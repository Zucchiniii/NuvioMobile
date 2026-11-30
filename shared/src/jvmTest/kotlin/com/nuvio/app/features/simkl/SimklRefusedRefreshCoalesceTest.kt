package com.nuvio.app.features.simkl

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
 * W4 C3 fix round 3, H1 (review r3 finding 1): a barrier refresh that entered the refresh gate but
 * did not really run (here its capture is refused, `SnapshotNotLoaded`) records no coalescible
 * completion. The review's schedule: A's snapshot loader has claimed and read but not published
 * (held at `beforeLoaderPublication`); refresh R1 enters the gate, its capture is refused, and it is
 * held before leaving the gate (`afterRefreshCapture`); the loader publishes; refresh R2, for the
 * same identity and generation, queues behind R1; R1 exits. R2 must send its request.
 * Break: the barrier refresh on the recording entry (`runIfNeeded`, every run recorded): R2
 * coalesces against R1's refused run and sends nothing.
 */
class SimklRefusedRefreshCoalesceTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun aRefreshQueuedBehindARefusedOneForTheSameIdentityRuns() {
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 901))
        fx.engine.respond = { ok(activitiesJson(all = W1)) }
        val loaderHold = SimklBarrierFixture.Hold(SimklTestHooks.BEFORE_LOADER_PUBLICATION)
        val r1Hold = SimklBarrierFixture.Hold(SimklTestHooks.AFTER_REFRESH_CAPTURE)
        SimklTestHooks.pauseForTest = { point ->
            // startsWith: in coroutine debug mode the running thread's name carries " @coroutine#N".
            val name = Thread.currentThread().name
            val hold = when {
                point == loaderHold.point && name.startsWith(LOADER_THREAD) -> loaderHold
                point == r1Hold.point && name.startsWith(R1_THREAD) -> r1Hold
                else -> null
            }
            if (hold != null && hold.reached.count > 0L) {
                hold.reached.countDown()
                check(hold.released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "hold ${hold.point} timed out" }
            }
        }
        val loader = thread(name = LOADER_THREAD, isDaemon = true) { SimklSyncRepository.ensureLoaded() }
        var r1: Thread? = null
        try {
            loaderHold.awaitReached() // claimed and read, not published
            r1 = thread(name = R1_THREAD, isDaemon = true) {
                runBlocking { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }
            }
            r1Hold.awaitReached() // inside the gate, its capture refused (SnapshotNotLoaded)
            assertEquals(emptyList(), fx.engine.calls.toList(), "R1 sent nothing")
            loaderHold.release()
            loader.join(10_000)
            assertFalse(loader.isAlive)
            assertTrue(fx.syncState().hasLoaded, "the loader published")
            runBlocking {
                withTimeout(HOLD_TIMEOUT_S * 1_000) {
                    // UNDISPATCHED: R2 runs up to its first suspension (the refresh gate's mutex, held by
                    // R1) before launch returns, so it is queued before R1 is released.
                    val r2 = launch(start = CoroutineStart.UNDISPATCHED) { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) }
                    r1Hold.release()
                    r2.join()
                }
            }
        } finally {
            loaderHold.release()
            r1Hold.release()
        }
        r1?.join(10_000)
        assertFalse(r1?.isAlive ?: false)
        val calls = fx.engine.calls.map { "${it.method} ${it.path} ${it.authorization}" }
        assertEquals(1, calls.count { it == "GET /sync/activities Bearer $TOKEN_X" }, "R2 ran: $calls")
    }

    private companion object {
        const val LOADER_THREAD = "simkl-claimed-loader"
        const val R1_THREAD = "simkl-refused-refresh"
    }
}
