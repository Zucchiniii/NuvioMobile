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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 snapshot sinks, 10.16.5 `SimklRefreshFailurePublicationTest`): the refresh's
 * failure publication is a publish section. (a) X's refresh request held and then failing, after the
 * profile was reconnected to Y: no failure state is published. (b) A fresh credential's first refresh
 * fails: its loading state and its failure state are both published.
 * Break: publish the failure unconditionally (today's generation-only `publishIfCurrent`; (a)
 * publishes X's error over Y).
 */
class SimklRefreshFailurePublicationTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val failure = """{"error":"fake_failure","message":"Fake failure"}"""

    private fun refreshHeld(path: String, during: () -> Unit) {
        val held = fx.holdResponse(path, { ok(failure, status = 400) })
        val worker = thread(name = "simkl-refresh-failure", isDaemon = true) {
            runBlocking { runCatching { SimklSyncRepository.refresh(TrackingRefreshIntent.INVALIDATED) } }
        }
        try {
            held.awaitEntered()
            during()
        } finally {
            held.release()
        }
        worker.join(15_000)
        assertFalse(worker.isAlive)
    }

    @Test
    fun aStaleCredentialsFailureIsNotPublished() {
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, seeded(showId = 101))
        fx.loadSync()
        refreshHeld("/sync/activities") { fx.load(A, TOKEN_Y) }
        assertEquals(listOf("Bearer $TOKEN_X"), fx.engine.calls.map { it.authorization })
        assertNull(fx.syncState().errorMessage, "no failure state published")
    }

    @Test
    fun aFreshCredentialsFirstFailurePublishesLoadingThenFailure() {
        fx.load(A, TOKEN_X)
        fx.loadSync() // no file: an empty, published snapshot
        var loadingSeen = false
        refreshHeld("/sync/all-items/shows") {
            loadingSeen = fx.syncState().isLoading && fx.syncState().errorMessage == null
        }
        assertTrue(loadingSeen, "the loading state was published")
        val state = fx.syncState()
        assertFalse(state.isLoading)
        assertTrue(state.hasLoaded)
        assertNotNull(state.errorMessage, "the failure state was published")
    }
}
