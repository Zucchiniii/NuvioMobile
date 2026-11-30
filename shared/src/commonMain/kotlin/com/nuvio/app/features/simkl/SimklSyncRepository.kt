package com.nuvio.app.features.simkl

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityToken
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingProfileStore
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object SimklSyncRepository : TrackingProfileStore {
    override val providerId: TrackingProviderId = TrackingProviderId.SIMKL

    private val log = Logger.withTag("SimklSync")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val refreshGate = SimklRefreshGate()
    private val snapshotMutex = Mutex()
    private val refreshRequestSequence = atomic(0L)
    private val engine = SimklSyncEngine(
        remote = SimklApiSyncRemote(),
        nowEpochMs = SimklPlatformClock::nowEpochMs,
    )

    private val _state = MutableStateFlow(SimklSyncUiState())
    val state: StateFlow<SimklSyncUiState> = _state.asStateFlow()

    /**
     * Where the commit functions run their snapshot work (reconcile, JSON-encode, file write). A
     * commit is called from the player's scrobble completion, so without this hop that work would
     * run on whichever thread resumed the network call. Fork-only; tests swap it to observe the hop.
     */
    internal var commitDispatcher: CoroutineDispatcher = Dispatchers.Default

    /** Test seam: runs on the writing thread after a snapshot is encoded, before the final currency check. */
    internal var beforeSaveHook: () -> Unit = {}

    /** Test seam: runs on the writing thread after the file is written, before the snapshot is published. */
    internal var afterSaveHook: () -> Unit = {}

    /**
     * Makes "still current, then write" one step against sign-out ("bump the generation, then wipe
     * the file", [clearLocalState]); otherwise a commit that passed its check could land its write
     * after the wipe and re-create signed-out data. Never held while taking [snapshotMutex].
     */
    internal val saveLock = SynchronizedObject()

    /**
     * Makes "still current, then publish" one step against a profile switch or sign-out ("bump the
     * generation, then reset the state"). Held only for those few instructions, never across I/O,
     * so [onProfileChanged] on Main never waits for a file write. Lock order: [saveLock] may enclose
     * this lock ([clearLocalState]); this lock never encloses [saveLock].
     */
    internal val stateLock = SynchronizedObject()

    /** The profile whose snapshot is loaded; null = none. Read and written under [stateLock]. */
    private var loadedProfileId: Int? = null
    // Read off the main thread by the commit functions, written by profile switch and sign-out.
    private val profileGeneration = atomic(0L)

    init {
        TrackingProviderRegistry.registerProfileStore(this)
    }

    fun ensureLoaded() {
        if (IdentityGate.barrierMode) {
            ensureLoadedBarrier()
            return
        }
        val request = synchronized(stateLock) {
            val active = ProfileRepository.activeProfileId
            if (loadedProfileId == active) {
                null
            } else {
                if (loadedProfileId != null) {
                    // The active profile changed without onProfileChanged (a profile restored or
                    // selected before this store was reset): retire the old profile's state and
                    // in-flight commits, as a switch does.
                    profileGeneration.incrementAndGet()
                    _state.value = SimklSyncUiState()
                }
                loadedProfileId = active
                profileGeneration.value to active
            }
        } ?: return
        val (generation, profileId) = request
        val snapshot = SimklSyncStorage.loadPayload(profileId)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { payload ->
                runCatching { json.decodeFromString<SimklSyncSnapshot>(payload) }
                    .onFailure { error -> log.w { "Failed to parse Simkl sync snapshot: ${error.message}" } }
                    .getOrNull()
            }
            ?: SimklSyncSnapshot()
        if (publishIfCurrent(generation, profileId) { SimklSyncUiState(snapshot = snapshot, hasLoaded = true) }) {
            SimklWatchDiagnostics.logSnapshot(stage = "cache-load", snapshot = snapshot)
        }
    }

    fun refreshAsync(intent: TrackingRefreshIntent) {
        refreshAsync(intent, SimklRefreshOrigin.UNKNOWN)
    }

    internal fun refreshAsync(
        intent: TrackingRefreshIntent,
        origin: SimklRefreshOrigin,
    ) {
        scope.launch { refresh(intent, origin) }
    }

    suspend fun refresh(intent: TrackingRefreshIntent): Boolean =
        refresh(intent, SimklRefreshOrigin.MANUAL_SYNC)

    internal suspend fun refresh(
        intent: TrackingRefreshIntent,
        origin: SimklRefreshOrigin,
    ): Boolean {
        if (IdentityGate.barrierMode) {
            val stamp = IdentityGate.stamp()
            return refreshStamped(intent, origin, requested = null, stamp = stamp)
        }
        ensureLoaded()
        val requestId = refreshRequestSequence.incrementAndGet()
        val requestedGeneration = profileGeneration.value
        val requestedProfileId = ProfileRepository.activeProfileId
        val before = _state.value
        SimklWatchDiagnostics.logRefreshRequest(
            requestId = requestId,
            origin = origin,
            intent = intent,
            profileId = requestedProfileId,
            profileGeneration = requestedGeneration,
            authenticated = SimklAuthRepository.isAuthenticated.value,
            snapshot = before.snapshot,
            errorMessage = before.errorMessage,
        )
        val outcome = refreshGate.runIfNeeded(
            profileGeneration = requestedGeneration,
            shouldRun = {
                val current = _state.value
                val authenticated = SimklAuthRepository.isAuthenticated.value
                val nowEpochMs = SimklPlatformClock.nowEpochMs()
                val eligible = requestedGeneration == profileGeneration.value &&
                    authenticated &&
                    shouldRunSimklRefresh(
                        intent = intent,
                        lastCheckedAtEpochMs = current.snapshot.lastCheckedAtEpochMs,
                        nowEpochMs = nowEpochMs,
                        hasError = current.errorMessage != null,
                    )
                SimklWatchDiagnostics.logRefreshDecision(
                    requestId = requestId,
                    origin = origin,
                    intent = intent,
                    nowEpochMs = nowEpochMs,
                    lastCheckedAtEpochMs = current.snapshot.lastCheckedAtEpochMs,
                    authenticated = authenticated,
                    hasError = current.errorMessage != null,
                    eligible = eligible,
                )
                eligible
            },
        ) {
            refreshSnapshot(requestedGeneration)
        }
        SimklWatchDiagnostics.logRefreshCompletion(
            requestId = requestId,
            origin = origin,
            intent = intent,
            outcome = outcome,
            before = before,
            after = _state.value,
        )
        val completed = _state.value
        return requestedGeneration == profileGeneration.value &&
            requestedProfileId == ProfileRepository.activeProfileId &&
            SimklAuthRepository.isAuthenticated.value &&
            completed.hasLoaded &&
            completed.errorMessage == null
    }

    private suspend fun refreshSnapshot(generation: Long) = snapshotMutex.withLock {
        val profileId = ProfileRepository.activeProfileId
        val previous = _state.value
        _state.value = previous.copy(isLoading = true, errorMessage = null)

        val result = try {
            engine.synchronize(previous.snapshot)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.w { "Simkl sync failed: ${error.message}" }
            publishIfCurrent(generation, profileId) {
                previous.copy(
                    isLoading = false,
                    hasLoaded = true,
                    errorMessage = error.message ?: "Unable to sync Simkl",
                )
            }
            return@withLock
        }

        if (!isCurrent(generation, profileId)) {
            return@withLock
        }
        SimklAuthRepository.synchronizeUserSettings(result.activities?.settings?.all)
        if (!isCurrent(generation, profileId)) {
            return@withLock
        }
        if (!saveIfCurrent(generation, profileId, result)) return@withLock
        if (publishIfCurrent(generation, profileId) { SimklSyncUiState(snapshot = result, hasLoaded = true) }) {
            SimklWatchDiagnostics.logSnapshot(stage = "network-commit", snapshot = result)
        }
    }

    internal suspend fun commitPlaybackRemoval(sessionIds: Set<Long>, op: SimklSnapshotOperation? = null) {
        if (IdentityGate.barrierMode) {
            if (sessionIds.isEmpty()) return
            val bound = op ?: beginSnapshotOperation(IdentityGate.stamp(), requested = null, expectedSyncGeneration = null, site = "simklPlaybackRemoval") ?: return
            commitPlaybackRemovalBound(sessionIds, bound)
            return
        }
        if (sessionIds.isEmpty()) return
        ensureLoaded()
        val generation = profileGeneration.value
        val profileId = ProfileRepository.activeProfileId
        withContext(commitDispatcher) {
            snapshotMutex.withLock {
                if (!isCurrent(generation, profileId)) return@withLock
                val current = _state.value
                val updatedPlayback = current.snapshot.playback.filterNot { session -> session.id in sessionIds }
                if (updatedPlayback.size == current.snapshot.playback.size) return@withLock
                val updatedSnapshot = current.snapshot.copy(playback = updatedPlayback)
                if (!saveIfCurrent(generation, profileId, updatedSnapshot)) return@withLock
                if (publishIfCurrent(generation, profileId) { it.copy(snapshot = updatedSnapshot) }) {
                    SimklWatchDiagnostics.logSnapshot(stage = "playback-removal", snapshot = updatedSnapshot)
                }
            }
        }
    }

    internal suspend fun commitScrobble(result: SimklScrobbleResult, op: SimklSnapshotOperation? = null) {
        if (IdentityGate.barrierMode) {
            val bound = op ?: beginSnapshotOperation(IdentityGate.stamp(), requested = null, expectedSyncGeneration = null, site = "simklScrobbleCommit") ?: return
            commitScrobbleBound(result, bound)
            return
        }
        ensureLoaded()
        val generation = profileGeneration.value
        val profileId = ProfileRepository.activeProfileId
        withContext(commitDispatcher) {
            snapshotMutex.withLock {
                if (!isCurrent(generation, profileId)) {
                    return@withLock
                }
                val current = _state.value
                val snapshot = current.snapshot.applyScrobbleResult(
                    result = result,
                    committedAtEpochMs = SimklPlatformClock.nowEpochMs(),
                )
                if (snapshot == current.snapshot) return@withLock
                if (!saveIfCurrent(generation, profileId, snapshot)) return@withLock
                if (publishIfCurrent(generation, profileId) { it.copy(snapshot = snapshot) }) {
                    SimklWatchDiagnostics.logSnapshot(stage = "scrobble-commit", snapshot = snapshot)
                }
            }
        }
    }

    internal suspend fun commitMutation(receipt: SimklMutationReceipt, op: SimklSnapshotOperation? = null) {
        if (IdentityGate.barrierMode) {
            val bound = op ?: beginSnapshotOperation(IdentityGate.stamp(), requested = null, expectedSyncGeneration = null, site = "simklMutationCommit") ?: return
            commitMutationBound(receipt, bound)
            return
        }
        ensureLoaded()
        val generation = profileGeneration.value
        val profileId = ProfileRepository.activeProfileId
        withContext(commitDispatcher) {
            snapshotMutex.withLock {
                if (!isCurrent(generation, profileId)) {
                    return@withLock
                }
                val current = _state.value
                val snapshot = current.snapshot.applyMutationReceipt(
                    receipt = receipt,
                    committedAtEpochMs = SimklPlatformClock.nowEpochMs(),
                )
                if (snapshot == current.snapshot) return@withLock
                if (!saveIfCurrent(generation, profileId, snapshot)) return@withLock
                if (publishIfCurrent(generation, profileId) { it.copy(snapshot = snapshot) }) {
                    SimklWatchDiagnostics.logSnapshot(stage = "mutation-commit", snapshot = snapshot)
                }
            }
        }
    }

    private fun isCurrent(generation: Long, profileId: Int): Boolean =
        generation == profileGeneration.value && profileId == ProfileRepository.activeProfileId

    /**
     * Encodes [snapshot] and writes it to [profileId]'s file, unless a profile switch or sign-out
     * has landed since [generation] was captured. Those run on the main thread and do not take
     * [snapshotMutex], so the check is repeated after the slow encode, right before the write,
     * under [saveLock] (shared with [clearLocalState]), and the write names the captured profile
     * instead of resolving the active one at write time. Returns false (nothing written) when the
     * world moved on. The caller then publishes with [publishIfCurrent].
     */
    private fun saveIfCurrent(generation: Long, profileId: Int, snapshot: SimklSyncSnapshot): Boolean {
        val payload = json.encodeToString(snapshot)
        beforeSaveHook()
        val written = synchronized(saveLock) {
            if (isCurrent(generation, profileId)) {
                SimklSyncStorage.savePayload(profileId, payload)
                true
            } else {
                false
            }
        }
        if (written) afterSaveHook()
        return written
    }

    /**
     * Publishes [transform] of the latest state unless the world moved on. The check and the set
     * run under [stateLock], which [onProfileChanged] / [clearLocalState] also hold for their
     * "bump the generation, reset the state", so a commit can neither publish into a state that
     * was reset after its check nor be fooled by a new state that equals the old one. The update
     * still builds on the latest state, so unlocked writers such as [invalidateProjections] are kept.
     */
    private fun publishIfCurrent(
        generation: Long,
        profileId: Int,
        transform: (SimklSyncUiState) -> SimklSyncUiState,
    ): Boolean {
        return synchronized(stateLock) {
            if (isCurrent(generation, profileId)) {
                _state.update(transform)
                true
            } else {
                false
            }
        }
    }

    override fun onProfileChanged() {
        synchronized(stateLock) {
            profileGeneration.incrementAndGet()
            loadedProfileId = null
            _state.value = SimklSyncUiState()
        }
        ensureLoaded()
    }

    override fun clearLocalState() {
        // Bump and wipe as one step against a commit's "still current, then write".
        synchronized(saveLock) {
            synchronized(stateLock) {
                profileGeneration.incrementAndGet()
                loadedProfileId = null
                _state.value = SimklSyncUiState()
            }
            SimklSyncStorage.savePayload("")
        }
    }

    /**
     * W4 C3 (10.16.3, generation table): [clearLocalState] with an explicit destination, for the
     * barrier-mode 401, expiry and disconnect clears: the same bump, claim reset and state reset,
     * with "" written to [profileId]'s file, never the live slot's. Called under the auth lock
     * (lock order auth → save → state).
     */
    internal fun clearLocalStateFor(profileId: Int) {
        synchronized(saveLock) {
            synchronized(stateLock) {
                profileGeneration.incrementAndGet()
                loadedProfileId = null
                _state.value = SimklSyncUiState()
            }
            SimklSyncStorage.savePayload(profileId, "")
        }
    }

    /**
     * Bumps the projection version to force downstream collectors (CW, library, watched badges)
     * to recompute their projections without re-fetching from the network.
     * Call this when a setting that affects projection output changes (e.g. anime ID preference).
     */
    fun invalidateProjections() {
        if (IdentityGate.barrierMode) {
            invalidateProjectionsBarrier()
            return
        }
        val current = _state.value
        _state.value = current.copy(projectionVersion = current.projectionVersion + 1L)
    }

    /**
     * W4 C3 fix round 1 (review B1): the version bump as one update of the CURRENT state, under
     * [stateLock] like every other barrier-mode state write. Today's read-then-write could read A's
     * state, lose a switch's reset and B's load in between, and write A's snapshot back under B's
     * claim. Takes [stateLock] alone (innermost); never called under another Simkl lock.
     */
    private fun invalidateProjectionsBarrier() {
        SimklTestHooks.pause(SimklTestHooks.BEFORE_PROJECTION_INVALIDATION)
        synchronized(stateLock) {
            _state.update { current -> current.copy(projectionVersion = current.projectionVersion + 1L) }
        }
    }

    override fun removeStoredProfile(profileId: Int) {
        SimklSyncStorage.removeProfile(profileId)
    }

    // ---------------------------------------------------------------------
    // W4 C3: barrier mode (docs/batch-scope-identity-spec.md, 10.16.3)
    // ---------------------------------------------------------------------

    /** "<site>|<reason>|<generation>" already logged. Under [stateLock]. */
    private val loggedRefusals = mutableSetOf<String>()

    private fun logRefusal(site: String, profileId: Int, reason: String) {
        val first = synchronized(stateLock) { loggedRefusals.add("$site|$reason|${profileGeneration.value}") }
        if (first) log.i { "[Simkl] $site refused profile=$profileId reason=$reason" }
    }

    /**
     * The snapshot loader in barrier mode (10.16.3, the snapshot loader; check/effect rows 7 and 8),
     * one body (fix round 1, review B2 + B4; fix round 2, review A3: the claim has an identity):
     * claim → gated, locked read → guarded publish → `finally` release.
     * 1. **Claim**: today's claim logic in a live-view step, taken only while the gate is live on
     *    the active profile, and issued a unique id ([loaderClaimId]). A closed gate (or another
     *    live slot) takes no claim and makes NO storage call: the loader returns before step 2.
     * 2. **Read**, under [saveLock], iff the claim is still this loader's ([simklLoaderClaim],
     *    decided under [stateLock] inside [saveLock]). The read was admitted with the gate open (at
     *    the claim); the gate may have closed since, and the read is ordered against the wipe's
     *    clear by [saveLock] (see the comment at the read).
     * 3. **Publish** in a live-view step (it cannot land after a slot write), iff the claim is still
     *    this loader's and the gate is live on its profile; otherwise the owner releases it there.
     * 4. **Release** in `finally`, iff the claim is still this loader's (an exception, or a claim
     *    overtaken before the read). A release clears the current id, so it happens at most once,
     *    and a loader whose claim was released or replaced (a later claim on the same profile and
     *    generation is another id) can neither read, publish nor release.
     * Never called under the commit lock, the auth lock or a sync lock.
     */
    private fun ensureLoadedBarrier() {
        var logDeferred = false
        val claim = IdentityGate.withLiveView { view ->
            synchronized(stateLock) {
                val active = ProfileRepository.activeProfileId
                if (view.slot == null || view.slot != active) {
                    logDeferred = loggedRefusals.add("simklSnapshotLoad|deferred|${profileGeneration.value}")
                    null
                } else if (loadedProfileId == active) {
                    null
                } else {
                    if (loadedProfileId != null) {
                        // As the base: the active profile changed without onProfileChanged.
                        profileGeneration.incrementAndGet()
                        _state.value = SimklSyncUiState()
                    }
                    loadedProfileId = active
                    nextLoaderClaimId += 1L
                    loaderClaimId = nextLoaderClaimId
                    SimklLoaderClaim(id = nextLoaderClaimId, generation = profileGeneration.value, profileId = active)
                }
            }
        }
        // Fix round 2 (review B2): routine, so silent for a profile with no Simkl credential and no flow.
        if (logDeferred && SimklAuthRepository.mayHaveCredentialOrFlow(ProfileRepository.activeProfileId)) {
            log.i { "[Simkl] snapshot load deferred" }
        }
        val mine = claim ?: return
        val profileId = mine.profileId
        try {
            SimklTestHooks.pause(SimklTestHooks.INSIDE_SNAPSHOT_LOAD)
            // The read runs under saveLock (review B2). `loadPayload` is not always a pure read: on
            // tvOS it can MIGRATE a legacy defaults value or a legacy-root file into the current
            // snapshot file (`PayloadFileStore.load`). Unlocked, a loader paused between that read
            // and the migration write could, after an account wipe and the next account opening the
            // same slot, write the old account's bytes into the new account's file. The read was
            // admitted with the gate open (the claim step); it can run after the gate has closed,
            // and is ordered against the wipe's registry clear by saveLock (`TvOsProviderInstaller`
            // → `TrackingProviderRegistry.clearLocalState()` → [clearLocalState], which takes
            // saveLock and runs BEFORE the wipe's key and file sweep):
            // - the clear ran first: it bumped the generation and reset the claim, so the claim
            //   decision below is Nothing and this loader makes no storage call at all (and while
            //   the gate is closed for the wipe no new claim is taken, step 1);
            // - the clear runs after: it waits for the read and its migration write, and the sweep
            //   that follows it removes both the migrated file (`AppleFilePayloadStores.deleteAll`,
            //   the `SimklSync` directory under every root) and the legacy sources it was read from
            //   (the legacy roots' `SimklSync` directories and the `simkl_sync_snapshot_<n>` defaults
            //   keys, `AccountDataStores`); the publication is refused by the bumped generation.
            // Lock order: no commit lock, auth lock or stateLock is held when saveLock is taken; under
            // saveLock only stateLock (the decision) and storage are taken, never the commit lock.
            // The install and the credential clears (commit → authLock → saveLock) can now wait for
            // this read, as they already wait for a snapshot write (10.16.7).
            var read = false
            val payload = synchronized(saveLock) {
                val action = synchronized(stateLock) { loaderClaimActionLocked(mine, SimklLoaderStage.BeforeRead, liveOnProfile = false) }
                if (action == SimklLoaderAction.Read) {
                    read = true
                    SimklTestHooks.pause(SimklTestHooks.INSIDE_SNAPSHOT_READ)
                    SimklSyncStorage.loadPayload(profileId)
                } else {
                    null
                }
            }
            // Not this loader's claim any more (a clear reset it, the install released it): nothing
            // was read, and the `finally` releases nothing.
            if (!read) return
            val snapshot = payload
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.let { text ->
                    runCatching { json.decodeFromString<SimklSyncSnapshot>(text) }
                        .onFailure { error -> log.w { "Failed to parse Simkl sync snapshot: ${error.message}" } }
                        .getOrNull()
                }
                ?: SimklSyncSnapshot()
            SimklTestHooks.pause(SimklTestHooks.BEFORE_LOADER_PUBLICATION)
            var logRefused = false
            val published = IdentityGate.withLiveView { view ->
                synchronized(stateLock) {
                    val live = view.slot == profileId && profileId == ProfileRepository.activeProfileId
                    when (loaderClaimActionLocked(mine, SimklLoaderStage.AtPublication, live)) {
                        SimklLoaderAction.Publish -> {
                            _state.update { SimklSyncUiState(snapshot = snapshot, hasLoaded = true) }
                            true
                        }
                        SimklLoaderAction.Release -> {
                            // Released in the same step (row 7); the `finally` then finds no claim of its own.
                            releaseLoaderClaimLocked()
                            logRefused = loggedRefusals.add("simklSnapshotLoad|refused|${mine.generation}")
                            false
                        }
                        // Not this loader's claim any more: it publishes nothing and releases nothing.
                        SimklLoaderAction.Read, SimklLoaderAction.Nothing -> {
                            logRefused = loggedRefusals.add("simklSnapshotLoad|refused|${mine.generation}")
                            false
                        }
                    }
                }
            }
            SimklTestHooks.pause(SimklTestHooks.AFTER_LOADER_PUBLICATION)
            if (published) {
                SimklWatchDiagnostics.logSnapshot(stage = "cache-load", snapshot = snapshot)
            } else if (logRefused && SimklAuthRepository.mayHaveCredentialOrFlow(profileId)) {
                // Fix round 3 (review r3 finding 2): routine for a profile with no credential and no
                // flow, so silent there; checked here, with no commit, save or state lock held.
                log.i { "[Simkl] snapshot load refused profile=$profileId" }
            }
        } finally {
            synchronized(stateLock) {
                if (loaderClaimActionLocked(mine, SimklLoaderStage.OnExit, liveOnProfile = false) == SimklLoaderAction.Release) {
                    releaseLoaderClaimLocked()
                }
            }
        }
    }

    /** One loader's claim: its unique id, the snapshot generation and the profile it was taken for. */
    private class SimklLoaderClaim(val id: Long, val generation: Long, val profileId: Int)

    /** The id of the claim the loader holds now; null = none. Under [stateLock]. */
    private var loaderClaimId: Long? = null

    /** The last claim id issued (monotonic). Under [stateLock]. */
    private var nextLoaderClaimId: Long = 0L

    /** [simklLoaderClaim] on the current claim id, published flag and generation. Under [stateLock]. */
    private fun loaderClaimActionLocked(mine: SimklLoaderClaim, stage: SimklLoaderStage, liveOnProfile: Boolean): SimklLoaderAction =
        simklLoaderClaim(
            stage = stage,
            mine = mine.id,
            current = loaderClaimId,
            published = _state.value.hasLoaded,
            liveOnProfile = liveOnProfile,
            generationMoved = profileGeneration.value != mine.generation,
        )

    /** Releases the current claim (only ever called for the owner's own, by [simklLoaderClaim]). Under [stateLock]. */
    private fun releaseLoaderClaimLocked() {
        loadedProfileId = null
        loaderClaimId = null
    }

    /**
     * W4 C3 (10.16.3, generation table, install row): the install's sync side, in memory only:
     * bump the snapshot generation under [saveLock] (so a save that has not checked yet is refused)
     * and, when no load has published, release the loader's claim so the next [ensureLoaded]
     * re-reads. No state reset, no file write. Called inside the install's publication step
     * (lock order auth → save → state).
     */
    internal fun bumpGenerationForInstall() {
        synchronized(saveLock) {
            synchronized(stateLock) {
                profileGeneration.incrementAndGet()
                if (!_state.value.hasLoaded) loadedProfileId = null
            }
        }
    }

    /**
     * W4 C3 (10.16.3, check/effect row 24): [profileId]'s published snapshot while the gate is live
     * on it AND the pull's original [stamp] still commits (fix round 1, review B5: the slot alone
     * let a pull started under account A return account B's same-slot projection after an account
     * transition, or one from a later epoch), else an empty one (what `pull` already returns for
     * another profile). Both checks and the read are in one live-view hold.
     */
    internal fun snapshotIfLive(stamp: WorkStamp?, profileId: Int): SimklSyncSnapshot {
        if (stamp == null) return SimklSyncSnapshot()
        return IdentityGate.withLiveView { view ->
            val live = view.slot == profileId && view.commits(stamp)
            synchronized(stateLock) {
                if (live && loadedProfileId == profileId && _state.value.hasLoaded) {
                    _state.value.snapshot
                } else {
                    SimklSyncSnapshot()
                }
            }
        }
    }

    /**
     * W4 C3 (10.16.3, Capture): one snapshot operation, captured at its outermost entry. Loads the
     * active profile's snapshot, then the capture section ([SimklAuthRepository.beginCapture]): the
     * snapshot side (claim, published, generation, [expectedSyncGeneration]) and the operation's
     * input snapshot are read in one [stateLock] hold inside it, after the credential is decided.
     * Null on any outcome but Capture. Never called under the auth or a sync lock.
     */
    internal fun beginSnapshotOperation(
        stamp: WorkStamp?,
        requested: Int?,
        expectedSyncGeneration: Long?,
        site: String,
    ): SimklSnapshotOperation? {
        ensureLoaded()
        val captured = SimklAuthRepository.beginCapture(stamp, requested, site) {
            synchronized(stateLock) {
                val generation = profileGeneration.value
                val current = _state.value
                SimklSnapshotRead(
                    side = SimklSnapshotSide(
                        claimedProfile = loadedProfileId,
                        published = current.hasLoaded,
                        generation = generation,
                        expected = expectedSyncGeneration,
                    ),
                    value = current.snapshot to generation,
                )
            }
        } ?: return null
        val (input, generation) = captured.read ?: return null
        return SimklSnapshotOperation(captured.credential, syncGeneration = generation, inputSnapshot = input)
    }

    /**
     * The verdict section of a snapshot sink (10.16.3): identity (the bound section commits),
     * credential ([SimklAuthRepository.withCurrentCredential]), snapshot generation (under
     * [stateLock]), in that order, decided by `simklSnapshotSinkVerdict`. Writes nothing.
     */
    private fun sinkVerdict(op: SimklSnapshotOperation, site: String): Boolean {
        val credential = op.credential
        val verdict = IdentityGate.commitBound(credential.stamp, CommitKind.LocalWrite, "${site}Verdict") {
            SimklAuthRepository.withCurrentCredential(credential) { current ->
                val snapshotCurrent = synchronized(stateLock) { isCurrent(op.syncGeneration, credential.profileId) }
                val decided = simklSnapshotSinkVerdict(simklProceed(identityCommits = true, credentialCurrent = current), snapshotCurrent)
                SimklTestHooks.pause(SimklTestHooks.INSIDE_VERDICT)
                decided
            }
        }.boundVerdict()
        if (verdict != SimklSnapshotSinkVerdict.Commit) logRefusal(site, credential.profileId, verdict.logReason())
        return verdict == SimklSnapshotSinkVerdict.Commit
    }

    /**
     * The publish section of a snapshot sink (10.16.3): the same three checks, then today's
     * [publishIfCurrent] for the operation's generation and profile, in one bound section. No I/O.
     */
    private fun publishSection(
        op: SimklSnapshotOperation,
        site: String,
        transform: (SimklSyncUiState) -> SimklSyncUiState,
    ): Boolean {
        val credential = op.credential
        val verdict = IdentityGate.commitBound(credential.stamp, CommitKind.LocalWrite, "${site}Publish") {
            SimklAuthRepository.withCurrentCredential(credential) { current ->
                val proceed = simklProceed(identityCommits = true, credentialCurrent = current)
                SimklTestHooks.pause(SimklTestHooks.INSIDE_PUBLISH)
                val published = proceed == SimklProceed.Proceed &&
                    publishIfCurrent(op.syncGeneration, credential.profileId, transform)
                simklSnapshotSinkVerdict(proceed, snapshotCurrent = published)
            }
        }.boundVerdict()
        if (verdict != SimklSnapshotSinkVerdict.Commit) logRefusal(site, credential.profileId, verdict.logReason())
        return verdict == SimklSnapshotSinkVerdict.Commit
    }

    private fun CommitResult<SimklSnapshotSinkVerdict>.boundVerdict(): SimklSnapshotSinkVerdict =
        (this as? CommitResult.Committed)?.value ?: SimklSnapshotSinkVerdict.RefusedIdentity

    private fun SimklSnapshotSinkVerdict.logReason(): String = when (this) {
        SimklSnapshotSinkVerdict.Commit -> "none"
        SimklSnapshotSinkVerdict.RefusedIdentity -> "identity"
        SimklSnapshotSinkVerdict.RefusedCredential -> "credential"
        SimklSnapshotSinkVerdict.RefusedSnapshot -> "snapshot"
    }

    /**
     * W4 C3 (10.16.3, refresh): today's `refresh` with the stamp taken at its entry ([stamp]) and
     * the operation begun in [refreshSnapshotBound]; [requested] is the named profile of `pull`,
     * `pullExtraWatchedKeys` and the install's follow-up (refused at capture unless the stamp's slot
     * is it), or null. The return value is today's (check/effect row 26, known).
     */
    internal suspend fun refreshStamped(
        intent: TrackingRefreshIntent,
        origin: SimklRefreshOrigin,
        requested: Int?,
        stamp: WorkStamp?,
    ): Boolean {
        ensureLoaded()
        // Fix round 1 (review B3 / C2): a stale entry never enters the refresh gate. The gate records
        // a coalescible completion for the generation a refresh entered with, whenever its block ran,
        // even when the block's capture was then refused; so a stale refresh that had read the NEW
        // profile's generation could make that profile's queued refresh coalesce and never run. The
        // stamp is checked (it commits, and names [requested] when one is given) in the same
        // live-view hold in which the generation is read; a refused entry returns false here, as a
        // refused capture does. An entry that goes stale later can record only the generation it
        // read while its stamp still committed, its own profile's, which a refresh of the next
        // profile (begun after that profile's load bumped the generation) never shares.
        val entryGeneration = refreshEntryGeneration(stamp, requested) ?: return false
        val liveStamp = checkNotNull(stamp)
        // Fix round 2 (review A2): the gate coalesces by the snapshot generation AND the identity this
        // refresh runs for. A same-slot auth window moves the stamp without bumping the generation, so
        // an old-epoch refresh refused at its capture (after the gate had admitted it) must not record
        // a completion that the new epoch's queued refresh, entering with the same generation, takes
        // for its own.
        val gateKey = synchronized(refreshKeysLock) { refreshKeys.keyFor(entryGeneration, liveStamp.token) }
        val requestId = refreshRequestSequence.incrementAndGet()
        val requestedGeneration = entryGeneration
        val requestedProfileId = ProfileRepository.activeProfileId
        val before = _state.value
        SimklWatchDiagnostics.logRefreshRequest(
            requestId = requestId,
            origin = origin,
            intent = intent,
            profileId = requestedProfileId,
            profileGeneration = requestedGeneration,
            authenticated = SimklAuthRepository.isAuthenticated.value,
            snapshot = before.snapshot,
            errorMessage = before.errorMessage,
        )
        val outcome = refreshGate.runIfNeededReportingRun(
            profileGeneration = gateKey,
            shouldRun = {
                val current = _state.value
                val authenticated = SimklAuthRepository.isAuthenticated.value
                val nowEpochMs = SimklPlatformClock.nowEpochMs()
                val eligible = requestedGeneration == profileGeneration.value &&
                    authenticated &&
                    // Fix round 1: a refresh whose stamp went stale while it waited does not run
                    // (and so records no completion).
                    IdentityGate.withLiveView { view -> view.commits(liveStamp) } &&
                    shouldRunSimklRefresh(
                        intent = intent,
                        lastCheckedAtEpochMs = current.snapshot.lastCheckedAtEpochMs,
                        nowEpochMs = nowEpochMs,
                        hasError = current.errorMessage != null,
                    )
                SimklWatchDiagnostics.logRefreshDecision(
                    requestId = requestId,
                    origin = origin,
                    intent = intent,
                    nowEpochMs = nowEpochMs,
                    lastCheckedAtEpochMs = current.snapshot.lastCheckedAtEpochMs,
                    authenticated = authenticated,
                    hasError = current.errorMessage != null,
                    eligible = eligible,
                )
                eligible
            },
        ) {
            // Fix round 3 (review r3 finding 1): the reporting entry: a completion is coalescible only
            // when the bound refresh really ran (capture and loading publication applied).
            refreshSnapshotBound(requestedGeneration, stamp, requested)
        }
        SimklWatchDiagnostics.logRefreshCompletion(
            requestId = requestId,
            origin = origin,
            intent = intent,
            outcome = outcome,
            before = before,
            after = _state.value,
        )
        val completed = _state.value
        return requestedGeneration == profileGeneration.value &&
            requestedProfileId == ProfileRepository.activeProfileId &&
            SimklAuthRepository.isAuthenticated.value &&
            completed.hasLoaded &&
            completed.errorMessage == null
    }

    /**
     * W4 C3 (10.16.3): one refresh on one operation, begun after [snapshotMutex] expecting
     * [generation]. Its loading and failure publications are publish sections (F9); the engine runs
     * on the operation's input with a remote bound to the operation's credential; the settings step
     * is handed the same credential; the commit is verdict, today's [saveIfCurrent], publish. A
     * refused capture or loading publication ends the refresh with nothing sent.
     */
    /**
     * The refresh entry check (fix round 1, review B3 / C2): in one live-view hold, [stamp] commits
     * and, when [requested] is given, is for it; then the snapshot generation, read under
     * [stateLock] in the same hold. Null (logged once, and only while Simkl is connected, so a
     * disconnected profile prints nothing) when refused.
     */
    private fun refreshEntryGeneration(stamp: WorkStamp?, requested: Int?): Long? {
        val generation = if (stamp == null) {
            null
        } else {
            IdentityGate.withLiveView { view ->
                val admitted = view.commits(stamp) && (requested == null || requested == stamp.token.scope.slot)
                if (admitted) synchronized(stateLock) { profileGeneration.value } else null
            }
        }
        if (generation == null && SimklAuthRepository.isAuthenticated.value) {
            logRefusal("simklRefresh", stamp?.token?.scope?.slot ?: requested ?: 0, if (stamp == null) "noStamp" else "identity")
        }
        return generation
    }

    /**
     * Fix round 1 (review C1): a mutation's reconciliation, launched as today's `refreshAsync` but
     * bound to the mutation's profile and stamp, so a follow-up that has gone stale by the time it
     * runs is refused at its entry instead of running for whoever is live. It captures its own
     * current credential under that stamp (a reconnect of the same profile after the mutation's
     * commit refreshes with the new credential).
     */
    internal fun refreshStampedAsync(
        intent: TrackingRefreshIntent,
        origin: SimklRefreshOrigin,
        requested: Int,
        stamp: WorkStamp,
    ) {
        scope.launch { refreshStamped(intent, origin, requested = requested, stamp = stamp) }
    }

    /** Barrier mode: the refresh gate's keys ([SimklRefreshKeys]), under [refreshKeysLock] (a leaf lock). */
    private val refreshKeys = SimklRefreshKeys<IdentityToken>()
    private val refreshKeysLock = SynchronizedObject()

    /** Tests only: waits for every refresh launched on this repository's scope. */
    internal suspend fun joinLaunchedForTest() {
        scope.coroutineContext[Job]?.children?.toList()?.joinAll()
    }

    private suspend fun refreshSnapshotBound(generation: Long, stamp: WorkStamp?, requested: Int?): Boolean = snapshotMutex.withLock {
        SimklTestHooks.pause(SimklTestHooks.BEFORE_REFRESH_CAPTURE)
        val captured = beginSnapshotOperation(stamp, requested, expectedSyncGeneration = generation, site = "simklRefresh")
        SimklTestHooks.pause(SimklTestHooks.AFTER_REFRESH_CAPTURE)
        // Fix round 3 (review r3 finding 1): false = this refresh did not really run (refused capture or
        // loading publication), so the gate records no coalescible completion for it.
        val op = captured ?: return@withLock false
        val profileId = op.credential.profileId
        var observed: SimklSyncUiState? = null
        val loading = publishSection(op, "simklRefreshLoading") { state ->
            observed = state
            state.copy(isLoading = true, errorMessage = null)
        }
        val previous = observed
        if (!loading || previous == null) return@withLock false

        val result = try {
            engine.synchronize(op.inputSnapshot, SimklApiSyncRemote(credential = op.credential))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.w { "Simkl sync failed: ${error.message}" }
            publishSection(op, "simklRefreshFailure") {
                previous.copy(
                    isLoading = false,
                    hasLoaded = true,
                    errorMessage = error.message ?: "Unable to sync Simkl",
                )
            }
            return@withLock true
        }

        if (!isCurrent(generation, profileId)) {
            return@withLock true
        }
        SimklTestHooks.pause(SimklTestHooks.AFTER_REFRESH_CHECK)
        SimklAuthRepository.synchronizeUserSettings(result.activities?.settings?.all, SimklAuthOperation(op.credential))
        if (!isCurrent(generation, profileId)) {
            return@withLock true
        }
        if (!sinkVerdict(op, "simklRefreshCommit")) return@withLock true
        if (!saveIfCurrent(generation, profileId, result)) return@withLock true
        if (publishSection(op, "simklRefreshCommit") { SimklSyncUiState(snapshot = result, hasLoaded = true) }) {
            SimklWatchDiagnostics.logSnapshot(stage = "network-commit", snapshot = result)
        }
        true
    }

    /** Today's `commitPlaybackRemoval` on [op]'s generation and profile, with the three checks around the save. */
    private suspend fun commitPlaybackRemovalBound(sessionIds: Set<Long>, op: SimklSnapshotOperation) {
        ensureLoaded()
        val generation = op.syncGeneration
        val profileId = op.credential.profileId
        withContext(commitDispatcher) {
            snapshotMutex.withLock {
                if (!isCurrent(generation, profileId)) return@withLock
                val current = _state.value
                val updatedPlayback = current.snapshot.playback.filterNot { session -> session.id in sessionIds }
                if (updatedPlayback.size == current.snapshot.playback.size) return@withLock
                val updatedSnapshot = current.snapshot.copy(playback = updatedPlayback)
                if (!sinkVerdict(op, "simklPlaybackRemoval")) return@withLock
                if (!saveIfCurrent(generation, profileId, updatedSnapshot)) return@withLock
                if (publishSection(op, "simklPlaybackRemoval") { it.copy(snapshot = updatedSnapshot) }) {
                    SimklWatchDiagnostics.logSnapshot(stage = "playback-removal", snapshot = updatedSnapshot)
                }
            }
        }
    }

    /** Today's `commitScrobble` on [op]'s generation and profile, with the three checks around the save. */
    private suspend fun commitScrobbleBound(result: SimklScrobbleResult, op: SimklSnapshotOperation) {
        ensureLoaded()
        val generation = op.syncGeneration
        val profileId = op.credential.profileId
        withContext(commitDispatcher) {
            snapshotMutex.withLock {
                if (!isCurrent(generation, profileId)) {
                    return@withLock
                }
                val current = _state.value
                val snapshot = current.snapshot.applyScrobbleResult(
                    result = result,
                    committedAtEpochMs = SimklPlatformClock.nowEpochMs(),
                )
                if (snapshot == current.snapshot) return@withLock
                if (!sinkVerdict(op, "simklScrobbleCommit")) return@withLock
                if (!saveIfCurrent(generation, profileId, snapshot)) return@withLock
                if (publishSection(op, "simklScrobbleCommit") { it.copy(snapshot = snapshot) }) {
                    SimklWatchDiagnostics.logSnapshot(stage = "scrobble-commit", snapshot = snapshot)
                }
            }
        }
    }

    /**
     * W4 C3 fix round 1 (review C1): the bound mutation commit, reporting whether it APPLIED, for
     * the reconciliation decision of `SimklMutationRepository`'s bound callback. Barrier mode only.
     */
    internal suspend fun commitMutationApplied(receipt: SimklMutationReceipt, op: SimklSnapshotOperation): Boolean =
        commitMutationBound(receipt, op)

    /**
     * Today's `commitMutation` on [op]'s generation and profile, with the three checks around the
     * save. True when the commit applied: its publication committed, or the receipt changed nothing
     * and the operation still passes the sink verdict (identity, credential, generation), as a
     * no-op on a live operation is today's commit. False on every refusal.
     */
    private suspend fun commitMutationBound(receipt: SimklMutationReceipt, op: SimklSnapshotOperation): Boolean {
        ensureLoaded()
        val generation = op.syncGeneration
        val profileId = op.credential.profileId
        return withContext(commitDispatcher) {
            snapshotMutex.withLock {
                if (!isCurrent(generation, profileId)) {
                    return@withLock false
                }
                val current = _state.value
                val snapshot = current.snapshot.applyMutationReceipt(
                    receipt = receipt,
                    committedAtEpochMs = SimklPlatformClock.nowEpochMs(),
                )
                if (snapshot == current.snapshot) return@withLock sinkVerdict(op, "simklMutationCommit")
                if (!sinkVerdict(op, "simklMutationCommit")) return@withLock false
                if (!saveIfCurrent(generation, profileId, snapshot)) return@withLock false
                val published = publishSection(op, "simklMutationCommit") { it.copy(snapshot = snapshot) }
                if (published) {
                    SimklWatchDiagnostics.logSnapshot(stage = "mutation-commit", snapshot = snapshot)
                }
                published
            }
        }
    }
}
