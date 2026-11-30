package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.HOLD_TIMEOUT_S
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.MOVIE_IMDB
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.W1
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.activitiesJson
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.awaitBlocked
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.authorized
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.pending
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.tokenFor
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingHistoryItem
import com.nuvio.app.features.tracking.TrackingListStatus
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import com.nuvio.app.features.tracking.TrackingScrobbleEvent
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * W4 C3 (10.16.3 lock order; 10.16.5 `SimklLockOrderTest`, `ThreadMXBean`): on every barrier path
 * the order is commit → `authLock` → `saveLock` → `stateLock` → storage, and nothing that takes the
 * commit lock (`admitted`, `admittedInView`, `beginCapture`, `commitBound`, `withLiveView`) runs
 * while `authLock`, `saveLock` or `stateLock` is held.
 *
 * (1) The spec's schedule: an auth sink (the settings store) held at `insideVerdict` holds the
 * commit lock, then `authLock`; a fan-out load on another thread is BLOCKED on the commit lock and
 * holds none of the Simkl locks; the recorder never sees `authLock` → commit.
 * (2) A tour of the barrier paths (loads, capture, every snapshot sink, the refresh with its
 * settings step, the five mutations and the three outer adapters, the removal loop, pull, the
 * 401, the disconnect, a closed gate, the account wipe, a switch, a device flow started, cancelled
 * and installed) under [SimklLockOrderRecorder]: every hold point, every live-view read and both
 * save hooks are probed; no probe sees a lower-ranked lock taken after a higher-ranked one, and
 * the save hooks run with neither the commit lock nor `authLock` held.
 * Break: one call into the commit lock from under `authLock` (`admitted` called from `loadLocked`).
 */
class SimklLockOrderTest {
    private val fx = SimklBarrierFixture()
    private val recorder = SimklLockOrderRecorder()
    private val pin = SimklFlowFixture.PinFake()

    @BeforeTest fun setUp() {
        fx.setUp()
        SimklTestHooks.pinEngineForTest = pin
    }

    @AfterTest fun tearDown() {
        recorder.uninstall()
        SimklAuthRepository.deviceFlowJobForTest()?.cancel()
        SimklAuthRepository.clearLocalState()
        fx.tearDown()
    }

    private val movie = TrackingMediaReference(kind = TrackingMediaKind.MOVIE, title = "Fake Film Order", ids = TrackingExternalIds(imdb = MOVIE_IMDB))
    private val acceptedBody = """{"added":{"movies":[{"to":"plantowatch","title":"Fake Film Order","ids":{"imdb":"$MOVIE_IMDB"}}]}}"""
    private val watched = WatchedItem(id = MOVIE_IMDB, type = "movie", name = "Fake Film Order", markedAtEpochMs = 1L)
    private val libraryItem = LibraryItem(id = MOVIE_IMDB, type = "movie", name = "Fake Film Order", savedAtEpochMs = 1L)
    private val planKey = simklLibraryStatusDefinitions.first { it.status == SimklListStatus.PLAN_TO_WATCH }.key
    private val sessions = listOf(SimklPlaybackSession(id = 31L, progress = 10.0))

    private fun progressEntry(sessionId: Long) = WatchProgressEntry(
        contentType = "movie",
        parentMetaId = "tt80000$sessionId",
        parentMetaType = "movie",
        videoId = "tt80000$sessionId",
        title = "Fake Progress $sessionId",
        lastPositionMs = 1_000L,
        durationMs = 10_000L,
        lastUpdatedEpochMs = 1L,
        progressKey = "simkl-playback:$sessionId",
    )

    private fun respondToEverything(unauthorizedActivities: Boolean = false) {
        fx.engine.respond = { call ->
            when {
                call.path == "/sync/activities" && unauthorizedActivities -> ok("{}", status = 401)
                call.path == "/sync/activities" -> ok(activitiesJson(all = W1, settings = "S1"))
                call.path == "/users/settings" -> ok("""{"user":{"name":"fake-name-order"}}""")
                call.path == "/sync/add-to-list" -> ok(acceptedBody)
                call.method == "DELETE" -> ok("", status = 204)
                call.path == "/sync/playback" -> ok("[]")
                else -> ok("{}")
            }
        }
    }

