package com.nuvio.app.features.simkl

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingHistoryItem
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProgressProvider
import com.nuvio.app.features.tracking.TrackingProgressSnapshot
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.tracking.TrackingWatchedProvider
import com.nuvio.app.features.tracking.isHistoryRemovable
import com.nuvio.app.features.tracking.trackingHistoryPushItems
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

object SimklWatchedSyncAdapter : TrackingWatchedProvider {
    private val log = Logger.withTag("SimklWatched")
    override val providerId: TrackingProviderId = TrackingProviderId.SIMKL
    override suspend fun pull(profileId: Int, pageSize: Int): List<WatchedItem> {
        if (IdentityGate.barrierMode) {
            val stamp = IdentityGate.stamp()
            return pullBound(profileId, stamp)
        }
        if (profileId != ProfileRepository.activeProfileId) return emptyList()
        SimklSyncRepository.refresh(
            intent = TrackingRefreshIntent.AUTOMATIC,
            origin = SimklRefreshOrigin.WATCHED_ITEMS,
        )
        val snapshot = SimklSyncRepository.state.value.snapshot
        val projection = snapshot.toSimklWatchedProjection()
        SimklWatchDiagnostics.logProjection(
            stage = "items-pull",
            snapshot = snapshot,
            projection = projection,
        )
        return projection.items
    }

    override suspend fun pullFullyWatchedSeriesKeys(profileId: Int): Set<String>? {
        // Simkl "completed" = all episodes watched; Nuvio "completed" = all
        // *available* episodes watched. Let local revalidation decide.
        return null
    }

    override suspend fun pullExtraWatchedKeys(profileId: Int): Set<String> {
        if (IdentityGate.barrierMode) {
            val stamp = IdentityGate.stamp()
            return pullExtraWatchedKeysBound(profileId, stamp)
        }
        if (profileId != ProfileRepository.activeProfileId) return emptySet()
        SimklSyncRepository.refresh(
            intent = TrackingRefreshIntent.AUTOMATIC,
            origin = SimklRefreshOrigin.WATCHED_ITEMS,
        )
        val snapshot = SimklSyncRepository.state.value.snapshot
        return snapshot.animeAlternateWatchedKeys() + snapshot.movieAlternateWatchedKeys()
    }

    override fun observeExtraWatchedKeys(profileId: Int): kotlinx.coroutines.flow.Flow<Set<String>> =
        SimklSyncRepository.state
            .map { state ->
                SimklAnimeWatchedFallback.clearOptimisticRemovals()
                state.snapshot.animeAlternateWatchedKeys() + state.snapshot.movieAlternateWatchedKeys()
            }
            .distinctUntilChanged()

    override suspend fun push(profileId: Int, items: Collection<WatchedItem>) {
        if (IdentityGate.barrierMode) {
            val stamp = IdentityGate.stamp()
            pushBound(profileId, items, stamp)
            return
        }
        if (profileId != ProfileRepository.activeProfileId || items.isEmpty()) return
        val pushableItems = simklHistoryPushItems(items)
        if (pushableItems.isEmpty()) {
            log.i { "Skipped ${items.size} Simkl history items: nothing but whole-series marks" }
            return
        }
        SimklSyncRepository.ensureLoaded()
        val snapshot = SimklSyncRepository.state.value.snapshot
        val historyItems = pushableItems.map { item ->
            TrackingHistoryItem(
                media = snapshot.mediaReference(
                    contentId = item.id,
                    contentType = item.type,
                    title = item.name,
                    releaseInfo = item.releaseInfo,
                    season = item.season,
                    episode = item.episode,
                    videoId = item.videoId,
                    posterUrl = item.poster,
                ),
                watchedAtEpochMs = item.markedAtEpochMs,
            )
        }
        val result = SimklMutationRepository.addToHistory(profileId = profileId, items = historyItems)
        check(result.isComplete) {
            "Simkl could not match ${result.notFoundCount} of ${result.attemptedCount} watched items"
        }
    }

