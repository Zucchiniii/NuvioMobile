package com.nuvio.app.features.simkl

import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.awaitBlocked
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.authorized
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.code
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.pending
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.rejected
import com.nuvio.app.features.simkl.SimklFlowFixture.PinFake.Companion.tokenFor
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 C3 part C (10.16.3 flow table and retired-flow hygiene, 10.16.5 `SimklDeviceFlowTest`, F7):
 * the barrier-mode PIN flow. Every flow effect is one publication step under the flow's
 * generations and original stamp; a dropped step retires the job through `retireFlow`.
 *
 * Invariants (P11m): no flow effect of A is written or shown on B ((a1), (b1), (c)); a stale flow
 * never installs ((a1), (d)); a replacement flow is never cleared by the old one ((a3), (f)).
 * Best-effort display hygiene (P11n): (e) to (k).
 * Breaks (each fails its case): (a1) the refused-install cleanup outside the publication step;
 * (a3) the flow check and the install in two steps; (b1) the base's unstamped start; (c) the base's
 * unstamped cancel; (d) flow effects decided without the flow's stamp; (e) no hygiene on the
 * retired job's exit; (f) the hygiene without the retiring-job and stored-stamp comparison;
 * (h) retire only on a stale flow identity; (i) no retry on `Leave(gateClosed)`; (g), (j), (k) no
 * fallback in the load and start steps.
 */
class SimklDeviceFlowTest {
    private val kit = SimklFlowFixture()
    private val fx get() = kit.fx
    private val pin get() = kit.pin
    private val points get() = kit.points

    @BeforeTest fun setUp() {
        kit.setUp()
        SimklAuthRepository.ensureLoaded(A)
    }

    @AfterTest fun tearDown() = kit.tearDown()

    private fun startA() {
        SimklAuthRepository.onStartDeviceFlow(A)
        kit.awaitCode(code(1))
    }

    /** The [n]th flow-effect point after the [polls]th poll was served (1: its check; 2: the effect after it). */
    private fun afterPoll(n: Int, polls: Int = 1) = points.nth(n) { pin.polls.get() >= polls }

    private fun assertNotConnected(profile: Int) {
        assertNull(fx.storedAuth(profile)?.accessToken, "no token stored for $profile")
    }

    // --- (a) the install ---------------------------------------------------------

    @Test
    fun a1_anInstallAfterASwitchIsRefusedAndLeavesBsFlow() {
        pin.poll = { c -> if (c == code(1)) authorized(c) else pending() }
        val hold = points.hold(SimklTestHooks.BEFORE_FLOW_EFFECT, afterPoll(2))
        startA()
        val aJob = assertNotNull(SimklAuthRepository.deviceFlowJobForTest())
        try {
            hold.awaitReached()
            fx.switchTo(B)
            SimklAuthRepository.onStartDeviceFlow(B)
            kit.awaitCode(code(2))
        } finally {
            hold.release()
        }
        kit.join(aJob)
        assertFalse(SimklAuthRepository.isAuthenticated.value, "no token in memory")
        assertNotConnected(A)
        assertNotConnected(B)
        assertEquals(code(2), kit.ui().deviceUserCode, "B's code still shown")
        assertEquals(SimklConnectionMode.AWAITING_APPROVAL, kit.ui().mode)
    }

    @Test
    fun a2_anInstallInsideItsStepHoldsTheSwitchOff() {
        pin.poll = { c -> authorized(c) }
        val hold = points.hold(SimklTestHooks.AFTER_FLOW_CHECK, afterPoll(2))
        startA()
        val switch: Thread
        try {
            hold.awaitReached()
            switch = fx.switchOnThread(B)
            assertTrue(awaitBlocked(switch), "the switch waits for the commit lock")
            assertEquals(A, ProfileRepository.activeProfileId, "the slot is still A")
        } finally {
            hold.release()
        }
        switch.join(10_000)
        assertEquals(tokenFor(code(1)), fx.storedAuth(A)?.accessToken, "A's token persisted to A while A was live")
        assertNotConnected(B)
        assertEquals(B, ProfileRepository.activeProfileId)
        assertFalse(SimklAuthRepository.isAuthenticated.value, "no A token in memory with B loaded")
    }

