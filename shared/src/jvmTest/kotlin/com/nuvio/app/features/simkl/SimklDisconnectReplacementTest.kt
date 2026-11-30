package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 fix round 1, F1 (review A1): a disconnect is bound to the credential generation present
 * when it was requested. A is loaded with credential X and its snapshot; A's disconnect is held at
 * `beforeDisconnectStep` (its generation read, its clear step not yet run); a replacement lands on
 * the same profile (the fixture's same-profile reload with another payload, plus the install's sync
 * bump), same stamp; released: the disconnect is dropped (`reason=credential`), credential Y, A's
 * snapshot file and the loaded snapshot are untouched. And a disconnect with no replacement still
 * clears.
 * Break: no generation comparison in the clear step (Y and A's snapshot are cleared).
 */
class SimklDisconnectReplacementTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private val cached = seeded(showId = 301)

    private fun prepare() {
        fx.load(A, TOKEN_X)
        fx.storeSnapshot(A, cached)
        fx.loadSync()
        assertTrue(fx.syncState().hasLoaded)
    }

    @Test
    fun aDisconnectWhoseCredentialWasReplacedClearsNothing() {
        prepare()
        val fileBefore = fx.snapshotFile(A)
        val hold = fx.holdAt(SimklTestHooks.BEFORE_DISCONNECT_STEP)
        val disconnect = thread(name = "simkl-test-disconnect", isDaemon = true) { SimklAuthRepository.onDisconnectRequested(A) }
        try {
            hold.awaitReached()
            fx.load(A, TOKEN_Y) // the replacement credential, same profile, same stamp
            SimklSyncRepository.bumpGenerationForInstall()
        } finally {
            hold.release()
        }
        disconnect.join(10_000)
        assertFalse(disconnect.isAlive)

        assertEquals(TOKEN_Y, fx.storedAuth(A)?.accessToken, "the replacement credential is kept")
        assertTrue(SimklAuthRepository.isAuthenticated.value, "still connected")
        assertEquals(fileBefore, fx.snapshotFile(A), "A's snapshot file untouched")
        assertTrue(fx.syncState().hasLoaded, "the loaded snapshot untouched")
        assertEquals(cached, fx.syncState().snapshot)
        assertFalse(SimklAuthRepository.uiState.value.statusMessage == "Disconnected from Simkl")
    }

    @Test
    fun aDisconnectWithNoReplacementStillClears() {
        prepare()
        SimklAuthRepository.onDisconnectRequested(A)
        assertNull(fx.storedAuth(A)?.accessToken, "A's token cleared")
        assertEquals("", fx.snapshotFile(A), "A's file written empty")
        assertFalse(SimklAuthRepository.isAuthenticated.value)
        assertEquals("Disconnected from Simkl", SimklAuthRepository.uiState.value.statusMessage)
    }
}
