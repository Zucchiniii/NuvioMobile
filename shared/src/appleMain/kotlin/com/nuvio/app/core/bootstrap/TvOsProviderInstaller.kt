package com.nuvio.app.core.bootstrap

import com.nuvio.app.core.account.AccountDataCleanerProvider
import com.nuvio.app.core.account.AccountDataStores
import com.nuvio.app.core.auth.AuthMarkerKeys
import com.nuvio.app.core.auth.AuthStorage
import com.nuvio.app.core.auth.resolveBoot
import com.nuvio.app.core.build.AppBuildConfig
import com.nuvio.app.core.build.FeaturePolicy
import com.nuvio.app.core.build.FeaturePolicyProvider
import com.nuvio.app.core.network.ServerAuthRequirement
import com.nuvio.app.core.network.ServerConfigurationRepository
import com.nuvio.app.core.identity.BarrierProfileIdentityRouter
import com.nuvio.app.core.identity.BootCacheAction
import com.nuvio.app.core.identity.BootProfileCache
import com.nuvio.app.core.identity.CheckedFanOut
import com.nuvio.app.core.identity.IdentityAccountHooks
import com.nuvio.app.core.identity.IdentityBarrier
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityImmediate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRevocation
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.ProfileIdentityRouterProvider
import com.nuvio.app.core.identity.ProfileRepositoryOps
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.core.profile.ActiveProfileIdProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.core.sync.ProfileSettingsSync
import com.nuvio.app.core.sync.SyncPlatformProvider
import com.nuvio.app.core.sync.TV_SYNC_PLATFORM
import com.nuvio.app.core.sync.TVOS_SYNC_PLATFORM
import com.nuvio.app.core.tracking.ensureTrackingProvidersRegistered
import com.nuvio.app.core.ui.CardDepthStyleRepository
import com.nuvio.app.core.ui.PosterCardStyleRepository
import com.nuvio.app.features.addons.AddonProfileContext
import com.nuvio.app.features.addons.AddonProfileProvider
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.auth.ServerConnectionController
import com.nuvio.app.features.catalog.CatalogRepository
import com.nuvio.app.features.collection.CollectionMobileSettingsRepository
import com.nuvio.app.features.collection.CollectionRepository
import com.nuvio.app.features.collection.CollectionSyncService
import com.nuvio.app.features.collection.FolderDetailRepository
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaScreenSettingsRepository
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.home.HomeCatalogSettingsRepository
import com.nuvio.app.features.home.HomeRepository
import com.nuvio.app.features.library.LibraryDisplaySettingsRepository
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.mdblist.MdbListSettingsRepository
import com.nuvio.app.features.mdblist.MdbListTracker
import com.nuvio.app.features.notifications.EpisodeReleaseNotificationsRepository
import com.nuvio.app.features.player.PlayerLaunchStore
import com.nuvio.app.features.player.PlayerStreamsRepository
import com.nuvio.app.features.cloud.CloudLibraryRepository
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.SubtitleRepository
import com.nuvio.app.features.profiles.AvatarRepository
import com.nuvio.app.features.profiles.MAX_PROFILES
import com.nuvio.app.features.profiles.ProfileAddonContext
import com.nuvio.app.features.profiles.ProfileLifecycleCoordinator
import com.nuvio.app.features.profiles.ProfileLifecycleProvider
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.search.SearchHistoryRepository
import com.nuvio.app.features.search.SearchRepository
import com.nuvio.app.features.settings.ThemeSettingsRepository
import com.nuvio.app.features.settings.ThemeSettingsStoreProvider
import com.nuvio.app.features.settings.TvOsThemeSettingsStore
import com.nuvio.app.features.shuffle.EpisodeShuffleRepository
import com.nuvio.app.features.streams.StreamBadgeSettingsRepository
import com.nuvio.app.features.streams.StreamContextStore
import com.nuvio.app.features.streams.StreamLaunchStore
import com.nuvio.app.features.streams.StreamSearchSessions
import com.nuvio.app.features.streams.StreamsRepository
import com.nuvio.app.features.tmdb.TmdbSettingsRepository
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktCommentsSettings
import com.nuvio.app.features.trakt.TraktScrobbleRepository
import com.nuvio.app.features.trakt.TraktSettingsRepository
import com.nuvio.app.features.upcoming.UpcomingEpisodesRepository
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchprogress.ContinueWatchingEnrichmentCache
import com.nuvio.app.features.watchprogress.ContinueWatchingNextUp
import com.nuvio.app.features.watchprogress.ContinueWatchingPreferencesRepository
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressSourceCoordinator
import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import platform.Foundation.NSUserDefaults

