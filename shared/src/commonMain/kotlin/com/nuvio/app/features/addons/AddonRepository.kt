package com.nuvio.app.features.addons

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthState
import com.nuvio.app.core.auth.PushCapture
import com.nuvio.app.core.auth.PushOutcome
import com.nuvio.app.core.auth.SessionBoundRpc
import com.nuvio.app.core.coroutines.uncaughtCoroutineLogger
import com.nuvio.app.core.i18n.StringKey
import com.nuvio.app.core.i18n.resourceString
import com.nuvio.app.core.identity.IdentityToken
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.network.urlIdentityKey
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Order
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
private data class AddonRow(
    val url: String,
    val name: String? = null,
    val enabled: Boolean = true,
    @SerialName("sort_order") val sortOrder: Int = 0,
)

/*
 * Fork (scope identity W3a, rule H; docs/batch-scope-identity-spec.md 9.2): the add-on list has
 * ONE owner, [AddonListOwner], whose decisions are the pure [AddonListModel]. This object keeps its
 * public API (upstream-shared, called by composeApp and the tvOS app) and maps every entry onto the
 * owner: `initialize` → Serve, `onProfileChanged` / `clearLocalState` → Reset, `pullFromServer` →
 * BeginPull, each edit → one Edit whose result is mapped onto its existing return value. Manifest
 * refreshes write only the [AddonRefreshBook]; the published [uiState] is the composition of the
 * owner's snapshot and the book (9.2.5).
 */
object AddonRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + uncaughtCoroutineLogger("AddonRepository"))
    private val log = Logger.withTag("AddonRepository")
    private val _uiState = MutableStateFlow(AddonsUiState())
    val uiState: StateFlow<AddonsUiState> = _uiState.asStateFlow()

    /** `refreshJobsLock` and everything a refresh writes (9.2.5). */
    private val book = AddonRefreshBook()

    private object Ports : AddonOwnerPorts {
        override val scope: CoroutineScope get() = AddonRepository.scope
        override fun context(): AddonProfileContext = AddonProfileProvider.context
        override fun loadStored(slot: Int, rowId: String?): List<AddonEntry> {
            when (AddonSlotStamp.read(AddonStorage.loadListOwnerRow(slot), rowId)) {
                AddonSlotStamp.Read.Foreign -> {
                    log.i { "[AddonOwner] stored list of slot=$slot belongs to another profile row; read as empty" }
                    return emptyList()
                }
                AddonSlotStamp.Read.Adopt -> AddonStorage.saveListOwnerRow(slot, rowId!!)
                AddonSlotStamp.Read.Own -> Unit
            }
            val enabledByUrl = AddonStorage.loadAddonEnabledStates(slot).mapKeys { (url, _) -> ensureManifestSuffix(url) }
            return dedupeManifestUrls(AddonStorage.loadInstalledAddonUrls(slot)).map { url ->
                AddonEntry(manifestUrl = url, enabled = enabledByUrl[url] ?: true)
            }
        }
        override fun persist(slot: Int, list: List<AddonEntry>, rowId: String?) {
            AddonStorage.saveInstalledAddonUrls(slot, dedupeManifestUrls(list.map { it.manifestUrl }))
            AddonStorage.saveAddonEnabledStates(slot, list.associate { it.manifestUrl to it.enabled })
            rowId?.let { AddonStorage.saveListOwnerRow(slot, it) }
        }
        override fun eraseStored(slot: Int) = AddonStorage.eraseSlot(slot)
        override suspend fun fetch(slot: Int): PullData = fetchServerRows(slot)
        override suspend fun capture(token: IdentityToken): PushCapture? = SessionBoundRpc.Default.capture(token)
        override suspend fun post(capture: PushCapture, slot: Int, items: List<AddonPushItem>): PushOutcome =
            SessionBoundRpc.Default.post(capture, slot, items)
        override fun startRefresh(url: String) = refreshAddon(url)
    }

    /** Rule H's owner (9.2.3). Internal: the stream accessor and the settle wait read it (9.2.6). */
    internal val owner = AddonListOwner(Ports, book, _uiState)

    /** Derived (9.2.5): hydration ≠ None, published in the same section as the list. */
    val initializedState: StateFlow<Boolean> = owner.initializedState

    /**
     * Derived (9.2.5): a server pull has settled (applied, found nothing, failed, or a migration
     * ended), never a cancelled one. The default-addon seed keys off it (seedingAllowed), so
     * seeding before the first settle can never wipe a signed-in account's list
     * (docs/addon-wipe-investigation-2026-08-28.md).
     */
    val serverPullSettled: StateFlow<Boolean> = owner.serverPullSettled

    /** Serve (9.2.3): the bootstrap is the owner's V2, reserved once per generation. */
    fun initialize() {
        owner.serve()
    }

    /** Reset (decision AP: also for the same slot). [profileId] is read by the next Serve from the context. */
    fun onProfileChanged(profileId: Int) {
        owner.reset()
    }

    /** Reset (account hook, wipe): pending pushes dropped; the key is set at the next Serve. */
    fun clearLocalState() {
        owner.reset()
    }

    /**
     * BeginPull (B1): one pull of the owner's own slot, joined here so callers keep today's "the
     * pull finished" ordering. Review r1 #4: when a pull is already reserved (the bootstrap's), the
     * join waits for that one. A differing [profileId] is logged and ignored (9.2.2).
     */
    suspend fun pullFromServer(profileId: Int) {
        owner.beginPull(requestedSlot = profileId)?.join()
    }

    /** The router's post-commit hook (9.2.3): Serve, whose drift check resets on a replaced row or sharing change. */
    internal fun onProfilesPublished() {
        owner.serve()
    }

    /** 9.2.7: close push admission for [slot] and cancel and join its push jobs (2 s). */
    internal suspend fun fencePushes(slot: Int): AddonPushFence? = owner.fencePushes(slot)

    /** Review r1 #1: a successful delete erases the slot's stored list and stamp (inside its fence). */
    internal fun eraseStoredSlot(slot: Int) = owner.eraseStored(slot)

    /** 9.2.7: reopen; one owed push after a failed delete. */
    internal fun release(fence: AddonPushFence, afterDelete: Boolean = false) = owner.release(fence, afterDelete)

    suspend fun awaitManifestsLoaded() {
        if (_uiState.value.addons.isEmpty()) return
        uiState.first { state ->
            state.addons.isEmpty() ||
                state.addons.any { it.manifest != null } ||
                state.addons.none { it.isRefreshing }
        }
    }

    /**
     * [enabled] (hub v2 C3 review r4): the new add-on's initial flag, set in the same edit that
     * appends it, so it applies only to the instance this call inserted.
     */
    suspend fun addAddon(rawUrl: String): AddAddonResult = addAddon(rawUrl, enabled = true)

    suspend fun addAddon(rawUrl: String, enabled: Boolean): AddAddonResult {
        if (isUsingPrimaryAddonsFromSecondaryProfile()) return primaryAddonsRequired()
        // 9.2.3 / P20e: the ticket is taken before the manifest fetch; an install whose profile
        // changed meanwhile is stale at its edit and lands nowhere.
        val ticket = owner.ticket()
        val manifestUrl = try {
            normalizeManifestUrl(rawUrl)
        } catch (error: IllegalArgumentException) {
            return AddAddonResult.Error(error.message ?: resourceString("Enter a valid addon URL", StringKey.addon_invalid_url))
        }

        if (_uiState.value.addons.any { isSameManifestUrl(it.manifestUrl, manifestUrl) }) {
            return alreadyInstalled()
        }

        val manifest = try {
            withContext(Dispatchers.Default) {
                val payload = fetchAddonResponseText(manifestUrl)
                AddonManifestParser.parse(
                    manifestUrl = manifestUrl,
                    payload = payload,
                )
            }
        } catch (error: Throwable) {
            // The same rule as the refresh path: a transport error carries the keyed URL (AddonFailureMessages.kt).
            return AddAddonResult.Error(manifestFailureMessage(error))
        }

        // C1 review r9: the duplicate check above runs before the (slow) fetch, so two installs of
        // one URL can both pass it; the append re-checks inside the edit and only one lands (E2a).
        val append = ListOp { list ->
            if (list.any { isSameManifestUrl(it.manifestUrl, manifestUrl) }) list else list + AddonEntry(manifestUrl, enabled)
        }
        return when (owner.edit(ticket, append, seeds = mapOf(manifestUrl to manifest))) {
            ListResult.Applied -> AddAddonResult.Success(manifest)
            ListResult.Unchanged -> alreadyInstalled()
            ListResult.ReadOnly -> primaryAddonsRequired()
            // No new copy for this rare case (decision B): the existing install-failure message.
            else -> {
                log.w { "addAddon() — refused: the profile changed during the install" }
                AddAddonResult.Error(resourceString("Unable to load manifest", StringKey.addon_load_manifest_failed))
            }
        }
    }

    private fun primaryAddonsRequired() =
        AddAddonResult.Error(resourceString("This profile uses primary addons.", StringKey.profile_primary_addons_required))

    private fun alreadyInstalled() =
        AddAddonResult.Error(resourceString("That addon is already installed.", StringKey.addon_already_installed))

    fun removeAddon(manifestUrl: String) {
        owner.edit(ListOp { list -> list.filterNot { it.manifestUrl == manifestUrl } })
    }

    fun moveAddon(fromIndex: Int, toIndex: Int) {
        owner.edit(
            ListOp { list ->
                if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) {
                    list
                } else {
                    list.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
                }
            },
        )
    }

    /**
     * Add-ons hub v2 A4 (review r3): moves [manifestUrl] one place by [delta] (±1). The add-on and
     * its destination are resolved INSIDE the owner's section, so a list replaced by a sync between
     * a caller's read and this call can never move a different add-on. Returns whether it moved.
     */
    fun moveAddonStep(manifestUrl: String, delta: Int): Boolean =
        owner.edit(ListOp { list -> reorderedEntries(list) { steppedOrder(it, manifestUrl, delta) } }) == ListResult.Applied

    /**
     * Add-ons hub v2 A4 (review r3): puts [manifestUrl] right after the last add-on of
     * [predecessors] still listed (first when none), resolved inside the section. The Move mode's
     * cancel uses it to restore the position relative to the survivors. Review A4-r4: a restored
     * order already in place still replaces a pending push with one of the current list (E2b,
     * `supersede`), so the cancelled order can never reach the server afterwards.
     */
    fun moveAddonAfter(manifestUrl: String, predecessors: Set<String>): Boolean =
        owner.edit(
            ListOp { list -> reorderedEntries(list) { restoredOrder(it, manifestUrl, predecessors) } },
            supersede = true,
        ) == ListResult.Applied

    /**
     * Add-ons hub v2 C1 (review r3): applies a list edited on the Remote Setup phone page in ONE
     * edit, and only if the list is still exactly [expectedUrls] (the list the page edited). The
     * result is [desiredUrls] in that order (add-ons left out are removed), with [enabled]
     * overriding each add-on's flag. STALE when the list moved under the page or an add-on's flag no
     * longer matches [expectedEnabled]; READ_ONLY when the active profile's add-ons are inherited
     * (E0; 9.2.2); APPLIED otherwise, including when nothing needed to change. Add-ons newly enabled
     * without a manifest are refreshed by the edit's StartRefreshes.
     */
    fun applyEditedListIfUnchanged(
        expectedUrls: List<String>,
        desiredUrls: List<String>,
        enabled: Map<String, Boolean>,
        addsNew: Boolean,
        expectedEnabled: Map<String, Boolean> = emptyMap(),
    ): RemoteListEditResult {
        var stale = false
        val op = ListOp { list ->
            val managed = list.map { ManagedAddon(manifestUrl = it.manifestUrl, enabled = it.enabled) }
            when (val outcome = editedListOutcome(managed, expectedUrls, desiredUrls, enabled, readOnly = false, addsNew, expectedEnabled)) {
                EditedListOutcome.Stale -> {
                    stale = true
                    list
                }
                EditedListOutcome.ReadOnly, EditedListOutcome.Unchanged -> list
                is EditedListOutcome.Edited -> {
                    val byUrl = list.associateBy { it.manifestUrl }
                    outcome.addons.map { m -> AddonEntry(m.manifestUrl, m.enabled, byUrl[m.manifestUrl]?.userSetName) }
                }
            }
        }
        return when (owner.edit(op)) {
            ListResult.ReadOnly -> RemoteListEditResult.READ_ONLY
            ListResult.Applied -> RemoteListEditResult.APPLIED
            ListResult.Unchanged -> if (stale) RemoteListEditResult.STALE else RemoteListEditResult.APPLIED
            else -> RemoteListEditResult.STALE
        }
    }

    fun setAddonEnabled(manifestUrl: String, enabled: Boolean) {
        owner.edit(
            ListOp { list ->
                list.map { entry -> if (entry.manifestUrl == manifestUrl && entry.enabled != enabled) entry.copy(enabled = enabled) else entry }
            },
        )
    }

    /**
     * Cancels a refresh still running for [manifestUrl] (a stuck request: [refreshAddon] is a no-op
     * while one is registered and not completed) and starts a fresh, cache-bypassing one. The cancelled job's cleanup
     * only removes its own map entry, so the new job stays tracked.
     */
    fun restartRefresh(manifestUrl: String) {
        startRefresh(manifestUrl = manifestUrl, forceRefresh = true, replaceExisting = true)
    }

    /**
     * C4 review r2: the hub's Check now. Every enabled add-on gets a fresh, cache-bypassing
     * fetch, replacing a refresh that is still running (a stalled one would otherwise block it).
     */
    fun checkAll() {
        _uiState.value.addons.filter { it.enabled }.distinctBy { it.manifestUrl }.forEach { addon ->
            restartRefresh(addon.manifestUrl)
        }
    }

    fun refreshAll() {
        _uiState.value.addons.filter { it.enabled }.distinctBy { it.manifestUrl }.forEach { addon ->
            refreshAddon(
                manifestUrl = addon.manifestUrl,
                forceRefresh = true,
            )
        }
    }

    fun refreshAddon(
        manifestUrl: String,
        forceRefresh: Boolean = false,
    ) {
        startRefresh(manifestUrl = manifestUrl, forceRefresh = forceRefresh, replaceExisting = false)
    }

    /**
     * 9.2.5: writes only the book. Membership and generation come from the owner's snapshot, read
     * under the book's lock (the owner writes its snapshot before it takes that lock to detach), so
     * a URL that left the list gets no job and a reset's old generation can never be written. The
     * active-job check (or, for [replaceExisting], taking the old job out), the id and the
     * registration are one step under the lock (review r7/r11); the job is created LAZY, the old
     * one cancelled and the new one started after the lock.
     */
    private fun startRefresh(manifestUrl: String, forceRefresh: Boolean, replaceExisting: Boolean) {
        var started: Job? = null
        var replaced: Job? = null
        synchronized(book.lock) {
            val snapshot = owner.snapshot
            if (!snapshot.lists(manifestUrl)) return
            val begin = book.beginLocked(manifestUrl, snapshot.generation, replaceExisting) ?: return
            replaced = begin.replaced
            val job = launchRefresh(manifestUrl, forceRefresh, snapshot.generation, begin.refreshId)
            book.registerJobLocked(manifestUrl, job)
            started = job
            owner.recomposeLocked()
        }
        replaced?.cancel()
        started?.start()
    }

    /** The refresh job itself (LAZY: [startRefresh] starts it after registering it). */
    private fun launchRefresh(
        manifestUrl: String,
        forceRefresh: Boolean,
        generation: Long,
        refreshId: Long,
    ): Job =
        scope.launch(start = CoroutineStart.LAZY) {
            try {
                val startMark = kotlin.time.TimeSource.Monotonic.markNow()
                val result = runCatching {
                    val payload = fetchAddonResponseText(
                        url = manifestUrl,
                        forceRefresh = forceRefresh,
                    )
                    AddonManifestParser.parse(
                        manifestUrl = manifestUrl,
                        payload = payload,
                    )
                }
                // Add-ons hub v2 review r2: a cancelled job (restartRefresh) must not publish a
                // failure over its replacement; a superseded one fails the (generation, id) check.
                result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                val elapsedMs = startMark.elapsedNow().inWholeMilliseconds
                synchronized(book.lock) {
                    val written = book.publishLocked(
                        url = manifestUrl,
                        generation = generation,
                        refreshId = refreshId,
                        manifest = result.getOrNull(),
                        // Transport errors carry the (possibly keyed) manifest URL; see AddonFailureMessages.kt.
                        errorMessage = result.exceptionOrNull()?.let(::manifestFailureMessage),
                    )
                    if (written) owner.recomposeLocked()
                    // C4 review r1/r2: health only while this job is still the add-on's current
                    // refresh and the add-on is still listed. Only forced refreshes count: a cached
                    // manifest says nothing about the server.
                    if (forceRefresh && book.isCurrentLocked(manifestUrl, generation, refreshId) && owner.snapshot.lists(manifestUrl)) {
                        AddonHealthTracker.record(
                            manifestUrl = manifestUrl,
                            latencyMs = elapsedMs,
                            failed = result.isFailure,
                        )
                    }
                }
            } finally {
                val self = coroutineContext[Job]
                synchronized(book.lock) { book.jobEndedLocked(manifestUrl, self) }
            }
        }

    /// Whether the default-addon seed may run right now. Guests/signed-out sessions seed
    /// immediately (nothing to pull); a signed-in account must wait until the first server pull
    /// settles, so the seed can never race the pull and full-replace-push a nearly-empty list
    /// over the account (docs/addon-wipe-investigation-2026-08-28.md). Derived from the owner (9.2.5).
    fun seedingAllowed(): Boolean = owner.seedingAllowed()

    private fun isUsingPrimaryAddonsFromSecondaryProfile(): Boolean = AddonListOwner.readOnly(AddonProfileProvider.context)

    /** tvOS Add-ons hub: a secondary profile that uses the primary profile's add-ons cannot add, move, enable or remove them; the hub greys its controls. */
    fun isReadOnly(): Boolean = isUsingPrimaryAddonsFromSecondaryProfile()

    /** 9.2.5 Fetch: the server's rows for [slot], de-duplicated by normalised URL (today's rules, :208–216). */
    private suspend fun fetchServerRows(slot: Int): PullData {
        val rows = try {
            SupabaseProvider.client.postgrest
                .from("addons")
                .select {
                    filter { eq("profile_id", slot) }
                    order("sort_order", Order.ASCENDING)
                }
                .decodeList<AddonRow>()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.e(error) { "pullFromServer() — FAILED" }
            return PullData.Failed
        }
        val rowsByUrl = linkedMapOf<String, AddonRow>()
        rows.forEach { row ->
            val manifestUrl = normalizeServerManifestUrl(row.url)
            if (!rowsByUrl.containsKey(manifestUrl)) rowsByUrl[manifestUrl] = row.copy(url = manifestUrl)
        }
        log.i { "pullFromServer() — server returned ${rows.size} addons" }
        if (rowsByUrl.isEmpty()) return PullData.Empty
        return PullData.Rows(
            rowsByUrl.values.map { row ->
                AddonEntry(manifestUrl = row.url, enabled = row.enabled, userSetName = row.name?.takeIf { it.isNotBlank() })
            },
        )
    }

    /** [list] reordered by [reorder] over the entries' URLs; unchanged when it returns null. */
    private fun reorderedEntries(list: List<AddonEntry>, reorder: (List<ManagedAddon>) -> List<ManagedAddon>?): List<AddonEntry> {
        val byUrl = list.associateBy { it.manifestUrl }
        val reordered = reorder(list.map { ManagedAddon(manifestUrl = it.manifestUrl, enabled = it.enabled) }) ?: return list
        return reordered.map { byUrl.getValue(it.manifestUrl) }
    }

    /** Declared last: collects the gate's Open emissions once every property is initialised (9.2.3). */
    private val gateCollector: Job = owner.start()

    /**
     * Tests only: the process-wide owner stops serving on gate emissions, so identity tests that
     * never use add-ons do not get its bootstrap pulls registered as profile work in their drains.
     */
    internal fun stopGateCollectionForTest() {
        gateCollector.cancel()
    }
}

