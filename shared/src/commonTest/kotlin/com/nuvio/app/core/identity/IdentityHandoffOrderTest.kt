package com.nuvio.app.core.identity

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/*
 * Scope identity W5 (spec 11.4): what a Swift hand-off check on the main thread is ordered with.
 * The main thread is modelled as turns: a check and its "effect" run inside an open turn, and the
 * installed revoker (standing for IdentityRevokerImpl's `DispatchQueue.main.sync`) waits until the
 * turn holding its revoke closes. The order is read from "main revoke <kind> <phase>", logged at
 * ENTRY to the simulated main-thread revoke body, AFTER the hold (design r3 finding 5).
 */

/** One main-thread turn: open while the test's check and effect run. */
internal class MainTurn {
    @Volatile
    var isOpen = false
        private set

    fun open() { isOpen = true }
    fun close() { isOpen = false }
}

/** The installed revoker: each revoke waits for the turn [holdFor] names, then runs its main-thread body. */
internal class MainTurnRevoker(private val log: EventLog) : IdentityRevoker {
    var holdFor: (IdentityState) -> MainTurn? = { null }
    private val lock = SynchronizedObject()
    private var entered = 0
    private val bodyStates = mutableListOf<IdentityState>()

    /** Revokes that have been called and are waiting (or ran). */
    val calls: Int get() = synchronized(lock) { entered }
    val states: List<IdentityState> get() = synchronized(lock) { bodyStates.toList() }

    /** Runs inside the body, after the entry line (a check from the revoke, for the order tests). */
    var onBody: (IdentityState) -> Unit = {}

    override fun revoke(state: IdentityState): Boolean {
        synchronized(lock) { entered++ }
        val turn = holdFor(state)
        if (turn != null) {
            val start = TimeSource.Monotonic.markNow()
            while (turn.isOpen) {
                check(start.elapsedNow().inWholeMilliseconds < 5_000) { "main turn never closed" }
            }
        }
        log.add(label(state))
        synchronized(lock) { bodyStates.add(state) }
        onBody(state)
        return true
    }

    companion object {
        fun label(state: IdentityState): String = "main revoke ${state.kind} ${phaseName(state.phase)}"

        fun phaseName(phase: IdentityPhase): String = when (phase) {
            IdentityPhase.Open -> "Open"
            is IdentityPhase.Draining -> "Draining"
            is IdentityPhase.Closed -> "Closed"
            is IdentityPhase.Applying -> "Applying"
            is IdentityPhase.Recovery -> "Recovery"
        }
    }
}

class IdentityHandoffOrderTest {
    private val log = EventLog()
    private val revoker = MainTurnRevoker(log)
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var ops: FakeProfileOps

    private fun real(deadlineMs: Long = 400, block: suspend CoroutineScope.() -> Unit) = runTest {
        ops = installDriverFakes(log, deadlineMs)
        IdentityRevocation.revoker = revoker
        withContext(Dispatchers.Default) { block() }
    }

    @AfterTest
    fun tearDown() {
        work.cancel()
        resetIdentityForTest()
    }

    private fun phase() = IdentityGate.state.value.phase
    private fun start(token: IdentityToken) = IdentityGate.check(token, CommitKind.Start, "handoff test")
    private fun before(a: String, b: String) {
        val all = log.all()
        assertTrue(all.indexOf(a) in 0 until all.indexOf(b), "expected \"$a\" before \"$b\" in $all")
    }

    /** No revoke body ran and nothing in [absent] happened, for [ms] while the turn is held. */
    private suspend fun stillHeld(ms: Long, vararg absent: String) {
        delay(ms)
        val all = log.all()
        for (entry in absent) assertFalse(entry in all, "\"$entry\" ran while the main turn was held: $all")
    }