/**
 * tvOS-side install block for the shared provider seams.
 *
 * The phone app wires these seams in `composeApp`'s `App()` (see the `.install()` / `.provider =`
 * block there), which the tvOS target never runs — so without this call every seam falls back to
 * its default (single primary profile, id 1) and nothing the user does is profile-scoped or
 * persisted per profile. Calling [installTvOsSharedProviders] once at NuvioTV startup backs the
 * profile seams with the real (already-migrated) [ProfileRepository], so any storage keyed through
 * `core.storage.ProfileScopedKey` follows the active profile. This is the foundation the later
 * tvOS feature areas build on: Profiles, Library/Collections, Settings persistence, and Trakt.
 *
 * Scope note — only seams whose backing lives in `:shared` are wired here:
 *  - [ActiveProfileProvider] and [AddonProfileProvider] → real [ProfileRepository]  ✅ wired below.
 *  - `core.i18n` StringProvider → left null; the shared helpers already return English fallbacks,
 *    which is correct for tvOS until localization is ported.
 *  - `core.build.FeaturePolicyProvider` → `DefaultFeaturePolicy` is the tvOS baseline; this
 *    installer wraps it to flip `customServerConnectionsEnabled` (self-hosted servers), and
 *    `installTvOsPlugins()` wraps again for `pluginsEnabled`. Each wrap delegates to whatever
 *    policy is current, so the overrides compose.
 *  - `core.account.AccountDataCleanerProvider` → left no-op: its real backing
 *    (`LocalAccountDataCleaner`) is a composeApp god-object not reachable from `:shared`. It only
 *    matters for full account sign-out wipes, which tvOS doesn't offer yet.
 *  - The remaining Compose-coupled seams (Toast, Theme/NativeTab, Downloads, Notifications,
 *    PluginSync, external-subtitle cache, cloud-poster, etc.) stay on their defaults until their
 *    features land on tvOS.
 *
 * Idempotent; safe to call more than once.
 */