/** Kept (9.2.8): the composition publishes a URL without a book entry exactly as this does for no instance. */
internal fun ManagedAddon?.toPendingAddon(
    manifestUrl: String,
    userSetName: String? = null,
    enabled: Boolean? = null,
): ManagedAddon =
    when {
        this == null -> ManagedAddon(
            manifestUrl = manifestUrl,
            isRefreshing = enabled ?: true,
            userSetName = userSetName,
            enabled = enabled ?: true,
        )
        manifest != null -> copy(
            manifestUrl = manifestUrl,
            isRefreshing = false,
            userSetName = userSetName ?: this.userSetName,
            enabled = enabled ?: this.enabled,
        )
        isRefreshing -> copy(
            manifestUrl = manifestUrl,
            userSetName = userSetName ?: this.userSetName,
            enabled = enabled ?: this.enabled,
        )
        else -> copy(
            manifestUrl = manifestUrl,
            isRefreshing = enabled ?: this.enabled,
            errorMessage = null,
            userSetName = userSetName ?: this.userSetName,
            enabled = enabled ?: this.enabled,
        )
    }

private fun dedupeManifestUrls(urls: List<String>): List<String> =
    urls.map(::ensureManifestSuffix).distinct()

private fun ensureManifestSuffix(url: String): String {
    val path = url.substringBefore("?").trimEnd('/')
    val query = url.substringAfter("?", "")
    val withSuffix = if (path.endsWith("/manifest.json")) path else "$path/manifest.json"
    return if (query.isEmpty()) withSuffix else "$withSuffix?$query"
}

