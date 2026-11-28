package com.nuvio.app.features.addons

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.coroutines.Job

/*
 * Rule H's refresh book (fork-only, scope identity W3a; docs/batch-scope-identity-spec.md 9.2.5).
 *
 * The owner (`AddonListOwner`) holds the add-on LIST; this book holds everything a manifest
 * refresh writes: per URL the owner generation it was started for, its refresh id, whether it is
 * running, the manifest and the last error. Refresh code (`AddonRepository.startRefresh` /
 * `launchRefresh`) writes only here, under [lock] (the repository's `refreshJobsLock`). The
 * published `AddonsUiState` is [AddonComposition.compose] of the owner's snapshot and this book.
 *
 * Every `…Locked` member requires [lock] held by the caller. No member takes another lock.
 */

internal data class BookEntry(
    val ownerGeneration: Long,
    val refreshId: Long,
    val isRefreshing: Boolean,
    val manifest: AddonManifest?,
    val errorMessage: String?,
)

/** What the owner last published: written only by the owner, inside its section, before it composes. */
internal data class OwnerSnapshot(
    val generation: Long,
    val key: ListKey?,
    val list: List<AddonEntry>,
    val initialized: Boolean,
) {
    fun lists(url: String): Boolean = list.any { it.manifestUrl == url }

    companion object {
        val Initial = OwnerSnapshot(generation = 0, key = null, list = emptyList(), initialized = false)
    }
}

internal class AddonRefreshBook {
    /** The repository's `refreshJobsLock` (lock line: … commit → refreshJobsLock → pushJobsLock …). */
    val lock = SynchronizedObject()

    private val entries = mutableMapOf<String, BookEntry>()
    private val jobs = mutableMapOf<String, Job>()

    /** Unique refresh ids from one process-wide counter, never reused (hub v2 review r6). */
    private var lastRefreshId = 0L

    class Begin(val refreshId: Long, val replaced: Job?)

    fun entriesLocked(): Map<String, BookEntry> = entries.toMap()

    fun entryLocked(url: String): BookEntry? = entries[url]

    /**
     * A refresh of [url] for owner [generation] (the caller checked membership against the owner's
     * snapshot). Null when a job is still registered for the URL and [replaceExisting] is false
     * (`isCompleted`, not `isActive`: a LAZY job reads inactive before its start). The entry is
     * marked refreshing with its error cleared; a manifest of the same generation is kept.
     */
    fun beginLocked(url: String, generation: Long, replaceExisting: Boolean): Begin? {
        val existing = jobs[url]
        if (existing?.isCompleted == false && !replaceExisting) return null
        val id = ++lastRefreshId
        val kept = entries[url]?.takeIf { it.ownerGeneration == generation }?.manifest
        entries[url] = BookEntry(generation, id, isRefreshing = true, manifest = kept, errorMessage = null)
        return Begin(id, existing)
    }

    fun registerJobLocked(url: String, job: Job) {
        jobs[url] = job
    }

    /** The refresh's result, only while it is still [url]'s current refresh. True when it was written. */
    fun publishLocked(url: String, generation: Long, refreshId: Long, manifest: AddonManifest?, errorMessage: String?): Boolean {
        val entry = entries[url] ?: return false
        if (entry.ownerGeneration != generation || entry.refreshId != refreshId) return false
        entries[url] = if (manifest != null) {
            entry.copy(isRefreshing = false, manifest = manifest, errorMessage = null)
        } else {
            entry.copy(isRefreshing = false, errorMessage = errorMessage)
        }
        return true
    }

    fun isCurrentLocked(url: String, generation: Long, refreshId: Long): Boolean =
        entries[url]?.let { it.ownerGeneration == generation && it.refreshId == refreshId } == true

    /** A job's identity-checked removal (its `finally`). */
    fun jobEndedLocked(url: String, job: Job?) {
        if (job != null && jobs[url] === job) jobs.remove(url)
    }

