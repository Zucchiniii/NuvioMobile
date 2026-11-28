import Combine
import Foundation
import SharedCore

/// Resolves and observes playable streams for a title via the shared `StreamsRepository`.
///
/// `load(type:videoId:...)` kicks off resolution across installed streaming addons; `uiState`
/// (`StateFlow<StreamsUiState>`) emits `groups` of `StreamItem`s as each addon responds.
///
/// A stream is surfaced when it either carries a direct HTTP(S) URL, or is a debrid candidate
/// (torrent/`clientResolve` result from an installed addon) while in-app debrid resolution is
/// enabled — those resolve to a direct link at click time in `StreamPickerView` (mobile parity:
/// `StreamsScreen.kt` / `App.kt` click paths). Also observes the shared badge + debrid settings
/// so the picker can render badge packs, file-size chips, placement, addon logos and the
/// "Instant" cached suffix exactly like mobile's `StreamCard`.
///
/// Empty state: `emptyReason` also covers the case where the shared repository found streams
/// but the local playability filter above dropped every one of them (torrent-only results with
/// debrid resolution off) — a different, actionable message from the shared "no streams found
/// at all" reasons, with `emptyReasonHint` pointing at the fix.
@MainActor
final class StreamsViewModel: ObservableObject {
    /// One playable, addon-grouped section for the picker UI. `Equatable` (the Kotlin streams
    /// compare by their data-class `equals`), so `apply(_:)` can skip an identical republish.
    struct Group: Identifiable, Equatable {
        let id: String           // addonId
        let addonName: String
        let streams: [StreamItem]
        /// One stable row key per stream, parallel to `streams` (see `rowKeys(groupId:streams:)`).
        let rowKeys: [String]
        /// W3-16 (F4): one prebuilt row model per stream, parallel to `streams` and `rowKeys`: built
        /// once in `apply(_:)` (keys, titles, badges, the playback key), never in the picker's body.
        let rows: [StreamRowModel]
        /// The display settings `rows` were built with (badge settings, Instant suffix); a change
        /// rebuilds the rows.
        let display: StreamRowDisplay
        /// Mirrors the shared `AddonStreamGroup.isLoading` — this addon hasn't finished
        /// responding yet (more streams may still arrive). Drives the per-group header spinner.
        let isLoading: Bool
        /// Direction C: the parsed facts of `streams` (from `factsCache`), kept for the best pick so a
        /// republish never re-reads the cache. Derived from `streams`, so `==` skips them.
        let facts: [StreamFacts]

        /// The same group with a new loading flag (rows, keys and facts are reused as built).
        func withLoading(_ loading: Bool) -> Group {
            Group(id: id, addonName: addonName, streams: streams, rowKeys: rowKeys, rows: rows,
                  display: display, isLoading: loading, facts: facts)
        }

        static func == (lhs: Group, rhs: Group) -> Bool {
            lhs.id == rhs.id && lhs.addonName == rhs.addonName && lhs.streams == rhs.streams
                && lhs.rowKeys == rhs.rowKeys && lhs.rows == rhs.rows && lhs.display == rhs.display
                && lhs.isLoading == rhs.isLoading
        }
    }

    @Published private(set) var groups: [Group] = []
    @Published private(set) var isLoading: Bool = false
    @Published private(set) var emptyReason: String?
    /// Secondary guidance line for `emptyReason` — where to go fix it (e.g. which Settings
    /// section). Nil for the plain "nothing found" reasons, which have nothing actionable to add.
    @Published private(set) var emptyReasonHint: String?
    /// Focus key of the first stream row; the picker moves initial focus here when rows arrive.
    @Published private(set) var firstRowKey: String?
    /// Polish D4: the list's labelled sections (quality tiers or add-on groups) over the same rows
    /// and keys as `groups`. Built in `apply(_:)`, published with a guarded write.
    @Published private(set) var sections: [StreamListSection] = []
    /// Shared badge settings (imported packs, file-size toggle, placement, addon logo).
    @Published private(set) var badgeSettings: StreamBadgeSettingsUiState?
    /// Whether in-app debrid can resolve torrent results (drives filtering + "Instant" suffix).
    @Published private(set) var debridResolveEnabled = false
    /// Mobile parity (`StreamsScreen.kt:229`): append "- <Provider> Instant" to cached rows
    /// only when debrid resolution is on and no custom stream-name template is active.
    @Published private(set) var instantSuffixEnabled = false
    /// Non-nil when the active resolver's stored credential has failed auth (401/403) on a
    /// recent provider call — the BUG-21 failure mode where "Connected" was a lie. Rendered as
    /// a warning banner above the stream list; clears itself on the next successful call or
    /// when the user reconnects (the shared health object is the source of truth).
    @Published private(set) var credentialWarning: String?
    /// The shared repository's auto-play fields for the current request (orivio batch item 1),
    /// read by the picker's `FirstPlayAutoPlayController`. Unfiltered: the playability filter in
    /// `apply(_:)` shapes the visible list only. Republished only when a field actually changes.
    @Published private(set) var autoPlayFeed = FirstPlayAutoPlayFeed.empty
    /// Stream picker A (P1): how far the fan-out is, for the info panel's progress line. Counts the
    /// shared groups (one per add-on asked, listable or not) and the listable sources.
    @Published private(set) var fanOut = StreamFanOutProgress()
    /// Stream picker A (P2): one chip per add-on of the fan-out, in the shared group order, with
    /// its listable count and fetch state. Every add-on asked, not only the listable ones.
    @Published private(set) var sourceChips: [SourceChip] = []
    /// Stream picker A (P2): the shared per-add-on filter (`StreamsUiState.selectedFilter`); nil is
    /// "All". `groups` is already filtered by it.
    @Published private(set) var selectedFilter: String?
    /// Direction C: the panel body. Published with a guarded write.
    @Published private(set) var panelBody = StreamPickerBodyModel()

    /// The visit's body mode: decided once (`start()`, or the first `apply` in tests), `.list` after Show all.
    private var visitMode: StreamPickerSourceContent?
    /// Tiers expanded this load (section ids). Cleared on a new load, a filter change and a grouping flip.
    private var expandedSections: Set<String> = []
    /// `RejectedStreamLinks` keys for this title, pushed by the picker (`setRejectedKeys`).
    private var rejectedKeys: Set<String> = []
    /// The last published selection with its gate inputs. Cleared on a new load.
    private var pickAnchor: StreamBestPickAnchor?
    /// Inputs of the last pick, so an unchanged republish skips the Kotlin call.
    private var lastPickCachedOnly: Bool?
    private var lastPickDebridKey: String?
    /// The fan-out's progress in the current filter at the last `apply`, reused by the body actions.
    private var lastAnswered = 0
    private var lastSettled = true
    /// Risks fallback switch. W1d may flip it to `.onCompletion`; nobody else edits it.
    static var bestPickUpgradePolicy: StreamBestPickUpgradePolicy = .perAnswer
    /// Seams (tests replace them): "Source List Opens With" and the walk's Cached Sources Only.
    var listOpensWith: () -> StreamListOpensWith = StreamsViewModel.liveListOpensWith
    var autoPlayCachedOnly: () -> Bool = StreamsViewModel.liveAutoPlayCachedOnly