    @Test
    fun a3_aSameProfileCancelAndRestartWaitForTheInstall() {
        pin.poll = { c -> if (c == code(1)) authorized(c) else pending() }
        val hold = points.hold(SimklTestHooks.AFTER_FLOW_CHECK, afterPoll(2))
        startA()
        val other: Thread
        try {
            hold.awaitReached()
            other = thread(name = "simkl-test-restart", isDaemon = true) {
                SimklAuthRepository.onCancelDeviceFlow(A)
                SimklAuthRepository.onStartDeviceFlow(A)
            }
            assertTrue(awaitBlocked(other), "the cancel waits for the install's step")
        } finally {
            hold.release()
        }
        other.join(10_000)
        kit.awaitCode(code(2))
        assertEquals(tokenFor(code(1)), fx.storedAuth(A)?.accessToken, "F1 installed once, before the cancel")
        Thread.sleep(1_200) // one poll interval of F2: its code must stay
        assertEquals(code(2), kit.ui().deviceUserCode, "F2's code is not cleared by F1")
        assertEquals(tokenFor(code(1)), fx.storedAuth(A)?.accessToken, "no second install")
    }

    // --- (b) start admission -----------------------------------------------------

    @Test
    fun b1_aStartOvertakenByASwitchIsRefused() {
        val hold = points.hold(SimklTestHooks.AFTER_ENTRY_CHECK)
        val start = thread(name = "simkl-test-start", isDaemon = true) { SimklAuthRepository.onStartDeviceFlow(A) }
        val before: SimklAuthUiState
        try {
            hold.awaitReached()
            fx.switchTo(B)
            before = kit.ui()
        } finally {
            hold.release()
        }
        start.join(10_000)
        Thread.sleep(300)
        assertEquals(0, pin.pinRequests.get(), "no PIN request for A")
        assertEquals(before, kit.ui(), "B's state untouched")
        assertNull(SimklAuthRepository.deviceFlowJobForTest(), "no flow job")
    }

    @Test
    fun b2_anAdmittedStartHoldsTheSwitchOffThenTheSwitchEndsIt() {
        pin.poll = { c -> authorized(c) }
        val hold = points.hold(SimklTestHooks.INSIDE_FLOW_START)
        val start = thread(name = "simkl-test-start", isDaemon = true) { SimklAuthRepository.onStartDeviceFlow(A) }
        val switch: Thread
        try {
            hold.awaitReached()
            switch = fx.switchOnThread(B)
            assertTrue(awaitBlocked(switch), "the switch waits for the start step")
        } finally {
            hold.release()
        }
        start.join(10_000)
        switch.join(10_000)
        SimklAuthRepository.onStartDeviceFlow(B)
        kit.awaitUntil("B connected") { fx.storedAuth(B)?.accessToken?.startsWith("fake-token-pin-") == true }
        assertNotConnected(A)
        assertTrue(SimklAuthRepository.isAuthenticated.value)
    }

    // --- (c) cancel admission ----------------------------------------------------

    @Test
    fun c_aCancelOvertakenByASwitchLeavesBsFlow() {
        val hold = points.hold(SimklTestHooks.BEFORE_FLOW_CANCEL)
        val cancel = thread(name = "simkl-test-cancel", isDaemon = true) { SimklAuthRepository.onCancelDeviceFlow(A) }
        try {
            hold.awaitReached()
            fx.switchTo(B)
            SimklAuthRepository.onStartDeviceFlow(B)
            kit.awaitCode(code(1))
        } finally {
            hold.release()
        }
        cancel.join(10_000)
        assertEquals(code(1), kit.ui().deviceUserCode, "B's code still shown")
        assertTrue(SimklAuthRepository.deviceFlowJobForTest()?.isActive == true, "B's flow continues")
    }

    // --- (d) a same-slot epoch change ---------------------------------------------

