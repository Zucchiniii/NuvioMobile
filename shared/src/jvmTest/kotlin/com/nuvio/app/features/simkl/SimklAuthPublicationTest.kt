package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.DrainedOp
import com.nuvio.app.core.identity.DrainedStage
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.features.profiles.ProfileRepository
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
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 publication step, 10.16.5 `SimklAuthPublicationTest`, the non-flow schedules
 * (ii-a), (ii-b), (iii); the flow schedules (i-a), (i-b) are part C's).
 * (ii-a) A's stored token expired; `ensureLoaded(A)` held at `beforeLoadStep`; a switch to B with
 * B's fan-out load skipped; released: no emission, A's payload unchanged.
 * (ii-b) The same, held at `insideLoadStep`: the switch is observed waiting; released: A's load
 * (its expired-on-load clear) lands while A is the active slot, then the switch completes.
 * (iii) A profile apply to B with an auth window overlapping it: an `ensureLoaded(B)` and a
 * `snapshot(B)` drop (no emission, no payload write); once the barrier is Open, `snapshot(B)` loads B.
 * Break: decide the publication on the active slot instead of the gate's live view ((iii) applies).
 */
class SimklAuthPublicationTest {
    private val fx = SimklBarrierFixture()

    @BeforeTest fun setUp() = fx.setUp()
    @AfterTest fun tearDown() = fx.tearDown()

    private fun expiredA() = fx.connect(A, TOKEN_X, expiresAt = 1L)

    @Test
    fun aLoadOvertakenBeforeItsStepDrops() {
        expiredA()
        fx.connect(B, TOKEN_Y)
        val hold = fx.holdAt(SimklTestHooks.BEFORE_LOAD_STEP)
        val load = thread(name = "simkl-test-load", isDaemon = true) { SimklAuthRepository.ensureLoaded(A) }
        val before: SimklAuthUiState
        try {
            hold.awaitReached()
            IdentityLocks.withCommit { // the slot write; B's fan-out load skipped
                fx.openSlot(B)
                ProfileRepository.selectProfile(B)
            }
            before = SimklAuthRepository.uiState.value
        } finally {
            hold.release()
        }
        load.join(10_000)
        assertSame(before, SimklAuthRepository.uiState.value, "no emission")
        assertEquals(TOKEN_X, fx.storedAuth(A)?.accessToken, "A's payload unchanged (no expired-on-load clear)")
    }

    @Test
    fun aLoadInsideItsStepHoldsTheSwitchOff() {
        expiredA()
        fx.connect(B, TOKEN_Y)
        val hold = fx.holdAt(SimklTestHooks.INSIDE_LOAD_STEP)
        val load = thread(name = "simkl-test-load", isDaemon = true) { SimklAuthRepository.ensureLoaded(A) }
        val switch: Thread
        try {
            hold.awaitReached()
            switch = fx.switchOnThread(B)
            assertTrue(awaitBlocked(switch), "the switch waits for the commit lock")
            assertEquals(A, ProfileRepository.activeProfileId, "the slot is still A")
        } finally {
            hold.release()
        }
        load.join(10_000)
        switch.join(10_000)
        assertNull(fx.storedAuth(A)?.accessToken, "A's expired-on-load clear persisted to A, while A was live")
        assertEquals(TOKEN_Y, fx.storedAuth(B)?.accessToken)
        assertTrue(SimklAuthRepository.isAuthenticated.value, "B loaded after the switch")
    }

    @Test
    fun nothingPublishesWhileAWindowOverlapsAProfileApply() {
        fx.load(A, TOKEN_X, username = "fake-user-a")
        fx.connect(B, TOKEN_Y, username = "fake-user-b")
        fx.setGate {
            it.copy(
                drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 1, gated = true),
                window = TransitionKind.AccountPublished,
            )
        }
        ProfileRepository.selectProfile(B) // the apply's slot write
        val before = SimklAuthRepository.uiState.value
        val payloadB = SimklAuthStorage.loadPayload(B)

        SimklAuthRepository.ensureLoaded(B)
        assertEquals(SimklAuthUiState(), SimklAuthRepository.snapshot(B))
        assertSame(before, SimklAuthRepository.uiState.value, "no emission")
        assertEquals(payloadB, SimklAuthStorage.loadPayload(B), "no payload write")

        fx.openSlot(B)
        assertEquals("fake-user-b", SimklAuthRepository.snapshot(B).username, "after the barrier opens, B loads")
    }
}
