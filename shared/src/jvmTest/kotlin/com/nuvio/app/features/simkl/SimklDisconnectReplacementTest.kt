package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.HOLD_TIMEOUT_S
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 fix round 1, F1 (review A1), and fix round 2, G1 (review B1): a disconnect is bound to the
 * credential generation present when it was requested, captured with its stamp in ONE hold.
 * (a) A is loaded with credential X and its snapshot; A's disconnect is held at
 * `beforeDisconnectStep` (after its one request capture, before its clear step); a replacement lands
 * on the same profile (the fixture's same-profile reload with another payload, plus the install's
 * sync bump), same stamp; released: the disconnect is dropped (`reason=credential`), credential Y,
 * A's snapshot file and the loaded snapshot are untouched.
 * (b) The review's schedule: the disconnect is held inside its request capture, its stamp taken and
 * its generation not yet read (`insideDisconnectCapture`); the replacement is started then. It
 * cannot land there (it waits for the commit lock the capture holds) and lands after the capture:
 * the disconnect is dropped and Y is kept.
 * (c) A disconnect with no replacement still clears.
 * Breaks: (a) no generation comparison in the clear step (Y and A's snapshot are cleared); (b) the
 * capture split back into two steps, the stamp taken first and the generation read in a later step
 * with the hold between: the replacement lands in between, its generation is read as the expected
 * one, and Y is cleared.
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
            hold.awaitReached() // after the request capture, before the clear step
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
    fun aReplacementStartedInsideTheRequestCaptureLandsAfterItAndIsKept() {
        prepare()
        val fileBefore = fx.snapshotFile(A)
        // Two holds on the disconnect's thread: inside its request capture, and after it (before the
        // clear step), so the replacement has landed before the clear step runs whichever way it went.
        val inside = SimklBarrierFixture.Hold(SimklTestHooks.INSIDE_DISCONNECT_CAPTURE)
        val after = SimklBarrierFixture.Hold(SimklTestHooks.BEFORE_DISCONNECT_STEP)
        SimklTestHooks.pauseForTest = { point ->
            val hold = listOf(inside, after).firstOrNull { it.point == point }
            if (hold != null && Thread.currentThread().name.startsWith(DISCONNECT_THREAD) && hold.reached.count > 0L) {
                hold.reached.countDown()
                check(hold.released.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "hold ${hold.point} timed out" }
            }
        }
        val disconnect = thread(name = DISCONNECT_THREAD, isDaemon = true) { SimklAuthRepository.onDisconnectRequested(A) }
        val replacement = thread(name = "simkl-test-replacement", isDaemon = true, start = false) {
            fx.load(A, TOKEN_Y) // the replacement credential, same profile, same stamp
            SimklSyncRepository.bumpGenerationForInstall()
        }
        var blocked = false
        try {
            inside.awaitReached() // the stamp is taken, the generation not yet read
            replacement.start()
            // Either the replacement waits for the capture's hold, or (split capture) it lands now.
            val deadline = System.currentTimeMillis() + HOLD_TIMEOUT_S * 1_000
            while (replacement.isAlive && System.currentTimeMillis() < deadline) {
                if (replacement.state == Thread.State.BLOCKED) {
                    blocked = true
                    break
                }
                replacement.join(5)
            }
            inside.release()
            after.awaitReached() // the capture is done; no lock is held here
            replacement.join(10_000) // the replacement lands now (if it had not already)
            assertFalse(replacement.isAlive, "the replacement landed before the clear step")
        } finally {
            inside.release()
            after.release()
        }
        disconnect.join(10_000)
        replacement.join(10_000)
        assertFalse(disconnect.isAlive)
        assertFalse(replacement.isAlive)

        assertEquals(TOKEN_Y, fx.storedAuth(A)?.accessToken, "the replacement credential is kept")
        assertTrue(SimklAuthRepository.isAuthenticated.value, "still connected")
        assertEquals(fileBefore, fx.snapshotFile(A), "A's snapshot file untouched")
        assertFalse(SimklAuthRepository.uiState.value.statusMessage == "Disconnected from Simkl")
        assertTrue(blocked, "the replacement waited for the capture: stamp and generation are one hold")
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

    private companion object {
        const val DISCONNECT_THREAD = "simkl-test-disconnect"
    }
}