    override suspend fun delete(profileId: Int, items: Collection<WatchedItem>) {
        if (IdentityGate.barrierMode) {
            val stamp = IdentityGate.stamp()
            deleteBound(profileId, items, stamp)
            return
        }
        if (profileId != ProfileRepository.activeProfileId || items.isEmpty()) return
        // Fork: upstream filters to episode entries here and returns early when there are none,
        // so unmarking a MOVIE never reached /sync/history/remove — it vanished locally and
        // reappeared on the next refresh. Movies are forwarded now, but series-level markers are
        // NOT: such an item has no season/episode, so it would become a show-level
        // /sync/history/remove that deletes the entire show's episode history on Simkl. That is
        // not hypothetical — reconcileSeriesWatchedState drops the series marker AUTOMATICALLY
        // (e.g. once a new episode airs and the show is no longer fully watched), which would
        // silently wipe history the user never asked to remove.
        // Allowlist, not denylist: an unrecognized type is skipped rather than sent destructively.
        val removableItems = items.filter { item -> item.isHistoryRemovable() }
        if (removableItems.isEmpty()) return
        val episodeItems = removableItems.filter { item -> item.season != null && item.episode != null }
        // Optimistically mark video IDs as removed so fallback won't show them as watched
        episodeItems.forEach { item -> item.videoId?.let(SimklAnimeWatchedFallback::markOptimisticallyRemoved) }
        SimklSyncRepository.ensureLoaded()
        val snapshot = SimklSyncRepository.state.value.snapshot
        val media = removableItems.map { item ->
            snapshot.mediaReference(
                contentId = item.id,
                contentType = item.type,
                title = item.name,
                releaseInfo = item.releaseInfo,
                season = item.season,
                episode = item.episode,
                videoId = item.videoId,
            ).let { ref ->
                val enriched = snapshot.enrichMediaReference(ref)
                // Anime episode resolution is meaningless without a season/episode pair.
                if (item.season != null && item.episode != null) {
                    enriched.resolveAnimeEpisodeForSimkl()
                } else {
                    enriched
                }
            }
        }
        val result = SimklMutationRepository.removeFromHistory(profileId = profileId, items = media)
        check(result.isComplete) {
            "Simkl could not match ${result.notFoundCount} of ${result.attemptedCount} watched items"
        }
    }

    // ---------------------------------------------------------------------
    // W4 C3: barrier mode (docs/batch-scope-identity-spec.md, 10.16.3)
    // ---------------------------------------------------------------------

    /** `pull` on [stamp]: the refresh for this profile, then the projection of its live snapshot only. */
    private suspend fun pullBound(profileId: Int, stamp: WorkStamp?): List<WatchedItem> {
        if (profileId != ProfileRepository.activeProfileId) return emptyList()
        SimklTestHooks.pause(SimklTestHooks.AFTER_ENTRY_CHECK)
        SimklSyncRepository.refreshStamped(
            intent = TrackingRefreshIntent.AUTOMATIC,
            origin = SimklRefreshOrigin.WATCHED_ITEMS,
            requested = profileId,
            stamp = stamp,
        )
        SimklTestHooks.pause(SimklTestHooks.BEFORE_PULL_READ)
        val snapshot = SimklSyncRepository.snapshotIfLive(stamp, profileId)
        val projection = snapshot.toSimklWatchedProjection()
        SimklWatchDiagnostics.logProjection(
            stage = "items-pull",
            snapshot = snapshot,
            projection = projection,
        )
        return projection.items
    }

    private suspend fun pullExtraWatchedKeysBound(profileId: Int, stamp: WorkStamp?): Set<String> {
        if (profileId != ProfileRepository.activeProfileId) return emptySet()
        SimklTestHooks.pause(SimklTestHooks.AFTER_ENTRY_CHECK)
        SimklSyncRepository.refreshStamped(
            intent = TrackingRefreshIntent.AUTOMATIC,
            origin = SimklRefreshOrigin.WATCHED_ITEMS,
            requested = profileId,
            stamp = stamp,
        )
        SimklTestHooks.pause(SimklTestHooks.BEFORE_PULL_READ)
        val snapshot = SimklSyncRepository.snapshotIfLive(stamp, profileId)
        return snapshot.animeAlternateWatchedKeys() + snapshot.movieAlternateWatchedKeys()
    }