fun installTvOsSharedProviders() {
    // FIRST, before any other seam: allow self-hosted servers on tvOS. ServerConfigurationRepository
    // reads this flag when it first loads the persisted selection, and SupabaseProvider.client /
    // SupabaseEndpointConfig / avatarStorageUrl all read that repository — if anything below
    // touched them before this flip, a saved custom server would silently fall back to the
    // official backend until the next launch. Delegation keeps every other flag on its current
    // value (same pattern as installTvOsPlugins()).
    val basePolicy = FeaturePolicyProvider.policy
    FeaturePolicyProvider.policy = object : FeaturePolicy by basePolicy {
        override val customServerConnectionsEnabled: Boolean = true
    }

    // Fork: reinstall guard for Keychain-backed credentials (MDBList account tokens). Keychain
    // items outlive an app delete while NSUserDefaults do not, so a missing defaults sentinel means
    // a fresh install: erase the previous install's Keychain stores before anything below (above
    // all ensureTrackingProvidersRegistered(), which loads MdbListTracker's tokens) can read them.
    // Touches only NSUserDefaults + the Keychain, so it cannot disturb the policy flip above.
    com.nuvio.app.core.storage.AppleKeychainStores.deleteAllIfFreshInstall()

    // Active profile id → real ProfileRepository. `core.storage.ProfileScopedKey` reads this, so
    // persisted per-profile data (watch progress, library, collections, settings) is keyed to the
    // active profile instead of the hard-coded default id 1.
    ActiveProfileProvider.provider = ActiveProfileIdProvider { ProfileRepository.activeProfileId }

    // Addon profile context → real ProfileRepository, so installed add-on sets can be
    // profile-scoped (mirrors composeApp's ProfileRepositoryAddonProfileContext).
    AddonProfileProvider.context = TvOsAddonProfileContext

    // Fan out profile switches to the per-profile repositories tvOS uses. The phone app does this
    // via composeApp's ProfileLifecycleCoordinatorAdapter (~24 repos); tvOS only needs the ones it
    // actually reads. Without this, switching profiles leaves stale data (continue watching,
    // library, addons) from the previous profile on screen.
    ProfileLifecycleProvider.coordinator = TvOsProfileLifecycleCoordinator

    // Platform-scoped settings sync: the Nuvio Cloud API keeps a separate settings blob per
    // platform (p_platform). BUG-20: this app must NOT identify as "tv" — upstream's Nuvio
    // Android TV app writes that same scope with a different schema, and the two clients kept
    // full-blob-replacing each other's settings on every launch (Android lost its TMDB
    // "Enable on Modern Home Screen" + settings-appearance keys; NuvioTV got card depth /
    // poster style flipped back). "tvos" is ours alone; the legacy "tv" blob is read once as a
    // migration seed if "tvos" has no blob yet, and never written.
    SyncPlatformProvider.platform = TVOS_SYNC_PLATFORM
    SyncPlatformProvider.legacySettingsPlatforms = listOf(TV_SYNC_PLATFORM)

    // Sources filters: the debrid sort / minimum-resolution / Dolby Vision / HDR / Cached Sources
    // Only settings reach every add-on's and plugin's streams on tvOS (mobile stays debrid-only).
    com.nuvio.app.features.streams.StreamPresentationPlatform.filtersApplyToAllStreams = true

    // Stream picker A (P0.1): the source chip survives a refresh of the same title; a new title
    // resets to "All". Mobile keeps upstream's reset-on-refresh.
    com.nuvio.app.features.streams.StreamPresentationPlatform.selectedFilterSurvivesRefresh = true

    // beta.19-rc1 verdict (A, BUG-136): "Auto-Play Best Source" (the shared FIRST_STREAM mode)
    // picks the best source among those that arrived (resolution > HDR/DV > cached > size), not
    // the first one in list order. Mobile keeps list order.
    com.nuvio.app.features.streams.StreamAutoPlayPlatform.firstStreamRanking =
        com.nuvio.app.features.streams.StreamAutoPlayRanking.BEST_QUALITY

    // Theme persistence: the shared default ThemeSettingsStore is a no-op (theme would reset every
    // launch). The tvOS adapter persists to NSUserDefaults (profile-scoped keys) and defaults to
    // CRIMSON — the app's launch look. Installed before any ThemeSettingsRepository.ensureLoaded().
    ThemeSettingsStoreProvider.store = TvOsThemeSettingsStore

    // Account-data cleaner: AuthRepository.signOut()/session-invalidation call this seam to wipe
    // local state. The default is a no-op, which on tvOS would let guest-mode data (keyed by
    // profile id, NOT user id) bleed into a signed-in account — and then sync UP to the cloud.
    // Mirrors composeApp's LocalAccountDataCleaner minus the flavor-bound/composeApp-only repos
    // (PluginRepository, P2pSettingsRepository) that tvOS doesn't ship.
    AccountDataCleanerProvider.cleaner = TvOsAccountDataCleaner

    // Self-hosted server discovery: a TV can sign in with QR (tv_login) alone, so accept servers
    // that advertise tv_login even without email+password (upstream's phone default requires
    // email+password). Then surface which backend this launch is pinned to — the persisted
    // selection was loaded by ServerConfigurationRepository on first access (after the policy
    // flip above), so this log line is also the "did the custom server survive the relaunch"
    // breadcrumb.
    ServerConnectionController.authRequirement = ServerAuthRequirement.EmailPasswordOrTvLogin
    ServerConfigurationRepository.active.value.let { server ->
        Logger.withTag("TvOsProviderInstaller").i {
            "Active server: ${if (server.isCustom) "custom" else "official"} ${server.displayHost}" +
                " (tvLogin=${server.capabilities.tvLogin}, emailPassword=${server.capabilities.emailPasswordAuth})"
        }
    }

    // Push settings changes to the per-platform ("tv") cloud blob — debrid/TMDB/MDBList keys,
    // subtitle style, poster style, theme, etc. composeApp starts this in App(); without it every
    // tvOS-set key stays local-only, so the sign-out wipe loses them and the next sign-in's pull
    // REPLACES local settings with the (empty) server blob. With it, sign-in restores everything.
    ProfileSettingsSync.startObserving()

    // Fork: tvOS now edits collection filters locally (the TMDB filter editor), so local changes
    // must PUSH to the per-profile collections blob — pulls already persist with sync=false.
    // Auth-gated inside (no-op for guests/anonymous), debounced like the settings push.
    CollectionSyncService.startObserving()

    // Tracking providers (Trakt today) → TrackingProviderRegistry. The sync spine
    // (WatchedRepository / WatchProgressRepository / LibraryRepository / SyncManager) resolves the
    // active watch-progress + library source through the registry, so nothing tracker-backed
    // resolves until the providers are registered. Each of those repositories also calls
    // `ensureTrackingProvidersRegistered()` defensively, but registering once at startup keeps the
    // very first `effectiveWatchProgressSource(...)` from seeing an empty registry and silently
    // falling back to NUVIO_SYNC.
    ensureTrackingProvidersRegistered()

    // Fork (scope identity, W2): every account and profile transition goes through the identity
    // barrier. Installed before the profile cache is restored and before AuthRepository starts.
    installIdentityBarrier()

    // Restore any previously-persisted profiles + active selection from NSUserDefaults before the
    // repositories read the active profile id. No-op on a fresh install (no stored payload yet);
    // wrapped defensively so a malformed cache can never crash startup. Fork (W2, 5.9): only a
    // cache that belongs to the trusted guest or the recorded account owner is applied here (P6);
    // otherwise the account's own publish loads it. Inside the apply lock, so the guarded slot
    // setter accepts the restored slot.
    restoreBootProfileCache()

    // The settings observers started above may already have loaded TraktSettingsRepository under
    // the default profile 1; if the restored active profile differs, reload so the coordinator
    // below (and everything after it) sees the restored profile's tracking-source settings —
    // tvOS has no onProfilesCached hook to do this, and for guests no cloud pull corrects it.
    TraktSettingsRepository.onProfileChanged()

    // BUG-75: arm this AFTER profile restore, so its first emitted context carries the restored
    // profile id instead of the default profile 1. Mobile only arms this for guests
    // (HomeScreen.kt:129); tvOS's sync path armed it too late (after the first full pull's
    // refreshActiveSource step), so guests here never got it at all.
    WatchProgressSourceCoordinator.ensureStarted()
}

