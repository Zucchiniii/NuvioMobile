package com.nuvio.app.core.auth

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.IdentityToken
import com.nuvio.app.core.network.BackendRateLimitCoordinator
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.sync.putSyncOriginClientId
import com.nuvio.app.features.addons.AddonPushItem
import com.nuvio.app.features.addons.AddonPushJson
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
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.errors.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Spec 9.2.10 rows "Raw request vs the current RPC", "Failure paths against the library",
 * "Cancellation during the send" and 9.2.11 `SessionBoundRpcTransportTest`: the library's own
 * `sync_push_addons` request, recorded on a Ktor MockEngine through the client exactly as
 * SupabaseProvider builds it, against the same push sent by [SessionBoundRpc.post] on a recording
 * fake transport that answers from the same script.
 */
class SessionBoundRpcTransportTest {

    /** One request as it left, on either path. Header names lower-cased; values as sent. */
    private data class Recorded(val method: String, val url: String, val headers: Map<String, String>, val body: String)

    private sealed interface Reply {
        data class Respond(val status: Int, val body: String = "", val headers: Map<String, String> = emptyMap()) : Reply
        data object Throw : Reply
        data object Hang : Reply
    }

    private var reply: Reply = Reply.Respond(204)
    private val libraryRequests = mutableListOf<Recorded>()
    private val libraryTimeouts = mutableListOf<Long?>()
    private val rawRequests = mutableListOf<Recorded>()

    /** A fake clock shared by both coordinators; a pause advances it and is recorded per side. */
    private var clockMs = 1_000_000L
    private val libraryPauses = mutableListOf<Long>()
    private val rawPauses = mutableListOf<Long>()
    private val libraryCooldown = BackendRateLimitCoordinator({ clockMs }, { libraryPauses += it; clockMs += it })
    private val rawCooldown = BackendRateLimitCoordinator({ clockMs }, { rawPauses += it; clockMs += it })

    private lateinit var library: SupabaseClient

    private val items = listOf(
        AddonPushItem(url = "https://addon-one.test/manifest.json", name = "One", enabled = true, sortOrder = 0),
        AddonPushItem(url = "https://addon-two.test/manifest.json", name = "", enabled = false, sortOrder = 1),
    )

    @BeforeTest
    fun setUp() = runTest {
        IdentityGate.resetForTest()
        val engine = MockEngine { data ->
            libraryRequests += data.recorded()
            libraryTimeouts += data.getCapabilityOrNull(HttpTimeoutCapability)?.requestTimeoutMillis
            when (val r = reply) {
                is Reply.Respond -> respond(
                    content = r.body,
                    status = HttpStatusCode.fromValue(r.status),
                    headers = headersOf(*r.headers.map { (k, v) -> k to listOf(v) }.toTypedArray()),
                )
                Reply.Throw -> throw IOException("scripted transport failure")
                Reply.Hang -> awaitCancellation()
            }
        }
        library = SupabaseProvider.buildClient(BACKEND, KEY, libraryCooldown, engine) {
            autoLoadFromStorage = false
            autoSaveToStorage = false
            alwaysAutoRefresh = false
            sessionManager = MemorySessionManager()
            codeVerifierCache = MemoryCodeVerifierCache()
        }
        // Review r1 #6: the Auth plugin's init launches `initDone` on its own scope, which sets
        // NotAuthenticated if the status is still Initializing: a check-then-set that, run after the
        // import below, dropped the session, so the library request went out with the publishable
        // key as its bearer. Wait for it first; the import then stands.
        library.auth.awaitInitialization()
        library.auth.importSession(
            UserSession(accessToken = ACCESS, refreshToken = "refresh-fixture", expiresIn = 3_600, tokenType = "bearer", user = null),
            autoRefresh = false,
        )
    }

    @AfterTest
    fun tearDown() = runTest { library.close() }