/// Server rows can carry `stremio://` deep-link URLs (the website stores what the user pasted) —
/// unfetchable by the HTTP client, so the manifest never loads and the addon is silently inert.
/// Map to https and ensure the manifest suffix so server rows dedupe with app-added ones.
private fun normalizeServerManifestUrl(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    val https = if (trimmed.startsWith("stremio://")) {
        "https://${trimmed.removePrefix("stremio://")}"
    } else {
        trimmed
    }
    return ensureManifestSuffix(https)
}

private fun normalizeManifestUrl(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    require(trimmed.isNotEmpty()) { resourceString("Enter an addon URL.", StringKey.addons_error_enter_url) }

    val normalizedScheme = when {
        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
        trimmed.startsWith("stremio://") -> "https://${trimmed.removePrefix("stremio://")}"
        else -> "https://$trimmed"
    }

    val withoutFragment = normalizedScheme.substringBefore("#")
    val query = withoutFragment.substringAfter("?", "")
    val path = withoutFragment.substringBefore("?").trimEnd('/')
    val manifestPath = if (path.endsWith("/manifest.json")) {
        path
    } else {
        "$path/manifest.json"
    }

    return if (query.isEmpty()) manifestPath else "$manifestPath?$query"
}

/// Guests and signed-out sessions have nothing to pull, so the default-addon seed may run as
/// soon as local state is known empty. A signed-in, non-anonymous account must instead wait for
/// the first server pull to settle, so the seed can't race the pull and get full-replace-pushed
/// over the account's real addon list. See docs/addon-wipe-investigation-2026-08-28.md.
internal fun defaultAddonSeedingAllowed(authState: AuthState, serverPullSettled: Boolean): Boolean =
    authState !is AuthState.Authenticated || authState.isAnonymous || serverPullSettled