    /** Kept from revision 51: B1 publishes Draining before the revoke, which runs with the commit lock released. */
    @Test
    fun aStartCheckBeforeB1CommitsAndB1PublishesBeforeTheRevoke() = real {
        val t = assertNotNull(IdentityGate.currentToken())
        assertEquals(Verdict.Commit, start(t))
        ops.listed = setOf(2, 3)
        var seenPhase: IdentityPhase? = null
        var depth = -1
        var later: Verdict? = null
        revoker.onBody = {
            seenPhase = phase()
            depth = IdentityLocks.commitDepth
            later = start(t)
        }
        IdentityBarrier.requestSlotRemoved(1, assertNotNull(IdentityGate.currentAccountToken()))
        eventually { "removed" in log.all() }
        assertIs<IdentityPhase.Draining>(seenPhase)
        assertEquals(0, depth, "the revoke runs with the commit lock released")
        assertEquals(Verdict.Reject(RejectReason.BarrierInProgress), later)
    }

    /** Kept from revision 51: a window publishes Closed before its revoke. */
    @Test
    fun windowClosedIsPublishedBeforeItsRevoke() = real {
        val t = assertNotNull(IdentityGate.currentToken())
        var seenPhase: IdentityPhase? = null
        var later: Verdict? = null
        revoker.onBody = { seenPhase = phase(); later = start(t) }
        IdentityImmediate.accountWipe { log.add("wipe") }
        IdentityImmediate.chainEnded()
        assertIs<IdentityPhase.Closed>(seenPhase)
        assertEquals(Verdict.Reject(RejectReason.WritesClosed), later)
        before("main revoke AccountWipe Closed", "wipe")
    }

    /**
     * Drained path: a hand-off admitted before B1 holds the main turn; the slot removal publishes
     * Draining, its revoke waits for the turn, and the apply waits for the revoke. The drain driver
     * is itself blocked in this revoke (it runs on the lane), so this pins the order, not the
     * effects-in-flight guard (the overlap test below does).
     */
    @Test
    fun drainedApplyWaitsForTheRevokeHeldByAnAdmittedHandoff() = real {
        val t = assertNotNull(IdentityGate.currentToken())
        ops.listed = setOf(2, 3)
        val turn = MainTurn()
        revoker.holdFor = { turn }
        turn.open()
        assertEquals(Verdict.Commit, start(t))
        IdentityBarrier.requestSlotRemoved(1, assertNotNull(IdentityGate.currentAccountToken()))
        eventually { phase() is IdentityPhase.Draining }
        eventually { revoker.calls == 1 }
        stillHeld(150, "main revoke SlotRemoved Draining", "removed")
        assertEquals(Verdict.Reject(RejectReason.BarrierInProgress), start(t), "a later check refuses")
        log.add("effect")
        turn.close()
        eventually { "removed" in log.all() }
        before("effect", "main revoke SlotRemoved Draining")
        before("main revoke SlotRemoved Draining", "removed")
    }

    /** Immediate path: a window's body waits for its revoke, which waits for the turn. */
    @Test
    fun windowBodyWaitsForTheRevokeHeldByAnAdmittedHandoff() = real {
        val t = assertNotNull(IdentityGate.currentToken())
        val turn = MainTurn()
        revoker.holdFor = { turn }
        turn.open()
        assertEquals(Verdict.Commit, start(t))
        val window = work.launch {
            IdentityImmediate.accountWipe { log.add("wipe") }
            IdentityImmediate.chainEnded()
        }
        eventually { phase() is IdentityPhase.Closed }
        eventually { revoker.calls == 1 }
        stillHeld(150, "main revoke AccountWipe Closed", "wipe")
        assertEquals(Verdict.Reject(RejectReason.WritesClosed), start(t))
        log.add("effect")
        turn.close()
        window.join()
        before("effect", "main revoke AccountWipe Closed")
        before("main revoke AccountWipe Closed", "wipe")
    }