/** Fork (scope identity, W2): the identity core's tvOS installation (8.0.5, 8.1). */
private fun installIdentityBarrier() {
    ProfileIdentityRouterProvider.router = BarrierProfileIdentityRouter()
    // W4 (10.3): the bound sections decide on their stamp (composeApp never sets it: base mode).
    IdentityGate.barrierMode = true
    IdentityBarrier.profileOps = ProfileRepositoryOps
    // 8.0.5: apply bodies run off Main, so Main never waits for the apply lock after boot.
    IdentityBarrier.applyDispatcher = Dispatchers.Default
    IdentityImmediate.onAccountPublished = IdentityAccountHooks::accountPublished
    // Audit #3: every settle under a new account token re-stamps the displayed list (one place).
    IdentityImmediate.onAccountTokenSettled = { ProfileRepository.stampListIfCurrent(it) }
    // W3a (9.2.2): no afterAccountOpen hook for add-ons any more; the add-on owner serves on every
    // Open emission of the gate itself (AddonListOwner.start).
    // Swift installs the revoker in NuvioTVApp.init; without one a profile transition fails closed.
    IdentityRevocation.required = true
    if (AppBuildConfig.IS_DEBUG_BUILD) {
        IdentityBarrier.debugHoldMs = { NSUserDefaults.standardUserDefaults.integerForKey("debug.identityHoldMs") }
        // W3b (8.5, 9.1.3): `-debug.cloudRefreshHoldMs <ms>`; Release and composeApp leave it null.
        CloudLibraryRepository.debugHoldMs = NSUserDefaults.standardUserDefaults.integerForKey("debug.cloudRefreshHoldMs").takeIf { it > 0 }
        // W3a (8.5): `-debug.consoleMirror YES` copies the device-row line families to stdout with a
        // wall-clock time (Kermit's own writer never reaches the devicectl console).
        if (NSUserDefaults.standardUserDefaults.boolForKey("debug.consoleMirror")) installConsoleMirror()
    }
}

/** DEBUG only (see the knob above): [ConsoleMirrorFilter]'s lines, `HH:mm:ss.SSS <message>`, to stdout. */
private fun installConsoleMirror() {
    val clock = platform.Foundation.NSDateFormatter().apply { dateFormat = "HH:mm:ss.SSS" }
    Logger.addLogWriter(object : co.touchlab.kermit.LogWriter() {
        override fun log(severity: co.touchlab.kermit.Severity, message: String, tag: String, throwable: Throwable?) {
            if (com.nuvio.app.core.observability.ConsoleMirrorFilter.shouldMirror(tag, message)) {
                println("${clock.stringFromDate(platform.Foundation.NSDate())} $message")
            }
        }
    })
}

private fun restoreBootProfileCache() {
    val log = Logger.withTag("Identity")
    if (AppBuildConfig.IS_DEBUG_BUILD && NSUserDefaults.standardUserDefaults.integerForKey("debug.identitySimulateForeignCache") == 1L) {
        NSUserDefaults.standardUserDefaults.removeObjectForKey(AuthMarkerKeys.OWNER)
        ProfileRepository.debugRewriteCachedOwner("debug-foreign")
        log.i { "[Identity] debug: simulated foreign profile cache" }
    }
    val owner = AuthStorage.loadAccountOwner()
    val action = BootProfileCache.decide(
        payloadUserId = ProfileRepository.cachedPayloadUserId(),
        trustedGuestId = resolveBoot(AuthStorage.loadAnonymousUserId(), owner).trustedGuestId,
        recordedAccountOwner = owner.takeIf { AuthStorage.isAccountOwnerRecorded() },
    )
    IdentityLocks.withApply {
        when (action) {
            BootCacheAction.Apply -> runCatching { ProfileRepository.loadCachedProfiles() }
            BootCacheAction.Defer -> log.i { "[Identity] boot: profile cache deferred to the account's publish" }
        }
    }
    IdentityRuntime.seedSlot(ProfileRepository.activeProfileId)
}