/** [current] with [generation] (a unique refresh id) as [manifestUrl]'s newest refresh. */
internal fun withRefreshGeneration(current: Map<String, Long>, manifestUrl: String, generation: Long): Map<String, Long> =
    current + (manifestUrl to generation)

/**
 * Races item 1: [current] generations kept only for the URLs still in [addons]. A generation for a
 * URL that is not listed is stale by definition (`startRefresh` refuses absent URLs), so a list
 * change ends the departed URLs' generations while every kept URL carries its own over (review r5).
 */
internal fun generationsForList(current: Map<String, Long>, addons: List<ManagedAddon>): Map<String, Long> {
    if (current.isEmpty()) return current
    val listed = addons.mapTo(HashSet()) { it.manifestUrl }
    return current.filterKeys { it in listed }
}

/** Review whole-stage r1: what a replacement of the list takes with it. */
internal data class ListChangeDetach(
    /** URLs whose health is dropped: listed before, not after. */
    val healthUrls: Set<String>,
    /** URLs whose registered refresh job is detached and cancelled: registered, not listed after. */
    val jobUrls: Set<String>,
)

/**
 * Review whole-stage r1: when the list [before] is replaced by [after], the URLs that left lose
 * their health and any registered refresh job in the same step (the caller applies it under the job
 * lock). A URL that is still listed keeps its job, so a kept add-on's refresh is never disturbed; a
 * URL removed and then restored holds no job by the time the restore arrives, so a new refresh can
 * start. [registeredJobUrls] is the key set of the job map at that moment.
 */
