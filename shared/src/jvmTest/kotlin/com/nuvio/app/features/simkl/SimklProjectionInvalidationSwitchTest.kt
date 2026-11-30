package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * W4 C3 fix round 1, F2 (review B1): `invalidateProjections()` in barrier mode bumps the version of
 * the CURRENT state. A's snapshot is loaded; an invalidation is held at
 * `beforeProjectionInvalidation`; a switch to B and B's load complete; released: the published
 * snapshot is still B's, B's claim stands (`snapshotIfLive(B)` returns B's), and the version moved
 * on B's state.
 * Break: today's read-then-write with the hold between the read and the write (A's state is written
 * back over B's).
 */
class SimklProjectionInvalidationSwitchTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun anInvalidationAcrossASwitchKeepsBsSnapshot() {
        val ofA = seeded(showId = 401)
        val ofB = seeded(showId = 402)
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(B, ofB)
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, ofA)
        fx.loadSync()
        assertEquals(ofA, fx.syncState().snapshot)

        val hold = fx.holdAt(SimklTestHooks.BEFORE_PROJECTION_INVALIDATION)
        val invalidation = thread(name = "simkl-test-invalidate", isDaemon = true) { SimklSyncRepository.invalidateProjections() }
        try {
            hold.awaitReached()
            fx.switchWithSync(B)
            assertEquals(ofB, fx.syncState().snapshot, "B's snapshot published")
        } finally {
            hold.release()
        }
        invalidation.join(10_000)
        assertFalse(invalidation.isAlive)

        val state = fx.syncState()
        assertEquals(ofB, state.snapshot, "still B's snapshot")
        assertTrue(state.hasLoaded)
        assertEquals(1L, state.projectionVersion, "the bump landed on B's state")
        assertEquals(ofB, SimklSyncRepository.snapshotIfLive(fx.stamp(), B), "B's claim and publication stand")
    }
}
