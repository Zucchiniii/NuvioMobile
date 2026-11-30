package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.profile.ActiveProfileIdProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 (docs/batch-scope-identity-spec.md, 10.16): a smoke of the Simkl barrier path through the
 * REAL repositories and client, in commonTest so it also runs on the tvOS simulator target, where
 * the barrier code ships and where the commit lock, coroutine dispatch and atomics are Kotlin/Native's.
 * The detailed suites are JVM-only (`jvmTest/.../simkl/`); this ports the smallest part of
 * `SimklBarrierFixture` with multiplatform APIs only (no threads: holds block a Default worker).
 *
 * Profiles: A = 1 (token X), B = 2 (token Y). Every token, id and title is fake.
 * Lock nesting (the spec's re-entrancy concern) is exercised by every case: a capture is
 * `commitBound` → `withLiveView`, a sink is `commitBound` → auth lock → state lock, a disconnect is
 * `withLiveView` → `commitBound` → `withLiveView`, and the fixture's switch runs the slot write
 * under the commit lock. So there is no separate re-entrancy case.
 */
class SimklBarrierSmokeTest {
    private val engine = FakeEngine()
    private var epoch = IdentityEpoch(5)
    private val user = AccountKey.Account("fake-user-a")
    private var savedProvider: ActiveProfileIdProvider = ActiveProfileProvider.provider
    private val releases = mutableListOf<CompletableDeferred<*>>()

    @BeforeTest
    fun setUp() {
        SimklTestHooks.resetForTest()
        savedProvider = ActiveProfileProvider.provider
        ActiveProfileProvider.provider = ActiveProfileIdProvider { ProfileRepository.activeProfileId }
        resetIdentityForTest(slot = A, serial = 1, activeSlot = { ProfileRepository.activeProfileId })
        IdentityGate.barrierMode = false
        SimklApi.engineForTest = engine
        drainSharedClient()
        wipeAll()
        IdentityGate.barrierMode = true
        openSlot(A)
        ProfileRepository.selectProfile(A)
    }

    @AfterTest
    fun tearDown() {
        // A failed case may have left a hold or an engine response waiting: free them first.
        releases.forEach { it.cancel() }
        SimklTestHooks.resetForTest()
        IdentityGate.barrierMode = false
        resetIdentityForTest()
        wipeAll()
        ProfileRepository.clearInMemory()
        ActiveProfileProvider.provider = savedProvider
        resetIdentityForTest()
    }

    // ---- fixture (ported from SimklBarrierFixture, multiplatform only)

    /** A request queued on the shared client by an earlier class must finish before the wipe. */
    private fun drainSharedClient() {
        engine.respond = { ok("{}") }
        runBlocking {
            withTimeout(TIMEOUT_MS) {
                runCatching {
                    SimklApi.client.execute(SimklApiRequest(method = SimklHttpMethod.GET, path = "/fixture/drain", requiresAuthentication = false))
                }
            }
        }
        engine.clear()
        engine.respond = { error("no response configured") }
    }

    private fun wipeAll() {
        for (profile in listOf(B, A)) {
            ProfileRepository.selectProfile(profile)
            SimklSyncRepository.clearLocalState()
            SimklAuthStorage.removeProfile(profile)
            SimklSyncStorage.removeProfile(profile)
        }
        SimklAuthRepository.clearLocalState()
    }

    private fun openSlot(slot: Int) {
        epoch = epoch.next()
        IdentityRuntime.setForTest(BarrierState.initial(slot).copy(scope = IdentityScope(user, slot), latestAccount = user, epoch = epoch))
    }

    /** A switch as the fan-out runs it: the slot write under the commit lock, the auth load, the sync load. */
    private fun switchTo(profile: Int) {
        IdentityLocks.withCommit {
            openSlot(profile)
            ProfileRepository.selectProfile(profile)
        }
        SimklAuthRepository.onProfileChanged(profile)
        SimklSyncRepository.onProfileChanged()
    }

    private fun connect(profile: Int, token: String) = SimklAuthStorage.savePayload(
        profile,
        json.encodeToString(SimklAuthState(accessToken = token, tokenType = "bearer", connectedAtEpochMs = 1L)),
    )

    private fun storedToken(profile: Int): String? =
        SimklAuthStorage.loadPayload(profile)?.trim()?.takeIf(String::isNotEmpty)?.let { json.decodeFromString<SimklAuthState>(it).accessToken }

    private fun file(profile: Int): String? = SimklSyncStorage.loadPayload(profile)

    private fun stored(profile: Int): SimklSyncSnapshot? =
        file(profile)?.trim()?.takeIf(String::isNotEmpty)?.let { json.decodeFromString(it) }

    /** B connected with a seeded file; A connected (X) with a seeded file, loaded on both sides. */
    private fun twoConnectedProfiles() {
        connect(B, TOKEN_Y)
        SimklSyncStorage.savePayload(B, json.encodeToString(seeded(showId = 202)))
        connect(A, TOKEN_X)
        SimklSyncStorage.savePayload(A, json.encodeToString(seeded(showId = 101)))
        SimklAuthRepository.onProfileChanged(A)
        SimklSyncRepository.onProfileChanged()
        assertTrue(SimklAuthRepository.isAuthenticated.value, "A loaded")
        assertTrue(SimklSyncRepository.state.value.hasLoaded, "A's snapshot loaded")
    }

    /** The refresh responses: activities at W2 (shows completed moved), then one delta show. */
    private fun refreshResponses(call: FakeEngine.Call): RawHttpResponse = when (call.path) {
        "/sync/activities" -> ok(activitiesJson(all = W2, showsCompleted = W2))
        "/sync/all-items" -> ok("""{"shows":[${showJson(DELTA_SHOW, "Fake Delta Show")}]}""")
        else -> ok("{}")
    }

    private fun <T> CompletableDeferred<T>.tracked(): CompletableDeferred<T> = also { releases += it }

    /** A hold at [point]: the first caller blocks its (Default) thread, bounded, until [released]. */
    private fun holdAt(point: String, reached: CompletableDeferred<Unit>, released: CompletableDeferred<Unit>) {
        SimklTestHooks.pauseForTest = { at ->
            // complete() is true for exactly one caller, so only the first arrival is held.
            if (at == point && reached.complete(Unit)) {
                runBlocking { withTimeout(TIMEOUT_MS) { released.await() } }
            }
        }
    }

    private fun real(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(TEST_TIMEOUT_MS) { block() } }

    private fun auths() = engine.calls().map { it.authorization }

    // ---- cases

    /** 1. A refresh on A sends X on every request and commits A's snapshot (state and A's file). */
    @Test
    fun aRefreshCapturesAsCredentialAndCommitsAsSnapshot() = real {
        twoConnectedProfiles()
        val bFile = file(B)
        engine.respond = ::refreshResponses

        val ok = async(Dispatchers.Default) { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }.await()

        assertTrue(ok, "the refresh committed")
        assertTrue(engine.calls().any { it.path == "/sync/all-items" }, "the delta was fetched: ${engine.calls()}")
        assertEquals(listOf("Bearer $TOKEN_X"), auths().distinct(), "every request carried X")
        val published = SimklSyncRepository.state.value.snapshot
        assertTrue(published.keys().any { "$DELTA_SHOW" in it }, "the delta show was published: ${published.keys()}")
        assertEquals(published, stored(A), "A's file holds the published snapshot")
        assertEquals(bFile, file(B), "B's file untouched")
    }

    /** 2. A refresh held after A's pre-send check; a switch to B; released: nothing reaches B, nothing carries Y. */
    @Test
    fun aStaleRefreshCommitsNothingAndNeverSendsTheNextProfilesToken() = real {
        twoConnectedProfiles()
        val aFile = file(A)
        val bFile = file(B)
        engine.respond = ::refreshResponses
        val reached = CompletableDeferred<Unit>().tracked()
        val released = CompletableDeferred<Unit>().tracked()
        holdAt(SimklTestHooks.AFTER_PRE_SEND, reached, released)
        var bState: SimklSyncSnapshot? = null

        val refresh = async(Dispatchers.Default) { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }
        try {
            withTimeout(TIMEOUT_MS) { reached.await() }
            switchTo(B)
            assertTrue(SimklAuthRepository.isAuthenticated.value, "B loaded")
            bState = SimklSyncRepository.state.value.snapshot
        } finally {
            released.complete(Unit)
        }
        assertFalse(withTimeout(TIMEOUT_MS) { refresh.await() }, "the stale refresh reports no commit")

        assertFalse("Bearer $TOKEN_Y" in auths(), "no request of A's refresh carried Y: ${engine.calls()}")
        assertEquals(listOf("/sync/activities Bearer $TOKEN_X"), engine.calls().map { "${it.path} ${it.authorization}" }, "the delta was never sent")
        assertEquals(bFile, file(B), "nothing written to B's file")
        assertEquals(aFile, file(A), "nor to A's")
        val published = SimklSyncRepository.state.value.snapshot
        assertFalse(published.keys().any { "$DELTA_SHOW" in it }, "nothing of A's result published")
        assertEquals(bState, published, "B's published snapshot unchanged")
    }

    /** 3. A's held request answered 401 after the switch to B: dropped; B and A's stored token untouched. */
    @Test
    fun aStale401IsDropped() = real {
        twoConnectedProfiles()
        val bFile = file(B)
        val op = assertNotNull(SimklAuthRepository.beginAuthOperation(IdentityGate.stamp(), A, "test"), "captured")
        val entered = CompletableDeferred<Unit>().tracked()
        val answer = CompletableDeferred<RawHttpResponse>().tracked()
        engine.respond = { entered.complete(Unit); answer.await() }

        val sent = async(Dispatchers.Default) { runCatching { SimklApi.client.execute(ACTIVITIES, op.credential) } }
        try {
            withTimeout(TIMEOUT_MS) { entered.await() }
            switchTo(B)
        } finally {
            answer.complete(ok("""{"error":"fake_unauthorized"}""", status = 401))
        }
        assertEquals(401, (withTimeout(TIMEOUT_MS) { sent.await() }.exceptionOrNull() as? SimklApiException)?.status)

        assertTrue(SimklAuthRepository.isAuthenticated.value, "B still connected")
        assertNull(SimklAuthRepository.uiState.value.errorMessage, "no rejection shown for B")
        assertEquals(TOKEN_Y, storedToken(B), "B's credential kept")
        assertEquals(bFile, file(B), "B's file kept")
        assertTrue(SimklSyncRepository.state.value.hasLoaded, "B's state kept")
        assertEquals(TOKEN_X, storedToken(A), "A's credential not cleared by a stale 401")
        assertEquals(listOf("Bearer $TOKEN_X"), auths())
    }

    /** 4. With A active, a refresh answered 401 clears A's credential and A's file only. */
    @Test
    fun aCurrent401ClearsOnlyItsOwnProfile() = real {
        twoConnectedProfiles()
        val bFile = file(B)
        engine.respond = { ok("""{"error":"fake_unauthorized"}""", status = 401) }

        assertFalse(async(Dispatchers.Default) { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }.await())

        assertEquals(listOf("Bearer $TOKEN_X"), auths().distinct())
        assertFalse(SimklAuthRepository.isAuthenticated.value, "A disconnected")
        assertNull(storedToken(A), "A's stored credential cleared")
        assertTrue(file(A).isNullOrEmpty(), "A's file written empty")
        assertEquals(TOKEN_Y, storedToken(B), "B's credential untouched")
        assertEquals(bFile, file(B), "B's file untouched")
        assertEquals(SimklConnectionMode.DISCONNECTED, SimklAuthRepository.uiState.value.mode)
    }

    /** 5. A disconnect on A clears A only; one for A after the switch to B is refused. */
    @Test
    fun aDisconnectIsBoundToItsProfile() = real {
        twoConnectedProfiles()
        val bFile = file(B)
        async(Dispatchers.Default) { SimklAuthRepository.onDisconnectRequested(A) }.await()
        assertNull(storedToken(A), "A's credential cleared")
        assertTrue(file(A).isNullOrEmpty(), "A's file written empty")
        assertEquals(TOKEN_Y, storedToken(B), "B's credential untouched")
        assertEquals(bFile, file(B), "B's file untouched")

        connect(A, TOKEN_X)
        SimklAuthRepository.onProfileChanged(A)
        switchTo(B)
        async(Dispatchers.Default) { SimklAuthRepository.onDisconnectRequested(A) }.await()
        assertTrue(SimklAuthRepository.isAuthenticated.value, "B still connected")
        assertEquals(TOKEN_Y, storedToken(B), "B untouched by A's refused disconnect")
        assertEquals(TOKEN_X, storedToken(A), "the refused disconnect cleared nothing")
        assertEquals(bFile, file(B))
        assertTrue(engine.calls().isEmpty(), "a disconnect sends nothing")
    }

    private class FakeEngine : SimklHttpEngine {
        data class Call(val method: String, val path: String, val authorization: String?)

        private val lock = SynchronizedObject()
        private val recorded = mutableListOf<Call>()

        @Volatile
        var respond: suspend (Call) -> RawHttpResponse = { error("no response configured") }

        fun calls(): List<Call> = synchronized(lock) { recorded.toList() }
        fun clear() = synchronized(lock) { recorded.clear() }

        override suspend fun execute(method: String, url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            val path = "/" + url.substringAfter("://").substringAfter('/').substringBefore('?')
            val call = Call(method, path, headers.entries.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }?.value)
            synchronized(lock) { recorded += call }
            // Read the responder (and any gate it awaits) before anything signals "entered".
            val responder = respond
            return responder(call)
        }
    }

    private companion object {
        const val A = 1
        const val B = 2
        const val TOKEN_X = "fake-token-x"
        const val TOKEN_Y = "fake-token-y"
        const val TIMEOUT_MS = 10_000L
        const val TEST_TIMEOUT_MS = 60_000L
        const val W1 = "2026-01-01T00:00:00Z"
        const val W2 = "2026-01-02T00:00:00Z"
        const val DELTA_SHOW = 9103L
        val ACTIVITIES = SimklApiRequest(method = SimklHttpMethod.GET, path = "/sync/activities")

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        fun showJson(id: Long, title: String) = """{"status":"watching","show":{"title":"$title","ids":{"simkl":$id}}}"""

        fun activitiesJson(all: String, showsCompleted: String? = null): String {
            val completed = showsCompleted?.let { ""","completed":"$it"""" }.orEmpty()
            return """{"all":"$all","tv_shows":{"all":"$all"$completed}}"""
        }

        /** An initialized snapshot with one show, at watermark [W1]. */
        fun seeded(showId: Long): SimklSyncSnapshot =
            json.decodeFromString<SimklAllItemsResponse>("""{"shows":[${showJson(showId, "Fake Seeded Show $showId")}]}""").let { items ->
                SimklSyncSnapshot(
                    isInitialized = true,
                    watermark = W1,
                    activities = json.decodeFromString<SimklActivities>(activitiesJson(all = W1)),
                    entries = items.entriesFor(SimklMediaType.SHOWS),
                    lastSyncedAtEpochMs = 1L,
                    lastCheckedAtEpochMs = 1L,
                )
            }

        fun SimklSyncSnapshot.keys(): Set<String> = entries.mapNotNull { it.stableKey() }.toSet()

        fun ok(body: String, status: Int = 200) = RawHttpResponse(
            status = status,
            statusText = "",
            url = "",
            body = body,
            headers = mapOf("content-type" to "application/json"),
        )
    }
}