    /**
     * `push` on [stamp]: the operation is captured here, at the outermost entry, and the media
     * references are read from its input snapshot (inside the capture step), then the same
     * operation is passed inward (10.16.3, Capture).
     */
    private suspend fun pushBound(profileId: Int, items: Collection<WatchedItem>, stamp: WorkStamp?) {
        if (profileId != ProfileRepository.activeProfileId || items.isEmpty()) return
        val pushableItems = simklHistoryPushItems(items)
        if (pushableItems.isEmpty()) {
            log.i { "Skipped ${items.size} Simkl history items: nothing but whole-series marks" }
            return
        }
        SimklTestHooks.pause(SimklTestHooks.AFTER_ENTRY_CHECK)
        val op = SimklSyncRepository.beginSnapshotOperation(
            stamp = stamp,
            requested = profileId,
            expectedSyncGeneration = null,
            site = "simklWatchedPush",
        ) ?: return
        SimklTestHooks.pause(SimklTestHooks.AFTER_OUTER_CAPTURE)
        val snapshot = op.inputSnapshot
        val historyItems = pushableItems.map { item ->
            TrackingHistoryItem(
                media = snapshot.mediaReference(
                    contentId = item.id,
                    contentType = item.type,
                    title = item.name,
                    releaseInfo = item.releaseInfo,
                    season = item.season,
                    episode = item.episode,
                    videoId = item.videoId,
                    posterUrl = item.poster,
                ),
                watchedAtEpochMs = item.markedAtEpochMs,
            )
        }
        val result = SimklMutationRepository.addToHistoryBound(
            profileId = profileId,
            items = historyItems,
            entry = SimklEntry.Supplied(op),
        )
        check(result.isComplete) {
            "Simkl could not match ${result.notFoundCount} of ${result.attemptedCount} watched items"
        }
    }

    /** `delete` on [stamp]: today's filters and optimistic removals, then the outer capture as [pushBound]. */
    private suspend fun deleteBound(profileId: Int, items: Collection<WatchedItem>, stamp: WorkStamp?) {
        if (profileId != ProfileRepository.activeProfileId || items.isEmpty()) return
        // As the base: series-level markers are never sent (see `delete`).
        val removableItems = items.filter { item -> item.isHistoryRemovable() }
        if (removableItems.isEmpty()) return
        val episodeItems = removableItems.filter { item -> item.season != null && item.episode != null }
        episodeItems.forEach { item -> item.videoId?.let(SimklAnimeWatchedFallback::markOptimisticallyRemoved) }
        SimklTestHooks.pause(SimklTestHooks.AFTER_ENTRY_CHECK)
        val op = SimklSyncRepository.beginSnapshotOperation(
            stamp = stamp,
            requested = profileId,
            expectedSyncGeneration = null,
            site = "simklWatchedDelete",
        ) ?: return
        SimklTestHooks.pause(SimklTestHooks.AFTER_OUTER_CAPTURE)
        val snapshot = op.inputSnapshot
        val media = removableItems.map { item ->
            snapshot.mediaReference(
                contentId = item.id,
                contentType = item.type,
                title = item.name,
                releaseInfo = item.releaseInfo,
                season = item.season,
                episode = item.episode,
                videoId = item.videoId,
            ).let { ref ->
                val enriched = snapshot.enrichMediaReference(ref)
                if (item.season != null && item.episode != null) {
                    enriched.resolveAnimeEpisodeForSimkl()
                } else {
                    enriched
                }
            }
        }
        val result = SimklMutationRepository.removeFromHistoryBound(
            profileId = profileId,
            items = media,
            entry = SimklEntry.Supplied(op),
        )
        check(result.isComplete) {
            "Simkl could not match ${result.notFoundCount} of ${result.attemptedCount} watched items"
        }
    }
}

data class SimklProgressUiState(
    val entries: List<WatchProgressEntry> = emptyList(),
    val isLoading: Boolean = false,
    val hasLoadedRemoteProgress: Boolean = false,
    val errorMessage: String? = null,
)