    private suspend fun HttpRequestData.recorded(): Recorded {
        val headers = buildMap {
            this@recorded.headers.entries().forEach { (name, values) -> put(name.lowercase(), values.joinToString(",")) }
            body.contentType?.let { put("content-type", it.toString()) }
        }
        return Recorded(method.value, url.toString(), headers, body.toByteArray().decodeToString())
    }

    private val transport = PushTransport { url, headers, body ->
        rawRequests += Recorded("POST", url, headers.mapKeys { it.key.lowercase() }, body)
        when (val r = reply) {
            is Reply.Respond -> RawHttpResponse(r.status, "", url, r.body, r.headers.mapKeys { it.key.lowercase() })
            Reply.Throw -> throw IOException("scripted transport failure")
            Reply.Hang -> awaitCancellation()
        }
    }

    private fun rpc(lane: SessionLane = FakeLane(LaneSession(ACCESS, null)), push: PushTransport = transport) = SessionBoundRpc(
        lane = lane,
        transport = push,
        rateLimit = rawCooldown,
        endpoint = { PushEndpoint("$BACKEND/rest/v1/", KEY) },
        userAgent = { SupabaseProvider.userAgent },
        nowEpochMs = { clockMs },
    )

    private val capture = PushCapture(ACCESS, "$BACKEND/rest/v1/", KEY)

    /** Exactly what AddonRepository.pushToServer sends today through the library. */
    private suspend fun libraryPush(slot: Int = SLOT) {
        val params = buildJsonObject {
            put("p_profile_id", slot)
            put("p_addons", AddonPushJson.encodeToJsonElement(items))
            putSyncOriginClientId()
        }
        library.postgrest.rpc("sync_push_addons", params)
    }

    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

    // ── The request itself ──────────────────────────────────────────────────────────────────────

    @Test
    fun rawRequestMatchesTheLibraryRequest() = runTest {
        libraryPush()
        val outcome = rpc().post(capture, SLOT, items)

        assertEquals(PushOutcome.Delivered(204), outcome)
        val lib = libraryRequests.single()
        val raw = rawRequests.single()
        assertEquals("Bearer $ACCESS", lib.headers["authorization"], "the library request carries the imported session")
        println("[transport] library headers: " + lib.headers.keys.sorted().joinToString())
        println("[transport] library content-type=${lib.headers["content-type"]} accept=${lib.headers["accept"]} prefer=${lib.headers["prefer"]} content-profile=${lib.headers["content-profile"]} platform=${lib.headers["x-supabase-client-platform"]}")
        assertEquals(lib.method, raw.method)
        assertEquals(lib.url, raw.url)
        assertEquals(lib.headers.keys.sorted(), raw.headers.keys.sorted(), "header names")
        lib.headers.forEach { (name, value) -> assertEquals(value, raw.headers[name], "header $name") }
        assertEquals(json(lib.body), json(raw.body), "parsed body")
        assertEquals(setOf("p_profile_id", "p_addons", "p_origin_client_id"), json(raw.body).keys)
    }

    /**
     * W4 (10.3): every RPC of [SessionRpc] goes out exactly as the library's own `rpc(function,
     * params)` request: method, URL, every header and the parsed body. Break: send every RPC to the
     * add-on path (`RPC_PATH`) in the general `post` → the URLs differ for the four new RPCs.
     */
    @Test
    fun everySessionRpcMatchesTheLibraryRequest() = runTest {
        val params = buildJsonObject {
            put("p_profile_id", SLOT)
            put("p_value", "fixture")
            putSyncOriginClientId()
        }
        SessionRpc.entries.forEach { rpcName ->
            libraryRequests.clear()
            rawRequests.clear()
            library.postgrest.rpc(rpcName.function, params)
            val outcome = rpc().post(capture, rpcName, params)
            assertEquals(PushOutcome.Delivered(204), outcome, "$rpcName")
            val lib = libraryRequests.single()
            val raw = rawRequests.single()
            assertEquals(lib.method, raw.method, "$rpcName method")
            assertEquals(lib.url, raw.url, "$rpcName url")
            assertTrue(raw.url.endsWith("/rest/v1/rpc/${rpcName.function}"), "$rpcName path")
            assertEquals(lib.headers.keys.sorted(), raw.headers.keys.sorted(), "$rpcName header names")
            lib.headers.forEach { (name, value) -> assertEquals(value, raw.headers[name], "$rpcName header $name") }
            assertEquals(json(lib.body), json(raw.body), "$rpcName body")
        }
    }

