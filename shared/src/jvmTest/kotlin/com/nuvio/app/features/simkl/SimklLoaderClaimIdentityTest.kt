package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.HOLD_TIMEOUT_S
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.W2
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.activitiesJson
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.showJson
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 C3 fix round 2, G2 (review A3): every loader claim has its own id; a loader reads, publishes
 * or releases only while the current claim is its own. The review's schedule: loader L1 reads A's
 * snapshot (held at `beforeLoaderPublication`); an auth window closes the gate, so L1's publication
 * is refused and it releases its claim inside that step (held at `afterLoaderPublication`, before
 * its `finally`); the gate reopens on A with no snapshot-generation bump; L2 claims (same profile,
 * same generation) and reads (held at `beforeLoaderPublication`); L1's `finally` runs.
 * (a) L2's claim survives: a third load returns at once (publishes nothing); released, L2 publishes.
 * (b) The variant: a third load and a refresh run before L2 is released; whatever they do, what is
 * finally visible is what is stored (L2 never publishes an older read over a newer save).
 * Break: the claim compared by attributes (same profile, same generation, unpublished) instead of
 * by id: L1's `finally` releases L2's claim; (a) the third load claims and publishes, (b) the
 * refresh saves and publishes newer data and L2 then publishes its older read over it.
 */
class SimklLoaderClaimIdentityTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val cached = seeded(showId = 701)

    /** Holds keyed by (thread-name prefix, point); each is passed once, every other thread passes freely. */
    private class Holds {
        private val holds = ConcurrentHashMap<Pair<String, String>, SimklBarrierFixture.Hold>()

        fun at(threadPrefix: String, point: String): SimklBarrierFixture.Hold =
            SimklBarrierFixture.Hold(point).also { holds[threadPrefix to point] = it }

        fun install() {
            SimklTestHooks.pauseForTest = { point ->
                // startsWith: in coroutine debug mode the running thread's name carries " @coroutine#N".
                val name = Thread.currentThread().name
                val hold = holds.entries.firstOrNull { (key, _) -> key.second == point && name.startsWith(key.first) }?.value
                if (hold != null && hold.reached.count > 0L) {
                    hold.reached.countDown()
                    check(hold.released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "hold ${hold.point} on $name timed out" }
                }
            }
        }
    }

    /** Runs the schedule up to "L1's `finally` has run, L2 is held before its publication"; returns L2's thread and hold. */
    private fun scheduleUpToL1Finally(): Pair<Thread, SimklBarrierFixture.Hold> {
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, cached)
        assertFalse(fx.syncState().hasLoaded, "nothing loaded")
        val holds = Holds()
        val l1BeforePublish = holds.at(L1, SimklTestHooks.BEFORE_LOADER_PUBLICATION)
        val l1AfterPublish = holds.at(L1, SimklTestHooks.AFTER_LOADER_PUBLICATION)
        val l2BeforePublish = holds.at(L2, SimklTestHooks.BEFORE_LOADER_PUBLICATION)
        holds.install()

        val l1 = thread(name = L1, isDaemon = true) { SimklSyncRepository.ensureLoaded() }
        try {
            l1BeforePublish.awaitReached()
            fx.setGate { it.copy(window = TransitionKind.AccountPublished) } // an auth window: the gate closes
            l1BeforePublish.release()
            l1AfterPublish.awaitReached() // refused, released in its step; its `finally` not yet run
            assertFalse(fx.syncState().hasLoaded, "L1 published nothing")
            fx.openSlot(A) // the window ends: live again on A, no snapshot-generation bump
        } finally {
            l1BeforePublish.release()
        }
        val l2 = thread(name = L2, isDaemon = true) { SimklSyncRepository.ensureLoaded() }
        try {
            l2BeforePublish.awaitReached() // L2 claimed (same profile, same generation) and read
        } finally {
            l1AfterPublish.release() // L1's `finally`
        }
        l1.join(10_000)
        assertFalse(l1.isAlive, "L1 returned")
        return l2 to l2BeforePublish
    }

    @Test
    fun aRefusedLoadersFinallyLeavesTheReplacementClaim() {
        val (l2, l2Hold) = scheduleUpToL1Finally()
        try {
            SimklSyncRepository.ensureLoaded() // a third load: L2 still holds the claim, so it returns
            assertFalse(fx.syncState().hasLoaded, "the third load took no claim (L2's survived) and published nothing")
        } finally {
            l2Hold.release()
        }
        l2.join(10_000)
        assertFalse(l2.isAlive, "L2 returned")
        assertTrue(fx.syncState().hasLoaded, "L2 published")
        assertEquals(cached, fx.syncState().snapshot)
    }

    @Test
    fun aLoaderThatLostItsClaimNeverPublishesOverNewerData() {
        val (l2, l2Hold) = scheduleUpToL1Finally()
        fx.engine.respond = { call ->
            when (call.path) {
                "/sync/activities" -> ok(activitiesJson(all = W2, showsCompleted = W2))
                "/sync/all-items" -> ok("""{"shows":[${showJson(702, "Fake Show Newer")}]}""")
                else -> ok("{}")
            }
        }
        try {
            SimklSyncRepository.ensureLoaded() // a third load
            runBlocking { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) } // and a refresh
        } finally {
            l2Hold.release()
        }
        l2.join(10_000)
        assertFalse(l2.isAlive, "L2 returned")
        assertTrue(fx.syncState().hasLoaded, "a snapshot is published")
        assertEquals(fx.storedSnapshot(A), fx.syncState().snapshot, "what is visible is what is stored (no older read published over a newer save)")
    }

    private companion object {
        const val L1 = "simkl-loader-one"
        const val L2 = "simkl-loader-two"
    }
}