/**
 * tvOS account-data wipe (guest→account transitions and sign-out). Two layers, mirroring
 * composeApp's `LocalAccountDataCleaner`:
 *  1. In-memory/repo state via each shared repository's `clearLocalState()`/`clear()`/`reset()`.
 *  2. NSUserDefaults keys for ALL profile slots (repo-level clears only touch the active profile's
 *     `ProfileScopedKey`s), driven entirely by `core.account.AccountDataStores` — the same registry
 *     composeApp's `PlatformLocalAccountDataCleaner.ios` reads, so the two Apple wipes can no
 *     longer drift. Both iterate 1..MAX_PROFILES.
 *
 * Adding a persisted store means adding a line to [AccountDataStores.all], NOT editing this file.
 */
private object TvOsAccountDataCleaner : com.nuvio.app.core.account.AccountDataCleaner {

    override fun wipe() {
        // FIRST, before any repository below is cleared: cancel the coordinator's observe job.
        // It watches auth/profile/settings state, and AuthRepository still reports the outgoing
        // account through most of this wipe — left running, the clears below can trigger an
        // automatic old-account refresh that races the wipe. Re-armed at the very end.
        WatchProgressSourceCoordinator.clearLocalState()

        // 0) tvOS-only extras installed from tvosMain (plugins today).
        TvOsExtraLifecycleHooks.onClearLocalState()

        // 1) Repo/in-memory state (active profile scope).
        ProfileRepository.clearInMemory()
        // The avatar catalog is server-scoped: without this, a server switch kept the previous
        // server's catalog in memory and the profile screens 404'd its filenames against the new
        // server. Persisted payload is step 2's job (registry entry "AvatarStorage").
        AvatarRepository.clearLocalState()
        AddonRepository.clearLocalState()
        HomeRepository.clear()
        HomeCatalogSettingsRepository.clearLocalState()
        MetaScreenSettingsRepository.clearLocalState()
        EpisodeShuffleRepository.clearLocalState()
        LibraryRepository.clearLocalState()
        LibraryDisplaySettingsRepository.clearLocalState()
        WatchProgressRepository.clearLocalState()
        WatchedRepository.clearLocalState()
        ContinueWatchingPreferencesRepository.clearLocalState()
        EpisodeReleaseNotificationsRepository.clearLocalState()
        // Home "Upcoming" row: in-memory per-show cache only (no persisted store, hence no
        // AccountDataStores entry) — cleared here so the next account never sees this one's shows.
        UpcomingEpisodesRepository.clearLocalState()
        // FEAT-85 Up Next: in-memory resolved next episodes (no persisted store either).
        ContinueWatchingNextUp.clearLocalState()
        CollectionMobileSettingsRepository.clearLocalState()
        CollectionRepository.clearLocalState()
        // UX-14 (beta.12, Codex gate 2): FolderDetailRepository now RETAINS state across screen
        // covers (detach() replaced clear() in the tvOS pop path), so the account wipe is the
        // teardown that guarantees the next profile can never hit initialize()'s same-key
        // early-return against the previous profile's cached folder items.
        FolderDetailRepository.clear()
        ThemeSettingsRepository.clearLocalState()
        PosterCardStyleRepository.clearLocalState()
        CustomPosterUrlRepository.clearLocalState()
        CardDepthStyleRepository.clearLocalState()
        TraktAuthRepository.clearLocalState()
        TraktSettingsRepository.clearLocalState()
        // BUG-220: marks in-flight pending-stop writes stale so none is written back after the
        // on-disk wipe below, and forgets the open session.
        TraktScrobbleRepository.clearLocalState()
        // MDBList account (upstream 0a654ac4): memory-only — stops a pending device-flow poll and
        // drops the in-memory tokens. The registry fan-out below reaches it too once registered;
        // naming it here keeps the wipe independent of registration order. Its Keychain items are
        // erased in step 3b (AppleKeychainStores), never by the tracker.
        MdbListTracker.clearLocalState()
        // Provider-neutral fan-out to every registered tracking provider (Trakt, Simkl, …).
        // NOTE: this only resets IN-MEMORY state — TrackingProfileStore.clearLocalState does not
        // erase persisted payloads (removeStoredProfile does). The actual on-disk erasure happens
        // in steps 2 and 3 below, so any new provider must ALSO get an entry in
        // AccountDataStores.all. Hand-maintaining that key list here is what let Simkl's auth
        // token and sync snapshot survive a wipe.
        TrackingProviderRegistry.clearLocalState()
        PlayerSettingsRepository.clearLocalState()
        StreamBadgeSettingsRepository.clearLocalState()
        CatalogRepository.clear()
        StreamsRepository.clear()
        // W3b (9.1.4): the Cloud listing and the player's stream lists belong to the account too.
        CloudLibraryRepository.clear()
        PlayerStreamsRepository.clearAll()
        // W4: the shared source searches hold the old account's results (and debrid key hash).
        StreamSearchSessions.clear()
        // W3b review r1 #4 (same shape in the wipe): cleared on main and awaited, not queued.
        MainThreadRunner.runAndWait { MetaDetailsRepository.clearOnMain() }
        SearchRepository.reset()
        SubtitleRepository.clear()
        MainThreadRunner.runAndWait {
            PlayerLaunchStore.clear()
            StreamLaunchStore.clear()
            StreamContextStore.clear()
        }
        // In-memory sync bookkeeping is account-scoped too: cascades into
        // ProviderCredentialSync.clearAccountState(), whose legacy-migration stash is keyed by
        // profile ID only — left alive, a stash staged before sign-out could seed the NEXT
        // account's same-numbered profile with the previous account's credentials (Codex round
        // 13; the Compose cleaner already does this). This also CANCELS the settings-push
        // observer; it is re-armed at the very end of this wipe (see below).
        // (WatchProgressSourceCoordinator.clearLocalState() runs at the very top of this wipe —
        // its observe job must die before the repository clears above, not merely before this.)
        ProfileSettingsSync.clearAccountState()

        // 2) Persisted keys for every profile slot, from the shared registry.
        val defaults = NSUserDefaults.standardUserDefaults

        AccountDataStores.applePlainKeys().forEach(defaults::removeObjectForKey)

        val profileIndexedPrefixes = AccountDataStores.appleProfileIndexedPrefixes()
        val profileScopedBaseKeys = AccountDataStores.appleProfileScopedBases()
        (1..MAX_PROFILES).forEach { profileId ->
            profileIndexedPrefixes.forEach { prefix ->
                defaults.removeObjectForKey("$prefix$profileId")
            }
            profileScopedBaseKeys.forEach { baseKey ->
                defaults.removeObjectForKey("${baseKey}_$profileId")
            }
        }

        // Keys that embed runtime data (content-id hashes, manifest URLs, debrid provider ids)
        // cannot be enumerated, so they are swept by prefix. This also clears legacy defaults
        // values left by pre-migration builds for stores that are file-backed today
        // (stream_link_*, cw_enrichment_cache_*, plugins_state_*).
        val dynamicPrefixes = AccountDataStores.appleDynamicPrefixes()
        for (key in defaults.dictionaryRepresentation().keys) {
            val keyString = key as? String ?: continue
            if (dynamicPrefixes.any { keyString.startsWith(it) }) {
                defaults.removeObjectForKey(keyString)
            }
        }
        // W3b (9.1.4): the Debrid settings in memory are reloaded from the now-empty store, so no
        // key of the old account survives in memory after the sweep.
        DebridSettingsRepository.onProfileChanged()

        // 3) File-backed payload stores (PayloadFileStore) — the defaults-key removals above only
        // cover values left behind by pre-migration builds.
        com.nuvio.app.core.storage.AppleFilePayloadStores.deleteAll()

        // 3b) Keychain-backed credential stores (MDBList account tokens today) — every
        // `AppleKeySpec.Keychain` service in the registry, all profile accounts at once. The
        // tracker's clearLocalState() in step 1 only reset memory; this is the on-disk erase.
        com.nuvio.app.core.storage.AppleKeychainStores.deleteAll()

        // 4) Re-arm settings-push observation for the NEXT account. clearAccountState() above
        // cancelled it, and no sign-in path on tvOS restarts it (pre-existing gap: after a
        // sign-out → sign-in, settings pushes were dead until relaunch; the server-switch flow
        // hits the same path). Safe to arm this early: pushes stay gated on an authenticated,
        // non-anonymous AuthRepository state, and startObserving() is idempotent.
        ProfileSettingsSync.startObserving()

        // Re-arm for the next account: clearLocalState() above bumped the coordinator's lifecycle
        // generation, so ensureStarted() here binds the new generation instead of leaving it unarmed.
        WatchProgressSourceCoordinator.ensureStarted()
    }
}

