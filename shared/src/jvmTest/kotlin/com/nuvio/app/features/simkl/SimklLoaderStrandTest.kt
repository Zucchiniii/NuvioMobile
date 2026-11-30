package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 generation table, install row; 10.16.5 `SimklLoaderStrandTest`, r4 finding 5): a
 * snapshot load overtaken by the install is re-read. A's file holds a cached library; A's loader is
 * held at `insideSnapshotLoad` (claim taken, file being read); the install's sync side runs
 * (`bumpGenerationForInstall`, called directly: the device-flow install is part C) with the new
 * credential; released, its publication is refused; the install's refresh then runs with the
 * engine failing: the state shows A's cached library, `hasLoaded` true, with the error.
 * Break: the install bump without the claim release (the claim strands: nothing ever publishes,
 * the refresh is never captured, the state stays empty).
 */
class SimklLoaderStrandTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun aLoadOvertakenByTheInstallIsReRead() = runBlocking {
        fx.load(A, TOKEN_X)
        val cached = seeded(showId = 101)
        fx.storeSnapshot(A, cached)
        assertFalse(fx.syncState().hasLoaded)

        val hold = fx.holdAt(SimklTestHooks.INSIDE_SNAPSHOT_LOAD)
        val loader = thread(name = "simkl-strand-loader", isDaemon = true) { SimklSyncRepository.ensureLoaded() }
        try {
            hold.awaitReached()
            fx.load(A, TOKEN_Y) // the install's credential change
            SimklSyncRepository.bumpGenerationForInstall()
        } finally {
            hold.release()
        }
        loader.join(15_000)
        assertFalse(loader.isAlive)
        assertFalse(fx.syncState().hasLoaded, "the overtaken load's publication was refused")

        fx.engine.respond = { ok("""{"error":"fake_failure","message":"Fake failure"}""", status = 400) }
        SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED)

        val state = fx.syncState()
        assertTrue(state.hasLoaded)
        assertEquals(cached, state.snapshot, "the cached library is shown")
        assertNotNull(state.errorMessage, "with the refresh's error")
        assertEquals(listOf("Bearer $TOKEN_Y"), fx.engine.calls.map { it.authorization }, "the refresh ran with the new credential")
    }
}
