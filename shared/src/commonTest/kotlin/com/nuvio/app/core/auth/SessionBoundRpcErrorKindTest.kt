package com.nuvio.app.core.auth

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.network.BackendRateLimitCoordinator
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.sync.putSyncOriginClientId
import com.nuvio.app.features.addons.AddonPushItem
import com.nuvio.app.features.addons.RawHttpResponse
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.errors.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.3 revision 36, 10.9): the same failing responses fed to
 * the library client (a Ktor MockEngine under the client exactly as SupabaseProvider builds it) and
 * to the raw path ([SessionBoundRpc.post] with `classifyErrors = true`) give the same session-error
 * kind: `Throwable.sessionErrorKind()` on the library's exception, [sessionErrorKindOf] on the raw
 * outcome. Also: the capture carries the lane's ticket, and the add-on push stays unclassified.
 *
 * Deliberate break: map a 401 to [SessionErrorKind.Other] in [sessionErrorKindOf] → the expired-JWT
 * row fails.
 */
class SessionBoundRpcErrorKindTest {

    private sealed interface Reply {
        data class Respond(val status: Int, val body: String, val headers: Map<String, String> = emptyMap()) : Reply
        data object Throw : Reply
    }

    private var reply: Reply = Reply.Respond(204, "")
    private var clockMs = 1_000_000L
    private val libraryCooldown = BackendRateLimitCoordinator({ clockMs }, { clockMs += it })
    private val rawCooldown = BackendRateLimitCoordinator({ clockMs }, { clockMs += it })
    private lateinit var library: SupabaseClient

    @BeforeTest
    fun setUp() = runTest {
        IdentityGate.resetForTest()
        val engine = MockEngine { _ ->
            when (val r = reply) {
                is Reply.Respond -> respond(
                    content = r.body,
                    status = HttpStatusCode.fromValue(r.status),
                    headers = headersOf(*(r.headers + ("Content-Type" to "application/json")).map { (k, v) -> k to listOf(v) }.toTypedArray()),
                )
                Reply.Throw -> throw IOException("scripted transport failure")
            }
        }
        library = SupabaseProvider.buildClient(BACKEND, KEY, libraryCooldown, engine) {
            autoLoadFromStorage = false
            autoSaveToStorage = false
            alwaysAutoRefresh = false
            sessionManager = MemorySessionManager()
            codeVerifierCache = MemoryCodeVerifierCache()
        }
        library.auth.awaitInitialization()
        library.auth.importSession(
            UserSession(accessToken = ACCESS, refreshToken = "refresh-fixture", expiresIn = 3_600, tokenType = "bearer", user = null),
            autoRefresh = false,
        )
    }

    @AfterTest
    fun tearDown() = runTest { library.close() }

    private class FakeLane(val session: LaneSession?) : SessionLane {
        override suspend fun <T> run(block: (LaneSession?) -> T): T = block(session)
    }

    private val transport = PushTransport { url, _, _ ->
        when (val r = reply) {
            is Reply.Respond -> RawHttpResponse(r.status, "", url, r.body, r.headers.mapKeys { it.key.lowercase() })
            Reply.Throw -> throw IOException("scripted transport failure")
        }
    }

    private fun rpc(lane: SessionLane = FakeLane(LaneSession(ACCESS, null))) = SessionBoundRpc(
        lane = lane,
        transport = transport,
        rateLimit = rawCooldown,
        endpoint = { PushEndpoint("$BACKEND/rest/v1/", KEY) },
        userAgent = { SupabaseProvider.userAgent },
        nowEpochMs = { clockMs },
    )

    private val capture = PushCapture(ACCESS, "$BACKEND/rest/v1/", KEY)

    private val params = buildJsonObject {
        put("p_profile_id", SLOT)
        put("p_value", "fixture")
        putSyncOriginClientId()
    }

    /** The library's kind for its own exception, and the raw path's kind, for the current [reply]. */
    private suspend fun kinds(rpcName: SessionRpc = SessionRpc.PushProviderCredentials): Pair<SessionErrorKind, SessionErrorKind?> {
        val thrown = assertNotNull(runCatching { library.postgrest.rpc(rpcName.function, params) }.exceptionOrNull(), "the library throws")
        val outcome = rpc().post(capture, rpcName, params, classifyErrors = true)
        assertIs<PushOutcome.Failed>(outcome)
        return thrown.sessionErrorKind() to sessionErrorKindOf(outcome)
    }

    private suspend fun assertSameKind(expected: SessionErrorKind, row: String) {
        SessionRpc.entries.forEach { rpcName ->
            val (library, raw) = kinds(rpcName)
            assertEquals(expected, library, "$row: library kind ($rpcName)")
            assertEquals(library, raw, "$row: raw kind ($rpcName)")
        }
    }

