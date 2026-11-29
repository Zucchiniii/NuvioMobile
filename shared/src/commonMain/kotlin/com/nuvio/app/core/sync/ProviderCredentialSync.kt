package com.nuvio.app.core.sync

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.AuthTicket
import com.nuvio.app.core.auth.PushOutcome
import com.nuvio.app.core.auth.SessionBoundRpc
import com.nuvio.app.core.auth.SessionErrorKind
import com.nuvio.app.core.auth.SessionRpc
import com.nuvio.app.core.auth.sessionErrorKind
import com.nuvio.app.core.auth.sessionErrorKindOf
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.CommitKind
import com.nuvio.app.core.identity.CommitResult
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.features.debrid.DebridProviders
import com.nuvio.app.features.debrid.DebridSettings
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.mdblist.MdbListSettings
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.PlayerSettingsUiState
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tmdb.TmdbSettings
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val PROVIDER_CREDENTIAL_PUSH_DEBOUNCE_MS = 500L

private data class ProviderCredentialScope(
    val userId: String,
    val profileId: Int,
)

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.4 path (iii)): what a staged legacy credential is
 * keyed by. Barrier mode (tvOS): the account and slot it was staged for. Base mode (composeApp):
 * [userId] is null, so the map is keyed by slot exactly as before.
 */
private data class StagedKey(val userId: String?, val profileId: Int)

/**
 * W4 (review C2 r4, part A, finding 1): what an observed snapshot is keyed by. Barrier mode (tvOS):
 * the (account, slot) it was observed for. Base mode (composeApp): [userId] is null, so the map is
 * keyed by slot exactly as before (the base booked an observation before it read the scope).
 */
private data class ObservedKey(val userId: String?, val profileId: Int)

/** W4 (10.4 path (iii)): a staged entry and its revision (a re-stage gets a new one). */
private class StagedEntry(val values: Map<String, String>, val revision: Long)

/**
 * W4 (10.4): a credential write that was not sent (the capture was refused: [ticket] null) or not
 * delivered ([ticket] is the captured session's, [kind] its classified error when the send
 * classifies). Every call site handles it exactly as a failed library send.
 */
private class CredentialSendFailed(val ticket: AuthTicket?, val kind: SessionErrorKind?) :
    Exception(if (ticket == null) "capture refused" else "not delivered")

/**
 * Cross-client sync for provider API-key credentials (the personal TMDB key override, MDBList,
 * every debrid provider, AnimeSkip client id, IntroDB API key).
 *
 * These used to ride the general [ProfileSettingsSync] blob, which does a whole-blob
 * signature diff: a device with an empty key set could blank a good key set on another device.
 * This object owns them instead, keyed per provider, so a remote row only ever replaces the one
 * credential it carries. [ProfileSettingsCredentialPolicy] keeps the same keys out of the
 * settings blob on both the push and the apply side.
 *
 * Persists nothing of its own — the snapshot maps below are in-memory bookkeeping, and the
 * credentials themselves live in the existing per-feature storages (already covered by
 * `core.account.AccountDataStores`).
 */