    private var watcher: FlowWatcher?
    private var badgeWatcher: FlowWatcher?
    private var debridWatcher: FlowWatcher?
    private var healthWatcher: FlowWatcher?
    /// Latest auth-failed provider ids from `DebridCredentialHealth`, kept to re-derive the
    /// warning when the active resolver changes (and vice versa).
    private var authFailedProviderIds: Set<String> = []
    private var activeResolverProviderId: String?
    /// Last state as applied (the raw emission as the request check presents it), kept so a
    /// debrid-settings flip re-filters without a reload.
    private var lastState: StreamsUiState?
    /// Scope identity W3a (spec 9.2.6, P21g): the raw last emission, re-presented when the request's
    /// phase moves without a new emission.
    private var lastRawState: StreamsUiState?

    // MARK: - Request-scoped check (scope identity W3a, spec 9.2.6)

    /// The picker's stream loads. `.live` is the shared repository; tests replace it.
    struct StreamLoadSeams {
        /// `reload` true: the repository's `reload` (forceRefresh); false: `load`.
        var load: @MainActor (_ reload: Bool, _ type: String, _ videoId: String, _ parentMetaId: String?,
                              _ season: KotlinInt?, _ episode: KotlinInt?, _ manualSelection: Bool) -> Void
        /// The flow's value right after a load: a deduplicated request publishes nothing new.
        var currentState: @MainActor () -> StreamsUiState?
        /// The repository's request token for these inputs (what its emissions carry).
        var requestToken: @MainActor (_ type: String, _ videoId: String, _ season: KotlinInt?,
                                      _ episode: KotlinInt?, _ manualSelection: Bool) -> String

        nonisolated static var live: StreamLoadSeams {
            StreamLoadSeams(
                load: { reload, type, videoId, parentMetaId, season, episode, manual in
                    if reload {
                        StreamsRepository.shared.reload(type: type, videoId: videoId, parentMetaId: parentMetaId,
                                                        season: season, episode: episode, manualSelection: manual)
                    } else {
                        StreamsRepository.shared.load(type: type, videoId: videoId, parentMetaId: parentMetaId,
                                                      season: season, episode: episode, manualSelection: manual)
                    }
                },
                currentState: { StreamsRepository.shared.uiState.value_ as? StreamsUiState },
                requestToken: { type, videoId, season, episode, manual in
                    StreamsRepository.shared.requestToken(type: type, videoId: videoId, season: season,
                                                          episode: episode, manualSelection: manual)
                }
            )
        }
    }

    var requestSeams: AddonRequestSeams = .live
    var loadSeams: StreamLoadSeams = .live
    /// The current request (one record per request; `requestId` checked by every terminal callback).
    private(set) var request = StreamRequestTracker<IdentityToken?>()
    /// The settle wait in flight (cancelled when the request is left or superseded).
    private var requestTask: Task<Void, Never>?
    /// The current request's inputs: its repository token, and whether its first load is a reload.
    private var requestStreamToken: String?
    private var requestIsReload = false
    private var requestManual = true
    /// Review r1 #3: the last raw emission arrived after the current request's load was issued (it is
    /// that load's own value). False from a request's start and from each re-settle until then, so
    /// the rows a re-settle rejected, and the rows a new request inherits, never count as its own.
    private var rawIsCurrentLoad = false
    /// Review r6 #1/#2/#6: the generation of the picker's pick-to-player chains. Every resolve
    /// ticket is made at its pick with the generation then (`resolveTicket`); leaving the picker
    /// (`stop()`), a newer pick and a playback start (`supersedeResolves`) move it, so a result
    /// that lands later is dropped silently (`acceptResolved`).
    private(set) var resolveGeneration = 0
    #if DEBUG
    /// Tests only: the settle wait of the current request, to await its landing.
    var requestTaskForTesting: Task<Void, Never>? { requestTask }
    #endif
    private let type: String
    private let videoId: String
    private let parentMetaId: String?
    private let season: KotlinInt?
    private let episode: KotlinInt?

    init(type: String, videoId: String, parentMetaId: String? = nil, season: Int? = nil, episode: Int? = nil) {
        self.type = type
        self.videoId = videoId
        self.parentMetaId = parentMetaId
        self.season = season.map { KotlinInt(int: Int32($0)) }
        self.episode = episode.map { KotlinInt(int: Int32($0)) }
    }

    // MARK: - Derived badge-setting conveniences (defaults mirror the shared repository)

    var showFileSizeBadges: Bool { badgeSettings?.showFileSizeBadges ?? true }
    /// Stream picker A (P1): the backdrop mode; the platform default (Cinematic on tvOS, decision
    /// D1) until the settings watcher has emitted.
    var backgroundMode: StreamBackgroundMode {
        badgeSettings?.backgroundMode ?? StreamBackgroundDefaults.shared.platformDefault
    }
    var showAddonLogo: Bool { badgeSettings?.showAddonLogo ?? false }
    var badgesOnTop: Bool { badgeSettings?.badgePlacement == .top }
    /// Polish D5: how the list is sectioned; Quality until the settings watcher has emitted.
    var groupingMode: StreamGroupingMode { badgeSettings?.groupingMode ?? .quality }
    /// GitHub #25: "Source Layout"; the launch knob wins, then the stored setting, Two-Pane until
    /// the settings watcher has emitted.
    var sourceLayout: StreamSourceLayout {
        StreamSourceLayoutDebugOverride.layout() ?? badgeSettings?.sourceLayout ?? .twoPane
    }
    /// GitHub #25: "Row Text"; the launch knob wins, then the stored setting, Nuvio by default.
    var rowText: StreamRowText {
        StreamRowTextDebugOverride.mode() ?? badgeSettings?.rowText ?? .nuvio
    }
    /// The picker draws the full-width layout (no info pane).
    var isFullWidth: Bool { sourceLayout == .fullWidth }

    /// What shapes a prebuilt row (W3-16 F4): the badge settings plus the Instant suffix.
    private var rowDisplay: StreamRowDisplay {
        StreamRowDisplay(showFileSize: showFileSizeBadges, badgesOnTop: badgesOnTop,
                         showAddonLogo: showAddonLogo, instantSuffix: instantSuffixEnabled,
                         fullWidth: isFullWidth, addonText: rowText == .addon)
    }

    /// The display settings the current `groups` were built with.
    private var appliedDisplay = StreamRowDisplay()
    /// The grouping mode and chip filter the current `sections` were built with (polish D4).
    private var appliedGrouping: StreamGroupingMode = .quality
    private var appliedSectionsFilter: String?
    /// Parsed facts by row key for the current load; cleared when a load starts (`resetForNewLoad`).
    let factsCache = StreamFactsCache()

