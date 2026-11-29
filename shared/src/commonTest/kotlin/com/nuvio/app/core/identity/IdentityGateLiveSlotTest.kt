package com.nuvio.app.core.identity

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * W4 C3 (docs/batch-scope-identity-spec.md, 10.16.3 "The gate's live view", 10.16.4): the live
 * slot over every combination of the hold fields (`window` × `recovery` × `drained` stage × kind)
 * against an oracle written from the seven-row truth table, with the active slot read before and
 * after a profile admission's slot write; the `Applying + window` overlap driven through the
 * reducer; and `LiveView.commits` agreeing with `commitBound` for a LocalWrite.
 * Breaks: return the scope's slot; decide on `phase` instead of the fields.
 */
class IdentityGateLiveSlotTest {

    private val scopeSlot = 2
    private val writtenSlot = 3
    private var active = scopeSlot

    private val openA: BarrierState
        get() = BarrierState.initial(scopeSlot).copy(
            scope = IdentityScope(accountA, scopeSlot), latestAccount = accountA, epoch = IdentityEpoch(3),
        )

    @BeforeTest
    fun reset() {
        resetIdentityForTest(slot = scopeSlot, serial = 9, activeSlot = { active })
        active = scopeSlot
        IdentityRuntime.setForTest(openA)
    }

    @AfterTest
    fun tearDown() {
        resetIdentityForTest()
    }

    private enum class Stage { None, Draining, Preempted, Applying }

    private data class Fields(
        val window: TransitionKind?,
        val recovery: RecoveryReason?,
        val stage: Stage,
        val kind: TransitionKind,
    )

    private fun allFields(): List<Fields> = buildList {
        for (window in listOf(null, TransitionKind.AccountPublished, TransitionKind.AccountWipe)) {
            for (recovery in listOf(null, RecoveryReason.FailedApply)) {
                for (stage in Stage.entries) {
                    for (kind in listOf(TransitionKind.ProfileSelect, TransitionKind.SignOut)) {
                        if (stage == Stage.None && kind != TransitionKind.ProfileSelect) continue // no drained op: kind is moot
                        add(Fields(window, recovery, stage, kind))
                    }
                }
            }
        }
    }

    private fun stateOf(f: Fields): BarrierState {
        val drained = when (f.stage) {
            Stage.None -> null
            Stage.Draining -> DrainedOp(f.kind, DrainedStage.Draining, windowsAtBegin = 0, transitionId = 1)
            Stage.Preempted -> DrainedOp(f.kind, DrainedStage.Preempted, windowsAtBegin = 0, transitionId = 1)
            Stage.Applying -> DrainedOp(f.kind, DrainedStage.Applying, windowsAtBegin = 0, transitionId = 1, gated = true)
        }
        return openA.copy(drained = drained, window = f.window, recovery = f.recovery)
    }

    /** The truth table, written as each row's full condition: the active slot exactly in rows 3, 4 and 5. */
    private fun oracle(f: Fields, activeSlot: Int): Int? {
        val noHold = f.window == null && f.recovery == null
        val row3 = noHold && f.stage == Stage.None
        val row4 = noHold && f.stage == Stage.Draining
        val row5 = noHold && f.stage == Stage.Applying && f.kind.isProfileKind
        return if (row3 || row4 || row5) activeSlot else null
    }

    @Test
    fun everyCombinationOfTheHoldFieldsMatchesTheTruthTable() {
        val fields = allFields()
        assertEquals(3 * 2 * (1 + 3 * 2), fields.size)
        var activeRows = 0
        for (f in fields) {
            IdentityRuntime.setForTest(stateOf(f))
            for (slot in listOf(scopeSlot, writtenSlot)) { // before and after a profile admission's slot write
                active = slot
                val expected = oracle(f, slot)
                assertEquals(expected, IdentityGate.withLiveView { it.slot }, "withLiveView $f active=$slot")
                assertEquals(expected, IdentityLocks.withCommit { IdentityGate.liveSlotLocked() }, "liveSlotLocked $f active=$slot")
                if (expected != null) activeRows++
            }
        }
        assertEquals(2 * 4, activeRows) // Open, Draining ×2 kinds, profile Applying; each at two active slots
    }

