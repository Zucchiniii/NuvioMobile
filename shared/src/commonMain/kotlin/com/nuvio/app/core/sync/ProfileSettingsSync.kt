package com.nuvio.app.core.sync

import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.PushOutcome
import com.nuvio.app.core.auth.SessionBoundRpc
import com.nuvio.app.core.auth.SessionRpc
import com.nuvio.app.core.build.AppBuildConfig
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BoundScope
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.poster.CustomPosterScreen
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.core.poster.CustomPosterUrlStorage
import com.nuvio.app.features.collection.CollectionMobileSettingsRepository
import com.nuvio.app.features.collection.CollectionMobileSettingsStorage
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DebridSettingsStorage
import com.nuvio.app.features.details.MetaScreenSettingsStorage
import com.nuvio.app.features.details.MetaScreenSettingsRepository
import com.nuvio.app.features.home.HomeCatalogSettingsSyncService
import com.nuvio.app.features.home.HomeRepository
import com.nuvio.app.features.mdblist.MdbListMetadataService
import com.nuvio.app.features.mdblist.MdbListSettingsStorage
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsRepository
import com.nuvio.app.features.player.PlayerSettingsStorage
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.core.ui.CardDepthStyleRepository
import com.nuvio.app.core.ui.CardDepthStyleStorage
import com.nuvio.app.core.ui.PosterCardStyleRepository
import com.nuvio.app.core.ui.PosterCardStyleStorage
import com.nuvio.app.features.settings.ThemeSettingsStoreProvider
import com.nuvio.app.features.settings.ThemeSettingsRepository
import com.nuvio.app.features.streams.StreamBadgeSettingsRepository
import com.nuvio.app.features.streams.StreamBadgeSettingsStorage
import com.nuvio.app.features.tmdb.TmdbSettingsStorage
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import com.nuvio.app.features.tracking.TrackingSourceSettingsSyncService
import com.nuvio.app.features.trakt.TraktCommentsStorage
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktSettingsStorage
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesStorage
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesRepository
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

private const val PUSH_DEBOUNCE_MS = 1500L

object ProfileSettingsSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("ProfileSettingsSync"))
    private val log = Logger.withTag("ProfileSettingsSync")

    /**
     * W4 seam only (no behaviour change): this file's two RPCs. Production sends through
     * [LibraryRemote], today's library calls moved verbatim; a test installs [remoteForTest].
     * The sanitise rewrite is a push (`rewriteLegacyBlobSanitized` → `pushToRemoteLocked`).
     */
    internal interface Remote {
        suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject?
        suspend fun push(parameters: JsonObject)
    }

    internal var remoteForTest: Remote? = null
    private val remote: Remote get() = remoteForTest ?: LibraryRemote

    private object LibraryRemote : Remote {
        override suspend fun pullSettingsJson(profileId: Int, platform: String): JsonObject? {
            val params = buildJsonObject {
                put("p_profile_id", profileId)
                put("p_platform", platform)
            }
            val result = SupabaseProvider.client.postgrest.rpc("sync_pull_profile_settings_blob", params)
            return result.decodeList<SettingsBlobResponse>().firstOrNull()?.settingsJson
        }

        override suspend fun push(parameters: JsonObject) {
            SupabaseProvider.client.postgrest.rpc("sync_push_profile_settings_blob", parameters)
        }
    }
    /**
     * W4 (10.4 path (ii)): on tvOS (`IdentityGate.barrierMode`) every settings write is sent with
     * the session captured for its stamp, through this sender; a test installs [sessionRpcForTest].
     * Base mode (composeApp) sends through [remote] exactly as before.
     */
    internal var sessionRpcForTest: SessionBoundRpc? = null

    /**
     * W4 test hook (spec 10.9): a pause at a named point. "beforePending", "afterPending",
     * "afterRecheck" and "beforeRecheckRetry" (a settled recheck, before its retry) are in the
     * observer's gated branch (T5; review C2 r4, part B, finding 1); "beforeInitialRead" is a pull
     * between its stamp and its initial-read section (finding 4); "beforeCapture" is a bound write
     * after its export section, before its capture (T2, LegacySeedHandOffTest). Null in production.
     */
    internal var gatePauseForTest: (suspend (point: String) -> Unit)? = null
    private val sessionRpc: SessionBoundRpc get() = sessionRpcForTest ?: SessionBoundRpc.Default

    private val syncMutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var isApplyingRemoteBlob: Boolean = false

    @Volatile
    private var isServerSyncInFlight: Boolean = false

    // W4 (docs/batch-scope-identity-spec.md, 10.4): the suppressing state is keyed by the
    // identity it was recorded for; a value recorded for another (user, profile) never suppresses
    // or replays a push. Reset semantics are unchanged (the pull's token-change reset below).
    @Volatile
    private var skipNextPushSignature: KeyedSignature? = null

    // Identity of the last SETTLED pull — "settled" meaning we definitively observed the remote
    // namespace for this (user, profile): applied a blob, found it matching, or found it provably
    // empty (incl. the legacy-seed path). A decode failure, a features-less blob, or a thrown
    // fetch is NOT settled: the namespace may hold data this client couldn't read, and the
    // observer's full-replace push must never be composed against unknown remote state — that is
    // the addon-wipe shape (docs/addon-wipe-investigation-2026-08-28.md). Mirrors
    // TrackingSourceSettingsSyncService.completedInitialPull.
    @Volatile
    private var completedInitialPull: SettingsPullToken? = null

    // Signature of an observer emission the settle gate skipped, kept so a user edit made
    // BEFORE the first pull settles is pushed right after it does (Codex 2026-08-28 P2) —
    // `distinctUntilChanged` would otherwise never re-emit it, leaving the edit local-only
    // until some unrelated setting changes.
    // W4 (review C2 r1 findings 2 and 3): owned per identity by the pure [SettingsPushDebt] in
    // barrier mode. Review C2 r4, part B, finding 2: base mode keeps the base's single slot and its
    // consumption exactly. Every site that records, spends, re-owes or clears it goes through
    // [pushDebtStore], the one place that picks the store.
    private val perIdentityDebt = PerIdentityPushDebt()
    private val singleSlotDebt = SingleSlotPushDebt()
    private val pushDebtStore: SettingsPushDebtStore
        get() = if (IdentityGate.barrierMode) perIdentityDebt else singleSlotDebt

    /** Tests only: the (barrier-mode) per-identity debt as it stands. */
    internal fun pushDebtForTest(): SettingsPushDebt = perIdentityDebt.snapshot()

    // Identity of the most recent pull — used only to drop a stale `skipNextPushSignature` when
    // the (user, profile) changes between pulls (see the reset in `pull`).
    @Volatile
    private var lastPullToken: SettingsPullToken? = null

    private fun hasCompletedInitialPull(token: SettingsPullToken): Boolean =
        settingsPushAllowed(completedInitialPull, token)

    /** W4 (10.4): the recorded signature, if it was recorded for [token]. */
    private fun KeyedSignature?.valueFor(token: SettingsPullToken): String? =
        this?.takeIf { it.token == token }?.signature

    // W4 (review C2 r4, part B, finding 1): every write of [skipNextPushSignature] holds this lock
    // (a leaf: nothing is taken under it), so a read-decide-write in [withMarkerFor] is one step
    // that no install can interleave.
    private val markerLock = SynchronizedObject()

    private fun setMarker(value: KeyedSignature?) {
        synchronized(markerLock) { skipNextPushSignature = value }
    }

    /**
     * W4 (review C2 r4, part B, finding 1): [token]'s marker read, decided on ([decide] returns the
     * remaining marker and its result), and the remainder written, as one step under [markerLock].
     * Barrier mode: the remainder is written only while the marker held is [token]'s (or none), so
     * an older identity's emission or deferred retry never clears the marker a newer identity's
     * apply installed. Base mode: written whatever was held, as the base wrote its one marker.
     */
    private inline fun <T> withMarkerFor(token: SettingsPullToken, decide: (marker: String?) -> Pair<String?, T>): T =
        synchronized(markerLock) {
            val held = skipNextPushSignature
            val (remaining, value) = decide(held.valueFor(token))
            if (!IdentityGate.barrierMode || held == null || held.token == token) {
                skipNextPushSignature = remaining?.let { KeyedSignature(token, it) }
            }
            value
        }

    /** W4 (10.4): barrier mode, whether [stamp] names [token]'s (account, slot). Base mode: always. */
    private fun stampMatches(stamp: WorkStamp, token: SettingsPullToken): Boolean =
        !IdentityGate.barrierMode || stamp.token.scope == IdentityScope(AccountKey.Account(token.userId), token.profileId)

    /** W4 (10.4): barrier mode, whether [stamp]'s slot is [profileId]. Base mode: always. */
    private fun stampSlotIs(stamp: WorkStamp, profileId: Int): Boolean =
        !IdentityGate.barrierMode || stamp.token.scope.slot == profileId

    /** W4 (10.3): barrier mode, a core failure handler rethrows cancellation before handling it. */
    private fun rethrowIfCancelled(error: Throwable) {
        if (IdentityGate.barrierMode && error is CancellationException) throw error
    }

    private fun <T> CommitResult<T>.valueOrNull(): T? = (this as? CommitResult.Committed<T>)?.value

    /** W4 (10.4): a section refused on its stamp; one console line, no value, key, token or URL. */
    private fun logRefused(what: String, profileId: Int, result: CommitResult<*>) {
        if (result is CommitResult.Rejected) log.i { "[SettingsSync] $what refused slot=$profileId reason=${result.reason}" }
    }

    /** W4 (10.6, row X5): DEBUG only, how long an apply section held the commit lock. */
    private fun logApplyHeld(heldMs: Long, profileId: Int) {
        if (IdentityGate.barrierMode && AppBuildConfig.IS_DEBUG_BUILD && heldMs >= 0) {
            log.i { "[SettingsSync] apply held=$heldMs slot=$profileId" }
        }
    }

    /**
     * W4 test hook (review C2 r4, part B, finding 3): called at an apply section's entry, inside it,
     * with its site. Null in production.
     */
    internal var applyEnteredForTest: ((site: String) -> Unit)? = null

    /**
     * One apply section on [stamp], timed; the block's result, or the refusal. In place on the
     * caller, with a debug check against the main dispatcher ([commitSettingsApplyInPlace], review
     * C2 r5, part B, finding 1).
     */
    private suspend fun <T> applySection(stamp: WorkStamp, site: String, profileId: Int, block: (BoundScope) -> T): CommitResult<T> {
        var heldMs = -1L
        val result = commitSettingsApplyInPlace(stamp, site) { bound ->
            applyEnteredForTest?.invoke(site)
            val started = TimeSource.Monotonic.markNow()
            try {
                block(bound)
            } finally {
                heldMs = started.elapsedNow().inWholeMilliseconds
            }
        }
        logApplyHeld(heldMs, profileId)
        logRefused("apply", profileId, result)
        return result
    }

    /** W4 (review C2 r2): records a spent debt's [outcome] ([SettingsPushDebt.report]). */
    private fun reportDeferredPush(ticket: SettingsPushDebt.Ticket, outcome: SettingsPushDebt.Outcome) {
        pushDebtStore.report(ticket, outcome)
    }

    /** W4 (review C2 r2): how a deferred push ended, before it is classified ([deferredPushOutcome]). */
    private sealed interface DeferredPushExit {
        data object IdentityChanged : DeferredPushExit
        data object NotOpen : DeferredPushExit
        data object ExportRefused : DeferredPushExit
        data object Delivered : DeferredPushExit
        /** After the export: a refused capture, an undelivered send, a failure or a cancellation. */
        data class NotDelivered(val stamp: WorkStamp) : DeferredPushExit
        /** Cancelled before it held the sync mutex: no attempt was made. */
        data object CancelledBeforeAttempt : DeferredPushExit
    }

    /**
     * W4 (review C2 r2 findings 1, 3, 4): THE mapping of a deferred push's exit to its debt outcome
     * (the table is [SettingsPushDebt]'s doc). Only an identity that could not be used keeps the
     * debt owed; an ordinary same-identity failure spends it, as the base spent the single slot on
     * the attempt; a confirmed 2xx is delivered whatever its empty result section does. Base mode:
     * nothing is ever re-owed.
     */
    private fun deferredPushOutcome(exit: DeferredPushExit): SettingsPushDebt.Outcome = when (exit) {
        DeferredPushExit.Delivered -> SettingsPushDebt.Outcome.Delivered
        DeferredPushExit.CancelledBeforeAttempt -> SettingsPushDebt.Outcome.NotDeliveredSameIdentity
        DeferredPushExit.IdentityChanged, DeferredPushExit.NotOpen, DeferredPushExit.ExportRefused ->
            if (IdentityGate.barrierMode) SettingsPushDebt.Outcome.IdentityUnavailable else SettingsPushDebt.Outcome.NotDeliveredSameIdentity
        is DeferredPushExit.NotDelivered ->
            if (IdentityGate.barrierMode && !stampStillCommits(exit.stamp)) {
                SettingsPushDebt.Outcome.IdentityUnavailable
            } else {
                SettingsPushDebt.Outcome.NotDeliveredSameIdentity
            }
    }

    /** Whether [stamp] still commits now (an empty section; refused when its identity moved on). */
    private fun stampStillCommits(stamp: WorkStamp): Boolean =
        IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "settingsDeferredPushOutcome") { _ -> Unit } is CommitResult.Committed

    /// Settles the gate with the identity the pull STARTED under — and only if that identity is
    /// still current on BOTH axes: `currentSettingsPullToken()` reads the live user AND the live
    /// active profile, so a mid-pull account switch or profile switch (the pull suspends across
    /// RPCs) can never settle a namespace that was not the one pulled (Codex 2026-08-28 P1 ×2 —
    /// the first round compared against `token.profileId`, which masked profile switches).
    private fun markInitialPullComplete(token: SettingsPullToken) {
        if (token != currentSettingsPullToken()) {
            log.d { "settle skipped — identity changed mid-pull (profile ${token.profileId})" }
            return
        }
        completedInitialPull = token
        maybeRetryGatedPush(token)
    }

    /// If the gate skipped an emission before settling, push now that it is safe — unless the
    /// current state is exactly what the pull just applied (`skipNextPushSignature`), in which
    /// case the server already holds it and the owed push would be a redundant rewrite.
    ///
    /// Known, deliberate limit (Codex 2026-08-28 P2, declined): only the SIGNATURE is retained,
    /// so a pre-settle edit that the pull's remote apply then overwrites locally is not restored
    /// — the post-apply state matches the server and this returns without pushing. Restoring a
    /// captured pre-settle payload would be worse: that payload is mostly unhydrated defaults,
    /// and re-applying it post-settle is exactly the full-replace wipe this gate exists to stop.
    /// Doing this properly needs per-setter edit provenance (the
    /// TrackingSourceSettingsSyncService model) across all 17 repositories — out of scope. The
    /// window is the few seconds before the ordered sync's FIRST step settles, the loss is one
    /// visible-in-UI setting reverting to the account's value, and the pre-gate behavior for the
    /// same window was pushing the whole unhydrated blob over the account.
    private fun maybeRetryGatedPush(token: SettingsPullToken) {
        // W4 (10.4; review C2 r1 finding 3): barrier mode, only this identity's debt is tested and
        // spent; with none, nothing moves (the base's no-pending case), and another identity's debt
        // stays owed to it. Spent, it is in flight until its push reports ([reportDeferredPush]).
        // Base mode (review C2 r4, part B, finding 2): the base's single slot, spent by any settle.
        val ticket = pushDebtStore.consume(token) ?: return
        val signature = currentObservedStateSignature()
        // Review C2 r4, part B, finding 1: tested and expired in one step, and (barrier mode) only
        // while the marker is still this identity's.
        val decision = withMarkerFor(token) { marker ->
            gatedPushDecision(pending = ticket.signature, marker = marker, signature = signature)
                .let { it.remainingMarker to it }
        }
        if (!decision.shouldPush) {
            // The marker matched: the server already holds this state, so nothing is owed
            // (gatedPushDecision's remainingPending is always null once tested).
            reportDeferredPush(ticket, SettingsPushDebt.Outcome.Delivered)
            return
        }
        // The launch runs after the settling pull releases syncMutex; the identity can change in
        // that gap, and pushCurrentProfileToRemote() exports whatever profile is active at push
        // time — so the push must be pinned to the settled token and revalidated under the mutex
        // (Codex 2026-08-28 P1 round 6), or a profile switched to mid-gap would be pushed unpulled.
        scope.launch { pushProfileToRemoteIfCurrent(token, ticket) }
    }

    /// pushCurrentProfileToRemote(), but only if the given settled identity is STILL the live
    /// (user, profile) once the mutex is held — the deferred-push path's guard against pushing a
    /// namespace that was never pulled.
    ///
    /// W4 (10.4, a push owed to one identity): it runs on a fresh stamp, only if that stamp names
    /// the owed (account, slot); the payload is re-read in the stamped export section and sent with
    /// the session captured for the stamp. Review C2 r2: every exit reports the spent [ticket] once,
    /// classified by [deferredPushOutcome]; an exit that held the sync mutex reports BEFORE releasing
    /// it, so a pull waiting on the mutex sees the outcome (an identity-unavailable debt is Owed, not
    /// in flight, when that pull settles).
    private suspend fun pushProfileToRemoteIfCurrent(token: SettingsPullToken, ticket: SettingsPushDebt.Ticket): Boolean {
        var reported = false
        try {
            ensureRepositoriesLoadedBeforeTheMutex()
            return syncMutex.withLock {
                val attempt = attemptDeferredPushLocked(token)
                reportDeferredPush(ticket, deferredPushOutcome(attempt.exit))
                reported = true
                attempt.cancellation?.let { throw it }
                attempt.result
            }.also { gatePauseForTest?.invoke("afterDeferredPushUnlocked") }
        } finally {
            if (!reported) reportDeferredPush(ticket, deferredPushOutcome(DeferredPushExit.CancelledBeforeAttempt))
        }
    }

    private class DeferredPushAttempt(
        val exit: DeferredPushExit,
        val result: Boolean,
        val cancellation: CancellationException? = null,
    )

    /** Under [syncMutex]: the deferred push's attempt, and how it ended. */
    private suspend fun attemptDeferredPushLocked(token: SettingsPullToken): DeferredPushAttempt {
        if (token != currentSettingsPullToken()) {
            log.d { "deferred push skipped — identity changed before it ran (profile ${token.profileId})" }
            return DeferredPushAttempt(DeferredPushExit.IdentityChanged, false)
        }
        val stamp = IdentityGate.stamp()?.takeIf { stampMatches(it, token) } ?: run {
            log.i { "[SettingsSync] push refused slot=${token.profileId} reason=notOpen" }
            return DeferredPushAttempt(DeferredPushExit.NotOpen, false)
        }
        return try {
            val export = IdentityGate.commitBound(stamp, CommitKind.Publish, "settingsDeferredPushExport") { _ ->
                exportSettingsBlob()
            }
            logRefused("push export", token.profileId, export)
            val blob = export.valueOrNull() ?: return DeferredPushAttempt(DeferredPushExit.ExportRefused, false)
            pushToRemoteLocked(token.profileId, blob, stamp)
            gatePauseForTest?.invoke("beforePushResult")
            DeferredPushAttempt(DeferredPushExit.Delivered, pushResultSection(stamp, token.profileId))
        } catch (error: Throwable) {
            if (IdentityGate.barrierMode && error is CancellationException) {
                DeferredPushAttempt(DeferredPushExit.NotDelivered(stamp), false, cancellation = error)
            } else {
                log.e(error) { "deferred push for profile ${token.profileId} FAILED" }
                DeferredPushAttempt(DeferredPushExit.NotDelivered(stamp), false)
            }
        }
    }

    /**
     * W4 (10.4 path (ii)): a push's result section, on the push's stamp. The settings pushes keep
     * no bookkeeping of their own after a delivered send (the base only logs), so it holds none;
     * a refusal means the identity changed after the send, and nothing more is done for it.
     */
    private fun pushResultSection(stamp: WorkStamp, profileId: Int): Boolean {
        val result = IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "settingsPushResult") { _ -> true }
        logRefused("push result", profileId, result)
        return result.valueOrNull() ?: false
    }

    private var observeJob: Job? = null

    fun startObserving() {
        if (observeJob?.isActive == true) return
        ensureRepositoriesLoaded()
        ProviderCredentialSync.startObserving()
        TrackingSourceSettingsSyncService.startObserving()
        observeLocalChangesAndPush()
    }

    fun clearAccountState() {
        observeJob?.cancel()
        observeJob = null
        setMarker(null)
        completedInitialPull = null
        // The wipe clears both stores: nothing is owed in either mode (each is the base's clear).
        perIdentityDebt.clearAll()
        singleSlotDebt.clearAll()
        lastPullToken = null
        ProviderCredentialSync.clearAccountState()
        TrackingSourceSettingsSyncService.clearAccountState()
        HomeCatalogSettingsSyncService.clearAccountState()
    }

    /**
     * Re-baselines both settings observers against the profile that is active RIGHT NOW
     * (upstream 1854dfc3). The profile fan-out reloads every settings repository, so the observer
     * would otherwise read the incoming profile's values as a local EDIT and push them — over the
     * account blob it has not pulled for this profile yet.
     *
     * Fork: `pull()` resets `skipNextPushSignature` when `lastPullToken` changes (it must — a
     * stale skip could swallow another profile's deferred push), which drops the signature this
     * sets if a pull for the new profile starts first. That window is already covered by the
     * fork-only initial-pull gate in [observeLocalChangesAndPush], which defers any push until
     * this (user, profile) has settled a pull.
     */
    fun onProfileChanged() {
        if (observeJob?.isActive != true) return
        // W4 (10.4): armed for the identity active now; with none signed in nothing can push.
        setMarker(currentSettingsPullToken()?.let { KeyedSignature(it, currentObservedStateSignature()) })
        ProviderCredentialSync.onProfileChanged()
    }

    suspend fun pull(profileId: Int): Boolean {
        ensureRepositoriesLoadedBeforeTheMutex()
        return syncMutex.withLock {
            if (settingsSyncActiveSlot() != profileId) {
                log.d { "pull(profileId=$profileId) — skipped because profile is no longer active" }
                return@withLock false
            }
            // The identity every settle in this pull is stamped with — captured BEFORE the first
            // suspension so a mid-pull account switch can never settle the new user's gate.
            val pullToken = currentSettingsPullToken(profileId) ?: run {
                log.d { "pull(profileId=$profileId) — skipped: no signed-in non-anonymous account" }
                return@withLock false
            }
            // W4 (10.4 path (i)): the stamp every section of this pull decides on, taken at its
            // entry, before the request (the request itself stays on the library client). Barrier
            // mode: null unless Open, and it must name the pull's (account, slot).
            val pullStamp = IdentityGate.stamp()?.takeIf { stampMatches(it, pullToken) } ?: run {
                log.i { "[SettingsSync] pull refused slot=$profileId reason=notOpen" }
                return@withLock false
            }
            // A skip signature is only meaningful for the identity whose apply produced it: left
            // global, a stale value could (on an exact composite-signature collision) swallow a
            // DIFFERENT profile's deferred push in maybeRetryGatedPush (Codex 2026-08-28 P2
            // round 6). Dropping it on identity change is free — the old echo emission would
            // compute the new profile's signature and never match it anyway.
            if (lastPullToken != pullToken) {
                setMarker(null)
                lastPullToken = pullToken
            }
            isServerSyncInFlight = true
            try {
                // W4 (review C2 r4, part B, finding 4): the repository load and the comparison
                // export run in a section on the pull's stamp. On a first load they read the slot's
                // storage AND install it in the repositories' shared state, so outside a section a
                // profile switch could reset and reload the repositories between that read and that
                // install, leaving this pull's slot's values live for the new one. Refused: the pull
                // stops here (nothing read, nothing fetched). Base mode: the block runs at once.
                gatePauseForTest?.invoke("beforeInitialRead")
                val initialRead = IdentityGate.commitBound(pullStamp, CommitKind.LocalWrite, "settingsPullInitialRead") { _ ->
                    exportSettingsBlob()
                }
                logRefused("pull initial read", profileId, initialRead)
                val localBlob = initialRead.valueOrNull() ?: return@withLock false
                if (settingsSyncActiveSlot() != profileId) return@withLock false
                val localSignature = buildSignature(localBlob)

                val remoteJson = fetchRemoteSettingsJson(profileId, SyncPlatformProvider.platform)
                if (settingsSyncActiveSlot() != profileId) return@withLock false

                if (remoteJson == null) {
                    // BUG-20: no blob under our own namespace yet — one-shot migration seed from
                    // the legacy scope(s) this client used to share with other apps.
                    return@withLock seedFromLegacyPlatformsLocked(profileId, pullToken, pullStamp)
                }

                // W4 (10.4 path (i)): the response is applied in ONE section on the pull's stamp: the
                // check, every setter and the apply-time bookkeeping (the skip marker and the settle).
                val applied = applySection(pullStamp, "settingsPullApply", profileId) { bound ->
                    applyPulledBlobLocked(profileId, pullToken, remoteJson, localSignature, bound)
                }
                applied.valueOrNull() ?: false
            } catch (error: Exception) {
                rethrowIfCancelled(error)
                log.e(error) { "pull(profileId=$profileId) — FAILED" }
                false
            } finally {
                isServerSyncInFlight = false
            }
        }
    }

    /** The pull's apply, moved whole into its section (W4, 10.4 path (i)); [bound] is the pull's stamp. */
    private fun applyPulledBlobLocked(
        profileId: Int,
        pullToken: SettingsPullToken,
        remoteJson: JsonObject,
        localSignature: String,
        bound: BoundScope,
    ): Boolean {
                isApplyingRemoteBlob = true
                try {
                    val remoteBlob = runCatching {
                        json.decodeFromJsonElement(MobileProfileSettingsBlob.serializer(), remoteJson)
                    }.getOrElse { error ->
                        log.e(error) { "pull(profileId=$profileId) — failed to decode remote settings blob" }
                        return false
                    }
                    // Compare CREDENTIAL-STRIPPED signatures: the local export is always
                    // sanitized now, so a legacy remote blob still carrying credentials would
                    // never compare equal and every foreground pull would re-apply everything +
                    // fan out onProfileChanged() with nothing changed (Codex round 6). BUT a
                    // legacy blob that matches on everything else must still APPLY once — that
                    // apply is the migration path that imports its credentials (see
                    // preservingLocalProfileCredentials) — so only the credential-free case may
                    // short-circuit.
                    val remoteSignature = buildSignature(withoutBlobCredentials(remoteBlob))
                    if (remoteSignature == localSignature && !blobCarriesCredentials(remoteBlob)) {
                        markInitialPullComplete(pullToken)
                        log.d { "pull(profileId=$profileId) — remote matches local" }
                        return false
                    }

                    if (settingsSyncActiveSlot() != profileId) return false
                    if (!applyRemoteBlob(remoteBlob, remoteJson, bound)) {
                        log.w { "pull(profileId=$profileId) — remote blob has no features object; preserving local" }
                        return false
                    }
                    setMarker(KeyedSignature(pullToken, currentObservedStateSignature()))
                } finally {
                    isApplyingRemoteBlob = false
                }

                markInitialPullComplete(pullToken)
                log.i { "pull(profileId=$profileId) — applied remote settings blob" }
                return true
    }

    private suspend fun fetchRemoteSettingsJson(profileId: Int, platform: String): JsonObject? =
        remote.pullSettingsJson(profileId, platform)

    /**
     * BUG-20 migration: called (under [syncMutex]) when [SyncPlatformProvider.platform] has no
     * settings blob for this profile yet. Reads each legacy namespace once, applies the first
     * blob found (presence-gated — a foreign-schema blob must not reset settings it doesn't
     * carry), and immediately writes the seeded state to our OWN namespace so later pulls find
     * it there. The legacy scope is never written: other clients keep their blob untouched.
     */
    ///
    /// W4 (10.4): every section here decides on the pull's [pullStamp]. The seed carries data
    /// captured in this operation (the export plus `legacyBlob`'s credentials), so it keeps that
    /// stamp and is refused whole if the stamp no longer commits.
    private suspend fun seedFromLegacyPlatformsLocked(profileId: Int, pullToken: SettingsPullToken, pullStamp: WorkStamp): Boolean {
        // A legacy fetch that THREW is inconclusive — that namespace may hold a migratable blob we
        // simply couldn't reach, and settling anyway would let the observer create our own-platform
        // blob from defaults, after which pulls never consult the legacy namespace again and the
        // user's legacy settings are stranded (Codex 2026-08-28 P1). A blob that fetched fine but
        // is undecodable / features-less is NOT inconclusive: it is definitively unusable and will
        // be on every retry, so it must not hold the gate closed forever.
        var legacyLookupInconclusive = false
        for (legacyPlatform in SyncPlatformProvider.legacySettingsPlatforms) {
            val legacyJson = runCatching { fetchRemoteSettingsJson(profileId, legacyPlatform) }
                .getOrElse { error ->
                    rethrowIfCancelled(error)
                    log.e(error) { "pull(profileId=$profileId) — legacy '$legacyPlatform' fetch FAILED" }
                    legacyLookupInconclusive = true
                    null
                } ?: continue
            if (settingsSyncActiveSlot() != profileId) return false

            val legacyBlob = runCatching {
                json.decodeFromJsonElement(MobileProfileSettingsBlob.serializer(), legacyJson)
            }.getOrElse { error ->
                log.e(error) { "pull(profileId=$profileId) — failed to decode legacy '$legacyPlatform' blob" }
                continue
            }

            // W4 (10.4 path (i)): the legacy apply, in one section on the pull's stamp.
            val legacyApplied = applySection(pullStamp, "settingsLegacyApply", profileId) { bound ->
                isApplyingRemoteBlob = true
                try {
                    if (!applyRemoteBlob(legacyBlob, legacyJson, bound)) {
                        log.w { "pull(profileId=$profileId) — legacy '$legacyPlatform' blob has no features object; skipping" }
                        false
                    } else {
                        setMarker(KeyedSignature(pullToken, currentObservedStateSignature()))
                        true
                    }
                } finally {
                    isApplyingRemoteBlob = false
                }
            }
            when (legacyApplied.valueOrNull()) {
                null -> return false
                false -> continue
                true -> Unit
            }

            // The seeded blob must keep the legacy blob's credentials (see
            // restoringLegacyCredentials): once this push lands, later pulls never consult the
            // legacy namespace again, so a credential-stripped seed would leave the in-memory
            // migration stash as their only copy — one process death away from losing them.
            // W4 (10.4): the export runs in a section on the pull's stamp; refused, nothing is sent.
            val seedExport = IdentityGate.commitBound(pullStamp, CommitKind.Publish, "settingsLegacySeedExport") { _ ->
            val export = exportSettingsBlob()
            export.copy(
                features = export.features.copy(
                    playerSettings = restoringLegacyCredentials(PROFILE_PLAYER_SETTINGS_FEATURE, export.features.playerSettings, legacyBlob.features.playerSettings),
                    debridSettings = restoringLegacyCredentials(PROFILE_DEBRID_SETTINGS_FEATURE, export.features.debridSettings, legacyBlob.features.debridSettings),
                    // Upstream df589078: the personal TMDB key is a real (optional) credential
                    // again, so it is carried forward like the others.
                    tmdbSettings = restoringLegacyCredentials(PROFILE_TMDB_SETTINGS_FEATURE, export.features.tmdbSettings, legacyBlob.features.tmdbSettings),
                    mdbListSettings = restoringLegacyCredentials(PROFILE_MDBLIST_SETTINGS_FEATURE, export.features.mdbListSettings, legacyBlob.features.mdbListSettings),
                ),
            )
            }
            logRefused("legacy seed export", profileId, seedExport)
            val seeded = seedExport.valueOrNull() ?: return false
            runCatching { pushToRemoteLocked(profileId, seeded, pullStamp) }
                .onFailure { error ->
                    rethrowIfCancelled(error)
                    // Seed push failed — settings applied locally; the next pull retries the
                    // migration (our namespace is still empty), which is safe to repeat.
                    log.e(error) { "pull(profileId=$profileId) — seed push to '${SyncPlatformProvider.platform}' FAILED" }
                }

            // W4 (10.4): the seed's result bookkeeping, in a section on the pull's stamp.
            val seedResult = IdentityGate.commitBound(pullStamp, CommitKind.LocalWrite, "settingsLegacySeedResult") { _ ->
                markInitialPullComplete(pullToken)
            }
            logRefused("legacy seed result", profileId, seedResult)
            if (seedResult !is CommitResult.Committed) return false
            log.i { "pull(profileId=$profileId) — seeded '${SyncPlatformProvider.platform}' settings from legacy '$legacyPlatform'" }
            return true
        }

        if (legacyLookupInconclusive) {
            log.w { "pull(profileId=$profileId) — legacy lookup inconclusive; gate stays closed, retried next sync" }
            return false
        }
        // Fresh-account case: no blob under our own namespace and none under any legacy
        // namespace either — this account's settings namespace is provably empty, not unread.
        // Without marking here a brand-new account could never pass the observer's gate and
        // would be unable to push settings for the very first time.
        // W4 (10.4 path (i)): the settle is apply-time bookkeeping, in a section on the pull's stamp.
        val settled = IdentityGate.commitBound(pullStamp, CommitKind.LocalWrite, "settingsPullEmpty") { _ ->
            markInitialPullComplete(pullToken)
        }
        logRefused("empty pull settle", profileId, settled)
        log.i { "pull(profileId=$profileId) — no remote settings blob found" }
        return false
    }

    /// W4 (10.4, a fresh-stamp push): the payload is re-read in a section stamped when the push
    /// runs and sent with the session captured for that stamp. The trigger carries no data: fired
    /// after a switch, it pushes the new identity's stored settings as that identity.
    suspend fun pushCurrentProfileToRemote(): Boolean {
        ensureRepositoriesLoadedBeforeTheMutex()
        return syncMutex.withLock {
            val stamp = IdentityGate.stamp() ?: run {
                log.i { "[SettingsSync] push refused reason=notOpen" }
                return@withLock false
            }
            runCatching {
                val export = IdentityGate.commitBound(stamp, CommitKind.Publish, "settingsPushExport") { _ ->
                val profileId = settingsSyncActiveSlot()
                val blob = exportSettingsBlob()
                if (settingsSyncActiveSlot() != profileId || !stampSlotIs(stamp, profileId)) null else profileId to blob
                }
                logRefused("push export", stamp.token.scope.slot, export)
                val (profileId, blob) = export.valueOrNull() ?: return@runCatching false
                pushToRemoteLocked(profileId, blob, stamp)
                pushResultSection(stamp, profileId)
            }.onFailure { error ->
                rethrowIfCancelled(error)
                log.e(error) { "pushCurrentProfileToRemote() — FAILED" }
            }.getOrDefault(false)
        }
    }

    @OptIn(FlowPreview::class)
    private fun observeLocalChangesAndPush() {
        val signatureFlows = listOf(
            ThemeSettingsRepository.selectedTheme.map { "theme" },
            ThemeSettingsRepository.amoledEnabled.map { "amoled" },
            ThemeSettingsRepository.liquidGlassNativeTabBarEnabled.map { "liquid_glass_tab_bar" },
            ThemeSettingsRepository.navBarStyle.map { "nav_bar_style" },
            PosterCardStyleRepository.uiState.map { "poster_card_style" },
            // Upstream cf59d255 / 92968510. Both must also be in currentObservedStateSignature():
            // the combine() below maps every emission to that signature, so a flow listed here but
            // absent there would emit an unchanged signature and never push.
            CustomPosterUrlRepository.pattern.map { "custom_poster_url" },
            CustomPosterUrlRepository.enabledScreens.map { "custom_poster_screens" },
            CardDepthStyleRepository.uiState.map { "card_depth_style" },
            PlayerSettingsRepository.uiState.map { "player" },
            StreamBadgeSettingsRepository.uiState.map { "stream_badges" },
            DebridSettingsRepository.uiState.map { "debrid" },
            TmdbSettingsRepository.uiState.map { "tmdb" },
            MdbListSettingsRepository.uiState.map { "mdblist" },
            MetaScreenSettingsRepository.uiState.map { "meta" },
            CollectionMobileSettingsRepository.uiState.map { "collection_mobile_settings" },
            ContinueWatchingPreferencesRepository.uiState.map { "continue_watching" },
            TraktSettingsRepository.uiState.map { "trakt_settings" },
            TraktCommentsSettings.enabled.map { "trakt_comments" },
            EpisodeReleaseNotificationsRepository.uiState.map { "episode_release_alerts" },
        )

        observeJob = scope.launch {
            combine(signatureFlows) { currentObservedStateSignature() }
                // Upstream 1854dfc3 reordered these: dropping BEFORE the distinct filter threw
                // away the first DISTINCT signature rather than the first emission, so a real
                // first edit could be swallowed. Safe for the fork's gate below, which only
                // relies on `distinctUntilChanged` never re-emitting an equal signature.
                .distinctUntilChanged()
                .drop(1)
                .debounce(PUSH_DEBOUNCE_MS)
                .collect { signature ->
                    val authState = settingsSyncAuthState()
                    if (authState !is AuthState.Authenticated || authState.isAnonymous) return@collect
                    // Addon-wipe class guard (docs/addon-wipe-investigation-2026-08-28.md): the profile fan-out
                    // mutates these 17 flows automatically, so an emission arriving before this (user, profile)'s
                    // first settled pull would full-replace the account's blob with unhydrated local defaults.
                    val token = currentSettingsPullToken() ?: return@collect
                    if (!hasCompletedInitialPull(token)) {
                        // Remembered, not dropped: `distinctUntilChanged` never re-emits this
                        // signature, so a genuine pre-settle user edit is owed a push once the
                        // pull settles — see maybeRetryGatedPush().
                        gatePauseForTest?.invoke("beforePending")
                        pushDebtStore.record(token, signature)
                        gatePauseForTest?.invoke("afterPending")
                        // Re-check AFTER recording (Codex 2026-08-28 P2 round 6): settling can
                        // race this collector between the gate read above and the record — the
                        // marker's retry would have found no pending yet. Either the marker sees
                        // the pending, or this re-check sees the settle; both firing just makes
                        // the second a no-op on the cleared pending. On a settled re-check the
                        // emission goes through the token-pinned retry, NOT the fall-through path
                        // below — the settling pull can still hold `isServerSyncInFlight`, whose
                        // bailout would drop the pending this branch just recorded (round 7).
                        if (hasCompletedInitialPull(token)) {
                            gatePauseForTest?.invoke("beforeRecheckRetry")
                            maybeRetryGatedPush(token)
                        } else {
                            log.d { "push — deferred until initial settings pull settles for profile ${token.profileId}" }
                            gatePauseForTest?.invoke("afterRecheck")
                        }
                        return@collect
                    }
                    if (isApplyingRemoteBlob || isServerSyncInFlight) return@collect
                    // Upstream 1854dfc3: the debounce window may have outlived the state that
                    // produced this signature (a profile switch, or a remote apply that landed
                    // while it waited) — push only what is still true.
                    if (signature != currentObservedStateSignature()) return@collect
                    // Fork: the marker expires on the very next emission that reaches this point,
                    // matching or not. Left set on a mismatch it outlives the echo it was armed
                    // for — reselecting the ACTIVE profile arms one for unchanged settings S, and
                    // `distinctUntilChanged` means no echo emission ever arrives to consume it, so
                    // a later S -> T pushes and the T -> S that follows is mistaken for the stale
                    // echo and never pushed, leaving the server at T for good.
                    // Review C2 r4, part B, finding 1: one step, and (barrier mode) only while it is this identity's.
                    val skipPush = withMarkerFor(token) { marker -> consumeSettingsSkipMarker(marker, signature).let { it.remainingMarker to it.skipPush } }
                    if (skipPush) return@collect
                    pushCurrentProfileToRemote()
                }
        }
    }

    /**
     * One-time cleanup completing the legacy credential migration: rewrites a still
     * credential-bearing remote blob in sanitized form. Without it the carries-credentials
     * bypass in [pull] re-applies the whole blob (and fans out onProfileChanged()) on EVERY
     * foreground sync — `skipNextPushSignature` suppresses exactly the observer push that would
     * otherwise rewrite it (Codex round 9). Called by ProviderCredentialSync ONLY after the
     * staged legacy credentials have been successfully seeded into provider rows — rewriting any
     * earlier would delete the credentials' only remote copy while the seed can still fail
     * (Codex round 10). A failed rewrite is safe: the next pull re-applies + re-stages from the
     * unchanged blob, the (insert-if-absent) re-seed no-ops, and the rewrite is retried.
     */
    ///
    /// W4 (10.4): it carries the stamp of the credential migration that authorised it, runs its
    /// export section and send under that stamp, and is refused whole if the stamp no longer
    /// commits (treated as a failed rewrite: the next pull retries). Null stamp (barrier mode, not
    /// Open): refused.
    internal suspend fun rewriteLegacyBlobSanitized(profileId: Int, stamp: WorkStamp?) {
        syncMutex.withLock {
            if (settingsSyncActiveSlot() != profileId) return@withLock
            runCatching {
                val bound = stamp?.takeIf { stampSlotIs(it, profileId) } ?: throw SettingsPushNotSent("no stamp")
                val export = IdentityGate.commitBound(bound, CommitKind.Publish, "settingsSanitiseExport") { _ -> exportSettingsBlob() }
                logRefused("sanitise export", profileId, export)
                val blob = export.valueOrNull() ?: throw SettingsPushNotSent("export refused")
                pushToRemoteLocked(profileId, blob, bound)
                pushResultSection(bound, profileId)
            }
                .onFailure { error ->
                    rethrowIfCancelled(error)
                    log.w(error) { "rewriteLegacyBlobSanitized(profileId=$profileId) failed — next pull retries" }
                }
        }
    }

    /**
     * W4 (10.4 path (ii)): barrier mode sends with the session captured for [stamp]
     * (`SessionBoundRpc.capture` + `post`, error classification off: the base does not report a
     * settings push failure). A refused capture or an undelivered send throws [SettingsPushNotSent],
     * so every call site handles it exactly as a failed library send. Base mode: [remote], as before.
     */
    private suspend fun pushToRemoteLocked(profileId: Int, blob: MobileProfileSettingsBlob, stamp: WorkStamp) {
        val params = buildJsonObject {
            put("p_profile_id", profileId)
            put("p_platform", SyncPlatformProvider.platform)
            put("p_settings_json", json.encodeToJsonElement(MobileProfileSettingsBlob.serializer(), blob))
            putSyncOriginClientId()
        }
        if (!IdentityGate.barrierMode) {
            remote.push(params)
        } else {
            gatePauseForTest?.invoke("beforeCapture")
            val capture = sessionRpc.capture(stamp.token) ?: run {
                log.i { "[SettingsSync] push refused slot=$profileId reason=capture" }
                throw SettingsPushNotSent("capture refused")
            }
            val outcome = sessionRpc.post(capture, SessionRpc.PushProfileSettingsBlob, params, label = "slot=$profileId")
            if (outcome !is PushOutcome.Delivered) throw SettingsPushNotSent("not delivered")
        }
        log.d { "pushToRemoteLocked(profileId=$profileId) — success" }
    }

    /** W4: a bound settings push that was not sent or not delivered (no value, key, token or URL). */
    private class SettingsPushNotSent(reason: String) : Exception(reason)

    private fun exportSettingsBlob(): MobileProfileSettingsBlob {
        ensureRepositoriesLoaded()
        return MobileProfileSettingsBlob(
            features = MobileProfileSettingsFeatures(
                themeSettings = ThemeSettingsStoreProvider.store.exportToSyncPayload(),
                posterCardStyleSettingsPayload = PosterCardStyleStorage.loadPayload().orEmpty().trim(),
                // Not a credential, and deliberately NOT routed through withoutProfileCredentials /
                // ProviderCredentialSync — but note an RPDB-family pattern embeds the user's personal
                // RPDB key in the URL (`https://api.ratingposterdb.com/<KEY>/imdb/...`). Upstream
                // syncs it in the settings blob as-is; the fork follows upstream here.
                customPosterUrlPattern = currentCustomPosterPatternForSync(),
                customPosterEnabledScreens = encodeCustomPosterScreenKeys(CustomPosterUrlStorage.loadEnabledScreens()),
                cardDepthStyleSettingsPayload = CardDepthStyleStorage.loadPayload().orEmpty().trim(),
                // Provider credentials are stripped here and synced per-provider by
                // ProviderCredentialSync instead — a whole-blob push must never carry them.
                playerSettings = withoutProfileCredentials(
                    PROFILE_PLAYER_SETTINGS_FEATURE,
                    PlayerSettingsStorage.exportToSyncPayload(),
                ),
                streamBadgeSettings = StreamBadgeSettingsStorage.exportToSyncPayload(),
                debridSettings = withoutProfileCredentials(
                    PROFILE_DEBRID_SETTINGS_FEATURE,
                    DebridSettingsStorage.exportToSyncPayload(),
                ),
                tmdbSettings = withoutProfileCredentials(
                    PROFILE_TMDB_SETTINGS_FEATURE,
                    TmdbSettingsStorage.exportToSyncPayload(),
                ),
                mdbListSettings = withoutProfileCredentials(
                    PROFILE_MDBLIST_SETTINGS_FEATURE,
                    MdbListSettingsStorage.exportToSyncPayload(),
                ),
                metaScreenSettingsPayload = MetaScreenSettingsStorage.loadPayload().orEmpty().trim(),
                collectionMobileSettingsPayload = CollectionMobileSettingsStorage.loadPayload().orEmpty().trim(),
                continueWatchingSettingsPayload = ContinueWatchingPreferencesStorage.loadPayload().orEmpty().trim(),
                traktSettingsPayload = TraktSettingsStorage.loadPayload().orEmpty().trim(),
                traktCommentsSettings = TraktCommentsStorage.exportToSyncPayload(),
                notificationsSettings = NotificationsSettingsPayload(
                    episodeReleaseAlertsEnabled = EpisodeReleaseNotificationsRepository.uiState.value.isEnabled,
                ),
            ),
        )
    }

    /**
     * Applies [blob] to local storage, but only the feature blocks actually PRESENT in the raw
     * [remoteJson] (BUG-20): the decoded struct fills absent fields with empty defaults, and
     * blindly applying those wiped every setting the writing client's schema doesn't carry —
     * e.g. upstream's Android TV blob has no card-depth/poster-style payloads, so each of its
     * pushes reset them here. Absence now means "that client doesn't model this" and the local
     * value is preserved.
     *
     * @return false (nothing applied) when [remoteJson] carries no `features` object at all.
     */
    private fun applyRemoteBlob(blob: MobileProfileSettingsBlob, remoteJson: JsonObject, bound: BoundScope): Boolean {
        val rawFeatures = remoteJson["features"] as? JsonObject ?: return false
        fun has(key: String) = rawFeatures.containsKey(key)

        // Legacy-blob credential migration (Codex rounds 4+7): a pre-split blob may still carry
        // credentials. They are STRIPPED from every payload applied below (see
        // preservingLocalProfileCredentials) and staged instead — ProviderCredentialSync applies
        // them only into true voids (no provider row, blank local), so a provider row's
        // clear-tombstone is never resurrected and the staged value never reads as a local edit.
        val legacy = extractLegacyCredentials(PROFILE_PLAYER_SETTINGS_FEATURE, blob.features.playerSettings) +
            extractLegacyCredentials(PROFILE_DEBRID_SETTINGS_FEATURE, blob.features.debridSettings) +
            extractLegacyCredentials(PROFILE_TMDB_SETTINGS_FEATURE, blob.features.tmdbSettings) +
            extractLegacyCredentials(PROFILE_MDBLIST_SETTINGS_FEATURE, blob.features.mdbListSettings)
        if (legacy.isNotEmpty()) {
            ProviderCredentialSync.stageLegacyBlobCredentials(bound.stamp, settingsSyncActiveSlot(), legacy)
        }

        if (has("theme_settings")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "theme_settings",
                current = ThemeSettingsStoreProvider.store.exportToSyncPayload(),
                incoming = blob.features.themeSettings,
                apply = { ThemeSettingsStoreProvider.store.replaceFromSyncPayload(blob.features.themeSettings) },
                notifyChanged = { ThemeSettingsRepository.onProfileChanged() },
            )
        }

        if (has("poster_card_style_settings_payload")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "poster_card_style_settings_payload",
                current = PosterCardStyleStorage.loadPayload().orEmpty().trim(),
                incoming = blob.features.posterCardStyleSettingsPayload.trim(),
                apply = { PosterCardStyleStorage.savePayload(blob.features.posterCardStyleSettingsPayload) },
                notifyChanged = { PosterCardStyleRepository.onProfileChanged() },
            )
        }

        applyRemoteCustomPosterSettings(
            log = log,
            rawFeatures = rawFeatures,
            incomingPattern = blob.features.customPosterUrlPattern,
            incomingScreens = blob.features.customPosterEnabledScreens,
        )

        if (has("card_depth_style_settings_payload")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "card_depth_style_settings_payload",
                current = CardDepthStyleStorage.loadPayload().orEmpty().trim(),
                incoming = blob.features.cardDepthStyleSettingsPayload.trim(),
                apply = { CardDepthStyleStorage.savePayload(blob.features.cardDepthStyleSettingsPayload) },
                notifyChanged = { CardDepthStyleRepository.onProfileChanged() },
            )
        }

        if (has("player_settings")) {
            // Credentials are owned by ProviderCredentialSync: snapshot the local values BEFORE
            // replaceFromSyncPayload() wipes this feature's keys, then re-assert them over the
            // remote payload. `introdb_api_key` is not part of exportToSyncPayload(), so it is
            // carried separately and written back explicitly.
            val localPlayerSettings = PlayerSettingsStorage.exportToSyncPayload()
            val localIntroDbApiKey = PlayerSettingsStorage.loadIntroDbApiKey()
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "player_settings",
                current = withoutProfileCredentials(PROFILE_PLAYER_SETTINGS_FEATURE, localPlayerSettings),
                incoming = withoutProfileCredentials(PROFILE_PLAYER_SETTINGS_FEATURE, blob.features.playerSettings),
                forceApply = blobCarriesFeatureCredentials(PROFILE_PLAYER_SETTINGS_FEATURE, blob.features.playerSettings),
                apply = {
                    PlayerSettingsStorage.replaceFromSyncPayload(
                        preservingLocalProfileCredentials(
                            PROFILE_PLAYER_SETTINGS_FEATURE,
                            blob.features.playerSettings,
                            localPlayerSettings,
                        ),
                    )
                    // Blank local = "no credential" (same rule as preservingLocalProfileCredentials):
                    // re-saving a blank here would clobber an IntroDB key the replace just imported
                    // from a legacy remote blob — the one place that key can come back from on an
                    // upgraded fresh install (Codex round 6).
                    localIntroDbApiKey?.takeUnless(String::isBlank)?.let(PlayerSettingsStorage::saveIntroDbApiKey)
                },
                notifyChanged = { PlayerSettingsRepository.onProfileChanged() },
            )
        }

        if (has("stream_badge_settings")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "stream_badge_settings",
                current = StreamBadgeSettingsStorage.exportToSyncPayload(),
                incoming = blob.features.streamBadgeSettings,
                apply = { StreamBadgeSettingsStorage.replaceFromSyncPayload(blob.features.streamBadgeSettings) },
                notifyChanged = { StreamBadgeSettingsRepository.onProfileChanged() },
            )
        }

        if (has("debrid_settings")) {
            val localDebridSettings = DebridSettingsStorage.exportToSyncPayload()
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "debrid_settings",
                current = withoutProfileCredentials(PROFILE_DEBRID_SETTINGS_FEATURE, localDebridSettings),
                incoming = withoutProfileCredentials(PROFILE_DEBRID_SETTINGS_FEATURE, blob.features.debridSettings),
                forceApply = blobCarriesFeatureCredentials(PROFILE_DEBRID_SETTINGS_FEATURE, blob.features.debridSettings),
                apply = {
                    DebridSettingsStorage.replaceFromSyncPayload(
                        preservingLocalProfileCredentials(
                            PROFILE_DEBRID_SETTINGS_FEATURE,
                            blob.features.debridSettings,
                            localDebridSettings,
                        ),
                    )
                },
                notifyChanged = { DebridSettingsRepository.onProfileChanged() },
            )
        }

        if (has("tmdb_settings")) {
            val localTmdbSettings = TmdbSettingsStorage.exportToSyncPayload()
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "tmdb_settings",
                current = withoutProfileCredentials(PROFILE_TMDB_SETTINGS_FEATURE, localTmdbSettings),
                incoming = withoutProfileCredentials(PROFILE_TMDB_SETTINGS_FEATURE, blob.features.tmdbSettings),
                forceApply = blobCarriesFeatureCredentials(PROFILE_TMDB_SETTINGS_FEATURE, blob.features.tmdbSettings),
                apply = {
                    TmdbSettingsStorage.replaceFromSyncPayload(
                        preservingLocalProfileCredentials(
                            PROFILE_TMDB_SETTINGS_FEATURE,
                            blob.features.tmdbSettings,
                            localTmdbSettings,
                        ),
                    )
                },
                notifyChanged = { TmdbSettingsRepository.onProfileChanged() },
            )
        }

        if (has("mdblist_settings")) {
            val localMdbListSettings = MdbListSettingsStorage.exportToSyncPayload()
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "mdblist_settings",
                current = withoutProfileCredentials(PROFILE_MDBLIST_SETTINGS_FEATURE, localMdbListSettings),
                incoming = withoutProfileCredentials(PROFILE_MDBLIST_SETTINGS_FEATURE, blob.features.mdbListSettings),
                forceApply = blobCarriesFeatureCredentials(PROFILE_MDBLIST_SETTINGS_FEATURE, blob.features.mdbListSettings),
                apply = {
                    MdbListSettingsStorage.replaceFromSyncPayload(
                        preservingLocalProfileCredentials(
                            PROFILE_MDBLIST_SETTINGS_FEATURE,
                            blob.features.mdbListSettings,
                            localMdbListSettings,
                        ),
                    )
                    MdbListMetadataService.clearCache()
                },
                notifyChanged = { MdbListSettingsRepository.onProfileChanged() },
            )
        }

        if (has("meta_screen_settings_payload")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "meta_screen_settings_payload",
                current = MetaScreenSettingsStorage.loadPayload().orEmpty().trim(),
                incoming = blob.features.metaScreenSettingsPayload.trim(),
                apply = { MetaScreenSettingsStorage.savePayload(blob.features.metaScreenSettingsPayload) },
                notifyChanged = { MetaScreenSettingsRepository.onProfileChanged() },
            )
        }

        if (has("collection_mobile_settings_payload")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "collection_mobile_settings_payload",
                current = CollectionMobileSettingsStorage.loadPayload().orEmpty().trim(),
                incoming = blob.features.collectionMobileSettingsPayload.trim(),
                apply = { CollectionMobileSettingsStorage.savePayload(blob.features.collectionMobileSettingsPayload) },
                notifyChanged = { CollectionMobileSettingsRepository.onProfileChanged() },
            )
        }

        if (has("continue_watching_settings_payload")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "continue_watching_settings_payload",
                current = ContinueWatchingPreferencesStorage.loadPayload().orEmpty().trim(),
                incoming = blob.features.continueWatchingSettingsPayload.trim(),
                apply = { ContinueWatchingPreferencesStorage.savePayload(blob.features.continueWatchingSettingsPayload) },
                notifyChanged = { ContinueWatchingPreferencesRepository.onProfileChanged() },
            )
        }

        if (has("trakt_settings_payload")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "trakt_settings_payload",
                current = TraktSettingsStorage.loadPayload().orEmpty().trim(),
                incoming = blob.features.traktSettingsPayload.trim(),
                apply = { TraktSettingsStorage.savePayload(blob.features.traktSettingsPayload) },
                notifyChanged = { TraktSettingsRepository.onProfileChanged() },
            )
        }

        if (has("trakt_comments_settings")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "trakt_comments_settings",
                current = TraktCommentsStorage.exportToSyncPayload(),
                incoming = blob.features.traktCommentsSettings,
                apply = { TraktCommentsStorage.replaceFromSyncPayload(blob.features.traktCommentsSettings) },
                notifyChanged = { TraktCommentsSettings.onProfileChanged() },
            )
        }

        if (has("notifications_settings")) {
            applyFeatureUnlessUnchanged(
                log = log,
                featureName = "notifications_settings",
                current = EpisodeReleaseNotificationsRepository.uiState.value.isEnabled,
                incoming = blob.features.notificationsSettings.episodeReleaseAlertsEnabled,
                apply = {
                    // W4 (10.4 path (i)): the nested call runs on the apply section's stamp.
                    EpisodeReleaseNotificationsRepository.applyFromSyncEnabled(
                        blob.features.notificationsSettings.episodeReleaseAlertsEnabled,
                        bound,
                    )
                },
                notifyChanged = {},
            )
        }

        return true
    }

    /**
     * W4 (review C2 r4, part B, finding 4): the load an operation ran before it held the sync mutex.
     * Base mode: [ensureRepositoriesLoaded], exactly as before. Barrier mode: nothing here; the
     * operation's export runs the load inside its section on the operation's stamp (a first load
     * reads the active slot's storage and installs it in shared state, so outside a section a profile
     * switch could land between that read and that install).
     */
    private fun ensureRepositoriesLoadedBeforeTheMutex() {
        if (!IdentityGate.barrierMode) ensureRepositoriesLoaded()
    }

    private fun ensureRepositoriesLoaded() {
        ThemeSettingsRepository.ensureLoaded()
        PosterCardStyleRepository.ensureLoaded()
        CustomPosterUrlRepository.ensureLoaded()
        CardDepthStyleRepository.ensureLoaded()
        PlayerSettingsRepository.ensureLoaded()
        StreamBadgeSettingsRepository.ensureLoaded()
        DebridSettingsRepository.ensureLoaded()
        TmdbSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.ensureLoaded()
        MetaScreenSettingsRepository.ensureLoaded()
        CollectionMobileSettingsRepository.ensureLoaded()
        ContinueWatchingPreferencesRepository.ensureLoaded()
        TraktSettingsRepository.ensureLoaded()
        TraktCommentsSettings.ensureLoaded()
        EpisodeReleaseNotificationsRepository.ensureLoaded()
    }

    private fun buildSignature(blob: MobileProfileSettingsBlob): String =
        json.encodeToString(MobileProfileSettingsBlob.serializer(), blob)

    // The four credential-bearing features, stripped — for signature comparison only (the
    // unstripped blob must still be the one applied, or legacy credentials never migrate).
    private fun withoutBlobCredentials(blob: MobileProfileSettingsBlob): MobileProfileSettingsBlob =
        blob.copy(
            features = blob.features.copy(
                playerSettings = withoutProfileCredentials(PROFILE_PLAYER_SETTINGS_FEATURE, blob.features.playerSettings),
                debridSettings = withoutProfileCredentials(PROFILE_DEBRID_SETTINGS_FEATURE, blob.features.debridSettings),
                tmdbSettings = withoutProfileCredentials(PROFILE_TMDB_SETTINGS_FEATURE, blob.features.tmdbSettings),
                mdbListSettings = withoutProfileCredentials(PROFILE_MDBLIST_SETTINGS_FEATURE, blob.features.mdbListSettings),
            ),
        )

    private fun blobCarriesCredentials(blob: MobileProfileSettingsBlob): Boolean =
        blobCarriesFeatureCredentials(PROFILE_PLAYER_SETTINGS_FEATURE, blob.features.playerSettings) ||
            blobCarriesFeatureCredentials(PROFILE_DEBRID_SETTINGS_FEATURE, blob.features.debridSettings) ||
            blobCarriesFeatureCredentials(PROFILE_TMDB_SETTINGS_FEATURE, blob.features.tmdbSettings) ||
            blobCarriesFeatureCredentials(PROFILE_MDBLIST_SETTINGS_FEATURE, blob.features.mdbListSettings)

    /// Whether [payload] — one credential-bearing feature's raw JsonObject — still carries its
    /// credential key(s). Used both by [blobCarriesCredentials] (whole-blob) and by
    /// `applyRemoteBlob()`'s per-feature `forceApply` (a stripped-payload comparison can never
    /// detect "this incoming payload still needs its one-time credential migration applied").
    private fun blobCarriesFeatureCredentials(feature: String, payload: JsonObject): Boolean =
        payload != withoutProfileCredentials(feature, payload)

    private fun currentObservedStateSignature(): String = listOf(
        "theme=${ThemeSettingsRepository.selectedTheme.value.name}",
        "amoled=${ThemeSettingsRepository.amoledEnabled.value}",
        "liquid_glass_tab_bar=${ThemeSettingsRepository.liquidGlassNativeTabBarEnabled.value}",
        "nav_bar_style=${ThemeSettingsRepository.navBarStyle.value.key}",
        "poster_card_style=${PosterCardStyleRepository.uiState.value}",
        "custom_poster_pattern=${CustomPosterUrlRepository.pattern.value}",
        // Keys sorted: the set's iteration order depends on toggle history, and an order-only
        // difference must not read as a local edit.
        "custom_poster_screens=${CustomPosterScreen.toKeys(CustomPosterUrlRepository.enabledScreens.value).sorted().joinToString(",")}",
        "card_depth_style=${CardDepthStyleRepository.uiState.value}",
        "player=${PlayerSettingsRepository.uiState.value}",
        "stream_badges=${StreamBadgeSettingsRepository.uiState.value}",
        "debrid=${DebridSettingsRepository.uiState.value}",
        "tmdb=${TmdbSettingsRepository.uiState.value}",
        "mdblist=${MdbListSettingsRepository.uiState.value}",
        "meta=${MetaScreenSettingsRepository.uiState.value}",
        "collection_mobile_settings=${CollectionMobileSettingsRepository.uiState.value}",
        "continue=${ContinueWatchingPreferencesRepository.uiState.value}",
        "trakt_settings=${TraktSettingsRepository.uiState.value}",
        "trakt_comments=${TraktCommentsSettings.enabled.value}",
        "episode_release_alerts=${EpisodeReleaseNotificationsRepository.uiState.value.isEnabled}",
    ).joinToString(separator = "||")

}

