package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.HOLD_TIMEOUT_S
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.W1
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.activitiesJson
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 C3 fix round 2, G3 (review A2): the refresh gate coalesces by snapshot generation AND the
 * identity a refresh runs for. The review's schedule: a refresh on A's stamp E passes the gate's
 * `shouldRun` and is held inside it before its capture (`beforeRefreshCapture`); a same-slot auth
 * window closes and reopens (stamp E+1, the SAME snapshot generation G); a new refresh is queued
 * behind the held one; the old one is released and refused at its capture (its stamp is stale).
 * The new refresh must actually run: its request reaches the fake engine with A's token.
 * (b) Fix round 3: the same window, but the old refresh really ran (held after its request, at
 * `afterRefreshCheck`): its completion is recorded, and the new epoch's refresh, a different
 * identity at the same G, still runs (a second request).
 * Breaks: the gate keyed by the snapshot generation alone: (b) the new refresh coalesces against the
 * old one's run (one request only). Since fix round 3 a refused run records nothing, so (a) no
 * longer depends on the key; it stays as the review's schedule.
 */
class SimklEpochRefreshCoalesceTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun aNewEpochsQueuedRefreshRunsBehindARefusedOldEpochOne() {
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 801))
        fx.loadSync()
        assertTrue(fx.syncState().hasLoaded, "A's snapshot loaded")
        fx.engine.respond = { ok(activitiesJson(all = W1)) }
        val oldStamp = fx.stamp()

        // Only the old refresh's own thread is held (the new one passes the same point).
        val hold = SimklBarrierFixture.Hold(SimklTestHooks.BEFORE_REFRESH_CAPTURE)
        SimklTestHooks.pauseForTest = { point ->
            // startsWith: in coroutine debug mode the running thread's name carries " @coroutine#N".
            if (point == hold.point && Thread.currentThread().name.startsWith(OLD_THREAD) && hold.reached.count > 0L) {
                hold.reached.countDown()
                check(hold.released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "hold ${hold.point} timed out" }
            }
        }
        val old = thread(name = OLD_THREAD, isDaemon = true) {
            runBlocking {
                SimklSyncRepository.refreshStamped(TrackingRefreshIntent.INVALIDATED, SimklRefreshOrigin.WATCHED_ITEMS, requested = A, stamp = oldStamp)
            }
        }
        try {
            hold.awaitReached() // inside the gate, past shouldRun, before its capture
            fx.setGate { it.copy(window = TransitionKind.AccountPublished) } // a same-slot auth window opens
            fx.openSlot(A) // and closes: live on A again at a new epoch; no snapshot-generation bump
            assertTrue(fx.syncState().hasLoaded, "A's snapshot still loaded (nothing reset it)")
            runBlocking {
                withTimeout(HOLD_TIMEOUT_S * 1_000) {
                    // UNDISPATCHED: the new refresh runs up to its first suspension (the refresh
                    // gate's mutex, which the old one holds) before launch returns, so it is queued
                    // before the old one is released.
                    val fresh = launch(start = CoroutineStart.UNDISPATCHED) { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }
                    hold.release()
                    fresh.join()
                }
            }
        } finally {
            hold.release()
        }
        old.join(10_000)
        assertFalse(old.isAlive)

        val calls = fx.engine.calls.map { "${it.method} ${it.path} ${it.authorization}" }
        assertEquals(1, calls.count { it == "GET /sync/activities Bearer $TOKEN_X" }, "the new epoch's refresh ran, once (the refused old one sent nothing): $calls")
        assertTrue(fx.engine.calls.all { it.authorization == "Bearer $TOKEN_X" }, "only A's credential: $calls")
    }

    @Test
    fun aNewEpochsQueuedRefreshRunsBehindAnOldEpochOneThatRan() {
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 802))
        fx.loadSync()
        fx.engine.respond = { ok(activitiesJson(all = W1)) }
        val oldStamp = fx.stamp()
        val hold = SimklBarrierFixture.Hold(SimklTestHooks.AFTER_REFRESH_CHECK)
        SimklTestHooks.pauseForTest = { point ->
            if (point == hold.point && Thread.currentThread().name.startsWith(OLD_THREAD) && hold.reached.count > 0L) {
                hold.reached.countDown()
                check(hold.released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "hold ${hold.point} timed out" }
            }
        }
        val old = thread(name = OLD_THREAD, isDaemon = true) {
            runBlocking {
                SimklSyncRepository.refreshStamped(TrackingRefreshIntent.INVALIDATED, SimklRefreshOrigin.WATCHED_ITEMS, requested = A, stamp = oldStamp)
            }
        }
        try {
            hold.awaitReached() // the old refresh ran: captured, loading published, request sent
            fx.setGate { it.copy(window = TransitionKind.AccountPublished) }
            fx.openSlot(A) // a same-slot window: a new epoch, the same snapshot generation
            runBlocking {
                withTimeout(HOLD_TIMEOUT_S * 1_000) {
                    val fresh = launch(start = CoroutineStart.UNDISPATCHED) { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }
                    hold.release()
                    fresh.join()
                }
            }
        } finally {
            hold.release()
        }
        old.join(10_000)
        assertFalse(old.isAlive)
        val calls = fx.engine.calls.map { "${it.method} ${it.path} ${it.authorization}" }
        assertEquals(2, calls.count { it == "GET /sync/activities Bearer $TOKEN_X" }, "both refreshes ran: $calls")
    }

    private companion object {
        const val OLD_THREAD = "simkl-old-epoch-refresh"
    }
}