    /// Drops the parsed facts so none cross titles or a refresh.
    func resetForNewLoad() {
        factsCache.clear()
        expandedSections = []
        pickAnchor = nil
        lastPickCachedOnly = nil
        lastPickDebridKey = nil
    }

    /// Row keys keyed by the stream's identity, not its position: add-ons stream in and the
    /// shared sort reorders, and a positional key moved focus and the resolve spinner onto a
    /// different stream. The identity is the add-on's own text plus the torrent hash, NOT the URL:
    /// debrid preparation swaps in a resolved URL while the picker is open (`replacePreparedStream`),
    /// and a URL-based key (`playbackStreamKey`) rebuilt the row and dropped its focus (review r1
    /// P2). Duplicates get a `~n` suffix; a stream with no identity falls back to its index. Keys
    /// keep the `"<groupId>#"` prefix the picker's collapse logic matches on. One SHA-256 per
    /// stream per `apply()`.
    static func rowKeys(groupId: String, streams: [StreamItem]) -> [String] {
        var seen: [String: Int] = [:]
        return streams.enumerated().map { index, stream in
            let identity = rowIdentity(stream)
            let base = identity.isEmpty ? "i\(index)" : identity
            let n = seen[base, default: 0]
            seen[base] = n + 1
            return n == 0 ? "\(groupId)#\(base)" : "\(groupId)#\(base)~\(n)"
        }
    }

    private static func rowIdentity(_ stream: StreamItem) -> String {
        let name: String = stream.name ?? ""
        let title: String = stream.title ?? ""
        let description: String = stream.description_ ?? ""
        let hash: String = stream.infoHash ?? stream.clientResolve?.infoHash ?? ""
        let fileIdx = stream.fileIdx.map { "\($0.intValue)" } ?? ""
        let text = [name, title, description, hash, fileIdx].joined(separator: "\u{1F}")
        guard !text.allSatisfy({ $0 == "\u{1F}" }) else { return "" }
        return PlaybackStreamKey.digestHex(text, bytes: 12)
    }

    /// `forceManual` false lets the shared repository run its direct auto-play flow for this load
    /// (`manualSelection: false`); the picker passes false only while first-play auto mode is armed.
    func start(forceManual: Bool = true) {
        guard watcher == nil else { return }
        resetForNewLoad()

        StreamBadgeSettingsRepository.shared.ensureLoaded()
        DebridSettingsRepository.shared.ensureLoaded()
        if visitMode == nil { resolveVisitMode() }

        watcher = FlowWatcherKt.watch(StreamsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let state = emitted as? StreamsUiState else { return }
            self.receive(state)
        }
        badgeWatcher = FlowWatcherKt.watch(StreamBadgeSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let value = emitted as? StreamBadgeSettingsUiState else { return }
            self.receive(badgeSettings: value)
        }
        debridWatcher = FlowWatcherKt.watch(DebridSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let value = emitted as? DebridSettings else { return }
            let canResolve = value.canResolvePlayableLinks
            let instant = canResolve && !value.hasCustomStreamFormatting
            if self.instantSuffixEnabled != instant { self.instantSuffixEnabled = instant }
            let previousResolverId = self.activeResolverProviderId
            self.activeResolverProviderId = canResolve ? value.activeResolverProviderId : nil
            self.updateCredentialWarning()
            if self.debridResolveEnabled != canResolve {
                self.debridResolveEnabled = canResolve
                // Filtering depends on this flag — re-derive the visible groups.
                if let last = self.lastState { self.apply(last) }
            } else if previousResolverId != self.activeResolverProviderId, let last = self.lastState {
                // Direction C: the best pick's eligibility reads the active resolver. An identical
                // republish publishes nothing, so this costs only the pick.
                self.apply(last)
            } else {
                self.reapplyIfDisplayChanged()
            }
        }
        healthWatcher = FlowWatcherKt.watch(DebridCredentialHealth.shared.authFailedProviderIds) { [weak self] emitted in
            guard let self else { return }
            // Kotlin Set<String> arrives as a Swift Set of AnyHashable.
            let ids = (emitted as? Set<AnyHashable>)?.compactMap { $0 as? String } ?? []
            self.authFailedProviderIds = Set(ids)
            self.updateCredentialWarning()
        }

        // BUG-74: the id this screen was actually handed, logged before the fetch so a tester's
        // photo shows it even if the fetch then reports nothing at all.
        StreamProbe.log("open type=\(type) id=\(videoId)"
            + (season.map { " s=\($0)" } ?? "")
            + (episode.map { " e=\($0)" } ?? ""))

        beginRequest(reload: false, forceManual: forceManual)
    }

    func stop() {
        endRequest()
        watcher?.cancel()
        watcher = nil
        badgeWatcher?.cancel()
        badgeWatcher = nil
        debridWatcher?.cancel()
        debridWatcher = nil
        healthWatcher?.cancel()
        healthWatcher = nil
        StreamsRepository.shared.clear()
    }

    /// Rebuilds `credentialWarning` from the latest health set + active resolver. Only the
    /// ACTIVE resolver's failure is surfaced here — a stale key on a non-active provider
    /// doesn't affect this screen and is handled by the Settings pane instead.
    private func updateCredentialWarning() {
        guard let providerId = activeResolverProviderId,
              authFailedProviderIds.contains(providerId) else {
            credentialWarning = nil
            return
        }
        let name = DebridProviders.shared.displayName(id: providerId)
        credentialWarning = String(
            localized: "Your \(name) session has expired. Reconnect in Settings \u{2192} Services \u{2192} Debrid."
        )
    }

    /// Stream picker A (P2): select a source chip; nil is "All". The repository republishes and
    /// `apply(_:)` rebuilds `groups` from the filtered groups.
    func selectFilter(_ addonId: String?) {
        StreamsRepository.shared.selectFilter(addonId: addonId)
    }

    /// Full re-fetch — the refresh chip (P2), and the stale-link path (a debrid resolve reports
    /// the picked link went stale; mobile shows the same "Refreshing results" toast and reloads).
    /// Uses the repository's reload() so the addon fetch carries forceRefresh=true and bypasses
    /// the HTTP cache — a stale-link retry that re-reads a cached stream list would just re-pick
    /// the dead link. No `clear()` first (P0.1 / P2): the repository starts the same request
    /// token afresh itself, and that is what lets the selected source chip survive the refresh
    /// (`StreamFilterRetention`); a `clear()` emptied the token and reset the chip to "All".
    func reload(forceManual: Bool = true) {
        lastState = nil
        resetForNewLoad()
        beginRequest(reload: true, forceManual: forceManual)
    }