/**
 * H-1B-i no-op suppression: applies [incoming] over [current] and fires [notifyChanged] only when
 * they differ. Every `applyRemoteBlob()` block used to replace-and-fan-out unconditionally on
 * every foreground pull whose feature was PRESENT in the remote blob — including a pull whose
 * payload is byte-identical to what's already stored locally. On tvOS the whole SwiftUI view tree
 * is re-identified by `.id(appTheme.themeName)` on that fan-out (`onProfileChanged()` →
 * `objectWillChange`), so an identical pull minutes after launch caused a full, visible remount
 * (2026-08-22 tester report, doubled hero) — this is defense in depth at the source, alongside the
 * Swift-side guard landed separately.
 *
 * [current] and [incoming] MUST be the exact serialized shape a feature's own
 * `exportToSyncPayload()` produces (a raw [kotlinx.serialization.json.JsonObject] for theme, the
 * raw stored payload string for poster/card-depth) — never fields decoded out of that payload. A
 * writing client on a different schema (e.g. one that doesn't model a given key) still serializes
 * to a payload that differs at this raw level, so it correctly reads as "changed" and applies
 * exactly as before; only a truly byte-identical payload is suppressed.
 *
 * [forceApply] bypasses the comparison and always applies + notifies — for the four
 * credential-bearing features, [current]/[incoming] are the CREDENTIAL-STRIPPED payloads (an
 * unstripped compare would never suppress, since the two sides' credentials are usually already
 * equal or already absent from [current], making the comparison meaningless either way); a remote
 * payload that still carries credentials must still apply once (the migration-import path — see
 * `preservingLocalProfileCredentials`) even when the stripped settings themselves are unchanged.
 */