    private fun epochChangeDropsTheEffect(hold: SimklFlowFixture.Points.Hold, start: Boolean = true, pastDeadline: Boolean = false) {
        if (start) SimklAuthRepository.onStartDeviceFlow(A)
        try {
            hold.awaitReached()
            kit.openWindow()
            kit.closeWindow()
        } finally {
            hold.release()
        }
        kit.awaitUntil("the flow ended") { SimklAuthRepository.deviceFlowJobForTest()?.isActive != true }
        if (pastDeadline) {
            // The expiry step runs at the code's expiry, which is also retireFlow's deadline: the
            // job stops with the code stored (best-effort, logged); the next load step clears it.
            assertNull(SimklAuthRepository.snapshot(A).deviceUserCode, "the next load step clears it")
        }
        assertNull(kit.ui().deviceUserCode, "no code shown")
        assertFalse(kit.ui().isLoading)
        assertNull(kit.ui().errorMessage, "no effect of the old epoch published")
        assertNotConnected(A)
        assertFalse(SimklAuthRepository.isAuthenticated.value)
    }

    @Test
    fun d1_theCodeOfAnOlderEpochIsNeverShown() {
        epochChangeDropsTheEffect(points.hold(SimklTestHooks.BEFORE_FLOW_EFFECT))
        assertEquals(0, pin.polls.get(), "the flow ended without polling")
    }

    @Test
    fun d2_theRejectionOfAnOlderEpochIsNotPublished() {
        pin.poll = { rejected() }
        epochChangeDropsTheEffect(points.hold(SimklTestHooks.BEFORE_FLOW_EFFECT, afterPoll(2)))
    }

    @Test
    fun d3_theExpiryOfAnOlderEpochIsNotPublished() {
        pin.expiresInSeconds = 1
        epochChangeDropsTheEffect(points.hold(SimklTestHooks.BEFORE_FLOW_EFFECT, afterPoll(2)), pastDeadline = true)
    }

    @Test
    fun d4_theInstallOfAnOlderEpochIsRefused() {
        pin.poll = { c -> authorized(c) }
        epochChangeDropsTheEffect(points.hold(SimklTestHooks.BEFORE_FLOW_EFFECT, afterPoll(2)))
    }

    @Test
    fun d5_theRefusedInstallCleanupOfAnOlderEpochDrops() {
        pin.poll = { c -> authorized(c) }
        // Held before the install, a switch refuses it; then the cleanup is held and the epoch moves.
        val install = points.hold(SimklTestHooks.BEFORE_FLOW_EFFECT, afterPoll(2))
        val cleanup = points.hold(SimklTestHooks.BEFORE_FLOW_EFFECT, afterPoll(3))
        SimklAuthRepository.onStartDeviceFlow(A)
        try {
            install.awaitReached()
            kit.openWindow()
            kit.closeWindow()
        } finally {
            install.release()
        }
        epochChangeDropsTheEffect(cleanup, start = false)
    }

    // --- (e)-(k) retired-flow hygiene (best-effort, P11n) ---------------------------

    @Test
    fun e_aDisplayedCodeIsClearedOnceTheGateIsOpenAgain() {
        startA()
        kit.openWindow()
        kit.closeWindow()
        kit.awaitUntil("the retired code cleared") { kit.ui().deviceUserCode == null }
        assertFalse(kit.ui().isLoading)
        assertEquals(SimklConnectionMode.DISCONNECTED, kit.ui().mode)
        assertEquals(0, pin.polls.get(), "no request after the refusal")
    }

    @Test
    fun f_theHygieneLeavesAReplacementFlow() {
        val hygiene = points.hold(SimklTestHooks.BEFORE_FLOW_HYGIENE)
        startA()
        val f1 = assertNotNull(SimklAuthRepository.deviceFlowJobForTest())
        kit.openWindow()
        kit.closeWindow()
        try {
            hygiene.awaitReached()
            SimklAuthRepository.onStartDeviceFlow(A)
            kit.awaitCode(code(2))
        } finally {
            hygiene.release()
        }
        kit.join(f1)
        assertEquals(code(2), kit.ui().deviceUserCode, "F1's hygiene left F2's code")
        assertTrue(SimklAuthRepository.deviceFlowJobForTest()?.isActive == true, "F2 still runs")
        pin.poll = { c -> if (c == code(2)) authorized(c) else pending() }
        kit.awaitUntil("F2 ran to its outcome") { fx.storedAuth(A)?.accessToken == tokenFor(code(2)) }
        assertTrue(SimklAuthRepository.isAuthenticated.value)
        assertEquals("Connected to Simkl", kit.ui().statusMessage)
    }