    /// The stream flow's emission: remembered for a display-only re-apply, then applied. A seam so a
    /// test can drive the view model without the repositories. W3a: an emission that is this
    /// request's completion point runs the check first, so its outcome is applied with it.
    func receive(_ state: StreamsUiState) {
        lastRawState = state
        if request.phase == .loading { rawIsCurrentLoad = true }
        evaluateCompletion(state)
        republish()
    }

    /// A new request (spec 9.2.6): supersedes the current one, captures the token, awaits settle.
    /// Until its outcome is known the picker shows its loading state, never a "no add-ons" emission.
    private func beginRequest(reload: Bool, forceManual: Bool) {
        requestTask?.cancel()
        requestTask = nil
        requestIsReload = reload
        requestManual = forceManual
        rawIsCurrentLoad = false
        requestStreamToken = loadSeams.requestToken(type, videoId, season, episode, forceManual)
        let id = request.begin(token: requestSeams.currentToken())
        StreamProbe.log("request begin id=\(id.uuidString.prefix(8)) reload=\(reload)")
        awaitSettle(id)
        republish()
    }

    /// The picker left: the current request reports nothing from here on.
    private func endRequest() {
        requestTask?.cancel()
        requestTask = nil
        request.cancel()
        // Review r6 #6: the picker left: every pick still in flight is gone (no message, no reload).
        resolveGeneration += 1
    }

    /// Review r4 #4: the ONE start of the request's one reload (from its completion check or an
    /// action point): the rows shown stop counting as its own until the reload's load is issued,
    /// and it awaits the settle again.
    private func reSettle(_ id: UUID) {
        rawIsCurrentLoad = false
        awaitSettle(id)
    }

    private func awaitSettle(_ id: UUID) {
        guard request.isCurrent(id) else { return }
        let token = request.token(of: id) ?? nil
        let settle = requestSeams.awaitSettle
        requestTask = Task { @MainActor [weak self] in
            let result = await settle(token)
            guard let self else { return }
            self.handleRequest(.settle(Task.isCancelled ? .cancelled : result), id)
            self.republish()
        }
    }

    /// The one entry for every event of a request; the tracker drops any event whose `requestId`
    /// is not the current one, so a left or superseded request performs nothing.
    private func handleRequest(_ event: StreamRequestEvent, _ id: UUID) {
        switch request.handle(event, requestId: id) {
        case .ignore:
            return
        case .awaitSettle:
            StreamProbe.log("request changed id=\(id.uuidString.prefix(8)) — re-settling for one reload")
            reSettle(id)
        case let .load(retry):
            rawIsCurrentLoad = false
            loadSeams.load(retry || requestIsReload, type, videoId, parentMetaId, season, episode, requestManual)
            // A deduplicated request publishes nothing new: judge the value the load left.
            if let now = loadSeams.currentState() {
                lastRawState = now
                rawIsCurrentLoad = true
                evaluateCompletion(now)
            }
        case let .check(generation, revision):
            let token = request.token(of: id) ?? nil
            handleRequest(.check(requestSeams.check(token, generation, revision)), id)
        case let .finish(outcome):
            StreamProbe.log("request end id=\(id.uuidString.prefix(8)) outcome=\(outcome)")
        }
    }

    /// The picker's completion point: the first emission for this request's token with nothing
    /// loading and an outcome (groups or a reason). A reload's first empty, non-loading frame is not one.
    private func evaluateCompletion(_ state: StreamsUiState) {
        guard let id = request.currentId, request.phase == .loading,
              Self.isCompletion(state, requestToken: requestStreamToken) else { return }
        handleRequest(.completed, id)
    }

    nonisolated static func isCompletion(_ state: StreamsUiState, requestToken: String?) -> Bool {
        let token: String? = state.requestToken
        return token == requestToken && !state.isAnyLoading
            && (!state.groups.isEmpty || state.emptyStateReason != nil)
    }

    // MARK: - The action point (review r3 #3/#4)

    /// The shown rows came from this request's own load (its emissions since the load was issued).
    private var rowsAreOwn: Bool {
        let rawToken: String? = lastRawState?.requestToken
        return rawIsCurrentLoad && rawToken == requestStreamToken
    }

    /// The picker's ONE action point: every consumer of a stream row goes through it at the moment
    /// it acts (a row press, the best-pick card, the alternative pills and the long-press player
    /// choices through `selectableStream(forRowKey:)`, "Try Next Source", and an auto-play candidate
    /// handed to the first-play controller in `republish()`). It revalidates the captured request
    /// synchronously (`StreamRequestTracker.checkAction`: token, generation, revision) and performs
    /// the outcome: a changed list runs the request's one reload, an identity change its silent
    /// end, a second change its failure. Rows stay visible, focusable and pressable meanwhile; only
    /// what an action does depends on the check. Returns whether the action may proceed.
    @discardableResult
    func streamActionStands(_ what: String) -> Bool { actionPoint(what) == .proceed }

    /// Review r4 #1: the same action point for an action on rows HELD since an earlier moment (the
    /// first-play walk's every pick, the list "Try Next Source" kept at the press, an engine retry
    /// of the failed source): `stamp` is the request and list those rows came from
    /// (`StreamRequestTracker.checkHeldAction`). Rows of the current result run the request's
    /// outcomes as above; rows of a list that no longer stands, from a request that is not (or no
    /// longer) the current result, are dropped and nothing else moves.
    @discardableResult
    func heldActionStands(_ stamp: StreamRequestStamp<IdentityToken?>, _ what: String) -> Bool {
        heldPickVerdict(stamp, what) == .stands
    }

    /// Review r5 #1: the held action point for a walk's pick, with why a dropped pick was dropped
    /// (`StreamActionDecision.pickVerdict`): the first-play walk's give-up then says list change or
    /// identity change, never one for the other. `stamp` nil: the current rows' own check.
    func heldPickVerdict(_ stamp: StreamRequestStamp<IdentityToken?>?, _ what: String) -> StreamPickVerdict {
        let check = requestSeams.check
        let decision: StreamActionDecision
        if let stamp {
            decision = perform(request.checkHeldAction(stamp) { check($0, $1, $2) }, what)
        } else {
            decision = actionPoint(what)
        }
        return decision.pickVerdict(phaseAfter: request.phase)
    }

    /// The request and list the current rows came from, for an action that holds them
    /// (`heldActionStands`); nil while the request has no result to act on.
    var requestStamp: StreamRequestStamp<IdentityToken?>? { request.stamp }

    /// Review r6 #2: the stamp of the rows shown now, for an action that snapshots them for later
    /// (the failure alert's "Try Next Source" on the live list): the request's stamp only while
    /// the rows are its own (loading with its own emissions, or a loaded result); nil otherwise,
    /// which drops the later action.
    var shownRowsStamp: StreamRequestStamp<IdentityToken?>? {
        switch request.phase {
        case .loading?: return rowsAreOwn ? request.stamp : nil
        case .finished(.loaded)?: return request.stamp
        default: return nil
        }
    }