    /** W4 (10.3): the RPC set the spec names, the seed's name as `ProviderCredentialSync.seedSnapshot` sends it. */
    @Test
    fun theRpcSetIsTheSpecsSet() {
        assertEquals(
            listOf(
                "sync_push_addons", "sync_push_profile_settings_blob", "sync_push_home_catalog_settings",
                "sync_push_provider_credentials", "sync_seed_provider_credentials",
            ),
            SessionRpc.entries.map { it.function },
        )
        assertEquals(SessionBoundRpc.RPC_PATH, SessionRpc.PushAddons.path)
    }

    /**
     * W4 (10.3): the kept add-on overload sends the same bytes as the general call with the
     * add-on parameters. Break: build a different body in the overload → the bodies differ.
     */
    @Test
    fun theAddonOverloadDelegatesToTheGeneralPost() = runTest {
        rpc().post(capture, SLOT, items)
        rpc().post(capture, SessionRpc.PushAddons, SessionBoundRpc.pushParams(SLOT, items))
        val (viaOverload, viaGeneral) = rawRequests
        assertEquals(viaGeneral.url, viaOverload.url)
        assertEquals(viaGeneral.headers, viaOverload.headers)
        assertEquals(json(viaGeneral.body), json(viaOverload.body))
        assertEquals(json(SessionBoundRpc.pushBody(SLOT, items)), json(viaOverload.body))
    }

    @Test
    fun libraryRequestTimeoutIsTenSeconds() = runTest {
        libraryPush()
        assertEquals(listOf<Long?>(SessionBoundRpc.PUSH_TIMEOUT_MS), libraryTimeouts)
    }

    // ── Failure paths on the same script ────────────────────────────────────────────────────────

    @Test
    fun transportExceptionSendsExactlyOnceOnBothPaths() = runTest {
        reply = Reply.Throw
        assertFails { libraryPush() }
        val outcome = rpc().post(capture, SLOT, items)

        assertEquals(1, libraryRequests.size, "library retried")
        assertEquals(1, rawRequests.size, "raw path retried")
        assertIs<PushFailure.Transport>(assertIs<PushOutcome.Failed>(outcome).failure)
    }

    @Test
    fun unavailableWithRetryAfterRecordsCooldownOnBoth() = runTest {
        reply = Reply.Respond(503, body = "busy", headers = mapOf("Retry-After" to "7"))
        assertFails { libraryPush() }
        val outcome = rpc().post(capture, SLOT, items)

        assertEquals(1, libraryRequests.size)
        assertEquals(1, rawRequests.size)
        assertEquals(PushOutcome.Failed(PushFailure.Status(503, 4)), outcome)
        val start = clockMs
        libraryCooldown.awaitPermission()
        clockMs = start
        rawCooldown.awaitPermission()
        assertEquals(listOf(7_000L), libraryPauses, "library cooldown")
        assertEquals(listOf(7_000L), rawPauses, "raw cooldown")
    }

    @Test
    fun aRecordedCooldownDelaysTheNextRawSend() = runTest {
        rawCooldown.record("3")
        rpc().post(capture, SLOT, items)
        assertEquals(listOf(3_000L), rawPauses)
        assertEquals(1, rawRequests.size)
    }