    @Test
    fun anExpiredJwtIsAJwtExpiredSessionErrorOnBothPaths() = runTest {
        reply = Reply.Respond(401, """{"code":"PGRST301","details":null,"hint":null,"message":"JWT expired"}""")
        assertSameKind(SessionErrorKind.JwtExpired, "401 JWT expired")
    }

    @Test
    fun theDeletedAccountResponsesAreDeletedAccountOnBothPaths() = runTest {
        reply = Reply.Respond(
            409,
            """{"code":"23503","details":"Key (user_id)=(fixture) is not present in table \"users\".","hint":null,""" +
                """"message":"insert or update on table \"profiles\" violates foreign key constraint \"profiles_user_id_fkey\""}""",
        )
        assertSameKind(SessionErrorKind.DeletedAccount, "409 foreign key on user_id")
        reply = Reply.Respond(400, """{"code":"P0001","details":null,"hint":null,"message":"User does not exist"}""")
        assertSameKind(SessionErrorKind.DeletedAccount, "400 user does not exist")
    }

    @Test
    fun theOtherFailuresAreNotSessionErrorsOnEitherPath() = runTest {
        reply = Reply.Respond(403, """{"code":"42501","details":null,"hint":null,"message":"permission denied for function"}""")
        assertSameKind(SessionErrorKind.Other, "403")
        reply = Reply.Respond(500, """{"code":"P0001","details":null,"hint":null,"message":"boom"}""")
        assertSameKind(SessionErrorKind.Other, "500")
        reply = Reply.Respond(429, """{"message":"Too Many Requests"}""", mapOf("Retry-After" to "1"))
        assertSameKind(SessionErrorKind.Other, "429 rate limit")
        reply = Reply.Respond(502, "Bad gateway")
        assertSameKind(SessionErrorKind.Other, "502 not JSON")
        reply = Reply.Throw
        assertSameKind(SessionErrorKind.Other, "network error")
    }

    @Test
    fun aRawFailureKeepsItsStatusAndTheErrorBodysFields() = runTest {
        reply = Reply.Respond(401, """{"code":"PGRST301","details":null,"hint":"fixture hint","message":"JWT expired"}""")
        val outcome = assertIs<PushOutcome.Failed>(rpc().post(capture, SessionRpc.PushProfileSettingsBlob, params, classifyErrors = true))
        assertEquals(PushFailure.Rejected(401), outcome.failure)
        assertEquals(RpcErrorBody(code = "PGRST301", message = "JWT expired", hint = "fixture hint", details = null), outcome.error)
        assertEquals("RpcErrorBody(code=PGRST301)", outcome.error.toString(), "no message in toString")
    }

    /** The add-on push (and any call that does not opt in) is never classified: as W3a, a 401 is only Rejected. */
    @Test
    fun theAddonPushStaysUnclassified() = runTest {
        reply = Reply.Respond(401, """{"code":"PGRST301","message":"JWT expired"}""")
        val items = listOf(AddonPushItem(url = "https://addon.test/manifest.json", name = "One", enabled = true, sortOrder = 0))
        val addon = rpc().post(capture, SLOT, items)
        assertEquals(PushOutcome.Failed(PushFailure.Rejected(401)), addon)
        assertNull((addon as PushOutcome.Failed).error)
        assertNull(sessionErrorKindOf(addon))
        assertNull(sessionErrorKindOf(rpc().post(capture, SessionRpc.PushHomeCatalogSettings, params)))
        reply = Reply.Respond(204, "")
        assertNull(sessionErrorKindOf(rpc().post(capture, SessionRpc.PushHomeCatalogSettings, params, classifyErrors = true)), "delivered")
    }

    @Test
    fun theCaptureCarriesTheLanesTicket() = runTest {
        IdentityRuntime.resetForTest(slot = SLOT, serial = 4)
        val account = AccountKey.Account("user-capture")
        IdentityRuntime.setForTest(
            BarrierState.initial(SLOT).copy(scope = IdentityScope(account, SLOT), latestAccount = account, epoch = IdentityEpoch(2)),
        )
        val token = assertNotNull(IdentityGate.currentToken())
        val taken = assertNotNull(rpc(FakeLane(LaneSession(ACCESS, null, AuthTicket(7)))).capture(token))
        assertEquals(AuthTicket(7), taken.ticket)
        assertEquals(ACCESS, taken.accessToken)
    }

    private companion object {
        const val BACKEND = "https://backend.invalid"
        const val KEY = "publishable-fixture"
        const val ACCESS = "access-fixture"
        const val SLOT = 3
    }
}