    // MARK: - Resolve tickets (review r6 #1/#2/#6)

    /// A ticket for a pick about to cross an asynchronous step (a resolve, the subtitle wait, the
    /// alert's delayed action). Supersedes every earlier chain of this picker.
    func resolveTicket(_ check: StreamResolveTicket<IdentityToken?>.Check) -> StreamResolveTicket<IdentityToken?> {
        resolveGeneration += 1
        return StreamResolveTicket(check: check, generation: resolveGeneration)
    }

    /// A playback started (or another chain took over): every chain in flight is gone.
    func supersedeResolves() { resolveGeneration += 1 }

    /// The picker's ONE acceptance of a result that crossed an asynchronous step since its pick
    /// (`StreamResolveTicket.acceptance`): gone (left or superseded) and left (the screen is off)
    /// drop it silently, before any message or reload; a held list that no longer stands is
    /// carried out here (`perform`: the request's one reload, its silent or failed end, or a plain
    /// drop) and nothing plays. The caller clears its own in-flight state on false (the row
    /// spinner, the hand-off cover). Returns whether the result may be acted on.
    func acceptResolved(_ ticket: StreamResolveTicket<IdentityToken?>, onScreen: Bool, _ what: String) -> Bool {
        let check = requestSeams.check
        switch request.acceptResolved(ticket, ownerGeneration: resolveGeneration, ownerHere: onScreen,
                                      check: { check($0, $1, $2) }) {
        case .accept:
            return true
        case .gone:
            StreamProbe.log("\(what) dropped: the pick was left or superseded")
            return false
        case .left:
            StreamProbe.log("\(what) dropped: the picker is off screen")
            return false
        case let .dropped(decision):
            _ = perform(decision, what)
            return false
        }
    }

    private func actionPoint(_ what: String) -> StreamActionDecision {
        let check = requestSeams.check
        return perform(request.checkAction(rowsAreOwn: rowsAreOwn) { check($0, $1, $2) }, what)
    }

    /// The ONE place an action point's decision is carried out (both kinds of action).
    private func perform(_ decision: StreamActionDecision, _ what: String) -> StreamActionDecision {
        switch decision {
        case .proceed:
            break
        case .ignore:
            StreamProbe.log("\(what) ignored: the rows are not the current request's own")
        case .reload:
            StreamProbe.log("\(what) dropped: the add-on list changed — re-settling for one reload")
            if let id = request.currentId { reSettle(id) }
            republish()
        case let .finish(outcome):
            StreamProbe.log("\(what) dropped: request end outcome=\(outcome)")
            republish()
        case let .drop(reason):
            StreamProbe.log("\(what) dropped: the list it was handed no longer stands (\(reason))")
        }
        return decision
    }

    /// The stream listed under `key` for a press, through the action point (nil if the list changed
    /// under the press, or the action point dropped it: the press does nothing).
    func selectableStream(forRowKey key: String) -> StreamItem? {
        var found: StreamItem?
        for group in groups {
            if let index = group.rowKeys.firstIndex(of: key), index < group.streams.count {
                found = group.streams[index]
                break
            }
        }
        guard let found, streamActionStands("row press") else { return nil }
        return found
    }

    /// Re-applies the last emission as the current request presents it. Review r3 #3: a NEW auto-play
    /// candidate is handed to the first-play controller only through the action point; one it does
    /// not let through (inherited from an earlier request, or shown while the request settles) is
    /// stripped and the state reads as still loading, so the controller waits.
    private func republish() {
        guard let raw = lastRawState ?? (request.currentId != nil ? Self.blankState : nil) else { return }
        var presented = Self.present(raw, phase: request.phase, requestToken: requestStreamToken)
        if Self.carriesAutoPlayCandidate(presented), !Self.sameCandidate(presented, autoPlayFeed) {
            switch actionPoint("auto-play candidate") {
            case .proceed:
                break
            case .ignore, .drop:
                presented = Self.loadingView(presented, force: true)
            case .reload, .finish:
                return // the action point republished the request's new phase
            }
        }
        lastState = presented
        apply(presented)
    }

    nonisolated static func carriesAutoPlayCandidate(_ state: StreamsUiState) -> Bool {
        let stream: StreamItem? = state.autoPlayStream
        return stream != nil || !state.autoPlayCandidates.isEmpty
    }

    /// The candidate part of `state` is the one the controller was already handed.
    private nonisolated static func sameCandidate(_ state: StreamsUiState, _ feed: FirstPlayAutoPlayFeed) -> Bool {
        let token: String? = state.requestToken
        let stream: StreamItem? = state.autoPlayStream
        return token == feed.requestToken && stream == feed.autoPlayStream
            && state.autoPlayCandidates == feed.autoPlayCandidates
    }

    private nonisolated static var blankState: StreamsUiState {
        StreamsUiState(
            requestToken: nil, groups: [], activeAddonIds: [], installedAddonIds: [], selectedFilter: nil,
            isAnyLoading: false, emptyStateReason: nil, autoPlayStream: nil, autoPlayCandidates: [],
            isDirectAutoPlayFlow: false, showDirectAutoPlayOverlay: false, overlayMessage: nil)
    }

    /// What the picker shows for `raw` in the request's `phase` (spec 9.2.6's path table): no request
    /// or a loaded result → the emission as is; settling (the first wait, or before the one reload),
    /// or another request's emission while this one loads → the loading state, never its empty reason;
    /// silent → nothing (loading cleared); failed → `StreamFetchFailed`, never `NoAddonsInstalled`.
    nonisolated static func present(_ raw: StreamsUiState, phase: StreamRequestPhase?,
                                    requestToken: String?) -> StreamsUiState {
        switch phase {
        case nil, .finished(.loaded)?:
            return raw
        case .settling?, .checking?:
            return loadingView(raw)
        case .loading?:
            let token: String? = raw.requestToken
            return token == requestToken ? raw : loadingView(raw)
        case .finished(.silent)?:
            return outcomeView(raw, reason: nil)
        case .finished(.failed)?:
            return outcomeView(raw, reason: .streamfetchfailed)
        }
    }

    /// `force`: strip the auto-play fields even from a state that is already loading (an emission
    /// that is still loading may carry a candidate the repository selected early).
    private nonisolated static func loadingView(_ raw: StreamsUiState, force: Bool = false) -> StreamsUiState {
        if !force && raw.isAnyLoading && raw.emptyStateReason == nil { return raw }
        return StreamsUiState(
            requestToken: raw.requestToken, groups: raw.groups, activeAddonIds: raw.activeAddonIds,
            installedAddonIds: raw.installedAddonIds, selectedFilter: raw.selectedFilter, isAnyLoading: true,
            emptyStateReason: nil, autoPlayStream: nil, autoPlayCandidates: [],
            isDirectAutoPlayFlow: raw.isDirectAutoPlayFlow, showDirectAutoPlayOverlay: false, overlayMessage: nil)
    }