/**
 * tvOS fan-out for profile-lifecycle events. `ProfileRepository.selectProfile()` calls
 * [onProfileSelected]; each target repository reloads its data for the new profile (mirrors the
 * subset of composeApp's adapter that applies to the screens tvOS ships today).
 */
/**
 * Extension points for tvOS-only source sets. appleMain compiles for iOS too (where these hooks
 * stay as no-ops), so appleMain code can't reference tvosMain classes directly — tvosMain
 * installers (e.g. `installTvOsPlugins()`) assign these instead, and the cleaner/coordinator
 * below invoke them alongside the statically-known repos.
 */
object TvOsExtraLifecycleHooks {
    @kotlin.concurrent.Volatile
    var onProfileChanged: (Int) -> Unit = {}

    @kotlin.concurrent.Volatile
    var onClearLocalState: () -> Unit = {}
}

internal object TvOsProfileLifecycleCoordinator : ProfileLifecycleCoordinator {
    private val log = Logger.withTag("TvOsProfileLifecycle")

    /** Tests only (W3b FanOutAdditionsTest): replaces every step's body; receives the step name. */
    internal var stepBodyForTest: ((String) -> Unit)? = null

    /**
     * The fan-out, step by step; a throw degrades that repository instead of killing the app.
     *
     * Fork (scope identity, W2, 8.0.2): the identity barrier runs it through
     * [onProfileSelectedChecked] on Dispatchers.Default inside an apply or window body, and a
     * must-succeed step's failure is reported (the barrier then enters Recovery(FailedApply)
     * instead of opening on a half-switched profile). Best-effort steps lose only a side effect
     * their own trigger repeats. Every step still runs whatever the others did. The step name is
     * logged so a crash report or console log names the culprit.
     */
    override fun onProfileSelected(profileIndex: Int) {
        runFanOut(profileIndex)
    }