internal fun detachedByListChange(
    before: List<ManagedAddon>,
    after: List<ManagedAddon>,
    registeredJobUrls: Set<String>,
): ListChangeDetach {
    val listedAfter = after.mapTo(HashSet()) { it.manifestUrl }
    return ListChangeDetach(
        healthUrls = before.mapNotNullTo(HashSet()) { it.manifestUrl.takeIf { url -> url !in listedAfter } },
        jobUrls = registeredJobUrls.filterTo(HashSet()) { it !in listedAfter },
    )
}

/** Races item 3: what appending a freshly installed add-on to the state comes to. */
internal sealed interface InstallAppend {
    data class Appended(val state: AddonsUiState) : InstallAppend
    /** The URL (or a host-case variant) is already listed (C1 review r9). */
    data object Duplicate : InstallAppend
    /** The active profile changed since the install started; nothing may be written. */
    data object ProfileChanged : InstallAppend
}

/**
 * Races item 3 (with item 1): the append of an installed [addon] to [current]. Refused when the
 * profile changed during the fetch ([sameProfile] false); re-checks duplicates with
 * [isSameManifestUrl] (the pre-fetch check can pass for two installs of one URL); otherwise appends
 * and ends any stale refresh generation for the URL ([withInstalledAddon]).
 */