    private nonisolated static func outcomeView(_ raw: StreamsUiState, reason: StreamsEmptyStateReason?) -> StreamsUiState {
        StreamsUiState(
            requestToken: raw.requestToken, groups: [], activeAddonIds: [], installedAddonIds: [],
            selectedFilter: raw.selectedFilter, isAnyLoading: false, emptyStateReason: reason,
            autoPlayStream: nil, autoPlayCandidates: [], isDirectAutoPlayFlow: false,
            showDirectAutoPlayOverlay: false, overlayMessage: nil)
    }

    #if DEBUG
    /// Tests only: `start()`'s request without its watchers and settings repositories.
    func beginRequestForTesting(reload: Bool = false, forceManual: Bool = true) {
        beginRequest(reload: reload, forceManual: forceManual)
    }

    /// Tests only: the picker left (`stop()`'s request half, without the repository clear).
    func endRequestForTesting() { endRequest() }
    #endif

    /// The badge-settings flow's emission. The prebuilt rows carry these settings (W3-16 F4): rebuild
    /// only if they moved. A seam for tests, like `receive(_:)`.
    func receive(badgeSettings value: StreamBadgeSettingsUiState) {
        badgeSettings = value
        reapplyIfDisplayChanged()
    }

    /// Re-derives the groups when only the row display settings moved (badge settings, Instant
    /// suffix) since the last `apply(_:)`; a no-op before the first emission or when they are equal.
    private func reapplyIfDisplayChanged() {
        guard let last = lastState, rowDisplay != appliedDisplay || groupingMode != appliedGrouping else { return }
        apply(last)
    }

    /// Publishes `state` to the picker. W3-16 (F4): the rows (keys included) are built here, once per
    /// stream — a group whose streams, name and display settings are unchanged since the last call
    /// is reused as built (no SHA for its keys, no Kotlin bridging for its titles) — and a result
    /// identical to what is already published is not republished at all: every `@Published` write
    /// below is guarded, because an equal write still invalidates the picker's body.
    func apply(_ state: StreamsUiState) {
        let loading = state.isAnyLoading
        if isLoading != loading { isLoading = loading }
        let debridEnabled = debridResolveEnabled
        let display = rowDisplay
        appliedDisplay = display

        var previous: [String: Group] = [:]
        for group in groups where previous[group.id] == nil { previous[group.id] = group }

        // P2: every add-on of the fan-out with its listable streams, computed ONCE per group (W3-16's
        // budget: `isListable` is three Kotlin bridge reads per stream). The chips see every add-on;
        // the list sees only the selected one (`selectedFilter`), or all of them.
        let filter: String? = state.selectedFilter
        let listed: [(group: AddonStreamGroup, playable: [StreamItem])] = state.groups.map { group in
            (group, group.streams.filter { Self.isListable(stream: $0, debridEnabled: debridEnabled) })
        }
        let chips: [SourceChip] = listed.map { entry in
            SourceChip(
                id: entry.group.addonId,
                name: entry.group.addonName,
                count: entry.playable.count,
                isLoading: entry.group.isLoading,
                error: { let e: String? = entry.group.error; return (e ?? "").isEmpty ? nil : e }()
            )
        }
        if chips != sourceChips { sourceChips = chips }
        if filter != selectedFilter { selectedFilter = filter }

        let next: [Group] = listed.compactMap { entry in
            let group = entry.group
            guard filter == nil || group.addonId == filter else { return nil }
            let playable = entry.playable
            guard !playable.isEmpty else { return nil }
            if let old = previous[group.addonId], old.display == display,
               old.addonName == group.addonName, old.streams == playable {
                return old.withLoading(group.isLoading)
            }
            let keys = Self.rowKeys(groupId: group.addonId, streams: playable)
            #if DEBUG
            let rowsStart = CFAbsoluteTimeGetCurrent()
            let missesBefore = factsCache.missCount
            #endif
            let facts = zip(keys, playable).map { key, stream in
                factsCache.facts(forKey: key, stream: stream)
            }
            let rows = zip(zip(keys, playable), facts).map { pair, f in
                StreamRowModel.make(stream: pair.1, facts: f, key: pair.0, display: display)
            }
            #if DEBUG
            StreamProbe.log("rows built n=\(rows.count) parsed=\(factsCache.missCount - missesBefore) ms=\(Int((CFAbsoluteTimeGetCurrent() - rowsStart) * 1000))")
            #endif
            return Group(id: group.addonId, addonName: group.addonName, streams: playable,
                         rowKeys: keys, rows: rows, display: display, isLoading: group.isLoading,
                         facts: facts)
        }
        // Polish D4: sections are rebuilt only when the groups, the mode or the filter moved; one
        // tier-bridge call per build. Compared BEFORE `groups` is overwritten.
        let mode = groupingMode
        let previousFilter = appliedSectionsFilter
        let previousGrouping = appliedGrouping
        let sectionsStale = next != groups || mode != appliedGrouping || filter != appliedSectionsFilter
        if next != groups { groups = next }
        let nextSections = sectionsStale
            ? StreamListSection.build(groups: next, mode: mode, selectedFilter: filter)
            : sections
        if nextSections != sections { sections = nextSections }
        appliedGrouping = mode
        appliedSectionsFilter = filter
        // The info pane's progress counts the whole fan-out, whatever chip is selected.
        let progress = StreamFanOutProgress(
            answered: state.groups.filter { !$0.isLoading }.count,
            expected: state.groups.count,
            sources: chips.reduce(0) { $0 + $1.count },
            addonsWithSources: chips.filter { $0.count > 0 }.count,
            isLoading: loading,
            hasOutcome: !state.groups.isEmpty || state.emptyStateReason != nil
        )
        if progress != fanOut { fanOut = progress }
        let first = nextSections.first?.rows.first?.key

        // Direction C: expansion is per filter and grouping (a different list).
        if sectionsStale && (filter != previousFilter || mode != previousGrouping) { expandedSections = [] }
        if visitMode == nil { resolveVisitMode() }
        let answeredNow = state.filteredGroups.filter { !$0.isLoading }.count
        let settledNow = !state.filteredGroups.contains { $0.isLoading }
        let cachedOnly = (visitMode == .tiers) ? autoPlayCachedOnly() : false
        let debridKey = "\(debridEnabled)|\(activeResolverProviderId ?? "")"
        let pickNeeded = visitMode == .tiers
            && (sectionsStale || cachedOnly != lastPickCachedOnly || debridKey != lastPickDebridKey
                || answeredNow != lastAnswered || settledNow != lastSettled)
        lastAnswered = answeredNow
        lastSettled = settledNow
        if pickNeeded { lastPickDebridKey = debridKey }
        rebuildPanelBody(pickNeeded: pickNeeded, cachedOnly: cachedOnly, firstKey: first)

        if firstRowKey != first { firstRowKey = first }

        var reason: String?
        var hint: String?
        // `hasOutcome` (review r2): a reload first emits an empty, non-loading state for a frame;
        // no reason for that one, it is not a verdict.
        if next.isEmpty && !loading && progress.hasOutcome {
            // Cached Sources Only hid links the add-ons did not mark cached: say so before any
            // generic reason, or the empty screen gives no hint the setting is the cause.
            let cachedOnlyHidden = state.filteredGroups.reduce(0) { $0 + Int($1.cachedOnlyHiddenCount) }
            if cachedOnlyHidden > 0 {
                (reason, hint) = Self.describeCachedOnlyHidden(count: cachedOnlyHidden)
            } else if let filter, let chip = chips.first(where: { $0.id == filter }) {
                // P2 (review r1): one add-on is selected and it has nothing listable: say so about
                // THAT add-on, never the whole fan-out's counts or debrid hints.
                (reason, hint) = Self.describeFilteredSource(chip)
            } else {
                // The shared repository's `emptyStateReason` only covers "we truly found nothing"
                // (no addons, fetch failed, etc.) — it has no concept of the local playability
                // filter above, so a title with plenty of raw torrent results but no debrid
                // connection still reports `NoStreamsFound`-adjacent nils here. Detect that case
                // ourselves: shared handed us streams, but every one of them got filtered out.
                let rawCount = state.filteredGroups.reduce(0) { $0 + $1.streams.count }
                if rawCount > 0 {
                    (reason, hint) = Self.describeFiltered(rawCount: rawCount, debridEnabled: debridEnabled)
                } else {
                    (reason, hint) = Self.describe(state.emptyStateReason)
                }
            }
        }
        if emptyReason != reason { emptyReason = reason }
        if emptyReasonHint != hint { emptyReasonHint = hint }

        // Last, so a controller reacting to it (`.onReceive`) already sees this state's list.
        // Never the overlay flag (`showDirectAutoPlayOverlay`): the tmdb→IMDb remap briefly
        // publishes a state with it off mid-flow. The controller reads the flow fields instead.
        let token: String? = state.requestToken
        let autoStream: StreamItem? = state.autoPlayStream
        let feed = FirstPlayAutoPlayFeed(
            requestToken: token,
            autoPlayStream: autoStream,
            autoPlayCandidates: state.autoPlayCandidates,
            isDirectAutoPlayFlow: state.isDirectAutoPlayFlow,
            isAnyLoading: state.isAnyLoading,
            hasOutcome: !state.groups.isEmpty || state.emptyStateReason != nil,
            // Review r4 #1: the list a candidate handed over here came from; the walk checks every
            // later pick against it.
            requestStamp: autoStream != nil || !state.autoPlayCandidates.isEmpty ? request.stamp : nil,
            // Review r6 #5: a request that ended without a result ends the controller's search.
            requestEnded: { () -> StreamRequestOutcome? in
                if case let .finished(outcome)? = request.phase, outcome != .loaded { return outcome }
                return nil
            }()
        )
        if feed != autoPlayFeed { autoPlayFeed = feed }
    }