    override fun onProfileSelectedChecked(profileIndex: Int): List<String> = runFanOut(profileIndex)

    private fun runFanOut(profileIndex: Int): List<String> {
        log.i { "Profile selected: $profileIndex — running fan-out" }
        val fanOut = CheckedFanOut { name, bestEffort, error ->
            log.e(error) { "Profile-select step '$name' failed${if (bestEffort) " (best-effort)" else ""}; continuing with the remaining steps" }
        }
        fun step(name: String, bestEffort: Boolean = false, block: () -> Unit) = fanOut.step(name, bestEffort) {
            stepBodyForTest?.invoke(name) ?: block()
        }
        // BUG-25: this list must mirror composeApp's ProfileLifecycleCoordinatorAdapter for every
        // repository tvOS uses — it had drifted to an early subset, so profile-scoped settings
        // repos NOT listed here (poster style being the reported one) kept the state loaded at
        // app boot, BEFORE the profile gate resolved the real profile id. Result: every write
        // persisted correctly under the selected profile's key while reads/renders stayed on the
        // boot-time (usually empty) row — "the option does nothing" for any profile whose id
        // differs from the boot default. The cloud-sync pull normally papers over this by calling
        // onProfileChanged() after applying a remote blob, but only presence-gated per feature —
        // a blob missing the feature key (e.g. one seeded from the BUG-20-mauled legacy "tv"
        // namespace) leaves the stale state in place for the whole session.
        step("tvOsExtras") { TvOsExtraLifecycleHooks.onProfileChanged(profileIndex) }
        step("watched") { WatchedRepository.onProfileChanged(profileIndex) }
        step("traktSettings") { TraktSettingsRepository.onProfileChanged() }
        // W4 (spec 10.4, kept): the per-slot Trakt comments toggle reloads with its profile, so the
        // settings observer's signature and the export read the incoming profile's value.
        step("traktComments") { TraktCommentsSettings.onProfileChanged() }
        step("traktAuth") { TraktAuthRepository.onProfileChanged(profileIndex) }
        // BUG-220: replay the incoming profile's pending Trakt scrobble stops (needs traktAuth
        // loaded first) and arm the watcher that replays again when Trakt auth turns on later.
        step("traktPendingScrobbleStops", bestEffort = true) { TraktScrobbleRepository.onProfileChanged(profileIndex) }
        // MDBList account: stop the outgoing profile's device-flow poll and load the incoming
        // profile's Keychain tokens. Idempotent with the registry fan-out LibraryRepository runs.
        step("mdbListAccount") { MdbListTracker.onProfileChanged() }
        step("library") { LibraryRepository.onProfileChanged(profileIndex) }
        step("libraryDisplaySettings") { LibraryDisplaySettingsRepository.onProfileChanged() }
        step("watchProgress") { WatchProgressRepository.onProfileChanged(profileIndex) }
        step("addons") { AddonRepository.onProfileChanged(profileIndex) }
        step("theme") { ThemeSettingsRepository.onProfileChanged() }
        step("posterCardStyle") { PosterCardStyleRepository.onProfileChanged() }
        // Upstream 13adcdd4: reload the pattern before the Home/catalog clears below, so the
        // incoming profile's rows are overlaid with ITS pattern, not the previous profile's.
        step("customPosters") { CustomPosterUrlRepository.onProfileChanged() }
        step("cardDepthStyle") { CardDepthStyleRepository.onProfileChanged() }
        step("playerSettings") { PlayerSettingsRepository.onProfileChanged() }
        step("streamBadges") { StreamBadgeSettingsRepository.onProfileChanged() }
        step("homeCatalogSettings") { HomeCatalogSettingsRepository.onProfileChanged() }
        step("home") { HomeRepository.clear() }
        // H1 (BUG-47/UX-13) made the See All grid's pop RETAIN CatalogRepository state (detach()
        // instead of clear()) so a detail round trip restores position. That retention must not
        // survive a profile switch: without this step the next profile opening the same
        // CatalogTarget hits load()'s same-request early-return and sees the previous profile's
        // items (Codex round 3).
        step("catalog") { CatalogRepository.clear() }
        step("metaScreenSettings") { MetaScreenSettingsRepository.onProfileChanged() }
        step("episodeShuffle") { EpisodeShuffleRepository.onProfileChanged() }
        step("continueWatchingPreferences") { ContinueWatchingPreferencesRepository.onProfileChanged() }
        step("continueWatchingEnrichment") { ContinueWatchingEnrichmentCache.onProfileChanged() }
        step("episodeReleaseAlerts") { EpisodeReleaseNotificationsRepository.onProfileChanged() }
        step("upcomingEpisodes") { UpcomingEpisodesRepository.onProfileChanged() }
        // FEAT-85 Up Next: drop the outgoing profile's resolved cards and dismiss-key map.
        step("continueWatchingNextUp") { ContinueWatchingNextUp.onProfileChanged() }
        step("tmdbSettings") { TmdbSettingsRepository.onProfileChanged() }
        step("mdbListSettings") { MdbListSettingsRepository.onProfileChanged() }
        step("searchHistory") { SearchHistoryRepository.onProfileChanged() }
        step("search") { SearchRepository.reset() }
        step("collections") { CollectionRepository.onProfileChanged() }
        // UX-14 (beta.12) made the folder grid's pop RETAIN FolderDetailRepository state
        // (detach() instead of clear()) so backing out of a title restores position — the exact
        // H1/UX-13 shape the catalog step above covers, with the exact same profile-boundary
        // hole (Codex gate 2 round 3): two profiles sharing collection/folder ids would let
        // initialize()'s same-key early-return show the previous profile's items.
        step("folderDetail") { FolderDetailRepository.clear() }
        step("collectionMobileSettings") { CollectionMobileSettingsRepository.onProfileChanged() }
        // Best-effort (8.0.2): tvOS ships no downloads feature; nothing profile-visible.
        step("downloads", bestEffort = true) { DownloadsRepository.onProfileChanged() }
        // Debrid keys/settings are profile-scoped too (tvOS-specific step; upstream keeps debrid
        // out of its adapter) — without this a guest profile switch (no cloud pull) would keep
        // the previous profile's keys in memory.
        step("debridSettings") { DebridSettingsRepository.onProfileChanged() }
        // W3b (9.1.4, S9/S27/S28): profile-scoped in-memory state the list above did not empty. All
        // must-succeed (8.0.2): a profile must never open on the previous profile's listing,
        // streams, player stream lists, searches, details, subtitles or launch payloads.
        step("cloudLibrary") { CloudLibraryRepository.clear() }
        step("streams") { StreamsRepository.clear() }
        step("playerStreams") { PlayerStreamsRepository.clearAll() }
        step("streamSearchSessions") { StreamSearchSessions.clear() }
        // Review r1 #4: main-confined state, cleared ON main and awaited (MainThreadRunner), so the
        // step neither succeeds before the clear ran nor loses its failure. MetaDetailsRepository's
        // own clear() only queues the work; the launch stores are plain maps the UI reads on main.
        step("metaDetails") { MainThreadRunner.runAndWait { MetaDetailsRepository.clearOnMain() } }
        step("subtitles") { SubtitleRepository.clear() }
        step("launchStores") {
            MainThreadRunner.runAndWait {
                PlayerLaunchStore.clear()
                StreamLaunchStore.clear()
                StreamContextStore.clear()
            }
        }
        // Upstream 1854dfc3 (upstream fans this out from ProfileRepository; tvOS owns its fan-out
        // here). MUST be last: it re-baselines the settings/credential observers from the
        // repositories every step above just reloaded, so an incoming profile's values are not
        // read as a local edit and pushed over the account blob for a profile this device has not
        // pulled yet.
        step("profileSettingsSync") { ProfileSettingsSync.onProfileChanged() }
        val failed = fanOut.failedSteps
        log.i { "Profile-select fan-out complete for profile $profileIndex${if (failed.isEmpty()) "" else " (failed: ${failed.joinToString()})"}" }
        return failed
    }

    override fun onProfilesCached() {}
}

/**
 * [AddonProfileContext] backed by the shared [ProfileRepository]. Kept private to this file and
 * given a tvOS-specific name so it does not collide with composeApp's
 * `ProfileRepositoryAddonProfileContext` (same seam, different module) when both are present in the
 * iOS framework build.
 */
private object TvOsAddonProfileContext : AddonProfileContext {
    // W3a (9.2.10): one computation, shared with the wiring tests' profile-list fixture.
    private fun now() = ProfileAddonContext(ProfileRepository.activeProfileId, ProfileRepository.state.value.activeProfile)

    override val activeProfileId: Int
        get() = now().activeProfileId

    override val activeProfileIndex: Int?
        get() = now().activeProfileIndex

    override val usesPrimaryAddons: Boolean
        get() = now().usesPrimaryAddons
}
