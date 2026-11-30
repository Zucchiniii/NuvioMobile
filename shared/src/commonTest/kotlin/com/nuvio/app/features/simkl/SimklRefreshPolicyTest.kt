package com.nuvio.app.features.simkl

import com.nuvio.app.features.tracking.TrackingRefreshGateDecision
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.tracking.trackingRefreshGateDecision
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SimklRefreshPolicyTest {
    @Test
    fun `startup refresh paths share automatic freshness`() {
        assertEquals(
            TrackingRefreshIntent.AUTOMATIC,
            simklConnectionRefreshIntent,
        )
        assertEquals(
            TrackingRefreshIntent.AUTOMATIC,
            simklProgressRefreshIntent,
        )
    }

    @Test
    fun `automatic refresh is throttled for fifteen minutes`() {
        val lastCheckedAt = 1_000L

        assertEquals(15, SIMKL_AUTOMATIC_REFRESH_INTERVAL_MINUTES)
        assertFalse(
            shouldRunSimklRefresh(
                intent = TrackingRefreshIntent.AUTOMATIC,
                lastCheckedAtEpochMs = lastCheckedAt,
                nowEpochMs = lastCheckedAt + SIMKL_AUTOMATIC_REFRESH_INTERVAL_MS - 1L,
                hasError = false,
            ),
        )
        assertTrue(
            shouldRunSimklRefresh(
                intent = TrackingRefreshIntent.AUTOMATIC,
                lastCheckedAtEpochMs = lastCheckedAt,
                nowEpochMs = lastCheckedAt + SIMKL_AUTOMATIC_REFRESH_INTERVAL_MS,
                hasError = false,
            ),
        )
    }

    @Test
    fun `missing stale or failed snapshots refresh automatically`() {
        assertTrue(
            shouldRunSimklRefresh(
                intent = TrackingRefreshIntent.AUTOMATIC,
                lastCheckedAtEpochMs = null,
                nowEpochMs = 1_000L,
                hasError = false,
            ),
        )
        assertTrue(
            shouldRunSimklRefresh(
                intent = TrackingRefreshIntent.AUTOMATIC,
                lastCheckedAtEpochMs = 1_000L,
                nowEpochMs = 1_001L,
                hasError = true,
            ),
        )
        assertTrue(
            shouldRunSimklRefresh(
                intent = TrackingRefreshIntent.AUTOMATIC,
                lastCheckedAtEpochMs = 2_000L,
                nowEpochMs = 1_000L,
                hasError = false,
            ),
        )
    }

    @Test
    fun `manual and invalidated refreshes bypass automatic freshness`() {
        TrackingRefreshIntent.entries
            .filterNot { intent -> intent == TrackingRefreshIntent.AUTOMATIC }
            .forEach { intent ->
                assertTrue(
                    shouldRunSimklRefresh(
                        intent = intent,
                        lastCheckedAtEpochMs = 1_000L,
                        nowEpochMs = 1_001L,
                        hasError = false,
                    ),
                )
            }
    }

    @Test
    fun `overlapping refreshes for one profile generation are coalesced`() = runBlocking {
        val gate = SimklRefreshGate()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        var executions = 0

        val first = async {
            gate.runIfNeeded(profileGeneration = 7L, shouldRun = { true }) {
                executions += 1
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()
        val second = async {
            secondStarted.complete(Unit)
            gate.runIfNeeded(profileGeneration = 7L, shouldRun = { true }) {
                executions += 1
            }
        }
        secondStarted.await()
        releaseFirst.complete(Unit)

        assertEquals(SimklRefreshGateOutcome.EXECUTED, first.await())
        assertEquals(SimklRefreshGateOutcome.COALESCED, second.await())
        assertEquals(1, executions)
    }

    @Test
    fun `sequential startup refresh paths execute only once`() = runBlocking {
        val gate = SimklRefreshGate()
        var lastCheckedAtEpochMs: Long? = null
        var executions = 0

        val outcomes = listOf(simklConnectionRefreshIntent, simklProgressRefreshIntent).map { intent ->
            gate.runIfNeeded(
                profileGeneration = 7L,
                shouldRun = {
                    shouldRunSimklRefresh(
                        intent = intent,
                        lastCheckedAtEpochMs = lastCheckedAtEpochMs,
                        nowEpochMs = 1_000L,
                        hasError = false,
                    )
                },
            ) {
                executions += 1
                lastCheckedAtEpochMs = 1_000L
            }
        }

        assertEquals(
            listOf(
                SimklRefreshGateOutcome.EXECUTED,
                SimklRefreshGateOutcome.FRESHNESS_SKIPPED,
            ),
            outcomes,
        )
        assertEquals(1, executions)
    }

    @Test
    fun `manual sync followed by read model refresh executes once`() = runBlocking {
        val gate = SimklRefreshGate()
        var lastCheckedAtEpochMs: Long? = null
        var executions = 0

        val outcomes = listOf(
            TrackingRefreshIntent.USER_INITIATED,
            TrackingRefreshIntent.AUTOMATIC,
            TrackingRefreshIntent.AUTOMATIC,
        ).map { intent ->
            gate.runIfNeeded(
                profileGeneration = 7L,
                shouldRun = {
                    shouldRunSimklRefresh(
                        intent = intent,
                        lastCheckedAtEpochMs = lastCheckedAtEpochMs,
                        nowEpochMs = 1_000L,
                        hasError = false,
                    )
                },
            ) {
                executions += 1
                lastCheckedAtEpochMs = 1_000L
            }
        }

        assertEquals(
            listOf(
                SimklRefreshGateOutcome.EXECUTED,
                SimklRefreshGateOutcome.FRESHNESS_SKIPPED,
                SimklRefreshGateOutcome.FRESHNESS_SKIPPED,
            ),
            outcomes,
        )
        assertEquals(1, executions)
    }

    @Test
    fun `mutation invalidation still refreshes after startup check`() = runBlocking {
        val gate = SimklRefreshGate()
        var lastCheckedAtEpochMs: Long? = null
        var executions = 0

        val outcomes = listOf(
            simklConnectionRefreshIntent,
            TrackingRefreshIntent.INVALIDATED,
        ).map { intent ->
            gate.runIfNeeded(
                profileGeneration = 7L,
                shouldRun = {
                    shouldRunSimklRefresh(
                        intent = intent,
                        lastCheckedAtEpochMs = lastCheckedAtEpochMs,
                        nowEpochMs = 1_000L,
                        hasError = false,
                    )
                },
            ) {
                executions += 1
                lastCheckedAtEpochMs = 1_000L
            }
        }

        assertEquals(
            listOf(
                SimklRefreshGateOutcome.EXECUTED,
                SimklRefreshGateOutcome.EXECUTED,
            ),
            outcomes,
        )
        assertEquals(2, executions)
    }

    @Test
    fun `a new profile generation is not coalesced with an old profile refresh`() = runBlocking {
        val gate = SimklRefreshGate()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val executedGenerations = mutableListOf<Long>()

        val first = async {
            gate.runIfNeeded(profileGeneration = 1L, shouldRun = { true }) {
                executedGenerations += 1L
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()
        val second = async {
            secondStarted.complete(Unit)
            gate.runIfNeeded(profileGeneration = 2L, shouldRun = { true }) {
                executedGenerations += 2L
            }
        }
        secondStarted.await()
        releaseFirst.complete(Unit)

        assertEquals(SimklRefreshGateOutcome.EXECUTED, first.await())
        assertEquals(SimklRefreshGateOutcome.EXECUTED, second.await())
        assertEquals(listOf(1L, 2L), executedGenerations)
    }

    // W4 C3 fix round 3: the reporting entry (`runIfNeededReportingRun`) and its pure rule.

    @Test
    fun theReportingGatesRuleExhaustively() {
        for (completed in listOf(false, true)) {
            for (last in listOf<Long?>(null, 7L, 8L)) {
                val expected = if (completed && last == 7L) TrackingRefreshGateDecision.COALESCE else TrackingRefreshGateDecision.RUN
                assertEquals(expected, trackingRefreshGateDecision(completed, last, myKey = 7L), "completed=$completed last=$last")
            }
        }
    }

    private suspend fun overlapWithReporting(firstRan: Boolean): Pair<SimklRefreshGateOutcome, Int> = coroutineScope {
        val gate = SimklRefreshGate()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        var executions = 0
        val first = async {
            gate.runIfNeededReportingRun(profileGeneration = 7L, shouldRun = { true }) {
                firstEntered.complete(Unit)
                releaseFirst.await()
                firstRan
            }
        }
        firstEntered.await()
        val second = async {
            secondStarted.complete(Unit)
            gate.runIfNeededReportingRun(profileGeneration = 7L, shouldRun = { true }) {
                executions += 1
                true
            }
        }
        secondStarted.await()
        releaseFirst.complete(Unit)
        assertEquals(SimklRefreshGateOutcome.EXECUTED, first.await())
        second.await() to executions
    }

    @Test
    fun aReportingRunThatDidNotRunIsNotCoalescible() = runBlocking {
        val (outcome, executions) = overlapWithReporting(firstRan = false)
        assertEquals(SimklRefreshGateOutcome.EXECUTED, outcome)
        assertEquals(1, executions)
    }

    @Test
    fun aReportingRunThatRanIsCoalescible() = runBlocking {
        val (outcome, executions) = overlapWithReporting(firstRan = true)
        assertEquals(SimklRefreshGateOutcome.COALESCED, outcome)
        assertEquals(0, executions)
    }

    @Test
    fun theExistingEntryStillRecordsEveryRun() = runBlocking {
        // runIfNeeded is unchanged: a run whose block does nothing useful still coalesces a waiter.
        val gate = SimklRefreshGate()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val first = async {
            gate.runIfNeeded(profileGeneration = 7L, shouldRun = { true }) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
        }
        firstEntered.await()
        val second = async {
            secondStarted.complete(Unit)
            gate.runIfNeeded(profileGeneration = 7L, shouldRun = { true }) {}
        }
        secondStarted.await()
        releaseFirst.complete(Unit)
        assertEquals(SimklRefreshGateOutcome.EXECUTED, first.await())
        assertEquals(SimklRefreshGateOutcome.COALESCED, second.await())
    }
}