    /**
     * Overlap (design r3 finding 5): turn 1 holds the drain's revoke behind an admitted hand-off;
     * once it closes the drain driver is free and waits for its teardown acknowledgement. Turn 2
     * holds only the WINDOW's revoke: the window pre-empts the drain, and while its revoke is in
     * flight the drain driver takes its end decision (the deadline passes and the acknowledgement
     * arrives), but must not end. Without the effects-in-flight guard in tryEndDrain it ends here.
     */
    @Test
    fun aWindowOverADrainWaitsForTheHeldRevoke() = real(deadlineMs = 300) {
        IdentityRevocation.required = true // the drain waits for teardownDone after its revoke
        val t = assertNotNull(IdentityGate.currentToken())
        ops.listed = setOf(2, 3)
        val turn1 = MainTurn()
        val turn2 = MainTurn()
        revoker.holdFor = { state -> if (state.phase is IdentityPhase.Draining) turn1 else turn2 }

        turn1.open()
        assertEquals(Verdict.Commit, start(t))
        IdentityBarrier.requestSlotRemoved(1, assertNotNull(IdentityGate.currentAccountToken()))
        eventually { phase() is IdentityPhase.Draining }
        eventually { revoker.calls == 1 }
        log.add("effect")
        turn2.open() // main is busy again before turn 1 ends: the window's revoke will wait for it
        turn1.close()
        eventually { "main revoke SlotRemoved Draining" in log.all() }
        val drain = assertNotNull(IdentityRuntime.snapshot().drained)

        assertEquals(Verdict.Reject(RejectReason.BarrierInProgress), start(t), "nothing new is admitted in turn 2")
        val window = work.launch {
            IdentityImmediate.accountWipe { log.add("wipe") }
            IdentityImmediate.chainEnded()
        }
        eventually { phase() is IdentityPhase.Closed }
        eventually { revoker.calls == 2 }
        // The driver's end decision runs now: on the acknowledgement and again at the deadline.
        IdentityBarrier.teardownDone(drain.transitionId)
        stillHeld(600, "wipe", "removed")
        assertEquals(drain.transitionId, IdentityRuntime.snapshot().drained?.transitionId,
            "the drain must not end while the window's revoke is in flight")
        assertFalse(log.all().any { it.endsWith(" Closed") }, "the window's revoke body has not run")

        turn2.close()
        window.join()
        eventually { IdentityRuntime.snapshot().drained?.transitionId != drain.transitionId }
        val windowRevoke = log.all().single { it.startsWith("main revoke") && it.endsWith(" Closed") }
        before("effect", "main revoke SlotRemoved Draining")
        before("main revoke SlotRemoved Draining", windowRevoke)
        before(windowRevoke, "wipe")
        assertFalse("removed" in log.all(), "the pre-empted removal applied nothing")
    }
}

/**
 * Scope identity W5, residual W5-R1 (decision CJ (b)): between a pulled list's publication without
 * the active slot and B1, a hand-off check is still admitted. Fails if a later change closes the
 * window without updating spec 11.3.
 */
class ProfileRemovalHandoffTest {
    private val log = EventLog()

    private inner class CheckingPorts(private val token: IdentityToken) : BarrierRouterPorts {
        var verdictAtRequest: Verdict? = null
        var phaseAtRequest: IdentityPhase? = null

        override fun launchSelect(slot: Int) { log.add("launch select $slot") }

        override fun requestSlotRemoved(slot: Int, token: AccountToken) {
            phaseAtRequest = IdentityGate.state.value.phase
            verdictAtRequest = IdentityGate.check(this.token, CommitKind.Start, "handoff test")
            log.add("request removal $slot")
        }

        override suspend fun deleteActiveProfile(slot: Int, token: AccountToken): TransitionResult =
            TransitionResult.Done(IdentityRuntime.state.value)

        override fun activeSlot(): Int = 1

        override fun removeTrackers(slot: Int) {}
    }

    @AfterTest
    fun tearDown() = resetIdentityForTest()

    @Test
    fun aHandoffBetweenPublicationAndB1IsAdmitted_residualW5R1() {
        resetIdentityForTest(serial = 1)
        IdentityRuntime.setForTest(BarrierState.initial(1).copy(scope = IdentityScope(accountA, 1), latestAccount = accountA))
        val t = assertNotNull(IdentityGate.currentToken())
        val ports = CheckingPorts(t)
        val router = BarrierProfileIdentityRouter(ports)
        router.publishPulledProfiles(emptyList(), AccountToken(accountA, 1)) {
            log.add("published without the active slot")
            1
        }
        assertEquals(listOf("published without the active slot", "request removal 1"), log.all())
        assertEquals(IdentityPhase.Open, ports.phaseAtRequest)
        assertEquals(Verdict.Commit, ports.verdictAtRequest,
            "W5-R1: a Start check after the list publication and before B1 is admitted (spec 11.3)")
    }
}
