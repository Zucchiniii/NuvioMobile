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

    /**
     * Review r4 part C, finding 4: the raw path decodes an error body exactly as the library's
     * `PostgrestImpl.parseErrorResponse` does (the library's own serializer and Json; on a
     * SerializationException the "Unknown error" fallback with no other field), so partial or
     * malformed bodies are classified as the library classifies them. A wrong DeletedAccount here
     * signs a person out and wipes their data.
     *
     * Deliberate break: decode field by field again (accept a body without `message`) → the
     * hint-only and details-only rows give DeletedAccount on the raw path and fail.
     */
    @Test
    fun malformedAndPartialErrorBodiesGetTheLibrarysKindOnTheRawPath() = runTest {
        val rows = listOf(
            Triple("500 hint only", Reply.Respond(500, """{"hint":"user deleted"}"""), SessionErrorKind.Other),
            Triple("500 details only", Reply.Respond(500, """{"details":"user not found"}"""), SessionErrorKind.Other),
            Triple("500 code and hint, no message", Reply.Respond(500, """{"code":"P0001","hint":"user does not exist"}"""), SessionErrorKind.Other),
            Triple("500 message of the wrong type", Reply.Respond(500, """{"message":{"text":"x"},"hint":"user deleted"}"""), SessionErrorKind.Other),
            Triple("500 message null", Reply.Respond(500, """{"message":null,"hint":"user deleted"}"""), SessionErrorKind.Other),
            Triple("500 a JSON array", Reply.Respond(500, """[{"message":"user deleted"}]"""), SessionErrorKind.Other),
            Triple("500 a JSON string", Reply.Respond(500, "\"user deleted\""), SessionErrorKind.Other),
            Triple("500 empty body", Reply.Respond(500, ""), SessionErrorKind.Other),
            Triple("500 not JSON", Reply.Respond(500, "user not found"), SessionErrorKind.Other),
            Triple("500 hint of the wrong type", Reply.Respond(500, """{"message":"user deleted","hint":5}"""), SessionErrorKind.Other),
            Triple("500 code of the wrong type", Reply.Respond(500, """{"message":"user deleted","code":{"a":1}}"""), SessionErrorKind.Other),
            Triple("500 marker in an unknown field", Reply.Respond(500, """{"message":"x","extra":"user deleted"}"""), SessionErrorKind.Other),
            Triple("500 truncated JSON", Reply.Respond(500, """{"message":"User does not exist","hint":"""), SessionErrorKind.Other),
            Triple(
                "400 well-formed deleted account",
                Reply.Respond(400, """{"code":"P0001","details":null,"hint":null,"message":"User does not exist"}"""),
                SessionErrorKind.DeletedAccount,
            ),
            Triple(
                "500 well-formed, marker in hint",
                Reply.Respond(500, """{"code":"P0001","details":null,"hint":"user deleted","message":"boom"}"""),
                SessionErrorKind.DeletedAccount,
            ),
            Triple(
                "401 expired JWT",
                Reply.Respond(401, """{"code":"PGRST301","details":null,"hint":null,"message":"JWT expired"}"""),
                SessionErrorKind.JwtExpired,
            ),
        )
        rows.forEach { (row, body, expected) ->
            reply = body
            assertSameKind(expected, row)
        }
    }

    /**
     * Review r5 part C, finding 1: the raw path runs the library's classifier on the library's own
     * exception, so a marker completed only by text the library inserts (the header name
     * `User-Agent` supplies "user") gets the library's kind on the raw path too. Until r5 the raw
     * path classified the body fields alone and gave Other here; the brief asks for the library's
     * result, quirks included.
     */
    @Test
    fun aMarkerCompletedOnlyByTextTheLibraryInsertsGetsTheLibrarysKindOnTheRawPath() = runTest {
        listOf("Not found", "deleted", "does not exist").forEach { message ->
            reply = Reply.Respond(500, """{"code":"P0001","details":null,"hint":null,"message":"$message"}""")
            assertSameKind(SessionErrorKind.DeletedAccount, "500 \"$message\", \"user\" from the User-Agent header name")
        }
    }

    /**
     * Review r5 part C, finding 1: markers split across valid fields. The library's exception puts
     * labels (`Code:`, `Hint:`, `Details:`, newlines, details as JSON text) between the fields, so
     * a phrase no single field holds is never a marker; joining the decoded fields with spaces made
     * `foreign key user_id` out of the reviewer's body and read DeletedAccount. Every row is
     * compared with the library client's kind for the same response.
     *
     * Deliberate break: classify the decoded fields joined with spaces again → the split rows give
     * DeletedAccount / JwtExpired on the raw path and fail.
     */
    @Test
    fun markersSplitAcrossValidFieldsGetTheLibrarysKindOnTheRawPath() = runTest {
        val rows = listOf(
            Triple("the reviewer's body", """{"message":"foreign","code":"key","hint":"user_id"}""", SessionErrorKind.Other),
            Triple("message|hint", """{"message":"foreign","hint":"key constraint on user_id"}""", SessionErrorKind.Other),
            Triple("code|hint|details", """{"message":"x","code":"foreign","hint":"key","details":"auth.users"}""", SessionErrorKind.Other),
            Triple("hint|details", """{"message":"x","hint":"foreign","details":"key user_id"}""", SessionErrorKind.Other),
            Triple("message|details", """{"message":"violates foreign","details":"key on user_id"}""", SessionErrorKind.Other),
            Triple("jwt|expired, message|code", """{"message":"jwt","code":"expired"}""", SessionErrorKind.Other),
            Triple("jwt|expired, hint|details", """{"message":"x","hint":"jwt","details":"expired"}""", SessionErrorKind.Other),
            Triple("does not|exist, message|code", """{"message":"user does not","code":"exist"}""", SessionErrorKind.Other),
            Triple("not|found, hint|details", """{"message":"user","hint":"not","details":"found"}""", SessionErrorKind.Other),
            Triple("details as a JSON object", """{"message":"x","details":{"a":"foreign key","b":"user_id"}}""", SessionErrorKind.DeletedAccount),
            Triple("whole marker in details", """{"message":"x","details":"violates foreign key on user_id"}""", SessionErrorKind.DeletedAccount),
            Triple("whole marker in code", """{"message":"x","code":"jwt expired"}""", SessionErrorKind.JwtExpired),
        )
        rows.forEach { (row, body, expected) ->
            listOf(409, 500).forEach { status ->
                reply = Reply.Respond(status, body)
                assertSameKind(expected, "$status $row")
            }
        }
    }

    /**
     * Review r5 part C, finding 1: the exception the raw path classifies is the library's own, built
     * as the library builds it: same class, same message (labelled fields, masked URL, masked
     * request headers in the library's order, HTTP method), same `error` and `description`, same
     * status, for the same response. Covers bodies with newlines and JSON details, which the
     * library's `trimIndent` and JSON printing reshape.
     */
    @Test
    fun theRawPathsExceptionIsTheLibrarysExceptionForTheSameResponse() = runTest {
        val bodies = listOf(
            409 to """{"message":"foreign","code":"key","hint":"user_id"}""",
            401 to """{"code":"PGRST301","details":null,"hint":null,"message":"JWT expired"}""",
            500 to """{"message":"line one\n    line two","hint":"  indented","details":{"k":["v",1]}}""",
            500 to """{"message":"x","details":"a\nb"}""",
            502 to "Bad gateway",
            500 to "",
        )
        val headers = SessionBoundRpc.pushHeaders(capture, SupabaseProvider.userAgent)
        bodies.forEach { (status, body) ->
            reply = Reply.Respond(status, body)
            SessionRpc.entries.forEach { rpcName ->
                val row = "$status $body ($rpcName)"
                val thrown = assertIs<io.github.jan.supabase.postgrest.exception.PostgrestRestException>(
                    runCatching { library.postgrest.rpc(rpcName.function, params) }.exceptionOrNull(),
                    row,
                )
                val built = libraryRestException(
                    url = capture.restBaseUrl + rpcName.path,
                    requestHeaders = headers,
                    requestBody = params.toString(),
                    response = RawHttpResponse(status, "", capture.restBaseUrl + rpcName.path, body, mapOf("content-type" to "application/json")),
                )
                assertEquals(thrown.message, built.message, "$row: message")
                assertEquals(thrown.error, built.error, "$row: error")
                assertEquals(thrown.description, built.description, "$row: description")
                assertEquals(thrown.statusCode, built.statusCode, "$row: status")
                assertEquals(thrown.sessionErrorKind(), built.sessionErrorKind(), "$row: kind")
            }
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
