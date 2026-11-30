package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityEpoch
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.core.identity.resetIdentityForTest
import com.nuvio.app.core.profile.ActiveProfileIdProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * W4 C3 part A test fixture (docs/batch-scope-identity-spec.md, 10.16.5): the Simkl singletons in
 * tvOS barrier mode over a fake engine ([SimklApi.engineForTest]), the JVM storages and a fake gate
 * driven through [IdentityRuntime.setForTest]. The active slot is [ProfileRepository.activeProfileId].
 * A switch moves the gate's scope to the new slot at a new epoch (so stamps taken before it are
 * stale), selects the profile and runs the auth load, as the fan-out does.
 *
 * Profiles: A = 1 with credential X, B = 2 with credential Y. Every token, id and name is fake.
 */
internal class SimklBarrierFixture {
    val engine = FakeEngine()
    private var epoch = IdentityEpoch(5)
    private val user = AccountKey.Account("fake-user-a")
    private var savedProvider: ActiveProfileIdProvider = ActiveProfileProvider.provider

    fun setUp(barrier: Boolean = true) {
        SimklTestHooks.resetForTest()
        savedProvider = ActiveProfileProvider.provider
        ActiveProfileProvider.provider = ActiveProfileIdProvider { ProfileRepository.activeProfileId }
        resetIdentityForTest(slot = A, serial = 1, activeSlot = { ProfileRepository.activeProfileId })
        IdentityGate.barrierMode = false
        SimklApi.engineForTest = engine
        drainSharedClient()
        wipeAll()
        IdentityGate.barrierMode = barrier
        openSlot(A)
        ProfileRepository.selectProfile(A)
    }

    fun tearDown() {
        SimklTestHooks.resetForTest()
        IdentityGate.barrierMode = false
        resetIdentityForTest()
        wipeAll()
        ProfileRepository.clearInMemory()
        ActiveProfileProvider.provider = savedProvider
        resetIdentityForTest()
    }

    /**
     * Earlier suites (base mode) can leave a background Simkl request in flight on the shared
     * [SimklApi.client]; its late 401 would run today's live-profile clear inside this test. One
     * public request through the same client waits for the request mutex, so every request queued
     * before it has finished (and had its effects) before the wipe.
     */
    private fun drainSharedClient() {
        engine.respond = { ok("{}") }
        runBlocking {
            withTimeout(30_000) {
                runCatching {
                    SimklApi.client.execute(
                        SimklApiRequest(method = SimklHttpMethod.GET, path = "/fixture/drain", requiresAuthentication = false),
                    )
                }
            }
        }
        engine.calls.clear()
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

    /** The gate Open on [slot] at a new epoch (a stamp taken before is stale). */
    fun openSlot(slot: Int) {
        epoch = epoch.next()
        IdentityRuntime.setForTest(openState(slot))
    }

    fun openState(slot: Int): BarrierState =
        BarrierState.initial(slot).copy(scope = IdentityScope(user, slot), latestAccount = user, epoch = epoch)

    /** The gate's state replaced by [transform] of the current one (a window, an apply). */
    fun setGate(transform: (BarrierState) -> BarrierState) {
        IdentityRuntime.setForTest(transform(IdentityRuntime.snapshot()))
    }

    /** A switch: the slot write (under the commit lock, as the barrier's), then the auth load. */
    fun switchTo(profile: Int) {
        IdentityLocks.withCommit {
            openSlot(profile)
            ProfileRepository.selectProfile(profile)
        }
        SimklAuthRepository.onProfileChanged(profile)
    }

    /** [switchTo] on another thread; it starts with the commit lock. */
    fun switchOnThread(profile: Int): Thread = thread(name = "simkl-test-switch", isDaemon = true) { switchTo(profile) }

    fun stamp(): WorkStamp = assertNotNull(IdentityGate.stamp(), "the gate is Open")

    fun connect(
        profile: Int,
        token: String,
        expiresAt: Long? = null,
        username: String? = null,
        hasFetchedUserSettings: Boolean = false,
        settingsWatermark: String? = null,
    ) {
        SimklAuthStorage.savePayload(
            profile,
            json.encodeToString(
                SimklAuthState(
                    accessToken = token,
                    tokenType = "bearer",
                    tokenExpiresAtEpochMs = expiresAt,
                    username = username,
                    hasFetchedUserSettings = hasFetchedUserSettings,
                    settingsActivityWatermark = settingsWatermark,
                    connectedAtEpochMs = 1L,
                ),
            ),
        )
    }

    /** [connect], then the auth load of [profile] (a credential change when it was already loaded). */
    fun load(profile: Int, token: String, username: String? = null) {
        connect(profile, token, username = username)
        SimklAuthRepository.onProfileChanged(profile)
    }

    fun storedAuth(profile: Int): SimklAuthState? =
        SimklAuthStorage.loadPayload(profile)?.trim()?.takeIf(String::isNotEmpty)?.let { json.decodeFromString(it) }

    fun storeSnapshotFile(profile: Int, payload: String) = SimklSyncStorage.savePayload(profile, payload)

    fun snapshotFile(profile: Int): String? = SimklSyncStorage.loadPayload(profile)

    // --- Snapshot helpers (W4 C3 part B) -----------------------------------------

    /** The sync side of a profile load, as the fan-out runs it: reset, then the active profile's file. */
    fun loadSync() = SimklSyncRepository.onProfileChanged()

    /** [switchTo], then the sync reload of the new profile, as the fan-out does. */
    fun switchWithSync(profile: Int) {
        switchTo(profile)
        loadSync()
    }

    fun storeSnapshot(profile: Int, snapshot: SimklSyncSnapshot) = storeSnapshotFile(profile, json.encodeToString(snapshot))

    fun storedSnapshot(profile: Int): SimklSyncSnapshot? =
        snapshotFile(profile)?.trim()?.takeIf(String::isNotEmpty)?.let { json.decodeFromString(it) }

    fun syncState(): SimklSyncUiState = SimklSyncRepository.state.value

    /** A held engine response: the first call to [path] waits (bounded) until [release]. */
    fun holdResponse(path: String, response: () -> RawHttpResponse, others: (FakeEngine.Call) -> RawHttpResponse = { ok("{}") }): HeldResponse {
        val held = HeldResponse(path)
        engine.respond = { call ->
            if (call.path == path && held.entered.count > 0L) {
                held.entered.countDown()
                check(held.released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "response $path timed out" }
                held.override?.invoke() ?: response()
            } else {
                others(call)
            }
        }
        return held
    }

    class HeldResponse(val path: String) {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        @Volatile var override: (() -> RawHttpResponse)? = null

        fun awaitEntered() = assertTrue(entered.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS), "entered $path")
        fun release() = released.countDown()
    }

