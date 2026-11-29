package com.nuvio.app.core.identity

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.3, r4-1): `stamp()` reads the lock-held snapshot, so it
 * is allowed inside a section, while the public `currentToken()` inside a section trips the DEBUG
 * assertion; and the two modes of the bound sections.
 */
class StampDebugApiTest {

    private val epoch = IdentityEpoch(4)

    @BeforeTest
    fun setUp() {
        resetIdentityForTest(slot = 1, serial = 5)
        IdentityRuntime.setForTest(
            BarrierState.initial(1).copy(scope = IdentityScope(accountA, 1), latestAccount = accountA, epoch = epoch),
        )
        IdentityGate.barrierMode = true
        IdentityLocks.strictLockOrder = true // the DEBUG flag
    }

    @AfterTest
    fun tearDown() = resetIdentityForTest()

    private val expected = IdentityToken(IdentityScope(accountA, 1), epoch, 5)

    /**
     * Outside and inside a section, `stamp()` gives the Open token. Break: make `stamp()` call
     * `currentToken()` → the stamp inside the section throws.
     */
    @Test
    fun stampSucceedsOutsideAndInsideASection() {
        assertEquals(WorkStamp(expected), IdentityGate.stamp())
        val inside = IdentityGate.commit(expected, CommitKind.LocalWrite, "test") { IdentityGate.stamp() }
        assertEquals(CommitResult.Committed(WorkStamp(expected)), inside)
        val nested = IdentityLocks.withCommit { IdentityLocks.withCommit { IdentityGate.stamp() } }
        assertEquals(WorkStamp(expected), nested)
    }

    /** The public read inside a section throws with the DEBUG flag on (and only on this thread). */
    @Test
    fun currentTokenInsideASectionThrows() {
        assertEquals(expected, IdentityGate.currentToken(), "outside a section it is allowed")
        assertFailsWith<IllegalStateException> {
            IdentityGate.commit(expected, CommitKind.LocalWrite, "test") { IdentityGate.currentToken() }
        }
        assertFailsWith<IllegalStateException> { IdentityLocks.withCommit { IdentityGate.currentToken() } }
        IdentityLocks.strictLockOrder = false
        assertEquals(expected, IdentityLocks.withCommit { IdentityGate.currentToken() }, "release builds do not assert")
    }

    /** Barrier mode: null unless Open. */
    @Test
    fun stampIsNullUnlessOpen() {
        IdentityRuntime.setForTest(
            BarrierState.initial(1).copy(
                scope = IdentityScope(accountA, 1), latestAccount = accountA, epoch = epoch,
                window = TransitionKind.AccountWipe,
            ),
        )
        assertNull(IdentityGate.stamp())
    }

    /** Barrier mode: a bound section decides on its stamp and runs under the commit lock. */
    @Test
    fun barrierModeSectionDecidesOnTheStamp() {
        val stamp = assertNotNull(IdentityGate.stamp())
        var depth = -1
        val committed = IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "test") { scope ->
            depth = IdentityLocks.commitDepth
            scope.stamp
        }
        assertEquals(CommitResult.Committed(stamp), committed)
        assertTrue(depth >= 1, "the block runs under the commit lock")

        IdentityRuntime.authSerial = { 6 } // same slot, another session: the stamp no longer commits
        var ran = false
        val refused = IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "test") { ran = true }
        assertIs<CommitResult.Rejected>(refused)
        assertEquals(false, ran)
        assertEquals(CommitResult.Rejected(RejectReason.WritesClosed), IdentityGate.commitBound(null, CommitKind.LocalWrite, "test") { 1 })
    }

    /**
     * Base mode (composeApp): `stamp()` is never null and takes no lock; a bound section runs its
     * block at once, with no lock and no check, even on a stale or null stamp. Break: decide in
     * base mode → the stale stamp is refused.
     */
    @Test
    fun baseModeRunsTheBaseCodePath() {
        IdentityGate.barrierMode = false
        val stamp = assertNotNull(IdentityGate.stamp())
        IdentityRuntime.setForTest(
            BarrierState.initial(1).copy(
                scope = IdentityScope(accountA, 1), latestAccount = accountA, epoch = epoch,
                window = TransitionKind.AccountWipe,
            ),
        )
        assertNotNull(IdentityGate.stamp(), "base mode: no phase check")
        IdentityRuntime.authSerial = { 6 }
        var depth = -1
        val result = IdentityGate.commitBound(stamp, CommitKind.Start, "test") { depth = IdentityLocks.commitDepth; 1 }
        assertEquals(CommitResult.Committed(1), result)
        assertEquals(0, depth, "base mode holds no lock across the block")
        assertEquals(CommitResult.Committed(2), IdentityGate.commitBound(null, CommitKind.LocalWrite, "test") { 2 })
    }
}
