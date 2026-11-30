package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.HOLD_TIMEOUT_S
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * W4 C3 fix round 1, F4 (review B3 / C2): a refused stale refresh never records a coalescible
 * completion for the live generation. The review's schedule: A's pull refresh is stamped (`sA`); a
 * switch to B completes (B's snapshot loaded); the stale refresh for A runs, and B's refresh is
 * queued right behind it on the refresh gate (it is launched while the stale one is held at
 * `beforeRefreshCapture`, if it ever gets there). B's refresh must actually run: its requests reach
 * the fake engine with B's token, and nothing goes out with A's.
 * Break: today's entry (the live generation read with no stamp check, and no stamp check in
 * `shouldRun`): the stale refresh enters the gate for B's generation, its capture is refused, the
 * gate records the run, and B's queued refresh coalesces (no request with B's token).
 */
class SimklStaleRefreshCoalesceTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun theNewProfilesQueuedRefreshRunsBehindAStaleOne() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(B, seeded(showId = 602))
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 601))
        fx.loadSync()
        fx.engine.respond = { ok(activitiesJson(all = W1)) }
        val staleA = fx.stamp()
        fx.switchWithSync(B)
        assertTrue(fx.syncState().hasLoaded, "B's snapshot loaded")

        // Only the stale refresh's own thread is held (B's refresh passes the same point).
        val hold = SimklBarrierFixture.Hold(SimklTestHooks.BEFORE_REFRESH_CAPTURE)
        SimklTestHooks.pauseForTest = { point ->
            // startsWith: in coroutine debug mode the running thread's name carries " @coroutine#N".
            if (point == hold.point && Thread.currentThread().name.startsWith(STALE_THREAD) && hold.reached.count > 0L) {
                hold.reached.countDown()
                check(hold.released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "hold ${hold.point} timed out" }
            }
        }
        val stale = thread(name = STALE_THREAD, isDaemon = true) {
            runBlocking {
                SimklSyncRepository.refreshStamped(TrackingRefreshIntent.INVALIDATED, SimklRefreshOrigin.WATCHED_ITEMS, requested = A, stamp = staleA)
            }
        }
        // Either the stale refresh entered the gate and is held before its capture, or it returned.
        val deadline = System.currentTimeMillis() + HOLD_TIMEOUT_S * 1_000
        while (stale.isAlive && !hold.reached.await(10, TimeUnit.MILLISECONDS)) {
            if (System.currentTimeMillis() > deadline) fail("the stale refresh neither returned nor reached its capture")
        }
        try {
            runBlocking {
                withTimeout(HOLD_TIMEOUT_S * 1_000) {
                    // UNDISPATCHED: B's refresh runs up to its first suspension (the refresh gate's
                    // mutex, when the stale one holds it) before launch returns, so it is queued
                    // before the stale one is released.
                    val ofB = launch(start = CoroutineStart.UNDISPATCHED) { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }
                    hold.release()
                    ofB.join()
                }
            }
        } finally {
            hold.release()
        }
        stale.join(10_000)
        assertFalse(stale.isAlive)

        val auth = fx.engine.calls.map { it.authorization }
        assertTrue("Bearer $TOKEN_Y" in auth, "B's refresh ran with B's token: $auth")
        assertFalse("Bearer $TOKEN_X" in auth, "nothing went out with A's token")
        assertTrue(hold.reached.count == 1L, "the stale refresh never entered the refresh gate")
    }

    private companion object {
        const val STALE_THREAD = "simkl-stale-refresh"
    }
}