    private fun retiredInAWindow(): SimklFlowFixture.Points.Hold {
        val waiting = points.observe(SimklTestHooks.BEFORE_RETIRE_WAIT)
        startA()
        kit.openWindow() // still open when the delay ends: the loop check drops as closed
        waiting.awaitReached()
        return waiting
    }

    @Test
    fun g_aCancelledRetiredJobsCodeIsClearedByTheNextLoad() {
        retiredInAWindow()
        SimklAuthRepository.deviceFlowJobForTest()?.cancel()
        kit.joinFlowJob()
        kit.closeWindow()
        Thread.sleep(200)
        assertEquals(code(1), kit.ui().deviceUserCode, "no hygiene from the cancelled job")
        val snapshot = SimklAuthRepository.snapshot(A)
        assertNull(snapshot.deviceUserCode, "the load step cleared the retired code")
        assertNull(kit.ui().deviceUserCode)
    }

    @Test
    fun g2_andTheNextStartShowsNoRetiredCode() {
        retiredInAWindow()
        SimklAuthRepository.deviceFlowJobForTest()?.cancel()
        kit.joinFlowJob()
        kit.closeWindow()
        val loading = points.hold(SimklTestHooks.INSIDE_FLOW_START)
        val start = thread(name = "simkl-test-start", isDaemon = true) { SimklAuthRepository.onStartDeviceFlow(A) }
        try {
            loading.awaitReached()
            assertTrue(kit.ui().isLoading, "the loading publication")
            assertNull(kit.ui().deviceUserCode, "it shows no retired code")
            assertNotEquals(SimklConnectionMode.AWAITING_APPROVAL, kit.ui().mode)
        } finally {
            loading.release()
        }
        start.join(10_000)
        kit.awaitCode(code(2))
    }

    @Test
    fun h_aLoopCheckInsideAWindowRetiresAndClearsWhenItCloses() {
        retiredInAWindow()
        kit.closeWindow()
        kit.awaitUntil("the retired code cleared") { kit.ui().deviceUserCode == null }
        assertFalse(kit.ui().isLoading)
        assertEquals(SimklConnectionMode.DISCONNECTED, kit.ui().mode)
        assertEquals(0, pin.polls.get())
    }

    @Test
    fun i_aSecondWindowBetweenTheWakeAndTheStepIsWaitedOut() {
        val wake = points.hold(SimklTestHooks.AFTER_RETIRE_WAKE)
        retiredInAWindow()
        kit.closeWindow()
        try {
            wake.awaitReached()
            kit.openWindow()
        } finally {
            wake.release()
        }
        Thread.sleep(300)
        assertEquals(code(1), kit.ui().deviceUserCode, "nothing cleared while the second window is open")
        kit.closeWindow()
        kit.awaitUntil("the retired code cleared") { kit.ui().deviceUserCode == null }
        assertEquals(SimklConnectionMode.DISCONNECTED, kit.ui().mode)
    }

    @Test
    fun j_theWaitStopsAtTheCodesExpiryAndTheNextLoadClears() {
        pin.expiresInSeconds = 2
        retiredInAWindow()
        kit.joinFlowJob(timeoutMs = 10_000) // the deadline is the code's expiry
        kit.closeWindow()
        Thread.sleep(200)
        assertEquals(code(1), kit.ui().deviceUserCode, "the code is still stored after the deadline")
        assertNull(SimklAuthRepository.snapshot(A).deviceUserCode, "the next load step clears it")
        assertFalse(kit.ui().isLoading)
    }

    @Test
    fun k_aJobCancelledInItsWaitIsClearedByTheNextStart() {
        retiredInAWindow()
        val job = assertNotNull(SimklAuthRepository.deviceFlowJobForTest())
        job.cancel()
        kit.joinFlowJob()
        kit.closeWindow()
        Thread.sleep(200)
        assertEquals(code(1), kit.ui().deviceUserCode, "no hygiene from the cancelled job")
        val loading = points.hold(SimklTestHooks.INSIDE_FLOW_START)
        val start = thread(name = "simkl-test-start", isDaemon = true) { SimklAuthRepository.onStartDeviceFlow(A) }
        try {
            loading.awaitReached()
            assertNull(kit.ui().deviceUserCode, "the start cleared the retired fields first")
        } finally {
            loading.release()
        }
        start.join(10_000)
    }
}