object ProviderCredentialSync {
    // Fork: uncaughtCoroutineLogger — an exception escaping this scope on Kotlin/Native reaches
    // the unhandled-exception hook and aborts the process.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("ProviderCredentialSync"),
    )
    private val log = Logger.withTag("ProviderCredentialSync")

    /**
     * W4 seam only (no behaviour change): this file's three RPCs. Production sends through
     * [LibraryRemote], today's library calls moved verbatim (same function, parameters, client,
     * retry and thrown error); a test installs [remoteForTest].
     */
    internal interface Remote {
        suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential>
        suspend fun seed(parameters: JsonObject)
        suspend fun push(parameters: JsonObject)
    }

    internal var remoteForTest: Remote? = null
    private val remote: Remote get() = remoteForTest ?: LibraryRemote

    private object LibraryRemote : Remote {
        override suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> {
            val params = buildJsonObject {
                put("p_profile_id", profileId)
            }
            return SupabaseProvider.client.postgrest
                .rpc("sync_pull_provider_credentials", params)
                .decodeList()
        }

        override suspend fun seed(parameters: JsonObject) {
            SupabaseProvider.client.postgrest.rpc(
                function = "sync_seed_provider_credentials",
                parameters = parameters,
            )
        }

        override suspend fun push(parameters: JsonObject) {
            SupabaseProvider.client.postgrest.rpc(
                function = "sync_push_provider_credentials",
                parameters = parameters,
            )
        }
    }
    /**
     * W4 (10.4 path (iv)): on tvOS (`IdentityGate.barrierMode`) every write (seed, replay, observer
     * push) is sent with the session captured for its stamp, through this sender; a test installs
     * [sessionRpcForTest]. Base mode (composeApp) sends through [remote] exactly as before. The pull
     * stays on the library client in both modes.
     */
    internal var sessionRpcForTest: SessionBoundRpc? = null
    private val sessionRpc: SessionBoundRpc get() = sessionRpcForTest ?: SessionBoundRpc.Default

    /**
     * W4 test hold points (null in production): "beforeLocalRead", "afterSeedExport", "beforeCapture:seed",
     * "beforeCapture:replay", "beforeCapture:observer", "beforeSanitise", "observerBeforeStamp".
     */
    internal var gatePauseForTest: (suspend (point: String) -> Unit)? = null

    /** W4 test seam (null in production): called with the site at the entry of the pull's apply section. */
    internal var applyEnteredForTest: ((site: String) -> Unit)? = null

    /** W4 test seam (null in production): called at each [ensureRepositoriesLoaded]. */
    internal var repositoriesLoadForTest: (() -> Unit)? = null

    /**
     * W4 test seam (null in production, where the reports go to `AuthRepository.reportSessionError`
     * exactly as before): records each session-error report with its ticket and kind.
     */
    /**
     * W4 test hooks (C2 final delta, part Y): called by the observer before it handles a debounced
     * emission (before it takes `syncMutex`) and after it has handled it (its send, result or failure
     * bookkeeping and its session-error report all done). Null in production.
     */
    internal var observerBeforeHandleForTest: (suspend (snapshot: ProviderCredentialSnapshot) -> Unit)? = null
    internal var observerHandledForTest: ((snapshot: ProviderCredentialSnapshot) -> Unit)? = null

    internal var reportSessionErrorForTest: (suspend (ticket: AuthTicket, kind: SessionErrorKind, source: String) -> Unit)? = null

    private val syncMutex = Mutex()
    private val stateLock = SynchronizedObject()
    // W4 (10.4 path (iv)): keyed by (account, slot), like the baselines and the pending edits, on
    // tvOS; by slot in base mode, as before ([ObservedKey]).
    private val observedSnapshots = mutableMapOf<ObservedKey, ProviderCredentialSnapshot>()
    private val baselineSnapshots = mutableMapOf<ProviderCredentialScope, ProviderCredentialSnapshot>()

    /**
     * Fork: credential edits whose observer push FAILED, per scope, provider id → value ("" is a
     * pending clear). Upstream 1854dfc3 dropped the whole-snapshot push-before-pull retry (and its
     * `pendingScopes` arming set) because that push rewrote EVERY provider row from one possibly
     * stale device. Dropping the retry outright regressed the other way: an edit made offline is
     * restored to the server's old value by the next [mergeRemote] and baselined, so the edit is
     * lost with no further local change to ride out on — and an unsuccessful CLEAR is resurrected.
     *
     * This keeps upstream's rule (no whole-snapshot push) while closing that hole: only providers
     * that actually changed against the baseline are remembered, they are overlaid onto the merged
     * snapshot on the next [syncFromRemote], and only THEY are pushed. Keyed by scope, i.e. per
     * (user, profile): a profile switch must not lose the outgoing profile's unpushed edit, and
     * must not apply it to the incoming profile's rows.
     *
     * [syncFromRemote] also WRITES here: an edit the user makes while a pull is in flight, or a
     * replay push that fails again, is (re)held at the value that was attempted, so the entry
     * survives until the server actually has it.
     */
    private val pendingEdits = mutableMapOf<ProviderCredentialScope, MutableMap<String, String>>()

    /**
     * Legacy-blob migration stash (Codex rounds 4+7): credential values found in a pre-split
     * remote settings blob, keyed profileId → storage key. Staged by ProfileSettingsSync during
     * blob apply and consumed by [syncFromRemote], which applies a staged value ONLY where the
     * provider has no remote row and the local slot is blank — so provider rows (including
     * clear-tombstones) always beat the blob, and a staged value can never masquerade as a
     * local edit that pushes over another device's state.
     *
     * W4 (10.4 path (iii)): keyed by [StagedKey] (account and slot on tvOS), each entry with a
     * revision; the consumer peeks it in a section on the pull's stamp and removes it, by the
     * peeked revision, only in that pull's result section.
     */
    private val legacyBlobCredentials = mutableMapOf<StagedKey, StagedEntry>()
    private var stagedRevision = 0L
    private var observeJob: Job? = null

    /**
     * W4 (review C2 r3): advanced by every account wipe ([clearAccountState]), under [stateLock].
     * An observer send captures it in its build section; a completion whose result section was
     * refused writes its scope's bookkeeping only if no wipe ran since (see [applyObserverSendLocked]).
     */
    private var accountGeneration = 0L

    /**
     * Storage key (as it appears in a legacy settings blob) → snapshot provider id. The debrid
     * spellings are NOT mechanical ("debrid_real_debrid_api_key" ↔ "realdebrid"), so this map is
     * explicit and mirrors `ProfileSettingsCredentialPolicy.profileCredentialKeys`.
     */
    /**
     * Providers the Nuvio backend refuses in `sync_push_provider_credentials` /
     * `sync_seed_provider_credentials` payloads. The RPC validates the WHOLE snapshot and rejects
     * the entire call over one unknown provider (Postgres 22023 "Unsupported provider credential:
     * debrid:alldebrid", observed live 2026-08-08 on the beta.11 device pass — every push from a
     * device holding an AllDebrid key failed, so nothing synced at all). AllDebrid is a fork-only
     * provider (FEAT-6); until the backend learns it, its credential stays device-local. Filtered
     * at the serialization boundary only: local snapshots still carry it, so change detection and
     * `applySnapshot` are untouched (a remote snapshot can never contain it, and apply only writes
     * providers present in the payload, so the local key is never blanked). Since upstream
     * 1854dfc3 a provider missing from a pull is BLANKED, so this set is also the
     * `clearWhenAbsent` exemption passed to [ProviderCredentialSnapshot.mergeRemote] — an
     * AllDebrid row can never exist remotely, and blanking on every pull would wipe the key.
     */
    private val BACKEND_UNSUPPORTED_PROVIDERS = setOf(
        ProviderCredentialIds.debrid(DebridProviders.ALLDEBRID_ID),
    )

    // internal for ProviderCredentialModelsTest (the TMDB legacy-staging case).
    internal val legacyStorageKeyToProvider = mapOf(
        // Upstream df589078: the personal TMDB key is an optional override again, synced as the
        // "tmdb" provider, so a legacy blob's key migrates like the others. (rc13 left this entry
        // out while the key was bundled-only; the staged value was then only used to trigger
        // `rewriteLegacyBlobSanitized`.)
        "tmdb_api_key" to ProviderCredentialIds.TMDB,
        "mdblist_api_key" to ProviderCredentialIds.MDBLIST,
        "animeskip_client_id" to ProviderCredentialIds.ANIMESKIP,
        "introdb_api_key" to ProviderCredentialIds.INTRODB,
        "debrid_torbox_api_key" to ProviderCredentialIds.debrid(DebridProviders.TORBOX_ID),
        "debrid_premiumize_api_key" to ProviderCredentialIds.debrid(DebridProviders.PREMIUMIZE_ID),
        "debrid_real_debrid_api_key" to ProviderCredentialIds.debrid(DebridProviders.REAL_DEBRID_ID),
        "debrid_alldebrid_api_key" to ProviderCredentialIds.debrid(DebridProviders.ALLDEBRID_ID),
    )

    /**
     * W4 (10.4 path (iii)): [stamp] is the stamp of the settings-pull section staging the values
     * (the producer runs inside it); on tvOS the entry is keyed by that stamp's account and slot.
     */
    fun stageLegacyBlobCredentials(stamp: WorkStamp, profileId: Int, values: Map<String, String>) {
        val nonBlank = values.filterValues(String::isNotBlank)
        if (nonBlank.isEmpty()) return
        val key = stagedKeyFor(stamp, profileId) ?: run {
            log.i { "[SettingsSync] legacy credential staging refused slot=$profileId reason=stamp" }
            return
        }
        synchronized(stateLock) {
            legacyBlobCredentials[key] = StagedEntry(legacyBlobCredentials[key]?.values.orEmpty() + nonBlank, ++stagedRevision)
        }
        log.d { "Staged ${nonBlank.size} legacy blob credential(s) for profile $profileId" }
    }

    /** W4 (10.4 path (iii)): barrier mode, the stamp's account and slot (null if it names no account or another slot); base mode, the slot. */
    private fun stagedKeyFor(stamp: WorkStamp, profileId: Int): StagedKey? {
        if (!IdentityGate.barrierMode) return StagedKey(null, profileId)
        val account = stamp.token.scope.account as? AccountKey.Account ?: return null
        if (stamp.token.scope.slot != profileId) return null
        return StagedKey(account.userId, profileId)
    }

    /** W4 (10.4 path (iii)): the consumer's key for [scope]: its account and slot (base mode: the slot). */
    private fun stagedKeyFor(scope: ProviderCredentialScope): StagedKey =
        StagedKey(if (IdentityGate.barrierMode) scope.userId else null, scope.profileId)

    /** W4 (review C2 r4, part A, finding 1): the observed snapshot's key for [scope] (base mode: its slot). */
    private fun observedKeyFor(scope: ProviderCredentialScope): ObservedKey =
        ObservedKey(if (IdentityGate.barrierMode) scope.userId else null, scope.profileId)

    /** W4 (10.4): barrier mode, whether [stamp] names [scope]'s (account, slot); base mode, always. */
    private fun stampNames(stamp: WorkStamp, scope: ProviderCredentialScope): Boolean =
        settingsStampNames(stamp, SettingsPullToken(scope.userId, scope.profileId))

    // Fork: @Volatile — read from the observer coroutine while the sync coroutine writes it.
    @Volatile
    private var isApplyingRemote = false

    @OptIn(FlowPreview::class)
    fun startObserving() {
        if (observeJob?.isActive == true) return
        ensureRepositoriesLoaded()
        observeJob = scope.launch {
            observeCredentialSnapshots()
                .distinctUntilChanged()
                .debounce(PROVIDER_CREDENTIAL_PUSH_DEBOUNCE_MS)
                .collect { snapshot ->
                    observerBeforeHandleForTest?.invoke(snapshot)
                    handleLocalSnapshot(snapshot)
                    observerHandledForTest?.invoke(snapshot)
                }
        }
    }

    fun clearAccountState() {
        observeJob?.cancel()
        observeJob = null
        synchronized(stateLock) {
            accountGeneration++
            observedSnapshots.clear()
            baselineSnapshots.clear()
            // Fork: pending edits belong to the signed-out account's scopes — never replay them
            // against whoever signs in next.
            pendingEdits.clear()
            legacyBlobCredentials.clear()
        }
    }

    /**
     * Re-baselines the observer against the profile that is active RIGHT NOW (upstream
     * 1854dfc3). The profile fan-out reloads every credential repository, so the observer sees a
     * burst of "changes" that are really just the new profile's values; without this re-baseline
     * the first of them reads as a local edit and pushes the outgoing profile's snapshot over the
     * incoming one's rows. Called from the tvOS profile installer after the repositories reload.
     *
     * Fork: [pendingEdits] is deliberately NOT cleared here. It is keyed by scope, so the outgoing
     * profile's unpushed edit is neither lost nor applied to the incoming profile — it is replayed
     * the next time that profile syncs. Re-baselining the incoming scope is enough to stop the
     * fan-out's reload burst reading as a local edit.
     */
    internal fun onProfileChanged() {
        if (observeJob?.isActive != true) return
        ensureRepositoriesLoaded()
        val profileId = settingsSyncActiveSlot()
        val snapshot = currentSnapshot(profileId)
        val credentialScope = currentScope(profileId)
        synchronized(stateLock) {
            // W4 (10.4 path (iv)): barrier mode keys the observed snapshot by (account, slot) too, so
            // it is recorded only when there is a scope. Base mode (review C2 r4, part A, finding 1):
            // recorded by slot whether or not there is a scope, exactly as the base did.
            if (!IdentityGate.barrierMode) observedSnapshots[ObservedKey(null, profileId)] = snapshot
            if (credentialScope != null) {
                if (IdentityGate.barrierMode) observedSnapshots[observedKeyFor(credentialScope)] = snapshot
                baselineSnapshots[credentialScope] = rebaselinedKeepingDebt(credentialScope, snapshot)
            }
        }
    }

    /**
     * W4 (review C2 r1 finding 1), under [stateLock]: the re-baseline for [scope] at [snapshot].
     * Barrier mode: a provider with a held edit for this (account, slot) keeps the value the server
     * is believed to hold (the previous baseline's), because the held value is still owed: baselining
     * it would let the pull's undo reconcile take it for an undo and drop it. No previous baseline:
     * nothing is known of the server, so the snapshot stands (as the base). Base mode: the snapshot,
     * exactly as before.
     */
    private fun rebaselinedKeepingDebt(scope: ProviderCredentialScope, snapshot: ProviderCredentialSnapshot): ProviderCredentialSnapshot {
        if (!IdentityGate.barrierMode) return snapshot
        val held = pendingEdits[scope]?.keys.orEmpty()
        val previous = baselineSnapshots[scope] ?: return snapshot
        return snapshot.replacingValues(from = previous, providers = held)
    }

    suspend fun syncFromRemote(profileId: Int): Boolean = syncMutex.withLock {
        // W4 (review C2 r4, part A, follow-on 2): the repository first load can read the slot's
        // storage and install it in the repository's shared state, so in barrier mode it runs in
        // the local-read section on the pull's stamp below, never before the stamp. Base mode: here.
        if (!IdentityGate.barrierMode) ensureRepositoriesLoaded()
        val credentialScope = currentScope(profileId) ?: return@withLock false
        // W4 (10.4 path (iv)): the stamp every section of this pull decides on, taken at its entry
        // before any suspension (the pull itself stays on the library client). Barrier mode: null
        // unless Open, and it must name this scope's (account, slot); base mode: always.
        val pullStamp = IdentityGate.stamp()?.takeIf { stampNames(it, credentialScope) } ?: run {
            log.i { "[SettingsSync] credential pull refused slot=$profileId reason=notOpen" }
            return@withLock false
        }
        val ticket = AuthRepository.sessionTicket()
        try {
            // W4 (10.4, r6-1): the seed's local input is captured in a section on the pull's stamp
            // (barrier mode: with the repository first load, review C2 r4, part A, follow-on 2).
            gatePauseForTest?.invoke("beforeLocalRead")
            val localSection = IdentityGate.commitBound(pullStamp, CommitKind.LocalWrite, "credentialPullLocal") { _ ->
                if (IdentityGate.barrierMode) ensureRepositoriesLoaded()
                currentSnapshot(profileId)
            }
            logSettingsSectionRefused("credential pull local", profileId, localSection)
            val localSnapshot = (localSection as? CommitResult.Committed)?.value ?: return@withLock false
            // Upstream 1854dfc3 removed the push-before-pull retry that used to run here (and the
            // `pendingScopes` set that armed it): the push serialized EVERY provider with no
            // client timestamp for the server to arbitrate on, so a device reconnecting with one
            // pending edit rewrote all provider rows with its possibly-stale values — the exact
            // "automatic sync restores deleted data" vector. The fork's own note here declined to
            // fix it unilaterally to keep upstream's distributed-sync semantics; upstream has now
            // made the call. Trade: a push that failed in the observer is retried on the next
            // local edit, not on the next foreground sync.

            // Perf (upstream 67b865a7, "seed only missing provider credentials"): pull FIRST, so
            // the seed below can be skipped entirely when nothing is missing remotely — the
            // seed RPC is insert-if-absent, so calling it when every seedable provider already
            // has a remote row is a wasted round-trip.
            val rows = pullRows(profileId)

            // Fork: the legacy-blob seed below is RETAINED (upstream 1854dfc3 deleted its seed
            // RPC outright). Consequence to know about: for a credential this device still holds
            // locally, upstream's new absent-provider blanking is inert here — pull returns no
            // row, the seed re-creates one from the staged legacy value, and `voidFill`/the next
            // merge refills the slot. The real protection against a stale device resurrecting
            // deleted data is [onProfileChanged] plus the two `handleLocalSnapshot` guards, not
            // the blanking. Follow-up (product call, NOT this batch): narrow the seed to
            // `stagedByProvider` only, so a plain local value never re-seeds a row the user
            // deleted elsewhere.

            // Legacy-blob migration (see [legacyBlobCredentials]): fill only true voids. The
            // staged values ride the SEED, whose RPC is insert-if-absent (it must be — it runs
            // with the plain local snapshot on every sync, and an upserting seed would clobber
            // remote rows before every pull, defeating mergeRemote entirely). So a provider that
            // already has a row — including a blank clear-tombstone — is untouched, while a
            // provider with no row gets created carrying the legacy value; mergeRemote below
            // applies it locally like any other remote credential once a later sync pulls it.
            // Fork: never merged into localSnapshot itself — the observer's push path compares
            // against the REAL local state (handleLocalSnapshot), so a staged value must not
            // appear there or it would read as a local edit and be pushed (Codex rounds 7–9).
            // Stash keys are STORAGE keys ("debrid_torbox_api_key"), snapshot providers are ids
            // ("debrid:torbox") — translated via [legacyStorageKeyToProvider].
            // PEEK, don't consume: the stash may be these credentials' only surviving copy (the
            // legacy blob rewrite waits on us), so it must outlive a failed/cancelled seed —
            // consumed only in the success bookkeeping below (Codex round 10).
            // W4 (10.4 path (iii), r6-1): the PEEK and the seed payload built from it run in a
            // section on the pull's stamp, keyed by this scope's (account, slot); the peeked
            // revision is what the result section may remove.
            val stagedKey = stagedKeyFor(credentialScope)
            val seedSection = IdentityGate.commitBound(pullStamp, CommitKind.Publish, "credentialSeedExport") { _ ->
            val peeked = synchronized(stateLock) { legacyBlobCredentials[stagedKey] }
            val staged = peeked?.values.orEmpty()
            val stagedByProvider = staged.entries.mapNotNull { (storageKey, value) ->
                legacyStorageKeyToProvider[storageKey]?.let { it to value }
            }.toMap()
            val seedSnapshotWithLegacy = if (stagedByProvider.isEmpty()) localSnapshot else localSnapshot.copy(
                values = localSnapshot.values.map { slot ->
                    val legacy = stagedByProvider[slot.provider]
                    if (legacy != null && slot.value.isBlank()) slot.copy(value = legacy) else slot
                },
            )
            // Seed only NON-BLANK values: an uninitialized client seeding blank rows for every
            // provider would mint authoritative tombstones out of nothing — the next device with
            // real local credentials baselines from local (no push), its seed can't replace the
            // existing blank rows, and the pull then erases its credentials (Codex round 14).
            // Blanks still travel on the explicit PUSH path, so an intentional clear remains a
            // tombstone.
            val seedPayload = seedSnapshotWithLegacy.copy(
                values = seedSnapshotWithLegacy.values.filter { it.value.isNotBlank() },
            )
            SeedPlan(peeked?.revision, staged, stagedByProvider, seedPayload)
            }
            logSettingsSectionRefused("credential seed export", profileId, seedSection)
            val (peekedRevision, staged, stagedByProvider, seedPayload) =
                (seedSection as? CommitResult.Committed)?.value ?: return@withLock false
            gatePauseForTest?.invoke("afterSeedExport")
            // shouldSeedProviderCredentials gates on the payload that would actually be sent
            // (post legacy-fill, post blank-filter), not the raw local snapshot — a provider
            // already present remotely never needs re-seeding even if other local slots are blank.
            // Because the pull now precedes the seed, values the seed just created are NOT in
            // `rows` — capture them so the merge below can apply them locally this round (the
            // success bookkeeping consumes the stash, so waiting for the next pull would leave a
            // freshly migrated credential inert for a whole sync round). Only providers with NO
            // remote row qualify: a provider that has a row — including a blank tombstone — was
            // untouched by the insert-if-absent seed, and the tombstone must keep winning.
            val remoteProviders = rows.mapTo(mutableSetOf()) { it.provider.lowercase() }
            var seededByProvider = emptyMap<String, String>()
            if (seedPayload.values.isNotEmpty() && shouldSeedProviderCredentials(seedPayload, rows)) {
                if (stagedByProvider.isNotEmpty()) {
                    log.i { "Seeding ${stagedByProvider.size} legacy blob credential(s) for profile $profileId (insert-if-absent)" }
                }
                // W4 (10.4, carrying): sent under the pull's stamp; refused whole if it no longer commits.
                seedSnapshot(seedPayload, pullStamp)
                seededByProvider = seedPayload.values
                    .filter { it.provider.lowercase() !in remoteProviders }
                    .associate { it.provider to it.value }
            }
            requireCurrentScope(credentialScope)
            // Fork: the clear-when-absent predicate exempts BACKEND_UNSUPPORTED_PROVIDERS.
            // Upstream 1854dfc3 blanks any provider the server did not return; AllDebrid is
            // filtered out of every outbound payload (see [credentialParams]), so it can NEVER
            // have a remote row and upstream's rule would erase the key on every single pull.
            val remoteSnapshot = localSnapshot.mergeRemote(rows) { it !in BACKEND_UNSUPPORTED_PROVIDERS }
            // Staged credentials for BACKEND_UNSUPPORTED_PROVIDERS never ride the seed (filtered
            // from every outbound payload), so no provider row exists for the pull to return —
            // yet the success bookkeeping below consumes the stash and sanitizes the legacy blob,
            // which held the only copy. Apply them LOCALLY instead, folded into the snapshot
            // `applySnapshot` writes (so the write happens under `isApplyingRemote` and the
            // baselines below include the value — no spurious follow-up push). Void-fill only,
            // mirroring the seed's insert-if-absent semantics: a real local credential wins over
            // a staged legacy one (Codex review, 2026-08-08 device-pass session).
            val unsupportedStaged = stagedByProvider.filterKeys { it in BACKEND_UNSUPPORTED_PROVIDERS }
            // Both maps void-fill only: just-seeded values (rows pulled pre-seed can't contain
            // them) and unsupported-provider staged values (no row will ever exist). Unsupported
            // wins on overlap — its value never rode the seed, so the stash is its only copy.
            val voidFill = seededByProvider + unsupportedStaged
            val mergedSnapshot = if (voidFill.isEmpty()) remoteSnapshot else remoteSnapshot.copy(
                values = remoteSnapshot.values.map { slot ->
                    val fill = voidFill[slot.provider]
                    if (!fill.isNullOrBlank() && slot.value.isBlank()) slot.copy(value = fill) else slot
                },
            )
            // Fork: replay credential edits whose observer push failed (see [pendingEdits]), and
            // protect edits the user made WHILE this pull was in flight.
            //
            // `localSnapshot` was captured BEFORE the pull suspended, so it is stale by the time
            // the rows come back: the user can change a credential in Settings across those
            // round-trips (the repositories write through immediately, while the observer's push
            // is debounced and then blocks on `syncMutex`, which this pull holds). Re-read the
            // live state here and reconcile against BOTH snapshots:
            //   * a provider with a HELD pending edit takes the value this device holds RIGHT NOW,
            //     not the one recorded at failure time — the map marks which providers have an
            //     unpushed local opinion, and the recorded value can be stale (the user edits the
            //     same provider again through a path that does not push; the observer's apply and
            //     profile guards all return early). Reasserting the live value keeps "the local
            //     edit wins" true without ever writing a value the user has already replaced.
            //   * a provider whose value CHANGED DURING THE PULL joins the replay for this round:
            //     the live local value wins over the row the pull returned, and is pushed on its
            //     own. Without this, `applySnapshot` writes the server's value (or a held edit's)
            //     over a change seconds old, the baselines make it permanent, and the observer
            //     emission still queued for it fails its own current-snapshot guard — the edit is
            //     gone with nothing left to retry it.
            // Deliberately coarse: "differs from the pre-pull snapshot" is the whole test, no
            // per-field revisions. The overlay covers BACKEND_UNSUPPORTED_PROVIDERS too (their
            // slot must keep the live local value); the push set below cannot carry them.
            requireCurrentScope(credentialScope)
            // W4 (10.4 path (iv), section 1): the post-pull read, the overlay, every setter and the
            // apply-time bookkeeping run in ONE section on the pull's stamp (every setter under
            // applySnapshot is synchronous). Review C2 r5, part B, finding 1: in place on the caller,
            // with a debug check against the main dispatcher (commitSettingsApplyInPlace).
            val applySection = commitSettingsApplyInPlace(pullStamp, "credentialPullApply") { _ ->
            applyEnteredForTest?.invoke("credentialPullApply")
            // Fork: runCatching — a profile switch racing the guard above can still slip past it
            // before currentSnapshot()'s own `check` runs; surface that as a cancellation (like
            // every other post-pull guard here) instead of letting SyncManager.runStep treat a
            // mid-pull profile switch as a failed step.
            val postPullSnapshot = runCatching { currentSnapshot(profileId) }
                .getOrElse { throw CancellationException("Provider credential sync target changed") }
            val localByProvider = postPullSnapshot.values.associate { it.provider to it.value }
            val concurrentEdits = postPullSnapshot.providersDifferingFrom(localSnapshot)
            // W4 (review C2 r4, part A, finding 2): the held providers this apply retired as undos.
            var undone = emptySet<String>()
            if (IdentityGate.barrierMode) {
                // W4 (10.4, r7-2): undo before overlay — the base's undo rule (handleLocalSnapshot),
                // per held provider: one whose live value is back at the believed-server baseline
                // owes nothing, so its debt is retired here and it is not overlaid (a pull that runs
                // ahead of the observer never replays an undone edit over a moved server).
                synchronized(stateLock) {
                    val held = pendingEdits[credentialScope]
                    val baselineByProvider = baselineSnapshots[credentialScope]?.values?.associate { it.provider to it.value }
                    if (held != null && baselineByProvider != null) {
                        undone = held.keys.filter { provider ->
                            val live = localByProvider[provider]
                            live != null && baselineByProvider[provider] == live
                        }.toSet()
                        undone.forEach { provider -> held.remove(provider) }
                        if (held.isEmpty()) pendingEdits.remove(credentialScope)
                    }
                }
            }
            val heldProviders = synchronized(stateLock) { pendingEdits[credentialScope]?.keys?.toSet() }.orEmpty()
            // W4 (review C2 r4, part A, finding 2), barrier mode: a provider retired as an undo is not
            // overlaid or replayed, even when the undo happened during this pull (and so also reads
            // as a concurrent edit): the server's value applies. Base mode: `undone` is empty.
            val overlay = (heldProviders + concurrentEdits - undone)
                .mapNotNull { provider -> localByProvider[provider]?.let { provider to it } }
                .toMap()
            val finalSnapshot = mergedSnapshot.overlayingPendingEdits(overlay)
            // Never let an unsupported provider into the push set: it has no remote row to
            // reconcile against and its slot is already exempt from blanking.
            val pending = overlay.filterKeys { it !in BACKEND_UNSUPPORTED_PROVIDERS }
            // An entry the server already agrees with is settled, whatever made it so (our push
            // did land and only the response was lost, or another device wrote the same value) —
            // retire it instead of spending a round-trip on it.
            val mergedByProvider = mergedSnapshot.values.associate { it.provider to it.value }
            val settledPending = pending.filter { (provider, value) -> mergedByProvider[provider] == value }
            val outstandingPending = pending - settledPending.keys
            // Against the POST-pull local state: the overlay re-asserts values the repositories
            // already hold, so comparing with the pre-pull snapshot would report an apply (and
            // run a no-op write burst under `isApplyingRemote`) for a pull that changed nothing.
            val applied = finalSnapshot != postPullSnapshot
            if (applied) {
                isApplyingRemote = true
                try {
                    applySnapshot(finalSnapshot, credentialScope)
                } finally {
                    isApplyingRemote = false
                }
            }
            if (IdentityGate.barrierMode) {
                // W4 (10.4 path (iv), r6-2, r7-1): the apply-time bookkeeping. Until the replay
                // reports success the baseline is what the server is believed to hold (the server's
                // value for every outstanding provider); settled debt is retired; and EVERY
                // outstanding edit, including one first found during this pull, is recorded as debt
                // at the value about to be replayed, so a cancellation before the replay completes
                // leaves it owed. The result section below then does the base's bookkeeping.
                synchronized(stateLock) {
                    observedSnapshots[observedKeyFor(credentialScope)] = finalSnapshot
                    baselineSnapshots[credentialScope] =
                        finalSnapshot.replacingValues(from = mergedSnapshot, providers = outstandingPending.keys)
                    val scoped = pendingEdits.getOrPut(credentialScope) { mutableMapOf() }
                    settledPending.keys.forEach { provider -> scoped.remove(provider) }
                    outstandingPending.forEach { (provider, value) -> scoped[provider] = value }
                    if (scoped.isEmpty()) pendingEdits.remove(credentialScope)
                }
            }
            PulledApply(finalSnapshot, overlay, settledPending, outstandingPending, applied, concurrentEdits)
            }
            logSettingsSectionRefused("credential pull apply", profileId, applySection)
            val (finalSnapshot, overlay, settledPending, outstandingPending, applied, concurrentEdits) =
                (applySection as? CommitResult.Committed)?.value ?: return@withLock false
            requireCurrentScope(credentialScope)
            // Push ONLY the pending providers — upstream 1854dfc3's whole point is that a
            // reconnecting device must not rewrite rows it has no fresh opinion about. A failure
            // here is not fatal to the pull: keep the entry and retry on the next sync.
            // Fork: `restrictedTo` assumes `sync_push_provider_credentials` UPSERTS the rows it is
            // given per provider and leaves omitted providers untouched — i.e. that a partial
            // payload is a partial write, not a replace-all. That is the contract the fork infers
            // from the RPC's design (the seed RPC is its insert-if-absent sibling, and the pull is
            // row-wise); there is no contract test for it here, and no schema to check from this
            // repo. If the RPC ever deletes omitted rows, this replay becomes a credential wipe —
            // verify against the backend before widening the payload rules.
            var failedReplay = emptySet<String>()
            if (outstandingPending.isNotEmpty()) {
                try {
                    // W4 (10.4, carrying): `finalSnapshot` from the apply section, sent under the
                    // pull's stamp; not classified (the base does not report a replay failure).
                    pushSnapshot(finalSnapshot.restrictedTo(outstandingPending.keys), pullStamp, classify = false, point = "replay")
                    log.i { "Replayed ${outstandingPending.size} pending credential edit(s) for profile $profileId" }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    failedReplay = outstandingPending.keys
                    log.e(error) { "Failed to replay pending credential edits for profile $profileId" }
                }
            }
            requireCurrentScope(credentialScope)
            // Fork: the baseline is what the SERVER is believed to hold, and a failed replay means
            // that is NOT what was just applied locally. Baselining the local value there buries
            // the edit: the observer diffs against the baseline, so a later B -> C -> B matches it,
            // returns without pushing (dropping the held entries on the way), and the next pull
            // restores the server's A. Pin the failed providers to the value the pull returned
            // instead — `observedSnapshots` still records what the repositories actually hold.
            // W4 (10.4 path (iv), section 2): this bookkeeping, moved whole, is the replay's result
            // section on the pull's stamp; refused, nothing is recorded and section 1's state stands.
            val resultSection = IdentityGate.commitBound(pullStamp, CommitKind.LocalWrite, "credentialPullResult") { _ ->
            val baselineSnapshot = finalSnapshot.replacingValues(from = mergedSnapshot, providers = failedReplay)
            synchronized(stateLock) {
                observedSnapshots[observedKeyFor(credentialScope)] = finalSnapshot
                baselineSnapshots[credentialScope] = baselineSnapshot
                // Everything considered this round is cleared and then the failures are re-held,
                // at the value that was actually attempted — including an edit that only appeared
                // during this pull, which has no other way back to the server. Nothing can have
                // touched the map since it was read above: every writer holds `syncMutex`. Dropped
                // entirely when empty, so a scope that never fails does not accumulate a husk. A
                // provider filtered out as BACKEND_UNSUPPORTED is deliberately left: it should
                // never have been recorded, and dropping it here would hide that.
                val scoped = pendingEdits.getOrPut(credentialScope) { mutableMapOf() }
                (settledPending.keys + outstandingPending.keys).forEach { provider -> scoped.remove(provider) }
                failedReplay.forEach { provider -> overlay[provider]?.let { scoped[provider] = it } }
                if (scoped.isEmpty()) pendingEdits.remove(credentialScope)
                // Migration round-trip succeeded (seed-if-missing + pull, unsupported providers
                // applied locally above) — every staged value now lives in a provider row
                // (whether just seeded or already present remotely) or the local store, so the
                // stash can go and the legacy blob may be sanitized.
                // W4 (10.4 path (iii)): barrier mode removes only the peeked revision (a re-stage
                // during this pull survives, and the sanitise waits for the pull that migrates it);
                // base mode removes the slot's entry as before.
                if (!IdentityGate.barrierMode) {
                    legacyBlobCredentials.remove(stagedKey)
                    staged.isNotEmpty()
                } else if (peekedRevision != null && legacyBlobCredentials[stagedKey]?.revision == peekedRevision) {
                    legacyBlobCredentials.remove(stagedKey)
                    staged.isNotEmpty()
                } else {
                    false
                }
            }
            }
            logSettingsSectionRefused("credential pull result", profileId, resultSection)
            val sanitise = (resultSection as? CommitResult.Committed)?.value ?: return@withLock false
            if (sanitise) {
                gatePauseForTest?.invoke("beforeSanitise")
                // W4 (10.4, carrying): authorised by this pull's migration, so it runs under the
                // credential pull's stamp and is refused whole if that no longer commits.
                ProfileSettingsSync.rewriteLegacyBlobSanitized(profileId, pullStamp)
            }
            log.d {
                "Synchronized ${finalSnapshot.values.size} credentials for profile $profileId " +
                    "applied=$applied pendingReplayed=${outstandingPending.size - failedReplay.size} " +
                    "pendingHeld=${failedReplay.size} concurrentEdits=${concurrentEdits.size}"
            }
            applied
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // W4 (10.3, revision 36): a failed seed is reported against the session that sent it
            // (its captured ticket and classified kind); a refused capture reports nothing; any
            // other failure (the pull's own) keeps the base's ticket.
            reportSessionFailure(ticket, error, "Provider credential sync")
            log.e(error) { "Provider credential sync failed for profile $profileId" }
            throw error
        }
    }

    /** W4 (10.4 path (iv)): what the pull's apply section hands to the replay and the result section. */
    private data class PulledApply(
        val finalSnapshot: ProviderCredentialSnapshot,
        val overlay: Map<String, String>,
        val settledPending: Map<String, String>,
        val outstandingPending: Map<String, String>,
        val applied: Boolean,
        val concurrentEdits: Set<String>,
    )

    /** W4 (10.4 path (iii)): what the seed section peeked and built. */
    private data class SeedPlan(
        val peekedRevision: Long?,
        val staged: Map<String, String>,
        val stagedByProvider: Map<String, String>,
        val seedPayload: ProviderCredentialSnapshot,
    )

    private suspend fun seedSnapshot(snapshot: ProviderCredentialSnapshot, stamp: WorkStamp) {
        sendCredentials(stamp, SessionRpc.SeedProviderCredentials, credentialParams(snapshot), snapshot.profileId, classify = true, point = "seed") {
            remote.seed(it)
        }
    }

    private suspend fun pushSnapshot(snapshot: ProviderCredentialSnapshot, stamp: WorkStamp, classify: Boolean, point: String) {
        sendCredentials(stamp, SessionRpc.PushProviderCredentials, credentialParams(snapshot), snapshot.profileId, classify, point) {
            remote.push(it)
        }
        log.d { "Pushed ${snapshot.values.size} credentials for profile ${snapshot.profileId}" }
    }

    /**
     * W4 (10.4): one credential write on [stamp]. Base mode: [library] (today's library call, its
     * thrown error unchanged). Barrier mode: the session captured for [stamp] (`capture` + `post`),
     * [classify] keeping a failed response's error for [sessionErrorKindOf]; a refused capture or an
     * undelivered send throws [CredentialSendFailed], so the call site's failure handling is today's.
     */
    private suspend fun sendCredentials(
        stamp: WorkStamp,
        rpc: SessionRpc,
        params: JsonObject,
        slot: Int,
        classify: Boolean,
        point: String,
        library: suspend (JsonObject) -> Unit,
    ) {
        if (!IdentityGate.barrierMode) {
            library(params)
            return
        }
        gatePauseForTest?.invoke("beforeCapture:$point")
        val capture = sessionRpc.capture(stamp.token) ?: run {
            log.i { "[SettingsSync] credential $point refused slot=$slot reason=capture" }
            throw CredentialSendFailed(ticket = null, kind = null)
        }
        val outcome = sessionRpc.post(capture, rpc, params, label = "slot=$slot", classifyErrors = classify)
        if (outcome !is PushOutcome.Delivered) {
            val kind = if (classify) sessionErrorKindOf(outcome) ?: SessionErrorKind.Other else null
            throw CredentialSendFailed(ticket = capture.ticket, kind = kind)
        }
    }

    /**
     * The base's `AuthRepository.reportSessionError(ticket, error, source)` for [error], except a
     * bound send's failure (W4, 10.3): reported with its captured ticket and classified kind, and
     * not at all for a refused capture or an unclassified send.
     */
    private suspend fun reportSessionFailure(baseTicket: AuthTicket, error: Throwable, source: String) {
        if (error is CredentialSendFailed) {
            val ticket = error.ticket ?: return
            val kind = error.kind ?: return
            reportSessionErrorForTest?.let { return it(ticket, kind, source) }
            AuthRepository.reportSessionError(ticket, kind, source)
            return
        }
        reportSessionErrorForTest?.let { return it(baseTicket, error.sessionErrorKind(), source) }
        AuthRepository.reportSessionError(baseTicket, error, source)
    }

    private suspend fun pullRows(profileId: Int): List<SupabaseProviderCredential> = remote.pullRows(profileId)

    private fun credentialParams(snapshot: ProviderCredentialSnapshot) = buildJsonObject {
        put("p_profile_id", snapshot.profileId)
        put("p_credentials", buildJsonArray {
            snapshot.values.forEach { credential ->
                if (credential.provider in BACKEND_UNSUPPORTED_PROVIDERS) return@forEach
                add(buildJsonObject {
                    put("provider", credential.provider)
                    put("credential_json", credential.credentialJson())
                })
            }
        })
        putSyncOriginClientId()
    }

    private fun observeCredentialSnapshots() = combine(
        ProfileRepository.state,
        DebridSettingsRepository.uiState,
        TmdbSettingsRepository.uiState,
        MdbListSettingsRepository.uiState,
        PlayerSettingsRepository.uiState,
    ) { _, debrid, tmdb, mdbList, player ->
        buildSnapshot(
            profileId = settingsSyncActiveSlot(),
            debrid = debrid,
            tmdb = tmdb,
            mdbList = mdbList,
            player = player,
        )
    }

    private fun currentSnapshot(profileId: Int): ProviderCredentialSnapshot {
        check(settingsSyncActiveSlot() == profileId)
        val snapshot = buildSnapshot(
            profileId = profileId,
            debrid = DebridSettingsRepository.snapshot(),
            tmdb = TmdbSettingsRepository.snapshot(),
            mdbList = MdbListSettingsRepository.snapshot(),
            player = PlayerSettingsRepository.uiState.value,
        )
        check(settingsSyncActiveSlot() == profileId)
        return snapshot
    }

    internal fun buildSnapshot(
        profileId: Int,
        debrid: DebridSettings,
        tmdb: TmdbSettings,
        mdbList: MdbListSettings,
        player: PlayerSettingsUiState,
    ): ProviderCredentialSnapshot = ProviderCredentialSnapshot(
        profileId = profileId,
        values = buildList {
            DebridProviders.all().forEach { provider ->
                add(
                    ProviderCredentialValue(
                        provider = ProviderCredentialIds.debrid(provider.id),
                        field = PROVIDER_API_KEY_FIELD,
                        value = debrid.apiKeyFor(provider.id).trim(),
                    ),
                )
            }
            // The personal override only — a blank slot means "use the bundled key" and syncs as
            // a clear tombstone, never as the bundled key itself.
            add(ProviderCredentialValue(ProviderCredentialIds.TMDB, PROVIDER_API_KEY_FIELD, tmdb.apiKey.trim()))
            add(ProviderCredentialValue(ProviderCredentialIds.MDBLIST, PROVIDER_API_KEY_FIELD, mdbList.apiKey.trim()))
            add(
                ProviderCredentialValue(
                    ProviderCredentialIds.ANIMESKIP,
                    PROVIDER_CLIENT_ID_FIELD,
                    player.animeSkipClientId.trim(),
                ),
            )
            add(
                ProviderCredentialValue(
                    ProviderCredentialIds.INTRODB,
                    PROVIDER_API_KEY_FIELD,
                    player.introDbApiKey.trim(),
                ),
            )
        },
    )

    // W4 (10.4 path (iv)): not `suspend` — every setter below is synchronous, and the call runs
    // inside the pull's apply section.
    private fun applySnapshot(
        snapshot: ProviderCredentialSnapshot,
        expectedScope: ProviderCredentialScope,
    ) {
        snapshot.values.forEach { credential ->
            requireCurrentScope(expectedScope)
            when {
                credential.provider.startsWith("debrid:") -> {
                    DebridSettingsRepository.setProviderApiKey(
                        credential.provider.substringAfter("debrid:"),
                        credential.value,
                    )
                }
                credential.provider == ProviderCredentialIds.TMDB -> {
                    TmdbSettingsRepository.setApiKey(credential.value)
                }
                credential.provider == ProviderCredentialIds.MDBLIST -> {
                    MdbListSettingsRepository.setApiKey(credential.value)
                }
                credential.provider == ProviderCredentialIds.ANIMESKIP -> {
                    PlayerSettingsRepository.setAnimeSkipClientId(credential.value)
                }
                credential.provider == ProviderCredentialIds.INTRODB -> {
                    PlayerSettingsRepository.setIntroDbApiKey(credential.value)
                }
            }
        }
    }

    private suspend fun handleLocalSnapshot(snapshot: ProviderCredentialSnapshot) {
        if (isApplyingRemote) return
        syncMutex.withLock {
            gatePauseForTest?.invoke("observerBeforeStamp")
            // W4 (10.4 path (iv)): stamped at its section's entry; the snapshot is rebuilt and
            // compared, and the bookkeeping read and written, inside that section, which must name
            // the scope it books for (barrier mode). The push carries what the section built, so it
            // keeps this stamp (10.4's exception) for its capture, send and result.
            val stamp = IdentityGate.stamp() ?: run {
                log.i { "[SettingsSync] credential push refused slot=${snapshot.profileId} reason=notOpen" }
                return@withLock
            }
            val built = IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "credentialObserverBuild") { _ ->
            // Upstream 1854dfc3: the debounced emission may have been produced under a profile
            // that is no longer active, or superseded by a newer local state while it waited on
            // this mutex — pushing either would write stale values over good remote rows.
            if (settingsSyncActiveSlot() != snapshot.profileId) return@commitBound null
            // Fork: runCatching — currentSnapshot() `check`s the active profile, and a switch
            // racing the line above would otherwise throw out of the collector and kill
            // observeJob for the rest of the session (upstream lets it throw).
            val current = runCatching { currentSnapshot(snapshot.profileId) }.getOrNull() ?: return@commitBound null
            if (snapshot != current) return@commitBound null
            // W4: barrier mode reads the scope before the observed snapshot is booked under it
            // (keyed by (account, slot)). Base mode (review C2 r4, part A, finding 1): booked by slot
            // and then the scope read, exactly as the base did, so an observation made with no
            // scope still makes the first edit after sign-in an edit.
            val (credentialScope, previous) = if (IdentityGate.barrierMode) {
                val scoped = currentScope(snapshot.profileId) ?: return@commitBound null
                if (!stampNames(stamp, scoped)) return@commitBound null
                scoped to synchronized(stateLock) { observedSnapshots.put(observedKeyFor(scoped), snapshot) }
            } else {
                val booked = synchronized(stateLock) { observedSnapshots.put(ObservedKey(null, snapshot.profileId), snapshot) }
                (currentScope(snapshot.profileId) ?: return@commitBound null) to booked
            }
            if (previous == null) {
                synchronized(stateLock) {
                    if (credentialScope !in baselineSnapshots) {
                        baselineSnapshots[credentialScope] = snapshot
                    }
                }
                return@commitBound null
            }
            // Compare only what a push can carry: BACKEND_UNSUPPORTED_PROVIDERS are device-local
            // by construction, so an edit touching ONLY them must not trigger a push — under
            // upstream's push-before-pull, a stale device pushing its whole (unchanged-remote)
            // snapshot over newer remote keys is exactly the overwrite race, widened to fire off
            // a credential that never even syncs (Codex round 2, 2026-08-08 device-pass session).
            if (previous.syncableSubset() == snapshot.syncableSubset()) return@commitBound null
            val baseline = synchronized(stateLock) {
                baselineSnapshots.getOrPut(credentialScope) { previous }
            }
            if (baseline.syncableSubset() == snapshot.syncableSubset()) {
                // Fork: local is back at the state the server is believed to hold (a failed edit
                // undone by hand, say), so nothing is owed — drop any held edits for this scope
                // before they get replayed over the value the user just restored.
                synchronized(stateLock) { pendingEdits.remove(credentialScope) }
                return@commitBound null
            }
            // W4 (review C2 r2 finding 2), barrier mode: the changed providers are held as this
            // scope's debt BEFORE the send, in this section, so a failure reported after a switch
            // (whose failure section is refused) still leaves the edit owed to its (account, slot).
            val recorded = if (IdentityGate.barrierMode) observerEdits(snapshot, baseline) else emptyMap()
            if (recorded.isNotEmpty()) {
                synchronized(stateLock) { pendingEdits.getOrPut(credentialScope) { mutableMapOf() }.putAll(recorded) }
            }
            ObserverBuild(credentialScope, baseline, recorded, synchronized(stateLock) { accountGeneration })
            }
            logSettingsSectionRefused("credential observer build", snapshot.profileId, built)
            val (credentialScope, baseline, recorded, generation) = (built as? CommitResult.Committed)?.value ?: return@withLock

            val ticket = AuthRepository.sessionTicket()
            try {
                pushSnapshot(snapshot, stamp, classify = true, point = "observer")
                gatePauseForTest?.invoke("observerBeforeResult")
                val result = IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "credentialObserverResult") { _ ->
                synchronized(stateLock) {
                    // Fork: this push carried the WHOLE snapshot, so every edit remembered for
                    // this scope is now on the server — a stale entry left here would later be
                    // overlaid over (and pushed back on top of) a newer value.
                    applyObserverSendLocked(credentialScope, ObserverSendOutcome.Committed, snapshot, emptyMap(), generation)
                }
                }
                logSettingsSectionRefused("credential observer result", snapshot.profileId, result)
                if (result !is CommitResult.Committed && recorded.isNotEmpty()) {
                    // W4 (review C2 r2 finding 2, r3): the send was confirmed, so the debt recorded
                    // for it is settled and the server's value baselined, though the result section
                    // was refused — for its own scope, only if no account wipe ran since.
                    synchronized(stateLock) {
                        applyObserverSendLocked(credentialScope, ObserverSendOutcome.DeliveredResultRefused, snapshot, recorded, generation)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // Upstream 1854dfc3: a failed push is NOT remembered as a whole-snapshot retry —
                // that re-push was exactly the stale-device overwrite the commit closes.
                // Fork: remember the CHANGED PROVIDERS only (see [pendingEdits]). Upstream's
                // trade — the edit rides the next local change or is lost to the next pull — is
                // a regression the fork does not take; replaying one provider is not the
                // whole-snapshot push upstream removed.
                // W4 (10.4 path (iv)): the failure bookkeeping, moved whole, in a section on the
                // push's stamp (refused: nothing held, as no identity of this push is current).
                val failed = IdentityGate.commitBound(stamp, CommitKind.LocalWrite, "credentialObserverFailed") { _ ->
                val edits = observerEdits(snapshot, baseline)
                if (edits.isNotEmpty()) {
                    synchronized(stateLock) {
                        applyObserverSendLocked(credentialScope, ObserverSendOutcome.NotDelivered, snapshot, edits, generation)
                    }
                }
                edits.size
                }
                logSettingsSectionRefused("credential observer failure", snapshot.profileId, failed)
                // W4 (10.3, revision 36): the captured session's ticket and classified kind (a
                // refused capture reports nothing); base mode, the base's ticket and error.
                reportSessionFailure(ticket, error, "Provider credential push")
                log.e(error) {
                    "Failed to push provider credentials for profile ${snapshot.profileId} " +
                        "— ${(failed as? CommitResult.Committed)?.value ?: 0} edit(s) held for the next sync"
                }
            }
        }
    }

    private data class ObserverBuild(
        val scope: ProviderCredentialScope,
        val baseline: ProviderCredentialSnapshot,
        val recorded: Map<String, String>,
        val generation: Long,
    )

    /**
     * Under [stateLock]: what a completed observer send of [sent] does to [scope]'s (baseline,
     * pending), decided by [observerSendBookkeeping]. A confirmed delivery whose result section was
     * refused writes nothing if an account wipe ran since the send's build section ([generation]):
     * every entry is keyed by its (account, slot), so the scope alone keeps another account's or
     * slot's state out of reach, and the wipe is the only thing besides this sync's own sections
     * (all under syncMutex, which this send holds) that removes the scope's entries.
     */
    private fun applyObserverSendLocked(
        scope: ProviderCredentialScope,
        outcome: ObserverSendOutcome,
        sent: ProviderCredentialSnapshot,
        edits: Map<String, String>,
        generation: Long,
    ) {
        if (outcome == ObserverSendOutcome.DeliveredResultRefused && generation != accountGeneration) return
        val next = observerSendBookkeeping(
            outcome = outcome,
            sent = sent,
            edits = edits,
            before = ObserverScopeBookkeeping(baselineSnapshots[scope], pendingEdits[scope].orEmpty()),
            observed = observedSnapshots[observedKeyFor(scope)],
            syncable = { it !in BACKEND_UNSUPPORTED_PROVIDERS },
        )
        next.baseline?.let { baselineSnapshots[scope] = it }
        if (next.pending.isEmpty()) pendingEdits.remove(scope) else pendingEdits[scope] = next.pending.toMutableMap()
    }

    /** The providers [snapshot] changed against [baseline] that a push can carry, provider id → value. */
    private fun observerEdits(snapshot: ProviderCredentialSnapshot, baseline: ProviderCredentialSnapshot): Map<String, String> {
        val baselineByProvider = baseline.values.associate { it.provider to it.value }
        return snapshot.values
            .filter { it.provider !in BACKEND_UNSUPPORTED_PROVIDERS }
            .filter { baselineByProvider[it.provider] != it.value }
            .associate { it.provider to it.value }
    }

    /**
     * The snapshot minus [BACKEND_UNSUPPORTED_PROVIDERS] — i.e. exactly what a push/seed payload
     * can carry after [credentialParams] filtering. Dirty/baseline comparisons use this so a
     * device-local-only edit never fires a network push; the STORED snapshots keep the full value
     * list (the local-only credential still participates in apply/merge bookkeeping).
     */
    private fun ProviderCredentialSnapshot.syncableSubset(): ProviderCredentialSnapshot =
        copy(values = values.filter { it.provider !in BACKEND_UNSUPPORTED_PROVIDERS })

    private fun currentScope(profileId: Int): ProviderCredentialScope? {
        val state = settingsSyncAuthState() as? AuthState.Authenticated ?: return null
        if (state.isAnonymous || settingsSyncActiveSlot() != profileId) return null
        return ProviderCredentialScope(state.userId, profileId)
    }

    private fun requireCurrentScope(expected: ProviderCredentialScope) {
        if (currentScope(expected.profileId) != expected) {
            throw CancellationException("Provider credential sync target changed")
        }
    }

    /**
     * W4 test view (never called in production): every bookkeeping entry, keyed "<account>/<slot>",
     * with the MDBList value (the credential the identity tests edit) or the staged storage keys
     * and revision; sorted. Fake values only ever reach it.
     */
    internal fun bookkeepingForTest(): List<String> = synchronized(stateLock) {
        fun mdbList(snapshot: ProviderCredentialSnapshot) =
            snapshot.values.firstOrNull { it.provider == ProviderCredentialIds.MDBLIST }?.value
        buildList {
            observedSnapshots.forEach { (key, snapshot) -> add("observed ${key.userId}/${key.profileId}=${mdbList(snapshot)}") }
            baselineSnapshots.forEach { (scope, snapshot) -> add("baseline ${scope.userId}/${scope.profileId}=${mdbList(snapshot)}") }
            pendingEdits.forEach { (scope, edits) -> add("pending ${scope.userId}/${scope.profileId}=${edits.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }}") }
            legacyBlobCredentials.forEach { (key, entry) -> add("staged ${key.userId}/${key.profileId}=${entry.values.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }}") }
        }.sorted()
    }

    private fun ensureRepositoriesLoaded() {
        repositoriesLoadForTest?.invoke()
        DebridSettingsRepository.ensureLoaded()
        TmdbSettingsRepository.ensureLoaded()
        MdbListSettingsRepository.ensureLoaded()
        PlayerSettingsRepository.ensureLoaded()
    }
}