object SimklProgressRepository {
    private val log = Logger.withTag("SimklProgress")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _uiState = MutableStateFlow(SimklProgressUiState())
    val uiState: StateFlow<SimklProgressUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            SimklSyncRepository.state.collectLatest(::publish)
        }
    }

    fun ensureLoaded() {
        SimklAuthRepository.ensureLoaded()
        SimklSyncRepository.ensureLoaded()
        publish(SimklSyncRepository.state.value)
    }

    suspend fun refresh(intent: TrackingRefreshIntent) {
        SimklSyncRepository.refresh(
            intent = intent,
            origin = SimklRefreshOrigin.PROGRESS,
        )
        publish(SimklSyncRepository.state.value)
    }

    suspend fun removeProgress(entries: Collection<WatchProgressEntry>) {
        if (IdentityGate.barrierMode) {
            val stamp = IdentityGate.stamp()
            removeProgressBound(entries, stamp)
            return
        }
        val sessionIds = entries.mapNotNullTo(linkedSetOf()) { entry ->
            entry.progressKey
                ?.removePrefix(SIMKL_PLAYBACK_PROGRESS_KEY_PREFIX)
                ?.takeIf { entry.progressKey.startsWith(SIMKL_PLAYBACK_PROGRESS_KEY_PREFIX) }
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
        }
        if (sessionIds.isEmpty()) return

        val removed = linkedSetOf<Long>()
        for (sessionId in sessionIds) {
            try {
                SimklApi.client.execute(
                    SimklApiRequest(
                        method = SimklHttpMethod.DELETE,
                        path = "/sync/playback/$sessionId",
                    ),
                )
                removed += sessionId
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val apiError = error as? SimklApiException
                log.w {
                    "Failed to remove Simkl playback: status=${apiError?.status} " +
                        "code=${apiError?.errorCode ?: "transport_failure"}"
                }
            }
        }
        SimklSyncRepository.commitPlaybackRemoval(removed)
    }

    /**
     * W4 C3 (10.16.3, playback removal): one operation, stamped at the entry, for every DELETE
     * (each carries its credential and its pre-send check), then the commit on that operation.
     */
    private suspend fun removeProgressBound(entries: Collection<WatchProgressEntry>, stamp: WorkStamp?) {
        val sessionIds = entries.mapNotNullTo(linkedSetOf()) { entry ->
            entry.progressKey
                ?.removePrefix(SIMKL_PLAYBACK_PROGRESS_KEY_PREFIX)
                ?.takeIf { entry.progressKey.startsWith(SIMKL_PLAYBACK_PROGRESS_KEY_PREFIX) }
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
        }
        if (sessionIds.isEmpty()) return
        val op = SimklSyncRepository.beginSnapshotOperation(
            stamp = stamp,
            requested = null,
            expectedSyncGeneration = null,
            site = "simklPlaybackRemoval",
        ) ?: return

        val removed = linkedSetOf<Long>()
        for (sessionId in sessionIds) {
            try {
                SimklApi.client.execute(
                    SimklApiRequest(
                        method = SimklHttpMethod.DELETE,
                        path = "/sync/playback/$sessionId",
                    ),
                    op.credential,
                )
                removed += sessionId
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val apiError = error as? SimklApiException
                log.w {
                    "Failed to remove Simkl playback: status=${apiError?.status} " +
                        "code=${apiError?.errorCode ?: "transport_failure"}"
                }
            }
        }
        SimklSyncRepository.commitPlaybackRemoval(removed, op)
    }

    private fun publish(syncState: SimklSyncUiState) {
        _uiState.value = SimklProgressUiState(
            entries = syncState.snapshot.toSimklProgressEntries(),
            isLoading = syncState.isLoading,
            hasLoadedRemoteProgress = syncState.hasLoaded && syncState.errorMessage == null,
            errorMessage = syncState.errorMessage,
        )
    }
}

object SimklTrackingProgressProvider : TrackingProgressProvider {
    override val providerId: TrackingProviderId = TrackingProviderId.SIMKL
    override val changes: Flow<Unit> = SimklProgressRepository.uiState.map { Unit }
    override fun showIdSiblings() = SimklSyncRepository.state.value.snapshot.toSimklShowIdSiblings()

    override fun ensureLoaded() = SimklProgressRepository.ensureLoaded()

    override fun onProfileChanged() = SimklProgressRepository.ensureLoaded()

    override suspend fun refresh(force: Boolean, sourceChanged: Boolean) =
        SimklProgressRepository.refresh(simklProgressRefreshIntent)

    override fun snapshot(): TrackingProgressSnapshot {
        val state = SimklProgressRepository.uiState.value
        return TrackingProgressSnapshot(
            entries = state.entries,
            hiddenContentIds = SimklSyncRepository.state.value.snapshot
                .hiddenFromContinueWatchingContentIds(),
            hasLoadedRemoteProgress = state.hasLoadedRemoteProgress,
            errorMessage = state.errorMessage,
        )
    }

    override suspend fun removeProgress(entries: Collection<WatchProgressEntry>) =
        SimklProgressRepository.removeProgress(entries)

    override fun isHiddenFromProgress(contentId: String): Boolean =
        SimklSyncRepository.state.value.snapshot.isHiddenFromContinueWatching(contentId)

    override fun normalizeParentContentId(parentContentId: String, videoId: String?): String {
        val snapshot = SimklSyncRepository.state.value.snapshot
        val resolvedId = snapshot.resolveCanonicalContentId(parentContentId)
        return resolvedId ?: parentContentId
    }
}

private const val SIMKL_PLAYBACK_PROGRESS_KEY_PREFIX = "simkl-playback:"

/**
 * What may travel to Simkl as a watched mark. The rule (upstream `ba786215`) lives in the shared
 * [trackingHistoryPushItems] so MDBList applies the same guard; see its KDoc.
 */
internal fun simklHistoryPushItems(items: Collection<WatchedItem>): List<WatchedItem> =
    trackingHistoryPushItems(items)