    fun captureAuth(requested: Int? = null): SimklAuthOperation =
        assertNotNull(SimklAuthRepository.beginAuthOperation(stamp(), requested, "test"), "captured")

    /** A hold at [point]: the first thread to reach it waits (bounded) until [release]. */
    fun holdAt(point: String): Hold {
        val hold = Hold(point)
        SimklTestHooks.pauseForTest = { reached ->
            if (reached == point && hold.reached.count > 0L) {
                hold.reached.countDown()
                check(hold.released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "hold $point timed out" }
            }
        }
        return hold
    }

    class Hold(val point: String) {
        val reached = CountDownLatch(1)
        val released = CountDownLatch(1)

        fun awaitReached() = assertTrue(reached.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS), "reached $point")
        fun release() = released.countDown()
    }

    class FakeEngine : SimklHttpEngine {
        data class Call(val method: String, val path: String, val authorization: String?)

        val calls = CopyOnWriteArrayList<Call>()

        @Volatile
        var respond: suspend (Call) -> RawHttpResponse = { error("no response configured") }

        override suspend fun execute(method: String, url: String, headers: Map<String, String>, body: String): RawHttpResponse {
            val call = Call(
                method = method,
                path = URI(url).path,
                authorization = headers.entries.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }?.value,
            )
            calls += call
            return respond(call)
        }
    }

    companion object {
        const val A = 1
        const val B = 2
        const val TOKEN_X = "fake-token-x"
        const val TOKEN_Y = "fake-token-y"
        const val HOLD_TIMEOUT_S = 10L

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        const val W1 = "2026-01-01T00:00:00Z"
        const val W2 = "2026-01-02T00:00:00Z"
        const val MOVIE_IMDB = "tt9000001"

        fun showJson(id: Long, title: String) =
            """{"status":"watching","show":{"title":"$title","ids":{"simkl":$id}}}"""

        fun activitiesJson(all: String, showsCompleted: String? = null, settings: String? = null): String {
            val completed = showsCompleted?.let { ""","completed":"$it"""" }.orEmpty()
            val settingsPart = settings?.let { ""","settings":{"all":"$it"}""" }.orEmpty()
            return """{"all":"$all"$settingsPart,"tv_shows":{"all":"$all"$completed}}"""
        }

        /** An initialized snapshot with one show, at watermark [W1]. */
        fun seeded(showId: Long, lastCheckedAtEpochMs: Long? = 1L, playback: List<SimklPlaybackSession> = emptyList()): SimklSyncSnapshot =
            json.decodeFromString<SimklAllItemsResponse>("""{"shows":[${showJson(showId, "Fake Seeded Show $showId")}]}""")
                .let { items ->
                    SimklSyncSnapshot(
                        isInitialized = true,
                        watermark = W1,
                        activities = json.decodeFromString<SimklActivities>(activitiesJson(all = W1)),
                        entries = items.entriesFor(SimklMediaType.SHOWS),
                        playback = playback,
                        lastSyncedAtEpochMs = 1L,
                        lastCheckedAtEpochMs = lastCheckedAtEpochMs,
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

        /** Waits (bounded) until [worker] is blocked on a monitor (the commit lock in these tests). */
        fun awaitBlocked(worker: Thread, timeoutMs: Long = 5_000): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (worker.state == Thread.State.BLOCKED) return true
                Thread.sleep(10)
            }
            return false
        }
    }
}
