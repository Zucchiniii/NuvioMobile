package com.nuvio.app.features.simkl

import co.touchlab.kermit.Logger
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.IdentityGate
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
     * The snapshot loader in barrier mode (10.16.3, the snapshot loader): today's claim logic, taken
     * only while the gate is live on the active profile; the file read between the claim and the
     * publication with no lock held; the publication in a live-view step (it cannot land after a
     * slot write); a refused publication releases its own claim only (same profile, same
     * generation, nothing published over it). Never called under the auth or a sync lock.
     */
    private fun ensureLoadedBarrier() {
        var deferred = false
        val request = IdentityGate.withLiveView { view ->
            synchronized(stateLock) {
                val active = ProfileRepository.activeProfileId
                if (view.slot == null || view.slot != active) {
                    deferred = true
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
                    profileGeneration.value to active
                }
            }
        }
        if (deferred) {
            log.i { "[Simkl] snapshot load deferred" }
            return
        }
        val (generation, profileId) = request ?: return
        SimklTestHooks.pause(SimklTestHooks.INSIDE_SNAPSHOT_LOAD)
        val snapshot = SimklSyncStorage.loadPayload(profileId)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { payload ->
                runCatching { json.decodeFromString<SimklSyncSnapshot>(payload) }
                    .onFailure { error -> log.w { "Failed to parse Simkl sync snapshot: ${error.message}" } }
                    .getOrNull()
            }
            ?: SimklSyncSnapshot()
        SimklTestHooks.pause(SimklTestHooks.BEFORE_LOADER_PUBLICATION)
        val published = IdentityGate.withLiveView { view ->
            synchronized(stateLock) {
                if (view.slot == profileId && isCurrent(generation, profileId)) {
                    _state.update { SimklSyncUiState(snapshot = snapshot, hasLoaded = true) }
                    true
                } else {
                    if (loadedProfileId == profileId && profileGeneration.value == generation && !_state.value.hasLoaded) {
                        loadedProfileId = null
                    }
                    false
                }
            }
        }
        if (published) {
            SimklWatchDiagnostics.logSnapshot(stage = "cache-load", snapshot = snapshot)
        } else {
            log.i { "[Simkl] snapshot load refused profile=$profileId" }
        }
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
     * on it, else an empty one (what `pull` already returns for another profile).
     */
    internal fun snapshotIfLive(profileId: Int): SimklSyncSnapshot = IdentityGate.withLiveView { view ->
        synchronized(stateLock) {
            if (view.slot == profileId && loadedProfileId == profileId && _state.value.hasLoaded) {
                _state.value.snapshot
            } else {
                SimklSyncSnapshot()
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
    private suspend fun refreshSnapshotBound(generation: Long, stamp: WorkStamp?, requested: Int?) = snapshotMutex.withLock {
        val op = beginSnapshotOperation(stamp, requested, expectedSyncGeneration = generation, site = "simklRefresh")
            ?: return@withLock
        val profileId = op.credential.profileId
        var observed: SimklSyncUiState? = null
        val loading = publishSection(op, "simklRefreshLoading") { state ->
            observed = state
            state.copy(isLoading = true, errorMessage = null)
        }
        val previous = observed
        if (!loading || previous == null) return@withLock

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
            return@withLock
        }

        if (!isCurrent(generation, profileId)) {
            return@withLock
        }
        SimklTestHooks.pause(SimklTestHooks.AFTER_REFRESH_CHECK)
        SimklAuthRepository.synchronizeUserSettings(result.activities?.settings?.all, SimklAuthOperation(op.credential))
        if (!isCurrent(generation, profileId)) {
            return@withLock
        }
        if (!sinkVerdict(op, "simklRefreshCommit")) return@withLock
        if (!saveIfCurrent(generation, profileId, result)) return@withLock
        if (publishSection(op, "simklRefreshCommit") { SimklSyncUiState(snapshot = result, hasLoaded = true) }) {
            SimklWatchDiagnostics.logSnapshot(stage = "network-commit", snapshot = result)
        }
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

    /** Today's `commitMutation` on [op]'s generation and profile, with the three checks around the save. */
    private suspend fun commitMutationBound(receipt: SimklMutationReceipt, op: SimklSnapshotOperation) {
        ensureLoaded()
        val generation = op.syncGeneration
        val profileId = op.credential.profileId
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
                if (!sinkVerdict(op, "simklMutationCommit")) return@withLock
                if (!saveIfCurrent(generation, profileId, snapshot)) return@withLock
                if (publishSection(op, "simklMutationCommit") { it.copy(snapshot = snapshot) }) {
                    SimklWatchDiagnostics.logSnapshot(stage = "mutation-commit", snapshot = snapshot)
                }
            }
        }
    }
}