    /**
     * An install's manifest, fetched before its edit (9.2.8 `addAddon`): written in the edit's own
     * section, with a fresh refresh id so no earlier refresh of the URL can publish over it. Returns
     * a job still registered for the URL, to cancel after the locks.
     */
    fun seedLocked(url: String, generation: Long, manifest: AddonManifest): Job? {
        entries[url] = BookEntry(generation, ++lastRefreshId, isRefreshing = false, manifest = manifest, errorMessage = null)
        return jobs.remove(url)
    }

    /**
     * After an owner list change within [generation]: every entry and job that is not for a
     * [listed] URL of that generation leaves the book. Returns the detached jobs (cancelled after
     * the locks).
     */
    fun detachLocked(generation: Long, listed: Set<String>): List<Job> {
        entries.entries.removeAll { (url, e) -> url !in listed || e.ownerGeneration != generation }
        val gone = jobs.keys.filter { it !in listed }
        return gone.mapNotNull { jobs.remove(it) }
    }

    /** R1: everything leaves the book. Returns the jobs to cancel after the locks. */
    fun clearLocked(): List<Job> {
        entries.clear()
        val running = jobs.values.toList()
        jobs.clear()
        return running
    }
}

internal object AddonComposition {
    /**
     * 9.2.5 composition. Per URL of the owner's list: a book entry of the owner's generation gives
     * the manifest, the refreshing flag and the error; a URL without one is published exactly as
     * `toPendingAddon` publishes a URL it has no manifest for (manifest null, `isRefreshing =
     * enabled`). An entry of another generation is never shown. `refreshGenerations` = the
     * current-generation entries' refresh ids for listed URLs; `isInitialized` = hydration ≠ None.
     */
    fun compose(snapshot: OwnerSnapshot, entries: Map<String, BookEntry>): AddonsUiState {
        val listed = snapshot.list.mapTo(HashSet()) { it.manifestUrl }
        val current = entries.filter { (url, e) -> e.ownerGeneration == snapshot.generation && url in listed }
        val addons = snapshot.list.map { entry ->
            val book = current[entry.manifestUrl]
            if (book == null) {
                pendingAddon(entry)
            } else {
                ManagedAddon(
                    manifestUrl = entry.manifestUrl,
                    manifest = book.manifest,
                    userSetName = entry.userSetName,
                    enabled = entry.enabled,
                    isRefreshing = book.isRefreshing,
                    errorMessage = book.errorMessage,
                )
            }
        }
        return AddonsUiState(
            addons = addons,
            isInitialized = snapshot.initialized,
            refreshGenerations = current.mapValues { it.value.refreshId },
        )
    }

    /** A URL with no current-generation book entry: `toPendingAddon` of no previous instance. */
    fun pendingAddon(entry: AddonEntry): ManagedAddon =
        null.toPendingAddon(manifestUrl = entry.manifestUrl, userSetName = entry.userSetName, enabled = entry.enabled)

    /**
     * The push payload (g3): distinct by URL, name = the user-set name, else the manifest name from
     * the book (current generation), else ""; `sortOrder` = index.
     */
    fun pushItems(list: List<AddonEntry>, entries: Map<String, BookEntry>, generation: Long): List<AddonPushItem> =
        list.distinctBy { it.manifestUrl }.mapIndexed { index, entry ->
            val manifestName = entries[entry.manifestUrl]?.takeIf { it.ownerGeneration == generation }?.manifest?.name
            AddonPushItem(
                url = entry.manifestUrl,
                name = entry.userSetName?.takeIf { it.isNotBlank() } ?: manifestName ?: "",
                enabled = entry.enabled,
                sortOrder = index,
            )
        }

    /**
     * The refresh predicate of `StartRefreshes` (9.2.2, from `initialize()` :153–159): each enabled
     * URL that is new to the book (no current-generation entry) or has no manifest and is not
     * refreshing.
     */
    fun needsRefresh(entry: AddonEntry, book: BookEntry?, generation: Long): Boolean {
        if (!entry.enabled) return false
        val current = book?.takeIf { it.ownerGeneration == generation } ?: return true
        return current.manifest == null && !current.isRefreshing
    }
}
