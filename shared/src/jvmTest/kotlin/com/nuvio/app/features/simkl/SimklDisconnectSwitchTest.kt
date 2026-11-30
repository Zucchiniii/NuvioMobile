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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 F12 (10.16.3 Disconnect, 10.16.5; the auth side): a disconnect is one stamped publication
 * step with an explicit destination. A's disconnect is held at `beforeDisconnectClear`; a switch to
 * B on another thread is observed waiting for the commit lock; released: A cleared (token, payload,
 * A's file), B's payload and file intact, B loaded after. And a disconnect for A requested after
 * the switch is refused (the entry rule): B untouched.
 * Break: the disconnect under `authLock` alone with the live-slot `clearLocalState()`.
 */
class SimklDisconnectSwitchTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    @Test
    fun aDisconnectHoldsTheSwitchOffAndClearsOnlyItsProfile() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshotFile(A, """{"lastSyncedAtEpochMs":7}""")
        fx.storeSnapshotFile(B, """{"lastSyncedAtEpochMs":8}""")
        fx.load(A, TOKEN_X)

        val hold = fx.holdAt(SimklTestHooks.BEFORE_DISCONNECT_CLEAR)
        val disconnect = thread(name = "simkl-test-disconnect", isDaemon = true) { SimklAuthRepository.onDisconnectRequested(A) }
        val switch: Thread
        try {
            hold.awaitReached()
            switch = fx.switchOnThread(B)
            assertTrue(awaitBlocked(switch), "the switch waits for the commit lock")
        } finally {
            hold.release()
        }
        disconnect.join(10_000)
        switch.join(10_000)

        assertNull(fx.storedAuth(A)?.accessToken, "A's token cleared")
        assertEquals("", fx.snapshotFile(A), "A's file written empty")
        assertEquals(TOKEN_Y, fx.storedAuth(B)?.accessToken, "B's payload intact")
        assertEquals("""{"lastSyncedAtEpochMs":8}""", fx.snapshotFile(B), "B's file intact")
        assertTrue(SimklAuthRepository.isAuthenticated.value, "B loaded after the switch")
    }

    @Test
    fun aDisconnectForAProfileNoLongerActiveIsRefused() {
        fx.connect(B, TOKEN_Y)
        fx.storeSnapshotFile(B, """{"lastSyncedAtEpochMs":8}""")
        fx.load(A, TOKEN_X)
        fx.switchTo(B)
        SimklAuthRepository.onDisconnectRequested(A)
        assertTrue(SimklAuthRepository.isAuthenticated.value)
        assertEquals(TOKEN_Y, fx.storedAuth(B)?.accessToken)
        assertEquals(TOKEN_X, fx.storedAuth(A)?.accessToken)
        assertEquals("""{"lastSyncedAtEpochMs":8}""", fx.snapshotFile(B))
        assertFalse(SimklAuthRepository.uiState.value.statusMessage == "Disconnected from Simkl")
    }
}