    // MARK: - Direction C: the panel body

    /// Direction C D1: "Show all" for this visit. Rebuilds `panelBody` as `.list`
    /// (`firstFocusKey` = `firstRowKey`).
    func showAll() {
        visitMode = .list
        rebuildPanelBody(pickNeeded: false, cachedOnly: lastPickCachedOnly ?? false, firstKey: firstRowKey)
    }

    /// Direction C D5: expand one section for this load (no collapse). No-op for an unknown id.
    func expandSection(_ id: String) {
        guard visitMode == .tiers, sections.contains(where: { $0.id == id }),
              !expandedSections.contains(id) else { return }
        expandedSections.insert(id)
        rebuildPanelBody(pickNeeded: false, cachedOnly: lastPickCachedOnly ?? false, firstKey: firstRowKey)
    }

    /// Direction C D8: the picker's `rejectedKeys` (re-read at the moments they change). Guarded.
    func setRejectedKeys(_ keys: Set<String>) {
        guard keys != rejectedKeys else { return }
        rejectedKeys = keys
        guard visitMode == .tiers else { return }
        let cachedOnly = lastPickCachedOnly ?? autoPlayCachedOnly()
        rebuildPanelBody(pickNeeded: true, cachedOnly: cachedOnly, firstKey: firstRowKey)
    }

    /// `.tiers` unless "Source List Opens With" (or the DEBUG knob) says Full List.
    private func resolveVisitMode() {
        visitMode = (listOpensWith() == .fullList) ? .list : .tiers
    }

    /// Rebuilds `panelBody` from the published sections and the pick anchor; a body equal to the
    /// published one is not written. `.list` is the A list untouched.
    private func rebuildPanelBody(pickNeeded: Bool, cachedOnly: Bool, firstKey: String?) {
        let mode = visitMode ?? .tiers
        let next: StreamPickerBodyModel
        if mode == .list {
            next = StreamPickerBodyModel.build(mode: .list, sections: sections, firstRowKey: firstKey,
                                               selection: .none, settled: lastSettled, expanded: [])
        } else {
            if pickNeeded { runBestPick(cachedOnly: cachedOnly) }
            next = StreamPickerBodyModel.build(mode: .tiers, sections: sections, firstRowKey: firstKey,
                                               selection: pickAnchor?.selection ?? .none,
                                               settled: lastSettled, expanded: expandedSections)
        }
        if next != panelBody { panelBody = next }
    }

    /// One Kotlin call over the facts the groups already hold (no parsing), then the upgrade gate.
    private func runBestPick(cachedOnly: Bool) {
        #if DEBUG
        let start = CFAbsoluteTimeGetCurrent()
        #endif
        let streams = groups.flatMap(\.streams)
        let facts = groups.flatMap(\.facts)
        let rows = groups.flatMap(\.rows)
        var fresh = StreamBestPickSelection.none
        var eligibleKeys: Set<String> = []
        var eligibleCount = 0
        if !rows.isEmpty {
            let rejected = rows.map { KotlinBoolean(bool: !rejectedKeys.isEmpty && rejectedKeys.contains($0.playbackKey)) }
            let result = StreamBestPick.shared.pick(
                streams: streams, facts: facts, rejected: rejected, debridEnabled: debridResolveEnabled,
                activeResolverProviderId: activeResolverProviderId, cachedOnly: cachedOnly)
            let ranked = result.ranked.map { $0.intValue }
            eligibleCount = ranked.count
            eligibleKeys = Set(ranked.map { rows[$0].key })
            fresh = StreamBestPickSelection(
                bestKey: result.best.map { rows[$0.intValue].key },
                fhdKey: result.bestFhd.map { rows[$0.intValue].key },
                directKey: result.bestDirect.map { rows[$0.intValue].key })
        }
        let availableKeys = Set(rows.filter { !rejectedKeys.contains($0.playbackKey) }.map(\.key))
        pickAnchor = StreamBestPickGate.resolve(
            previous: pickAnchor, fresh: fresh, eligibleKeys: eligibleKeys, availableKeys: availableKeys,
            answered: lastAnswered, settled: lastSettled, filter: selectedFilter,
            policy: Self.bestPickUpgradePolicy)
        lastPickCachedOnly = cachedOnly
        #if DEBUG
        StreamProbe.log("best pick n=\(rows.count) eligible=\(eligibleCount) ms=\(Int((CFAbsoluteTimeGetCurrent() - start) * 1000))")
        #endif
    }