    private fun prepare() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(B, seeded(showId = 202))
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 101, playback = sessions))
        fx.loadSync()
    }

    private fun quietly(block: suspend () -> Unit) {
        runBlocking { runCatching { block() } }
    }

    private fun awaitUntil(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        fail("timed out waiting for: $what")
    }

    @Test
    fun anAuthSinkInsideItsVerdictBlocksTheFanOutLoadOnTheCommitLock() {
        prepare()
        val op = fx.captureAuth(A)
        fx.engine.respond = { ok("""{"user":{"name":"fake-name-order"}}""") }
        val reached = CountDownLatch(1)
        val released = CountDownLatch(1)
        var holderLocks: List<SimklLockOrderRecorder.Held> = emptyList()
        recorder.install { point ->
            if (point == SimklTestHooks.INSIDE_VERDICT && reached.count > 0L) {
                holderLocks = recorder.held()
                reached.countDown()
                check(released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "hold $point timed out" }
            }
        }
        val sink = thread(name = "simkl-order-sink", isDaemon = true) {
            runBlocking { SimklAuthRepository.fetchAndStoreUserSettings(op) }
        }
        var fanOut: Thread? = null
        try {
            assertTrue(reached.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS), "the sink reached its verdict")
            val outermostCommit = holderLocks.filter { it.rank == 0 }.maxOf { it.depth }
            val auth = holderLocks.single { it.rank == 1 }
            assertTrue(outermostCommit > auth.depth, "the sink took the commit lock before authLock: $holderLocks")

            val loader = thread(name = "simkl-order-fanout", isDaemon = true) { SimklAuthRepository.onProfileChanged(A) }
            fanOut = loader
            assertTrue(awaitBlocked(loader), "the fan-out load waits")
            val info = ManagementFactory.getThreadMXBean().getThreadInfo(longArrayOf(loader.id), true, false).single()
            assertEquals(System.identityHashCode(recorder.commit), info.lockInfo?.identityHashCode, "it waits for the commit lock")
            val fanOutHeld = info.lockedMonitors.map { it.identityHashCode }.toSet()
            for (lock in listOf(recorder.authLock, recorder.saveLock, recorder.stateLock)) {
                assertFalse(System.identityHashCode(lock) in fanOutHeld, "the waiting load holds no Simkl lock")
            }
        } finally {
            released.countDown()
        }
        sink.join(15_000)
        fanOut?.join(15_000)
        assertFalse(sink.isAlive)
        assertFalse(fanOut?.isAlive == true)
        assertEquals(emptyList(), recorder.violations.toList())
    }

    @Test
    fun everyBarrierPathTakesTheLocksInOrder() {
        val points = ConcurrentHashMap.newKeySet<String>()
        prepare()
        recorder.install { point -> points += point }
        respondToEverything()

        // Loads, the snapshot loader and the lazy forms.
        SimklAuthRepository.ensureLoaded(A)
        SimklAuthRepository.snapshot(A)
        SimklAuthRepository.onProfileChanged(A)
        SimklSyncRepository.ensureLoaded()

        // The refresh (capture, loading publication, settings step, verdict, save, publish).
        quietly { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }
        // The five mutations, the outer adapters, the removal loop, pull, settings.
        quietly { SimklMutationRepository.moveToList(A, listOf(movie), TrackingListStatus.PLAN_TO_WATCH) }
        quietly { SimklMutationRepository.removeFromList(A, listOf(movie)) }
        quietly { SimklMutationRepository.addToHistory(A, listOf(TrackingHistoryItem(media = movie))) }
        quietly { SimklMutationRepository.removeFromHistory(A, listOf(movie)) }
        quietly { SimklMutationRepository.scrobble(A, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(movie, 90.0)) }
        quietly { SimklWatchedSyncAdapter.push(A, listOf(watched)) }
        quietly { SimklWatchedSyncAdapter.delete(A, listOf(watched)) }
        quietly { SimklLibraryRepository.applyStatusMembership(A, libraryItem, mapOf(planKey to true)) }
        quietly { SimklProgressRepository.removeProgress(listOf(progressEntry(31L))) }
        quietly { SimklWatchedSyncAdapter.pull(A, 100) }
        quietly { SimklWatchedSyncAdapter.pullExtraWatchedKeys(A) }
        quietly { SimklAuthRepository.refreshUserSettings(A) }

        // A switch, a mutation on B, and back.
        fx.switchWithSync(B)
        quietly { SimklMutationRepository.moveToList(B, listOf(movie), TrackingListStatus.PLAN_TO_WATCH) }
        fx.switchWithSync(A)

        // A closed gate: loads and the snapshot loader drop.
        fx.setGate { it.copy(window = TransitionKind.AccountPublished) }
        SimklAuthRepository.ensureLoaded(A)
        SimklAuthRepository.snapshot(A)
        SimklSyncRepository.ensureLoaded()
        fx.openSlot(A)
        SimklSyncRepository.ensureLoaded()

        // A 401 for the current credential (the clear with its explicit destination).
        respondToEverything(unauthorizedActivities = true)
        quietly { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }
        respondToEverything()
        fx.load(A, TOKEN_X)
        fx.loadSync()

        // The disconnect, then the account wipe.
        SimklAuthRepository.onDisconnectRequested(A)
        fx.load(A, TOKEN_X)
        SimklAuthRepository.clearLocalState()
        SimklSyncRepository.clearLocalState()

        // A device flow: started (its code shown), cancelled; started again and installed.
        pin.poll = { pending() }
        SimklAuthRepository.onStartDeviceFlow(A)
        awaitUntil("the first code shown") { SimklAuthRepository.uiState.value.deviceUserCode != null }
        SimklAuthRepository.onCancelDeviceFlow(A)
        pin.poll = { code -> authorized(code) }
        SimklAuthRepository.onStartDeviceFlow(A)
        val installed = "Bearer ${tokenFor(SimklFlowFixture.PinFake.code(2))}"
        awaitUntil("the install's refresh sent") { fx.engine.calls.any { it.path == "/sync/activities" && it.authorization == installed } }
        awaitUntil("the install's refresh finished") { !fx.syncState().isLoading }
        SimklAuthRepository.deviceFlowJobForTest()?.let { job -> runBlocking { job.join() } }

        assertEquals(emptyList(), recorder.violations.toList())
        // Not vacuous: the probes ran under authLock, inside the sinks, the publish sections and the loads.
        assertTrue(recorder.probesUnderAuthLock.get() >= 20, "probes under authLock: ${recorder.probesUnderAuthLock.get()}")
        for (point in listOf(
            SimklTestHooks.AFTER_ENTRY_CHECK,
            SimklTestHooks.AFTER_PRE_SEND,
            SimklTestHooks.INSIDE_VERDICT,
            SimklTestHooks.INSIDE_PUBLISH,
            SimklTestHooks.BEFORE_LOAD_STEP,
            SimklTestHooks.INSIDE_LOAD_STEP,
            SimklTestHooks.INSIDE_SNAPSHOT_LOAD,
            SimklTestHooks.BEFORE_LOADER_PUBLICATION,
            SimklTestHooks.BEFORE_SNAPSHOT_RETURN,
            SimklTestHooks.BEFORE_SETTINGS_RETURN,
            SimklTestHooks.AFTER_OUTER_CAPTURE,
            SimklTestHooks.BEFORE_PULL_READ,
            SimklTestHooks.AFTER_REFRESH_CHECK,
            SimklTestHooks.BEFORE_DISCONNECT_CLEAR,
            SimklTestHooks.BEFORE_FLOW_CANCEL,
            SimklTestHooks.INSIDE_FLOW_START,
            SimklTestHooks.BEFORE_FLOW_EFFECT,
            SimklTestHooks.AFTER_FLOW_CHECK,
        )) {
            assertTrue(point in points, "hold point $point probed (seen: ${points.sorted()})")
        }
    }
}