/** W4 (review C2 r3): how an observer credential send completed. */
internal enum class ObserverSendOutcome { Committed, DeliveredResultRefused, NotDelivered }

/** One scope's believed-server baseline and its held edits (provider id → value). */
internal data class ObserverScopeBookkeeping(
    val baseline: ProviderCredentialSnapshot?,
    val pending: Map<String, String>,
)

/**
 * W4 (review C2 r3): what a completed observer send of [sent] does to its scope's bookkeeping.
 *  - [ObserverSendOutcome.Committed] (the base's success): the baseline is [sent], nothing is held.
 *  - [ObserverSendOutcome.NotDelivered] (the base's failure): [edits] are held, the baseline stays.
 *  - [ObserverSendOutcome.DeliveredResultRefused]: the send carried every [syncable] provider of
 *    [sent] (review C2 r4, part A, finding 3), so the server holds all of them and each is
 *    baselined at its sent value. Per carried provider: the local value [observed] for the scope
 *    still equals the sent one (or is unknown) → ANY held entry for it is retired, this send's or an
 *    older one (review C2 r5, part A, finding 1: the server now holds the local value, as at the
 *    base, where a successful whole-snapshot send cleared every debt); it differs (edited again, or
 *    undone, since) → that local value is held as debt (an edit against what the server now holds).
 *    [edits] no longer decides anything here; it is kept for the other outcomes.
 */
internal fun observerSendBookkeeping(
    outcome: ObserverSendOutcome,
    sent: ProviderCredentialSnapshot,
    edits: Map<String, String>,
    before: ObserverScopeBookkeeping,
    observed: ProviderCredentialSnapshot?,
    syncable: (String) -> Boolean = { true },
): ObserverScopeBookkeeping = when (outcome) {
    ObserverSendOutcome.Committed -> ObserverScopeBookkeeping(sent, emptyMap())
    ObserverSendOutcome.NotDelivered -> before.copy(pending = before.pending + edits)
    ObserverSendOutcome.DeliveredResultRefused -> {
        val local = observed?.values?.associate { it.provider to it.value }.orEmpty()
        val pending = before.pending.toMutableMap()
        val carried = sent.values.filter { syncable(it.provider) }.associate { it.provider to it.value }
        carried.forEach { (provider, value) ->
            val now = local[provider]
            if (now == null || now == value) {
                pending.remove(provider)
            } else {
                pending[provider] = now
            }
        }
        ObserverScopeBookkeeping((before.baseline ?: sent).replacingValues(from = sent, providers = carried.keys), pending)
    }
}
