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
import kotlinx.coroutines.awaitCancellation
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
 * W4 (docs/batch-scope-identity-spec.md, 10.3 revision 36, 10.9; decision BP, 2026-11-29): the
 * raw path's session-error kind ([SessionBoundRpc.post] with `classifyErrors = true`, then
 * [sessionErrorKindOf]). The raw path NEVER produces DeletedAccount: an expired session (401 with
 * "JWT expired" in the decoded message) is JwtExpired, every other response failure is Other,
 * whatever the status, body, fields or headers. The library client (a Ktor MockEngine under the
 * client exactly as SupabaseProvider builds it) is kept as the reference for the expired-session
 * case and to show what the library itself decides. Also: the capture carries the lane's ticket,
 * and calls that did not opt in stay unclassified.
 *
 * Deliberate break: classify the decoded fields with the library classifier
 * (`Exception(fields).sessionErrorKind()`) → the never-DeletedAccount table fails.
 */
class SessionBoundRpcErrorKindTest {

    private sealed interface Reply {
        data class Respond(val status: Int, val body: String, val headers: Map<String, String> = emptyMap()) : Reply
        data object Throw : Reply
        /** The raw transport never answers (the raw path's timeout); the library is not asked. */
        data object Hang : Reply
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
                Reply.Throw, Reply.Hang -> throw IOException("scripted transport failure")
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
            Reply.Hang -> awaitCancellation()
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