    /// The knob wins over the stored setting.
    static func liveListOpensWith() -> StreamListOpensWith {
        if let pinned = StreamListOpensWithDebugOverride.mode() { return pinned }
        let state = StreamBadgeSettingsRepository.shared.uiState.value_ as? StreamBadgeSettingsUiState
        return state?.listOpensWith ?? .bestPick
    }

    /// Cached Sources Only counts only while Auto-Play Best Source is on (the toggle is hidden
    /// otherwise): the same gate the walk has.
    static func liveAutoPlayCachedOnly() -> Bool {
        PlayerSettingsRepository.shared.ensureLoaded()
        let state = PlayerSettingsRepository.shared.uiState.value_ as? PlayerSettingsUiState
        return state?.streamAutoPlayMode == StreamAutoPlayMode.firstStream
            && (state?.streamAutoPlayCachedOnly ?? false)
    }

    /// Whether the picker lists `stream` at all: it has a direct link, it is a torrent /
    /// clientResolve result from an installed add-on that the in-app debrid connection resolves at
    /// click time (`DirectDebridPlaybackResolver`), or (batch D U2, upstream 94976222) its only
    /// playable field is a YouTube video id, which `StreamPickerView` resolves on the device when
    /// the row is picked. Note the first-play auto-start never sees a ytId-only stream: the shared
    /// `autoPlayCandidates` selector and `FirstPlayAutoPlayController` walk only direct links and
    /// debrid candidates, which excludes it on purpose (the resolve costs seconds and its link
    /// expires within hours).
    /// The rule lives in shared `StreamListability` so the Cached Sources Only hidden count uses
    /// the same one (one bridge call per stream).
    static func isListable(stream: StreamItem, debridEnabled: Bool) -> Bool {
        // Single source of truth in shared Kotlin (StreamListability), shared with the format-badge probe.
        StreamListability.shared.isListable(stream: stream, debridCanResolve: debridEnabled)
    }

    /// Builds the reason/hint pair for the "shared found streams, but our playability filter
    /// dropped all of them" case. Distinguishes the common cause (debrid off, torrent-only
    /// results) from the rarer one (debrid already on, but nothing still resolved) so the hint
    /// never tells someone to do something they've already done.
    private static func describeFiltered(rawCount: Int, debridEnabled: Bool) -> (String, String?) {
        let sourceWord = rawCount == 1 ? "source" : "sources"
        if !debridEnabled {
            let reason = String(localized: "Found \(rawCount) torrent \(sourceWord), but no debrid service is connected.")
            let hint = String(localized: "Connect one in Settings \u{2192} Services \u{2192} Debrid, or turn on \u{201C}Resolve Streams with Debrid\u{201D}.")
            return (reason, hint)
        }
        let reason = String(localized: "Found \(rawCount) \(rawCount == 1 ? "stream" : "streams"), but none could be resolved to a playable link.")
        return (reason, nil)
    }

    /// Empty state when "Cached Sources Only" hid every link: the add-ons sent sources, none of
    /// them marked cached. `count` holds only rows the other source filters would keep, so the
    /// hint's promise holds. One catalog key with a plural variation: the whole sentence localizes.
    static func describeCachedOnlyHidden(count: Int) -> (String, String?) {
        let reason = String(localized: "\(count) uncached sources hidden by Cached Sources Only.")
        let hint = String(localized: "Turn it off in Settings \u{2192} Sources to see them.")
        return (reason, hint)
    }

    /// P2: the empty state for one selected add-on: its failure (the shared `error` as the hint),
    /// or simply nothing playable from it.
    static func describeFilteredSource(_ chip: SourceChip) -> (String, String?) {
        if let error = chip.error, !error.isEmpty {
            return (String(localized: "\(chip.name) couldn\u{2019}t be reached."), error)
        }
        return (String(localized: "\(chip.name) returned no playable sources."), nil)
    }

    /// BUG-74: `NoCompatibleAddons` used to assert "only a metadata catalog (Cinemeta) is set up",
    /// which was a guess dressed as a fact — and when a `tmdb:` id filtered out addons the user
    /// definitely had installed, it was a confident lie that sent them looking in the wrong place
    /// for three weeks. Both strings now describe what we actually know, and the id case has its
    /// own reason so it can say so.
    private static func describe(_ reason: StreamsEmptyStateReason?) -> (String, String?) {
        switch reason?.name {
        case "NoAddonsInstalled":
            return (String(localized: "No addons installed."),
                    String(localized: "Add one in the Add-ons tab."))
        case "NoCompatibleAddons":
            return (String(localized: "None of your addons provide streams for this title."),
                    String(localized: "Your installed addons either don\u{2019}t serve streams, or don\u{2019}t cover this content type."))
        case "IncompatibleContentId":
            return (String(localized: "Couldn\u{2019}t look this title up with your stream addons."),
                    String(localized: "It was opened from a TMDB source and has no matching IMDb id, which is what stream addons need. Opening it from search or a different row usually works."))
        case "NoStreamsFound":
            return (String(localized: "No streams found for this title."), nil)
        case "StreamFetchFailed":
            return (String(localized: "Stream lookup failed."), nil)
        default:
            return (String(localized: "No playable streams. Install a streaming addon, or connect a debrid account in Settings \u{2192} Services \u{2192} Debrid to play torrent results."), nil)
        }
    }

    deinit {
        watcher?.cancel()
        badgeWatcher?.cancel()
        debridWatcher?.cancel()
        healthWatcher?.cancel()
    }
}

// MARK: - Fan-out progress (stream picker A, P1)

/// What the info panel's progress line reads: add-ons answered of add-ons asked, the listable
/// source count, and whether anything is still loading. Equatable so an unchanged value is not
/// republished.
nonisolated struct StreamFanOutProgress: Equatable {
    /// Add-ons that have answered (with or without sources).
    var answered = 0
    /// Add-ons asked in this fan-out (one shared group each).
    var expected = 0
    /// Listable sources across every answered add-on.
    var sources = 0
    /// Add-ons that returned at least one listable source (the "from N add-ons" count).
    var addonsWithSources = 0
    var isLoading = false
    /// The shared repository has said something for this request (groups or an empty-state
    /// reason). False before the first emission, when nothing is known yet (review r1 P3).
    var hasOutcome = false
}
