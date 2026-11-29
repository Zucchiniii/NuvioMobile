package com.nuvio.app.core.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.3, r4-15 / r5-9): work admitted inside a nested commit
 * section is registered there (rule D's atomic admission) and started by the outermost
 * acquisition after it releases, through the one after-unlock queue, also when the outer block
 * throws. At depth 1 nothing changes. Breaks: start inside the section; drop the queue on a throw.
 */
class NestedAdmissionStartsAfterUnlockTest {

    private val epoch = IdentityEpoch(2)
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val token = IdentityToken(IdentityScope(accountA, 1), epoch, 3)

    @BeforeTest
    fun setUp() {
        resetIdentityForTest(slot = 1, serial = 3)
        IdentityRuntime.setForTest(
            BarrierState.initial(1).copy(scope = IdentityScope(accountA, 1), latestAccount = accountA, epoch = epoch),
        )
        IdentityGate.afterFollowUpAdmitted = {}
    }

    @AfterTest
    fun tearDown() {
        IdentityGate.afterFollowUpAdmitted = {}
        work.cancel()
        resetIdentityForTest()
    }

    /** A LAZY job not yet started is neither active nor completed. */
    private fun Job.notStarted() = !isActive && !isCompleted

    @Test
    fun nestedLaunchStartsAfterTheOutermostUnlock() {
        var job: Job? = null
        var registeredInside = false
        var startedInside = true
        IdentityGate.commit(token, CommitKind.LocalWrite, "outer") {
            job = assertNotNull(IdentityWork.launch(token, "nested", work) { awaitCancellation() })
            registeredInside = job!! in IdentityWork.jobsOf(profile = true)
            startedInside = !job!!.notStarted()
        }
        assertTrue(registeredInside, "registered inside the section (rule D)")
        assertFalse(startedInside, "not started inside the section")
        assertTrue(assertNotNull(job).isActive, "started after the outermost unlock")
    }

    @Test
    fun aLaunchAtDepthOneStartsAsBefore() {
        val job = assertNotNull(IdentityWork.launch(token, "plain", work) { awaitCancellation() })
        assertTrue(job.isActive)
    }

    @Test
    fun nestedFollowUpStartsAfterTheOutermostUnlock() {
        var startDepth = -1
        IdentityGate.afterFollowUpAdmitted = { startDepth = IdentityLocks.commitDepth }
        var startedInside = true
        IdentityGate.commit(token, CommitKind.LocalWrite, "outer") {
            val result = IdentityGate.commitWithFollowUp(token, CommitKind.LocalWrite, "inner", { 1 }) {
                FollowUp("push", work) { awaitCancellation() }
            }
            assertEquals(CommitResult.Committed(1), result)
            val admitted = IdentityWork.jobsOf(profile = true).single()
            startedInside = !admitted.notStarted()
        }
        assertFalse(startedInside, "the follow-up is not started inside the outer section")
        assertEquals(0, startDepth, "it starts after the outermost unlock")
        assertTrue(IdentityWork.jobsOf(profile = true).single().isActive)
    }

    @Test
    fun aFollowUpAtDepthOneStartsAsBefore() {
        var startDepth = -1
        IdentityGate.afterFollowUpAdmitted = { startDepth = IdentityLocks.commitDepth }
        IdentityGate.commitWithFollowUp(token, CommitKind.LocalWrite, "plain", { 1 }) {
            FollowUp("push", work) { awaitCancellation() }
        }
        assertEquals(0, startDepth)
        assertTrue(IdentityWork.jobsOf(profile = true).single().isActive)
    }

    /** The outer block throws after the admissions: they were admitted, so they still start. */
    @Test
    fun anOuterBlockThatThrowsStillStartsWhatItAdmitted() {
        var job: Job? = null
        assertFailsWith<IllegalStateException> {
            IdentityGate.commit(token, CommitKind.LocalWrite, "outer") {
                job = IdentityWork.launch(token, "nested", work) { awaitCancellation() }
                IdentityGate.commitWithFollowUp(token, CommitKind.LocalWrite, "inner", { 1 }) {
                    FollowUp("push", work) { awaitCancellation() }
                }
                error("the outer write failed")
            }
        }
        val jobs = IdentityWork.jobsOf(profile = true)
        assertEquals(2, jobs.size)
        assertTrue(jobs.all { it.isActive }, "both admissions started after the outer throw")
        assertTrue(assertNotNull(job).isActive)
        assertNull(IdentityThreadDepth.afterUnlock(), "nothing is left queued on this thread")
    }

    /** A start that throws is logged; the rest still start. */
    @Test
    fun aThrowingStartDoesNotStopTheRest() {
        val ran = mutableListOf<String>()
        IdentityLocks.withCommit {
            IdentityLocks.withCommit {
                IdentityLocks.afterOutermostUnlock { ran += "first"; error("start failed") }
                IdentityLocks.afterOutermostUnlock { ran += "second" }
            }
            assertEquals(emptyList(), ran, "nothing runs before the outermost unlock")
        }
        assertEquals(listOf("first", "second"), ran)
    }
}
