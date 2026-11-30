package com.nuvio.app.features.simkl

import com.nuvio.app.features.tracking.TrackingRefreshIntent

internal const val SIMKL_AUTOMATIC_REFRESH_INTERVAL_MINUTES = 15
internal const val SIMKL_AUTOMATIC_REFRESH_INTERVAL_MS =
    SIMKL_AUTOMATIC_REFRESH_INTERVAL_MINUTES * 60L * 1_000L
internal val simklConnectionRefreshIntent = TrackingRefreshIntent.AUTOMATIC
internal val simklProgressRefreshIntent = TrackingRefreshIntent.AUTOMATIC

internal fun shouldRunSimklRefresh(
    intent: TrackingRefreshIntent,
    lastCheckedAtEpochMs: Long?,
    nowEpochMs: Long,
    hasError: Boolean,
    automaticIntervalMs: Long = SIMKL_AUTOMATIC_REFRESH_INTERVAL_MS,
): Boolean {
    if (intent != TrackingRefreshIntent.AUTOMATIC) return true
    if (hasError || lastCheckedAtEpochMs == null) return true

    val elapsedMs = nowEpochMs - lastCheckedAtEpochMs
    return elapsedMs < 0L || elapsedMs >= automaticIntervalMs
}

internal typealias SimklRefreshGate = com.nuvio.app.features.tracking.TrackingRefreshGate
internal typealias SimklRefreshGateOutcome = com.nuvio.app.features.tracking.TrackingRefreshGateOutcome

/**
 * W4 C3 fix round 2 (review A2), barrier mode only: the refresh gate's coalescing key for one
 * refresh identity, the snapshot generation it entered with AND the identity it runs for (its
 * stamp's token: account, slot, epoch, auth serial). [TrackingRefreshGate] compares its key only
 * for equality, so an interned [Long] carries the composite without changing the gate: equal
 * composites get the same key; different composites never do (keys are issued once, in order).
 * So a refused old-epoch refresh records a completion that a new-epoch refresh with the same
 * generation never coalesces with. Bounded: a composite evicted after [capacity] newer ones gets
 * a fresh key, which can only make a refresh run that might have coalesced, never the reverse.
 * Not thread-safe: the caller serialises it.
 */
internal class SimklRefreshKeys<I>(private val capacity: Int = 16) {
    private val keys = LinkedHashMap<Pair<Long, I>, Long>()
    private var lastKey = 0L

    fun keyFor(generation: Long, identity: I): Long {
        val composite = generation to identity
        keys[composite]?.let { return it }
        lastKey += 1L
        keys[composite] = lastKey
        while (keys.size > capacity) keys.remove(keys.keys.first())
        return lastKey
    }
}