internal inline fun <T> applyFeatureUnlessUnchanged(
    log: Logger,
    featureName: String,
    current: T,
    incoming: T,
    forceApply: Boolean = false,
    apply: () -> Unit,
    notifyChanged: () -> Unit,
) {
    if (!forceApply && current == incoming) {
        log.d { "applyRemoteBlob() — '$featureName' payload unchanged; skipping replace + onProfileChanged() (no-op suppression)" }
        return
    }
    apply()
    notifyChanged()
}

// `internal` (not private) so commonTest can round-trip real blobs through the serializer.
// Version 4 = upstream 92968510 (custom poster fields). The reader never branches on `version`:
// a v3 (or unknown-version) blob decodes normally and every feature is presence-gated in
// applyRemoteBlob(), so a blob without the poster keys leaves local poster settings untouched.
@Serializable
internal data class MobileProfileSettingsBlob(
    val version: Int = 4,
    val features: MobileProfileSettingsFeatures = MobileProfileSettingsFeatures(),
)

@Serializable
internal data class MobileProfileSettingsFeatures(
    @SerialName("theme_settings") val themeSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("poster_card_style_settings_payload") val posterCardStyleSettingsPayload: String = "",
    @SerialName(CUSTOM_POSTER_URL_PATTERN_FEATURE) val customPosterUrlPattern: String = "",
    // Comma-joined CustomPosterScreen keys; blank = all screens (CustomPosterScreen.fromKeys).
    @SerialName(CUSTOM_POSTER_ENABLED_SCREENS_FEATURE) val customPosterEnabledScreens: String = "",
    @SerialName("card_depth_style_settings_payload") val cardDepthStyleSettingsPayload: String = "",
    @SerialName("player_settings") val playerSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("stream_badge_settings") val streamBadgeSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("debrid_settings") val debridSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("tmdb_settings") val tmdbSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("mdblist_settings") val mdbListSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("meta_screen_settings_payload") val metaScreenSettingsPayload: String = "",
    @SerialName("collection_mobile_settings_payload") val collectionMobileSettingsPayload: String = "",
    @SerialName("continue_watching_settings_payload") val continueWatchingSettingsPayload: String = "",
    @SerialName("trakt_settings_payload") val traktSettingsPayload: String = "",
    @SerialName("trakt_comments_settings") val traktCommentsSettings: JsonObject = JsonObject(emptyMap()),
    @SerialName("notifications_settings") val notificationsSettings: NotificationsSettingsPayload = NotificationsSettingsPayload(),
)

