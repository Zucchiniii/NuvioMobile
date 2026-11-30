package com.nuvio.app.features.simkl

import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_X
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.TOKEN_Y
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.awaitBlocked
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 F10 (10.16.3 Capture, 10.16.5): the expiry decision and its clear are one step. A capture
 * for A whose token expired is held at `afterExpiryDecision`, inside the step; a switch to B (the
 * slot write, then B's load) on another thread is observed BLOCKED on the commit lock; released: A
 * is cleared (token, payload, A's file), B untouched and loaded after.
 * Break: run the clear after the step, on the live profile (the base's `invalidateCredentials`).
 */
class SimklExpiryClearTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun theExpiryClearActsOnlyOnTheCapturingProfile() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshotFile(A, """{"lastSyncedAtEpochMs":7}""")
        fx.storeSnapshotFile(B, """{"lastSyncedAtEpochMs":8}""")
        // Valid at load (outside the skew), expired 400 ms later.
        fx.connect(A, TOKEN_X, expiresAt = SimklPlatformClock.nowEpochMs() + SIMKL_TOKEN_EXPIRY_SKEW_MS + 400)
        SimklAuthRepository.onProfileChanged(A)
        assertTrue(SimklAuthRepository.isAuthenticated.value, "A loaded before the expiry")
        Thread.sleep(600)

        val stamp = fx.stamp()
        val hold = fx.holdAt(SimklTestHooks.AFTER_EXPIRY_DECISION)
        var captured: SimklAuthOperation? = SimklAuthOperation(SimklCredential(stamp, A, -1, "unset"))
        val capture = thread(name = "simkl-test-capture", isDaemon = true) {
            captured = SimklAuthRepository.beginAuthOperation(stamp, requested = A, site = "test")
        }
        val switch: Thread
        try {
            hold.awaitReached()
            switch = fx.switchOnThread(B)
            assertTrue(awaitBlocked(switch), "the switch waits for the commit lock")
        } finally {
            hold.release()
        }
        capture.join(10_000)
        switch.join(10_000)

        assertNull(captured, "an expired token captures nothing")
        assertNull(fx.storedAuth(A)?.accessToken, "A's token cleared")
        assertEquals("", fx.snapshotFile(A), "A's file written empty")
        assertEquals(TOKEN_Y, fx.storedAuth(B)?.accessToken, "B's payload untouched")
        assertEquals("""{"lastSyncedAtEpochMs":8}""", fx.snapshotFile(B), "B's file untouched")
        assertTrue(SimklAuthRepository.isAuthenticated.value, "B loaded after the switch")
    }
}
