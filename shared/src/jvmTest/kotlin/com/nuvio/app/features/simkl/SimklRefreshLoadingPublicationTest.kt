package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/**
 * W4 C3 F9 (10.16.3 snapshot sinks, 10.16.5 `SimklRefreshLoadingPublicationTest`): a refresh for A
 * stamped before a switch to B and reaching its snapshot step after it (the switch lands before
 * `snapshotMutex`) never publishes B's state as loading: B keeps its `isLoading` false and its error,
 * and nothing is sent.
 * Break: keep today's unconditional loading assignment (B is shown loading with its error cleared).
 */
class SimklRefreshLoadingPublicationTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun aRefreshStampedForAProfileLeftBehindLeavesTheNextProfilesStateAlone() = runBlocking {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshot(B, seeded(showId = 202))
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 101))
        fx.loadSync()
        val stampA = fx.stamp()

        fx.switchWithSync(B)
        fx.engine.respond = { ok("""{"error":"fake_failure","message":"Fake failure"}""", status = 400) }
        SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) // B's own refresh fails: B shows an error
        val before = fx.syncState()
        val error = assertNotNull(before.errorMessage)
        fx.engine.calls.clear()

        SimklSyncRepository.refreshStamped(TrackingRefreshIntent.INVALIDATED, SimklRefreshOrigin.UNKNOWN, requested = null, stamp = stampA)

        val after = fx.syncState()
        assertFalse(after.isLoading, "B is not shown loading")
        assertEquals(error, after.errorMessage, "B's error is kept")
        assertEquals(before.snapshot, after.snapshot)
        assertEquals(emptyList(), fx.engine.calls.map { it.path }, "nothing sent")
    }
}