    @Test
    fun unauthorizedIsFailedNotDelivered() = runTest {
        reply = Reply.Respond(401, body = """{"message":"JWT expired"}""")
        assertFails { libraryPush() }
        assertEquals(PushOutcome.Failed(PushFailure.Rejected(401)), rpc().post(capture, SLOT, items))
        reply = Reply.Respond(403)
        assertEquals(PushOutcome.Failed(PushFailure.Rejected(403)), rpc().post(capture, SLOT, items))
    }

    @Test
    fun errorBodyIsFailedWithStatusAndLengthOnly() = runTest {
        val body = """{"code":"P0001","message":"boom"}"""
        reply = Reply.Respond(500, body = body)
        assertFails { libraryPush() }
        assertEquals(1, libraryRequests.size)
        assertEquals(PushOutcome.Failed(PushFailure.Status(500, body.length)), rpc().post(capture, SLOT, items))
        assertEquals(1, rawRequests.size)
    }

    @Test
    fun aSlowServerTimesOutAtTenSeconds() = runTest {
        reply = Reply.Hang
        val outcome = rpc().post(capture, SLOT, items)
        assertEquals(PushOutcome.Failed(PushFailure.TimedOut), outcome)
        assertEquals(SessionBoundRpc.PUSH_TIMEOUT_MS, currentTime)
        assertEquals(1, rawRequests.size)
    }

    @Test
    fun cancellationDuringTheSendPropagates() = runTest {
        val sending = CompletableDeferred<Unit>()
        val push = PushTransport { url, headers, body ->
            rawRequests += Recorded("POST", url, headers, body)
            sending.complete(Unit)
            awaitCancellation()
        }
        var thrown: Throwable? = null
        var outcome: PushOutcome? = null
        val job = launch {
            try {
                outcome = rpc(push = push).post(capture, SLOT, items)
            } catch (error: Throwable) {
                thrown = error
                throw error
            }
        }
        sending.await()
        job.cancelAndJoin()
        assertIs<CancellationException>(thrown)
        assertNull(outcome)
        assertTrue(job.isCancelled)
    }

    // ── Capture ─────────────────────────────────────────────────────────────────────────────────

    private class FakeLane(var session: LaneSession?) : SessionLane {
        var runs = 0
        override suspend fun <T> run(block: (LaneSession?) -> T): T {
            runs++
            return block(session)
        }
    }

    private fun openAccountToken(): IdentityToken {
        IdentityRuntime.resetForTest(slot = SLOT, serial = 4)
        val account = AccountKey.Account("user-capture")
        IdentityRuntime.setForTest(
            BarrierState.initial(SLOT).copy(scope = IdentityScope(account, SLOT), latestAccount = account, epoch = IdentityEpoch(2)),
        )
        return assertNotNull(IdentityGate.currentToken())
    }

    @Test
    fun captureTakesTheLaneSessionAndTheEndpoint() = runTest {
        val token = openAccountToken()
        val lane = FakeLane(LaneSession(ACCESS, clockMs + 60_000))
        val taken = assertNotNull(rpc(lane).capture(token))
        assertEquals(1, lane.runs)
        assertEquals(ACCESS, taken.accessToken)
        assertEquals("$BACKEND/rest/v1/", taken.restBaseUrl)
        assertTrue(ACCESS !in taken.toString())
    }

    @Test
    fun captureRefusesAStaleTokenNoSessionAndAnExpiredToken() = runTest {
        val token = openAccountToken()
        val stale = token.copy(epoch = IdentityEpoch(1))
        assertNull(rpc(FakeLane(LaneSession(ACCESS, null))).capture(stale), "stale epoch")
        assertNull(rpc(FakeLane(null)).capture(token), "no session")
        assertNull(rpc(FakeLane(LaneSession(ACCESS, clockMs))).capture(token), "expiry already reached")
        assertNotNull(rpc(FakeLane(LaneSession(ACCESS, null))).capture(token), "unknown expiry")
    }

    private companion object {
        const val BACKEND = "https://backend.invalid"
        const val KEY = "publishable-fixture"
        const val ACCESS = "access-fixture"
        const val SLOT = 3
    }
}