internal fun appendInstalled(current: AddonsUiState, addon: ManagedAddon, sameProfile: Boolean): InstallAppend = when {
    !sameProfile -> InstallAppend.ProfileChanged
    current.addons.any { isSameManifestUrl(it.manifestUrl, addon.manifestUrl) } -> InstallAppend.Duplicate
    else -> InstallAppend.Appended(withInstalledAddon(current, addon))
}

/** Races item 1: [current] with [addon] appended and any stale refresh generation for its URL ended. */
internal fun withInstalledAddon(current: AddonsUiState, addon: ManagedAddon): AddonsUiState =
    current.copy(
        addons = current.addons + addon,
        refreshGenerations = current.refreshGenerations - addon.manifestUrl,
    )

/**
 * Add-ons hub v2 review r6: a same-profile rebuild of the list (`initialize`, a server pull) builds
 * rows through `toPendingAddon`, which drops `isRefreshing` for an add-on that already has a
 * manifest. A refresh job still running for it would then be invisible (no spinner, no stall
 * ceiling, no retry). Keep the live flag from [current] on the rebuilt rows.
 */
internal fun keepingLiveRefresh(rebuilt: List<ManagedAddon>, current: AddonsUiState): List<ManagedAddon> {
    val refreshing = current.addons.filter { it.isRefreshing }.mapTo(HashSet()) { it.manifestUrl }
    if (refreshing.isEmpty()) return rebuilt
    return rebuilt.map { if (it.manifestUrl in refreshing && !it.isRefreshing) it.copy(isRefreshing = true) else it }
}

/**
 * Whether [generation] is still the newest refresh of [manifestUrl]. Strict (review r5): every
 * refresh bumps its entry before it starts and same-profile replacements carry the map over, so a
 * missing entry only follows a reset (`clearLocalState`), whose refreshes must not publish.
 */
internal fun isCurrentRefreshGeneration(generations: Map<String, Long>, manifestUrl: String, generation: Long): Boolean =
    generations[manifestUrl] == generation

/** [addons] with [manifestUrl] moved one place by [delta] (±1), or null when absent or at the end. */
/** Add-ons hub v2 C1: how a Remote Setup add-on edit ended. */
enum class RemoteListEditResult { APPLIED, STALE, READ_ONLY }

