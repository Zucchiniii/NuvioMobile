package com.nuvio.app.features.tracking

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class TrackingRefreshGateOutcome {
    COALESCED,
    EXECUTED,
    FRESHNESS_SKIPPED,
}

internal class TrackingRefreshGate {
    private val mutex = Mutex()
    private val completionSequence = atomic(0L)
    private var lastCompletedProfileGeneration: Long? = null

    suspend fun runIfNeeded(
        profileGeneration: Long,
        shouldRun: () -> Boolean,
        block: suspend () -> Unit,
    ): TrackingRefreshGateOutcome {
        val observedSequence = completionSequence.value
        return mutex.withLock {
            if (
                completionSequence.value != observedSequence &&
                lastCompletedProfileGeneration == profileGeneration
            ) {
                return@withLock TrackingRefreshGateOutcome.COALESCED
            }
            if (!shouldRun()) return@withLock TrackingRefreshGateOutcome.FRESHNESS_SKIPPED

            try {
                block()
                TrackingRefreshGateOutcome.EXECUTED
            } finally {
                lastCompletedProfileGeneration = profileGeneration
                completionSequence.incrementAndGet()
            }
        }
    }

    /**
     * W4 C3 fix round 3 (fork-only, additive; Simkl's barrier-mode refresh is its one caller): as
     * [runIfNeeded], but [block] reports whether it really ran. Only a run that returns true is
     * recorded as a completion, so waiters with the same key are left to run themselves after a run
     * that did nothing (or threw). [runIfNeeded] and its callers are unchanged.
     */
    suspend fun runIfNeededReportingRun(
        profileGeneration: Long,
        shouldRun: () -> Boolean,
        block: suspend () -> Boolean,
    ): TrackingRefreshGateOutcome {
        val observedSequence = completionSequence.value
        return mutex.withLock {
            val decision = trackingRefreshGateDecision(
                completedWhileWaiting = completionSequence.value != observedSequence,
                lastCompletedKey = lastCompletedProfileGeneration,
                myKey = profileGeneration,
            )
            if (decision == TrackingRefreshGateDecision.COALESCE) {
                return@withLock TrackingRefreshGateOutcome.COALESCED
            }
            if (!shouldRun()) return@withLock TrackingRefreshGateOutcome.FRESHNESS_SKIPPED

            var ran = false
            try {
                ran = block()
                TrackingRefreshGateOutcome.EXECUTED
            } finally {
                if (ran) {
                    lastCompletedProfileGeneration = profileGeneration
                    completionSequence.incrementAndGet()
                }
            }
        }
    }
}

internal enum class TrackingRefreshGateDecision { RUN, COALESCE }

/**
 * W4 C3 fix round 3: the reporting entry's coalescing rule, pure. Coalesce iff a recorded
 * completion (one that really ran: the reporting entry records no other) landed while this caller
 * waited, for its own key. The same rule [TrackingRefreshGate.runIfNeeded] applies inline.
 */
internal fun trackingRefreshGateDecision(
    completedWhileWaiting: Boolean,
    lastCompletedKey: Long?,
    myKey: Long,
): TrackingRefreshGateDecision =
    if (completedWhileWaiting && lastCompletedKey == myKey) TrackingRefreshGateDecision.COALESCE else TrackingRefreshGateDecision.RUN