    /** The library decides DeletedAccount for these; the raw path reports Other (decision BP). */
    @Test
    fun theDeletedAccountResponsesAreOtherOnTheRawPath() = runTest {
        listOf(
            Reply.Respond(
                409,
                """{"code":"23503","details":"Key (user_id)=(fixture) is not present in table \"users\".","hint":null,""" +
                    """"message":"insert or update on table \"profiles\" violates foreign key constraint \"profiles_user_id_fkey\""}""",
            ),
            Reply.Respond(400, """{"code":"P0001","details":null,"hint":null,"message":"User does not exist"}"""),
        ).forEach { r ->
            reply = r
            SessionRpc.entries.forEach { rpcName ->
                val (library, raw) = kinds(rpcName)
                assertEquals(SessionErrorKind.DeletedAccount, library, "${r.status} library ($rpcName)")
                assertEquals(SessionErrorKind.Other, raw, "${r.status} raw ($rpcName)")
            }
        }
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

    /** The raw path's kind alone, for [body] at [status] (and optional response headers). */
    private suspend fun rawKind(rpcName: SessionRpc, status: Int, body: String, headers: Map<String, String> = emptyMap()): SessionErrorKind? {
        reply = Reply.Respond(status, body, headers)
        return sessionErrorKindOf(assertIs<PushOutcome.Failed>(rpc().post(capture, rpcName, params, classifyErrors = true)))
    }

    /**
     * Decision BP: statuses × bodies × every opted-in RPC, the raw kind is never DeletedAccount
     * (and is Other: no body here carries the expired-session message at 401). Bodies: every
     * deleted-account marker the library recognises ("user" with "does not exist" / "not found" /
     * "deleted"; "foreign key" with "auth.users" / "user_id") whole in each of message, code, hint
     * and details; markers split across fields; the bare "not found" / "deleted" / "does not exist"
     * messages the library completes with its `User-Agent` header text; the foreign-key-on-user_id
     * response; malformed, partial, empty and non-JSON bodies; "JWT expired" outside the message.
     * The mislabelled-charset row can only be expressed as the response header plus the text the
     * raw transport hands over (the fake transport supplies a decoded string, not wire bytes).
     */
    @Test
    fun theRawPathNeverClassifiesADeletedAccount() = runTest {
        val markers = listOf("user does not exist", "user not found", "user deleted", "violates foreign key on auth.users", "foreign key on user_id")
        val whole = markers.flatMap { m ->
            listOf(
                """{"message":"$m"}""",
                """{"message":"x","code":"$m"}""",
                """{"message":"x","hint":"$m"}""",
                """{"message":"x","details":"$m"}""",
                """{"message":"x","details":{"text":"$m"}}""",
                """{"message":"x","details":["$m"]}""",
            )
        }
        val split = listOf(
            """{"message":"foreign","code":"key","hint":"user_id"}""",
            """{"message":"foreign","hint":"key constraint on user_id"}""",
            """{"message":"x","code":"foreign","hint":"key","details":"auth.users"}""",
            """{"message":"user","hint":"not","details":"found"}""",
            """{"message":"user does not","code":"exist"}""",
            """{"message":"user","details":"deleted"}""",
            """{"message":"foreign key","details":"user_id"}""",
        )
        val bare = listOf("Not found", "deleted", "does not exist").map { """{"code":"P0001","details":null,"hint":null,"message":"$it"}""" }
        val foreignKey = listOf(
            """{"code":"23503","details":"Key (user_id)=(fixture) is not present in table \"users\".","hint":null,""" +
                """"message":"insert or update on table \"profiles\" violates foreign key constraint \"profiles_user_id_fkey\""}""",
        )
        val malformed = listOf(
            """{"hint":"user deleted"}""",
            """{"details":"user not found"}""",
            """{"message":{"text":"user deleted"}}""",
            """[{"message":"user deleted"}]""",
            "\"user deleted\"",
            "",
            "user not found",
            """{"message":"User does not exist","hint":""",
        )
        val jwtElsewhere = listOf(
            """{"message":"x","code":"JWT expired"}""",
            """{"message":"x","hint":"JWT expired"}""",
            """{"message":"x","details":"JWT expired"}""",
        )
        val bodies = whole + split + bare + foreignKey + malformed + jwtElsewhere
        val statuses = listOf(400, 401, 403, 404, 409, 500)
        var rows = 0
        statuses.forEach { status ->
            bodies.forEach { body ->
                SessionRpc.entries.forEach { rpcName ->
                    assertEquals(SessionErrorKind.Other, rawKind(rpcName, status, body), "$status $body ($rpcName)")
                    rows++
                }
            }
        }
        // The mislabelled charset (the reviewer's response): a UTF-16 label on UTF-8 text.
        statuses.forEach { status ->
            SessionRpc.entries.forEach { rpcName ->
                val kind = rawKind(rpcName, status, """{"message":"not found"} """, mapOf("Content-Type" to "application/json; charset=UTF-16"))
                assertEquals(SessionErrorKind.Other, kind, "$status mislabelled charset ($rpcName)")
                rows++
            }
        }
        assertEquals(statuses.size * (bodies.size + 1) * SessionRpc.entries.size, rows)
    }

    /**
     * Decision BP: JwtExpired needs 401 AND the marker in the decoded message: the message "JWT
     * expired" at any other status is Other, and so is the marker in an unrelated field at 401
     * (covered by the table); at 401 any case of the marker in the message is JwtExpired.
     */
    @Test
    fun anExpiredSessionNeeds401AndTheMarkerInTheMessage() = runTest {
        SessionRpc.entries.forEach { rpcName ->
            listOf(400, 403, 404, 409, 500).forEach { status ->
                assertEquals(SessionErrorKind.Other, rawKind(rpcName, status, """{"code":"PGRST301","message":"JWT expired"}"""), "$status ($rpcName)")
            }
            assertEquals(SessionErrorKind.JwtExpired, rawKind(rpcName, 401, """{"message":"jwt EXPIRED"}"""), "401 any case ($rpcName)")
            assertEquals(SessionErrorKind.JwtExpired, rawKind(rpcName, 401, """{"code":"PGRST301","details":null,"hint":null,"message":"JWT expired"}"""), "401 ($rpcName)")
        }
    }

    /** The fallback the raw path records for a body the library cannot decode is the library's own. */
    @Test
    fun anUndecodableBodyKeepsOnlyTheLibrarysFallbackMessage() = runTest {
        reply = Reply.Respond(500, """{"hint":"user deleted","details":"x"}""")
        val outcome = assertIs<PushOutcome.Failed>(rpc().post(capture, SessionRpc.PushProviderCredentials, params, classifyErrors = true))
        assertEquals(RpcErrorBody(code = null, message = "Unknown error", hint = null, details = null), outcome.error)
    }

    /**
     * Review r4 part C, finding 5: a call that did not opt in is never classified, whatever the
     * failure: a transport failure and a timeout give null for the add-on overload and for a
     * general call with `classifyErrors = false`, and Other only for a call that opted in.
     *
     * Deliberate break: classify transport failures and timeouts without the opt-in check → the
     * unclassified rows fail.
     */
    @Test
    fun transportFailuresAndTimeoutsAreClassifiedOnlyForACallThatOptedIn() = runTest {
        val items = listOf(AddonPushItem(url = "https://addon.test/manifest.json", name = "One", enabled = true, sortOrder = 0))
        listOf(Reply.Throw to "transport failure", Reply.Hang to "timeout").forEach { (r, row) ->
            reply = r
            val addon = assertIs<PushOutcome.Failed>(rpc().post(capture, SLOT, items), row)
            assertEquals(if (r == Reply.Hang) PushFailure.TimedOut else PushFailure.Transport("IOException"), addon.failure, row)
            assertNull(sessionErrorKindOf(addon), "$row: add-on push")
            assertNull(sessionErrorKindOf(rpc().post(capture, SessionRpc.PushHomeCatalogSettings, params)), "$row: general call, no opt-in")
            assertNull(
                sessionErrorKindOf(rpc().post(capture, SessionRpc.PushHomeCatalogSettings, params, classifyErrors = false)),
                "$row: general call, classifyErrors = false",
            )
            assertEquals(
                SessionErrorKind.Other,
                sessionErrorKindOf(rpc().post(capture, SessionRpc.PushHomeCatalogSettings, params, classifyErrors = true)),
                "$row: opted in",
            )
        }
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