/** Add-ons hub v2 C1 (review r4/r5): what applying a Remote Setup edit to [current] comes to. */
internal sealed interface EditedListOutcome {
    /** The list moved under the page. */
    data object Stale : EditedListOutcome
    /** The list is inherited and the edit would change it or install a new add-on. */
    data object ReadOnly : EditedListOutcome
    data object Unchanged : EditedListOutcome
    data class Edited(val addons: List<ManagedAddon>) : EditedListOutcome
}

internal fun editedListOutcome(
    current: List<ManagedAddon>,
    expectedUrls: List<String>,
    desiredUrls: List<String>,
    enabled: Map<String, Boolean>,
    readOnly: Boolean,
    addsNew: Boolean = false,
    expectedEnabled: Map<String, Boolean> = emptyMap(),
): EditedListOutcome {
    if (current.map { it.manifestUrl } != expectedUrls) return EditedListOutcome.Stale
    // C3 review r2: the flags the confirm dialog was built from must still hold, or what the user
    // approved is not what would apply.
    if (current.any { addon -> expectedEnabled[addon.manifestUrl]?.let { it != addon.enabled } == true }) {
        return EditedListOutcome.Stale
    }
    val edited = editedAddonList(current, desiredUrls, enabled)
    return when {
        readOnly && (addsNew || edited != current) -> EditedListOutcome.ReadOnly
        edited == current -> EditedListOutcome.Unchanged
        else -> EditedListOutcome.Edited(edited)
    }
}

/**
 * Add-ons hub v2 C1: [addons] reduced and reordered to [desiredUrls] (unknown urls ignored, later
 * duplicates dropped), each flag overridden by [enabled] where given.
 */
internal fun editedAddonList(
    addons: List<ManagedAddon>,
    desiredUrls: List<String>,
    enabled: Map<String, Boolean>,
): List<ManagedAddon> {
    val byUrl = addons.associateBy { it.manifestUrl }
    return desiredUrls.distinct().mapNotNull { url ->
        val addon = byUrl[url] ?: return@mapNotNull null
        val flag = enabled[url]
        if (flag == null || flag == addon.enabled) addon else addon.copy(enabled = flag)
    }
}

/**
 * Add-ons hub v2 C1 (review r21): two normalised manifest URLs name the same add-on when they
 * match with the scheme and host compared case-insensitively (the rule the tvOS install field and
 * Remote Setup use); userinfo, path and query keep their case.
 */
internal fun isSameManifestUrl(a: String, b: String): Boolean = manifestComparisonKey(a) == manifestComparisonKey(b)

private fun manifestComparisonKey(raw: String): String {
    // Review r22: a synced URL can be schemeless (`EXAMPLE.com/manifest.json`) or `stremio://`;
    // both mean https, as normalizeManifestUrl reads them. Only a `://` before the first `/` or
    // `?` is a scheme separator.
    val trimmed = raw.trim()
    val firstBreak = trimmed.indexOfFirst { it == '/' || it == '?' }.let { if (it < 0) trimmed.length else it }
    val schemeAt = trimmed.indexOf("://").takeIf { it in 0 until firstBreak }
    val url = when {
        schemeAt == null -> "https://$trimmed"
        trimmed.substring(0, schemeAt).equals("stremio", ignoreCase = true) -> "https://" + trimmed.substring(schemeAt + 3)
        else -> trimmed
    }
    return urlIdentityKey(url)
}

internal fun steppedOrder(addons: List<ManagedAddon>, manifestUrl: String, delta: Int): List<ManagedAddon>? {
    val from = addons.indexOfFirst { it.manifestUrl == manifestUrl }
    if (from < 0 || delta == 0) return null
    val to = from + delta
    if (to !in addons.indices) return null
    return addons.toMutableList().apply { add(to, removeAt(from)) }
}

/**
 * [addons] with [manifestUrl] placed right after the last add-on of [predecessors] still listed
 * (first when none survives), or null when absent.
 */
internal fun restoredOrder(addons: List<ManagedAddon>, manifestUrl: String, predecessors: Set<String>): List<ManagedAddon>? {
    val moving = addons.firstOrNull { it.manifestUrl == manifestUrl } ?: return null
    val others = addons.filter { it.manifestUrl != manifestUrl }
    val insertAt = others.indexOfLast { it.manifestUrl in predecessors } + 1
    return others.toMutableList().apply { add(insertAt, moving) }
}