    @Test
    fun theSevenRows() {
        fun slotFor(window: TransitionKind?, recovery: RecoveryReason?, stage: Stage, kind: TransitionKind): Int? {
            IdentityRuntime.setForTest(stateOf(Fields(window, recovery, stage, kind)))
            return IdentityGate.withLiveView { it.slot }
        }
        active = writtenSlot
        val profile = TransitionKind.ProfileSelect
        val account = TransitionKind.SignOut
        // 1: a window, whatever else holds (including a profile apply)
        assertEquals(null, slotFor(TransitionKind.AccountPublished, null, Stage.Applying, profile))
        // 2: a recovery hold
        assertEquals(null, slotFor(null, RecoveryReason.FailedApply, Stage.None, profile))
        // 3: Open
        assertEquals(writtenSlot, slotFor(null, null, Stage.None, profile))
        // 4: Draining, any kind
        assertEquals(writtenSlot, slotFor(null, null, Stage.Draining, profile))
        assertEquals(writtenSlot, slotFor(null, null, Stage.Draining, account))
        // 5: a profile apply
        assertEquals(writtenSlot, slotFor(null, null, Stage.Applying, profile))
        // 6: an account apply
        assertEquals(null, slotFor(null, null, Stage.Applying, account))
        // 7: Preempted, any kind
        assertEquals(null, slotFor(null, null, Stage.Preempted, profile))
        assertEquals(null, slotFor(null, null, Stage.Preempted, account))
    }

    @Test
    fun aProfileApplyFollowsTheSlotWriteAndAnOverlappingWindowClosesIt() {
        assertEquals(scopeSlot, IdentityGate.withLiveView { it.slot }) // Open
        IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.ProfileSelect))
        assertEquals(scopeSlot, IdentityGate.withLiveView { it.slot }) // Draining
        IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
        IdentityRuntime.reduce(BarrierEvent.ApplyGate())
        assertIs<IdentityPhase.Applying>(IdentityGate.state.value.phase)
        assertEquals(scopeSlot, IdentityGate.withLiveView { it.slot }) // before the slot write
        active = writtenSlot // the admission's slot write
        assertEquals(writtenSlot, IdentityGate.withLiveView { it.slot }) // after it: never the scope's slot
        assertEquals(scopeSlot, IdentityRuntime.snapshot().scope.slot)

        // The overlap: a window opens while the profile apply runs; phase still reports Applying.
        IdentityRuntime.reduce(BarrierEvent.WindowOpened(TransitionKind.AccountPublished))
        val model = IdentityRuntime.snapshot()
        assertIs<IdentityPhase.Applying>(model.phase)
        assertEquals(DrainedStage.Applying, model.drained?.stage)
        assertTrue(model.window != null)
        assertEquals(null, IdentityGate.withLiveView { it.slot })
    }

    @Test
    fun anAccountApplyIsClosed() {
        IdentityRuntime.reduce(BarrierEvent.Begin(TransitionKind.SignOut))
        assertEquals(scopeSlot, IdentityGate.withLiveView { it.slot }) // Draining
        IdentityRuntime.reduce(BarrierEvent.DrainEnded(DrainEnd.Settled))
        assertIs<IdentityPhase.Applying>(IdentityGate.state.value.phase)
        assertEquals(null, IdentityGate.withLiveView { it.slot })
    }

    private fun stamp(account: AccountKey = accountA, slot: Int = scopeSlot, epoch: Long = 3, serial: Long = 9) =
        WorkStamp(IdentityToken(IdentityScope(account, slot), IdentityEpoch(epoch), serial))

    private fun commitBoundCommits(s: WorkStamp): Boolean =
        IdentityGate.commitBound(s, CommitKind.LocalWrite, "liveSlotTest") { } is CommitResult.Committed

    @Test
    fun commitsAgreesWithCommitBoundForALocalWrite() {
        IdentityGate.barrierMode = true
        val current = stamp()
        val olderEpoch = stamp(epoch = 2)
        val otherAccount = stamp(account = accountB)
        val otherSlot = stamp(slot = writtenSlot)
        val stamps = listOf(current, olderEpoch, otherAccount, otherSlot, stamp(serial = 8))

        // Open: the current stamp commits; an older epoch on the same slot does not.
        assertTrue(IdentityGate.withLiveView { it.commits(current) })
        assertEquals(false, IdentityGate.withLiveView { it.commits(olderEpoch) })
        // The auth serial moves: the same stamp stops committing.
        IdentityRuntime.authSerial = { 10 }
        assertEquals(false, IdentityGate.withLiveView { it.commits(current) })
        assertEquals(false, commitBoundCommits(current))
        IdentityRuntime.authSerial = { 9 }

        // Every hold combination, every stamp: the same verdict as commitBound.
        for (f in allFields()) {
            IdentityRuntime.setForTest(stateOf(f))
            for (s in stamps) {
                assertEquals(commitBoundCommits(s), IdentityGate.withLiveView { it.commits(s) }, "$f $s")
            }
        }
    }

    @Test
    fun commitsOutsideItsBlockIsADebugError() {
        val escaped = IdentityGate.withLiveView { it }
        assertFailsWith<IllegalStateException> { escaped.commits(stamp()) }
        assertEquals(0, IdentityLocks.commitDepth)
    }
}
