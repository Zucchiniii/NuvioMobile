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
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.authorized
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.code
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.pending
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.rejected
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.3 publication step, 10.16.5 `SimklAuthPublicationTest`).
 * (i-a) A's PIN response (then its rejection, its expiry, its install) held at `beforeFlowEffect`; a
 * switch to B completes and B starts its own flow and shows its code; released: A's effect is never
 * written or shown, B's code and loading state are unchanged, A's flow ends.
 * (i-b) A's code publication held at `afterFlowCheck` inside its step: the switch waits (the slot is
 * still A); released: A's code lands while A is live, then B's load replaces the shared state.
 * (iii, flow) a pending A flow effect inside the window that overlaps B's apply drops too.
 * (ii-a) A's stored token expired; `ensureLoaded(A)` held at `beforeLoadStep`; a switch to B with
 * B's fan-out load skipped; released: no emission, A's payload unchanged.
 * (ii-b) The same, held at `insideLoadStep`: the switch is observed waiting; released: A's load
 * (its expired-on-load clear) lands while A is the active slot, then the switch completes.
 * (iii) A profile apply to B with an auth window overlapping it: an `ensureLoaded(B)` and a
 * `snapshot(B)` drop (no emission, no payload write); once the barrier is Open, `snapshot(B)` loads B.
 * Breaks: decide the publication on the active slot instead of the gate's live view ((iii) applies);
 * decide the flow effects on the live slot without the flow check ((i-a): A's code shown on B).
 */
class SimklAuthPublicationTest {
    private val fx = SimklBarrierFixture()
    private val kit = SimklFlowFixture(fx)

    @BeforeTest fun setUp() = kit.setUp()
    @AfterTest fun tearDown() = kit.tearDown()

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

    // --- (i) flow effects --------------------------------------------------------

    private fun afterPoll(n: Int) = kit.points.nth(n) { kit.pin.polls.get() >= 1 }

    private fun aFlowEffectAfterASwitchIsNeverShownOnB(prepare: () -> Unit, match: () -> Boolean) {
        prepare()
        val hold = kit.points.hold(SimklTestHooks.BEFORE_FLOW_EFFECT, match)
        SimklAuthRepository.ensureLoaded(A)
        SimklAuthRepository.onStartDeviceFlow(A)
        val aJob = assertNotNull(SimklAuthRepository.deviceFlowJobForTest())
        val bState: SimklAuthUiState
        try {
            hold.awaitReached()
            kit.pin.expiresInSeconds = 30
            kit.pin.poll = { pending() }
            fx.switchTo(B)
            SimklAuthRepository.onStartDeviceFlow(B)
            kit.awaitUntil("B's code shown") { SimklAuthRepository.uiState.value.deviceUserCode != null }
            bState = SimklAuthRepository.uiState.value
        } finally {
            hold.release()
        }
        kit.join(aJob)
        assertEquals(bState, SimklAuthRepository.uiState.value, "B's code and loading state unchanged")
        assertNull(fx.storedAuth(A)?.accessToken, "nothing of A's flow stored for A")
        assertNull(fx.storedAuth(B)?.accessToken, "nor for B")
    }

    @Test
    fun i_a_aPinResponseAfterASwitchIsNeverShownOnB() {
        aFlowEffectAfterASwitchIsNeverShownOnB(prepare = {}, match = { true })
        assertEquals(code(2), SimklAuthRepository.uiState.value.deviceUserCode, "B's own code, not A's")
    }

    @Test
    fun i_a_aRejectionAfterASwitchIsNeverShownOnB() =
        aFlowEffectAfterASwitchIsNeverShownOnB(prepare = { kit.pin.poll = { rejected() } }, match = afterPoll(2))

    @Test
    fun i_a_anExpiryAfterASwitchIsNeverShownOnB() =
        aFlowEffectAfterASwitchIsNeverShownOnB(prepare = { kit.pin.expiresInSeconds = 1 }, match = afterPoll(2))

    @Test
    fun i_a_anInstallAndItsCleanupAfterASwitchAreNeverShownOnB() =
        aFlowEffectAfterASwitchIsNeverShownOnB(prepare = { kit.pin.poll = { c -> authorized(c) } }, match = afterPoll(2))

    @Test
    fun i_b_aCodePublicationInsideItsStepHoldsTheSwitchOff() {
        fx.connect(B, TOKEN_Y, username = "fake-user-b")
        SimklAuthRepository.ensureLoaded(A)
        val hold = kit.points.hold(SimklTestHooks.AFTER_FLOW_CHECK)
        SimklAuthRepository.onStartDeviceFlow(A)
        val switch: Thread
        try {
            hold.awaitReached()
            switch = fx.switchOnThread(B)
            assertTrue(awaitBlocked(switch), "the switch waits for the commit lock")
            Thread.sleep(300)
            assertEquals(A, ProfileRepository.activeProfileId, "the slot is still A")
        } finally {
            hold.release()
        }
        switch.join(10_000)
        assertFalse(switch.isAlive)
        assertEquals(B, ProfileRepository.activeProfileId)
        val ui = SimklAuthRepository.uiState.value
        assertNull(ui.deviceUserCode, "B's load replaced the shared state")
        assertEquals("fake-user-b", ui.username)
        assertEquals(SimklConnectionMode.CONNECTED, ui.mode)
    }

    @Test
    fun iii_aFlowEffectInsideAWindowOverlappingAProfileApplyDrops() {
        fx.connect(B, TOKEN_Y, username = "fake-user-b")
        SimklAuthRepository.ensureLoaded(A)
        val hold = kit.points.hold(SimklTestHooks.BEFORE_FLOW_EFFECT)
        val retiring = kit.points.observe(SimklTestHooks.BEFORE_RETIRE_WAIT)
        SimklAuthRepository.onStartDeviceFlow(A)
        val before: SimklAuthUiState
        try {
            hold.awaitReached()
            fx.setGate {
                it.copy(
                    drained = DrainedOp(TransitionKind.ProfileSelect, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 1, gated = true),
                    window = TransitionKind.AccountPublished,
                )
            }
            ProfileRepository.selectProfile(B)
            before = SimklAuthRepository.uiState.value
        } finally {
            hold.release()
        }
        retiring.awaitReached()
        assertSame(before, SimklAuthRepository.uiState.value, "A's code publication dropped: no emission")
        assertNull(fx.storedAuth(A)?.accessToken)
        fx.openSlot(B)
        val b = SimklAuthRepository.snapshot(B)
        assertEquals("fake-user-b", b.username, "after the barrier opens, B loads")
        assertNull(b.deviceUserCode)
    }
}