@Serializable
internal data class NotificationsSettingsPayload(
    @SerialName("episode_release_alerts_enabled") val episodeReleaseAlertsEnabled: Boolean = false,
)

@Serializable
private data class SettingsBlobResponse(
    @SerialName("profile_id") val profileId: Int = 0,
    @SerialName("settings_json") val settingsJson: JsonObject? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

internal const val CUSTOM_POSTER_URL_PATTERN_FEATURE = "custom_poster_url_pattern"
internal const val CUSTOM_POSTER_ENABLED_SCREENS_FEATURE = "custom_poster_enabled_screens"

internal fun currentCustomPosterPatternForSync(): String =
    CustomPosterUrlStorage.loadPattern().orEmpty().trim()

/// Canonical wire form of the enabled-screens set: trimmed, de-duplicated, SORTED keys joined by
/// commas (upstream joins the raw stored set, whose order is platform-dependent; the reader on
/// both sides splits into a set, so sorting is wire-compatible and keeps the blob signature
/// stable). Null/empty = "" = all screens.
internal fun encodeCustomPosterScreenKeys(keys: Set<String>?): String =
    keys.orEmpty().map(String::trim).filter(String::isNotEmpty).distinct().sorted().joinToString(",")

/// Inverse of [encodeCustomPosterScreenKeys]: blank -> null (stored as "no explicit selection",
/// which [CustomPosterScreen.fromKeys] reads as all screens).
internal fun decodeCustomPosterScreenKeys(value: String): Set<String>? =
    value.split(',').map(String::trim).filter(String::isNotEmpty).toSet().takeIf { it.isNotEmpty() }

/**
 * Upstream cf59d255 / 92968510, in the fork's shape: each of the two fields applies only when its
 * key is PRESENT in [rawFeatures] (a v3 blob, or a client that doesn't model the feature, leaves
 * the local values untouched), and only when it differs from local storage (H-1B-i no-op
 * suppression). A blank incoming pattern clears the local one; blank screens = all screens.
 *
 * Upstream re-applies Home unconditionally after every pull; here the repository reload and ONE
 * [reapplyHome] run only when at least one field actually changed, so an identical pull never
 * touches Home. Storage is written directly (not via the repository setters, which would each call
 * `HomeRepository.applyCurrentSettings()` themselves and double the re-application).
 *
 * @return whether anything changed.
 */
internal fun applyRemoteCustomPosterSettings(
    log: Logger,
    rawFeatures: JsonObject,
    incomingPattern: String,
    incomingScreens: String,
    reapplyHome: () -> Unit = { HomeRepository.applyCurrentSettings() },
): Boolean {
    var changed = false
    if (rawFeatures.containsKey(CUSTOM_POSTER_URL_PATTERN_FEATURE)) {
        val incoming = incomingPattern.trim()
        applyFeatureUnlessUnchanged(
            log = log,
            featureName = CUSTOM_POSTER_URL_PATTERN_FEATURE,
            current = currentCustomPosterPatternForSync(),
            incoming = incoming,
            apply = { CustomPosterUrlStorage.savePattern(incoming.ifBlank { null }) },
            notifyChanged = { changed = true },
        )
    }
    if (rawFeatures.containsKey(CUSTOM_POSTER_ENABLED_SCREENS_FEATURE)) {
        val incomingKeys = decodeCustomPosterScreenKeys(incomingScreens)
        applyFeatureUnlessUnchanged(
            log = log,
            featureName = CUSTOM_POSTER_ENABLED_SCREENS_FEATURE,
            current = encodeCustomPosterScreenKeys(CustomPosterUrlStorage.loadEnabledScreens()),
            incoming = encodeCustomPosterScreenKeys(incomingKeys),
            apply = { CustomPosterUrlStorage.saveEnabledScreens(incomingKeys) },
            notifyChanged = { changed = true },
        )
    }
    if (changed) {
        CustomPosterUrlRepository.onProfileChanged()
        reapplyHome()
    }
    return changed
}

/** W4 (spec 10.4): a suppressing signature and the (user, profile) it was recorded for. */
internal data class KeyedSignature(
    val token: SettingsPullToken,
    val signature: String,
)

/// A settings push may only run when the CURRENT (user, profile) identity has a settled pull
/// recorded — non-null current token (authenticated, non-anonymous) matching the settled one.
internal fun settingsPushAllowed(
    settledToken: SettingsPullToken?,
    currentToken: SettingsPullToken?,
): Boolean = currentToken != null && settledToken == currentToken

/// Outcome of testing a push emission against the echo marker: whether to suppress the push, and
/// what the marker should be afterwards.
internal data class SettingsSkipMarkerDecision(
    val skipPush: Boolean,
    val remainingMarker: String?,
)

/// Fork: the echo marker (`skipNextPushSignature`) suppresses exactly ONE emission — the echo of a
/// remote apply or of a profile re-selection — and then expires, whether or not it matched.
///
/// It used to survive a mismatch, which turned it into a landmine: `onProfileChanged()` arms it
/// with the CURRENT signature, so reselecting the active profile with unchanged settings S arms a
/// marker no emission ever consumes (`distinctUntilChanged` never re-emits S). A later S -> T then
/// pushes normally, and the T -> S that follows matches the stale marker, is taken for the echo,
/// and is dropped — leaving the server on T with no further emission able to correct it.
///
/// Clearing on mismatch is safe for the echo case it exists for: the echo emission is the first
/// one to reach the observer's push decision after the apply, so a mismatch there already means
/// the state moved on and the echo is moot.
internal fun consumeSettingsSkipMarker(
    marker: String?,
    signature: String,
): SettingsSkipMarkerDecision = SettingsSkipMarkerDecision(
    skipPush = marker != null && marker == signature,
    remainingMarker = null,
)

/// Outcome of testing a deferred, gate-skipped emission against the echo marker once the gate
/// settles: whether to spend it as a push, and what the marker/pending signature should be
/// afterwards.
internal data class GatedPushDecision(
    val shouldPush: Boolean,
    val remainingMarker: String?,
    val remainingPending: String?,
)

/// Fork: [maybeRetryGatedPush]'s pure decision. A settle with no deferred push
/// (`pending == null`) is not an emission — the marker is left exactly as it was for whatever
/// emission arms or consumes it next. A deferred push present routes through the same
/// [consumeSettingsSkipMarker] the observer uses, so the marker expires on EITHER outcome (a
/// match spends it as the echo; a mismatch still expires it — Codex 2026-08-28 P2 round 7's
/// fix for the stale-marker landmine, see that function's doc) — and the pending signature is
/// always cleared once tested, whether or not it was pushed.
internal fun gatedPushDecision(
    pending: String?,
    marker: String?,
    signature: String,
): GatedPushDecision {
    if (pending == null) {
        return GatedPushDecision(shouldPush = false, remainingMarker = marker, remainingPending = null)
    }
    val skipDecision = consumeSettingsSkipMarker(marker, signature)
    return GatedPushDecision(
        shouldPush = !skipDecision.skipPush,
        remainingMarker = skipDecision.remainingMarker,
        remainingPending = null,
    )
}
