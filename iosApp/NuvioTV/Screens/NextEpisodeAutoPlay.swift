import Combine
import Foundation
import SwiftUI
import SharedCore

/// Next-episode autoplay orchestration for the tvOS player (Phase 8b).
///
/// Swift port of mobile's `PlayerNextEpisodeAutoPlay` orchestration on the shared pieces:
///  - next-episode resolution over the `PlaybackContext.episodes` list (aired episodes only),
///  - trigger thresholds from shared `PlayerSettingsUiState` (percentage / minutes-before-end),
///  - stream resolution via shared `PlayerStreamsRepository.loadEpisodeStreams`,
///  - stream choice via shared `StreamAutoPlaySelector` (binge-group preference included), plus
///    NuvioTV's same-release filename match (shared `FilenameEpisodeMatcher`, upstream 953938c72),
///  - a 3-2-1 countdown, then handing the new `PlaybackContext` back to the presenter.
///
/// Mobile parity notes: the default settings (MANUAL mode + prefer-binge-group) auto-select the
/// first stream, preferring the current stream's binge group — same as the phone. Downloads are
/// skipped (not functional on tvOS) and outro-segment timing is simplified to the settings
/// threshold, except that a post-credits scene after the last outro holds the trigger until the
/// scene ends (shared `nextEpisodeHoldUntilMs`, upstream 77ce8a73).
///
/// Offline (upstream bb94cb1c1, reworked in review): only the AUTOMATIC search starts (the
/// threshold and the #2150 re-arm) are gated on the network path. Offline, the threshold puts the
/// card up in its own phase, `.offlineDeferred` ("Offline — press to find the next episode", no
/// spinner, mapped to the Play Next action on both engines), instead of a `.searching` spinner
/// with no search behind it. The deferred search starts by itself on the first progress tick
/// that sees the path satisfied again, or at once on a press (which is tried even while the path
/// says offline). A pressed or reconnect-started search that ends with no stream while still
/// offline goes back to the offline card, so a later press can retry. At end of file, still
/// offline, the card drops to `.hidden` so the post-play screen (gated on `.hidden`) takes over;
/// Menu dismisses it like any live card, and an offline #2150 re-arm at end of file shows no card.
@MainActor
final class NextEpisodeEngine: ObservableObject {
    enum Phase: Equatable {
        case hidden
        case searching
        /// The threshold fired offline: no search is running. A press starts it, as does the
        /// first tick that sees the path back (see `resumeOrEndOfflineDeferral`).
        case offlineDeferred
        case counting(Int)
        case stillWatching
        case noStream
    }

    /// Consecutive episodes started WITHOUT any remote interaction. Any handled press in the
    /// player resets it (see `MPVTVPlayerViewController.pressesBegan`), as does a manual stream
    /// pick in `StreamPickerView`. At `stillWatchingThreshold` the countdown ends in a
    /// "Still watching?" prompt instead of autoplaying (Android TV parity).
    static var consecutiveAutoPlays = 0
    static let stillWatchingThreshold = 3

    @Published private(set) var phase: Phase = .hidden
    @Published private(set) var nextEpisodeTitle = ""
    @Published private(set) var sourceName: String?

    /// Alternate streams for the CURRENTLY-playing video (in-player source switching).
    @Published private(set) var sources: [StreamItem] = []
    @Published private(set) var sourcesLoading = false
    /// BUG-129: the Sources column was opened while an up-next search (or an episode jump's
    /// search) owns the shared `episodeStreamsState` flow. The list is not loaded; the column shows
    /// a busy line instead, and the list loads by itself once the search ends (while the column is up).
    @Published private(set) var sourcesBlockedBySearch = false
    /// The search that blocked the list is a manual episode jump (its busy copy differs).
    @Published private(set) var sourcesBlockedByJump = false
    /// r1 P3: the Sources column is on screen (`sourceColumnAppeared`/`Disappeared`). A search
    /// that ends while it is reloads the list itself, so the busy line never falls through to
    /// "No alternate sources found yet." and the viewer never has to re-open the tab.
    private var sourceColumnVisible = false
    /// `jumpToEpisode`'s teardown is followed at once by a new search: no list reload in between.
    private var suppressSourceReload = false
    /// Batch D review r1: a one-shot notice for a source switch that could not start (a ytId
    /// source whose YouTube resolve failed). `playSource` has already answered true and the tab
    /// closed, so this is the only feedback; both players draw it in the shared chip slot, and it
    /// clears itself after a few seconds. Playback is untouched.
    @Published private(set) var sourceSwitchFailure: String?
    private var sourceSwitchFailureTask: Task<Void, Never>?
    /// Identity of the playback this engine is switching to. Bumped on every `playSource` entry
    /// and on every hand-off to `onPlayNext` (a source switch, the next episode, an episode jump),
    /// so a resolve that lands after the viewer moved on is dropped instead of replacing the
    /// playback they started since (review r1).
    private var sourceSwitchGeneration = 0
    /// The ytId source switch's resolve Task (review r2 P3-3): cancelled, not just outrun by the
    /// generation, whenever the switch is superseded (another pick, a hand-off, an episode jump,
    /// `stop()`), so the extractor's network work ends with the viewer's interest in it.
    private var sourceSwitchResolveTask: Task<Void, Never>?
    /// The in-player source switch's debrid resolve (never cancelled: a superseded one lands and is
    /// dropped by its ticket); kept for the tests to await.
    private var sourceSwitchDebridTask: Task<Void, Never>?
    private var sourcesWatcher: FlowWatcher?
    /// The in-player source list owns the shared streams flow (set by `loadSources`, cleared by
    /// `cancelSourceLoad`/`stop`). Kept beside the watcher because the test seam's watcher is nil.
    private var sourceListOwnsFlow = false
    /// Insights review r4 (P2): the current episode's list finished loading and its rows are
    /// still held (review r5: only a non-empty list latches; an empty or all-error answer gets
    /// another try on the next bar raise). Kept true when an idle list hands the flow to the FEAT-49
    /// preload (`releaseIdleSourceList`), so the native transport bar never loads it again for the
    /// same playback; cleared by anything that blanks the rows (`cancelSourceLoad`, a new load).
    private var sourceListSettled = false
    /// Insights review r4 (P2): the native transport bar asked for the list while a next-episode
    /// preload was pending, so the list was held (busy line) instead of clearing the preload.
    private var sourcesHeldForPreload = false
    /// W4 Stage B review (finding 1): the list for the playing episode was asked for while a pick
    /// watch still listens to the next episode's request on the same shared flow. Loading it then
    /// would clear that flow and blind the retry walk's wait, so it stays deferred on its busy
    /// line until the pick watch ends (every exit: the walk's hand-off, its end on the card, the
    /// viewer's pick, Menu / cancel, a jump, the player's teardown).
    private var sourcesHeldForPick = false
    /// Review r6 (finding 1): the hold's bound (the search deadline, or `SourcesListHold.boundSeconds`
    /// with none known) and the task that releases the list when it passes.
    private var sourcesListHold = SourcesListHold()
    private var sourcesHoldReleaseTask: Task<Void, Never>?
    /// Review r6: a list asked for now waits for the pick watch (bounded; see `SourcesListHold`).
    private var pickHoldsList: Bool {
        sourcesListHold.holds(pickWatchActive: pickWatchActive, now: hooks.now(), searchDeadline: searchDeadlineAt)
    }
    /// Review r5 (P3): the current list load's soft deadline (`Hooks.sourceListDeadline`).
    private var sourcesDeadlineTask: Task<Void, Never>?
    /// Matches the up-next search's soft timeout plus its grace window (3 s + 12 s).
    nonisolated static let sourceListDeadlineSeconds: UInt64 = 15
    /// r2 P3: an up-next search (or a jump's search) owns the shared streams flow: set when its
    /// watcher is installed, cleared the moment it ends (select, no stream, teardown) and BEFORE
    /// `searchEnded()` runs, so the deferred list reload is not turned away by a stale `.searching`
    /// phase. Kept as a flag because the test seam's watcher is nil.
    private var searchOwnsFlow = false
    /// BUG-129: identity of the current up-next search watcher. `beginSearch()` bumps it before
    /// installing the watcher; `tearDownSearch()` and `cancelSourceLoad()` bump it too, so an
    /// emission that belongs to a torn-down search (or to the source list that replaced it) is dropped.
    private var searchGeneration = 0
    #if DEBUG
    /// Tests only: search emissions that passed the generation guard.
    private(set) var searchEmissionsAccepted = 0
    #endif
    /// Identity of the current `loadSources()` request. `episodeStreamsState` is a shared StateFlow
    /// that replays its last value on subscribe — without this, a new subscription can adopt the
    /// previous episode's (or the autoplay search's) streams as if they were ours (ME-005).
    private var sourceLoadGeneration = 0

    // Scope identity W3a (spec 9.2.6, P21g): one request record per load path. Each awaits the
    // add-on list's settle under the token captured when it started; the search and the source list
    // ask `checkAddonsSettled` at their completion point. Only with `hooks.addonRequest` set.
    private var searchRequest = StreamRequestTracker<IdentityToken?>()
    private var searchRequestTask: Task<Void, Never>?
    /// The search's episode (its video id), for the preload hand-over below.
    private var searchVideoId: String?
    private var sourceListRequest = StreamRequestTracker<IdentityToken?>()
    private var sourceListRequestTask: Task<Void, Never>?
    /// The source list saw its load start (loading or rows) since its last (re)load.
    private var sourceListSawActivity = false
    /// The FEAT-49 preload: it waits for the settle and loads; it has no completion point of its
    /// own. A search for the same episode replays its reads (the repository's request-key dedupe),
    /// so that search is checked against the generation and revision the preload loaded at.
    private var preloadRequest = StreamRequestTracker<IdentityToken?>()
    private var preloadRequestTask: Task<Void, Never>?
    private var preloadRead: (videoId: String, generation: Int64, revision: Int64)?

    /// The engine's one outside dependency that the trigger tests replace: the stream load that
    /// both the FEAT-49 preload and `beginSearch()` issue. `.live` is the shared repository.
    /// (Tier 2 note: a warmup-aware loader slots in here; keep the request key stable.)
    struct Hooks {
        var loadStreams: (_ type: String, _ videoId: String, _ season: KotlinInt?, _ episode: KotlinInt?) -> Void
        /// Invoked first thing in `beginSearch()`, before the `settings` guard, so tests can see
        /// that a search was attempted (the offline gate sits before it, in `beginAutoSearch()`,
        /// so the offline card itself never fires it). No-op in `.live`.
        var searchBegan: () -> Void = {}
        /// Upstream bb94cb1c1: connectivity gate for the preload and the auto-play search fan-out.
        /// Live value is the shared path monitor (true until its first update, so a cold start
        /// never blocks). Tests replace it.
        var networkSatisfied: () -> Bool = { NetworkPathMonitor.shared.isSatisfied }
        /// Decision BC: the clock for the search deadline the retry walk may wait up to (uptime).
        var now: () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }
        /// Decision BC: how often the waiting walk looks for new sources (tests shorten it).
        var waitPollSeconds: TimeInterval = 0.25
        /// Review r6: the Up Next walk's and the Sources pick's resolve deadline (tests shorten it).
        var resolveDeadline: TimeInterval = FirstPlayAutoPlayController.defaultResolveDeadline
        /// BUG-129 seams: the shared flow's reset and its subscription, used by `loadSources`,
        /// `beginSearch` and `tearDownSearch`. Tests replace them with spies (a nil watcher).
        var clearStreams: () -> Void = { PlayerStreamsRepository.shared.clearEpisodeStreams() }
        var watchStreams: (@escaping (StreamsUiState) -> Void) -> FlowWatcher? = { callback in
            FlowWatcherKt.watch(PlayerStreamsRepository.shared.episodeStreamsState) { emitted in
                guard let state = emitted as? StreamsUiState else { return }
                callback(state)
            }
        }
        /// BUG-229 seam: the next-episode pick over an episode list (shuffle-aware in `.live`, see
        /// `liveNextEpisode`). Tests replace it with the plain aired-order pick so no shuffle
        /// singleton is read.
        var resolveNextEpisode: @MainActor (_ context: PlaybackContext, _ episodes: [MetaVideo]) -> MetaVideo? = {
            context, episodes in NextEpisodeEngine.liveNextEpisode(context: context, episodes: episodes)
        }
        /// BUG-229 seam: the series' episode list, fetched when the launch carried none. `.live`
        /// is the `@Throws` twin (`fetchChecked`): a Kotlin exception out of the plain suspend
        /// export would abort the process. Same call and cache flag as the stream picker's fetch.
        /// Review r5 (P3): the source list's soft deadline. A hung add-on can keep the flow
        /// "loading" for good; once this returns, a list still loading stops loading (rows kept),
        /// so the FEAT-49 preload is not blocked for the rest of the playback. Tests replace it.
        var sourceListDeadline: @MainActor () async -> Void = {
            try? await Task.sleep(nanoseconds: NextEpisodeEngine.sourceListDeadlineSeconds * 1_000_000_000)
        }
        var fetchEpisodes: @MainActor (_ type: String, _ id: String) async throws -> [MetaVideo] = { type, id in
            let details = try await MetaDetailsRepository.shared.fetchChecked(type: type, id: id, cacheResult: true)
            return details?.videos ?? []
        }
        /// W3 (upstream ff7500fdd): the next episode's debrid resolve, the `@Throws` twin (a Kotlin
        /// exception out of the plain suspend export aborts the process). Tests replace it.
        var resolveDebrid: @MainActor (_ stream: StreamItem, _ season: KotlinInt?, _ episode: KotlinInt?) async throws -> DirectDebridPlayableResult = {
            stream, season, episode in
            try await DirectDebridPlaybackResolver.shared.resolveToPlayableStreamChecked(
                stream: stream, season: season, episode: episode
            )
        }
        /// Whether the in-player source switch resolves `stream` through the in-app debrid
        /// connection (`resolvesThroughDebrid`; tests replace it to need no debrid settings).
        var resolvesThroughDebrid: @MainActor (_ stream: StreamItem) -> Bool = { stream in
            NextEpisodeEngine.resolvesThroughDebrid(stream)
        }
        /// W3 (Q6): a next-episode source whose resolve failed through the link's own fault is
        /// remembered for eight hours (`RejectedStreamLinks`, keyed on the stream as listed, title =
        /// the episode's video id) and its cached resolve dropped, exactly as the stream picker's
        /// first-play walk does (`FirstPlayAutoPlayController.Dependencies.live`). Tests replace it.
        var rememberFailedLink: @MainActor (_ listed: StreamItem, _ title: String, _ season: KotlinInt?, _ episode: KotlinInt?) -> Void = {
            listed, title, season, episode in
            RejectedStreamLinks.reject(listed.playbackStreamKey, title: title)
            guard listed.isAddonDebridCandidate else { return }
            DirectDebridPlaybackResolver.shared.invalidate(stream: listed, season: season, episode: episode)
        }
        /// W4: the next episode's further-source budget (Settings › Sources › Sources to Try; 0 with
        /// Try Another Source on Failure off). The rule is shared; tests replace it.
        var furtherSources: @MainActor (_ settings: PlayerSettingsUiState?) -> Int = { settings in
            Int(PlayerSourceFallback.shared.furtherSources(settings: settings, entry: .nextEpisode))
        }
        /// The search's subtitle prefetch for the next episode (tests replace it with a no-op).
        var prefetchSubtitles: @MainActor (_ type: String, _ videoId: String) -> Void = { type, videoId in
            SubtitleRepository.shared.fetchAddonSubtitles(type: type, videoId: videoId)
        }
        /// Scope identity W3a (spec 9.2.6, P21g): the request-scoped add-on check. nil = no check
        /// (the loads go out at once, as before W3a); `.live` sets the SharedCore seams.
        var addonRequest: AddonRequestSeams?

        /// `nonisolated` so the init's default argument can be read off the main actor without a warning.
        nonisolated static var live: Hooks {
            var hooks = Hooks(loadStreams: { type, videoId, season, episode in
                PlayerStreamsRepository.shared.loadEpisodeStreams(
                    type: type,
                    videoId: videoId,
                    season: season,
                    episode: episode,
                    forceRefresh: false
                )
            })
            hooks.addonRequest = .live
            return hooks
        }
    }

    /// The slice of `PlayerSettingsUiState` the trigger reads, as plain Swift values so
    /// `NextEpisodeTriggerPolicy` is testable without SharedCore singletons.
    struct TriggerSettings: Equatable {
        var percentageMode: Bool
        var thresholdPercent: Double
        var thresholdMinutesBeforeEnd: Double
        var autoPlayTimeoutSeconds: Int
        var preloadEnabled: Bool
    }

    private let context: PlaybackContext
    private let onPlayNext: (PlaybackContext) -> Void
    private let hooks: Hooks
    /// W4 review r1: the viewer made a choice of their own in the player (a source from the
    /// Sources panel, even one that still resolves; an episode jump; Play Next; the offline card).
    /// Fired when the choice is made, before any resolve, so the host invalidates its automatic
    /// walks at once. Review r2: every choice then ends exactly once: it reaches the screen (a
    /// hand-off through `onPlayNext`), or `onViewerChoiceAbandoned` reports it with the same id
    /// (resolve failed, cannot play, nothing found, cancelled). A newer choice supersedes it.
    private let onViewerChoice: ((UUID) -> Void)?
    private let onViewerChoiceAbandoned: ViewerChoiceEndHandler?
    /// Review r2: the choice that has neither reached the screen nor been abandoned yet, and what
    /// kind it is (a Sources pick resolves on its own; a jump, Play Next or the offline card runs
    /// through Up Next's search and ends with it).
    private var openChoice: UUID?
    private var openChoiceIsUpNext = false

    /// Panel accessors (the playback-settings panel renders episode/source sections from these).
    /// BUG-229: the launch's list, or the one fetched after launch when it arrived empty (see
    /// `fetchEpisodesIfMissing`). Both players' Episodes entry and the next-episode and
    /// source-switch contexts read this rather than `context.episodes`.
    var episodes: [MetaVideo] { context.episodes.isEmpty ? lateEpisodes : context.episodes }
    /// Exposed for the player's episode jump list (watched-badge lookups).
    var parentMetaId: String { context.parentMetaId }
    var contentType: String { context.contentType }
    var currentSeason: Int? { context.season }
    var currentEpisode: Int? { context.episode }
    var currentUrlString: String { context.url.absoluteString }
    /// The playing stream as listed (`PlaybackContext.streamKey`); "" for a launch that carried
    /// no listed stream (the test stream, some Top Shelf paths).
    var currentStreamKey: String { context.streamKey }

    /// Whether `stream` is the one playing now (the Sources tab's "Playing" mark). Review r1: by
    /// listed-stream key, so a ytId source (whose resolved googlevideo URL never matches a listed
    /// URL) and a debrid source (resolved link vs. listed torrent) are recognised; the URL
    /// comparison remains only for a context that carries no key.
    func isCurrentSource(_ stream: StreamItem) -> Bool {
        let key = stream.playbackStreamKey
        if !context.streamKey.isEmpty, !key.isEmpty { return key == context.streamKey }
        let direct: String? = stream.playableDirectUrl
        return direct == context.url.absoluteString
    }

    /// True while a manual episode jump is searching — plays immediately when a stream is found
    /// (no countdown, no Still Watching gate: a jump IS user interaction).
    private var immediatePlay = false

    /// Upstream bb94cb1c1: the threshold fired while offline, so the auto-play search was skipped
    /// but the card is up (`.offlineDeferred`). The phase IS the deferral: a press (`playNow`) or
    /// the first tick that sees the path back (`onProgress`) starts the search; `tearDownSearch()`
    /// (cancel, Menu, jump, stop) and the end of file while still offline drop it to `.hidden`.
    var searchDeferredOffline: Bool { phase == .offlineDeferred }
    /// The running search was started from the offline card (a press or the reconnect tick). If
    /// it ends with no stream while the path is still down, the card goes back to
    /// `.offlineDeferred` instead of the no-stream toast, so a later press can retry.
    private var searchFromOfflineCard = false

    private var settings: PlayerSettingsUiState?
    /// Built from `settings` in the same watcher callback; `onProgress` reads only this.
    private var trigger: TriggerSettings?
    private var settingsWatcher: FlowWatcher?
    /// mpv only: closes of the in-player panel (source-list collision, FEAT-49 layer 2).
    private var panelWatch: AnyCancellable?
    private var streamsWatcher: FlowWatcher?
    private var countdownTask: Task<Void, Never>?
    private var timeoutTask: Task<Void, Never>?
    private var hideTask: Task<Void, Never>?

    /// The episode the up-next machinery searches for: the resolved next episode, or an episode
    /// jump's target once `performJump` set it.
    private var nextVideo: MetaVideo?
    /// The Up Next pill's episode. Review r7: published only from the next-episode resolve, never
    /// from a jump (which overwrites `nextVideo`), so a jump that ends without a stream leaves the
    /// pill (and its Play) on the real next episode instead of the failed one.
    @Published private(set) var upNextEpisode: MetaVideo?
    /// BUG-229: the episode list fetched after launch. A play started before the stream picker's own
    /// episode fetch finished (a quick auto-picked source from Continue Watching with Auto-Play Best
    /// Source, or Detail's Play) hands the player an EMPTY list, so `nextVideo` stayed nil and the
    /// card never armed for that episode. Published: the Episodes column and pill appear on arrival.
    @Published private(set) var lateEpisodes: [MetaVideo] = []
    private var lateEpisodesTask: Task<Void, Never>?
    /// The fetch was skipped offline at start, or failed (or came back empty) with an outage during
    /// it: the first tick that sees the path back starts it once more. A fetch that fails or comes
    /// back empty with no outage seen is not retried.
    private var lateEpisodesRetryOnReconnect = false
    /// A tick saw the path down while the fetch was in flight. The shared fetch times out each
    /// attempt, so a short drop can empty the result even though the path is back by the time it
    /// lands; reading the path only on arrival would make that result final.
    private var lateFetchSawOutage = false
    /// The list landed inside the end-of-file slack: no next episode is resolved there, so no Up
    /// Next is offered over the end screen for a list that arrives this late (the viewer gets the
    /// post-play screen, which has no next-episode action; the #2150 re-arm is for a card the
    /// viewer saw and dismissed). The first tick back out of the slack (a Replay, a seek back)
    /// resolves it; otherwise the next launch resolves the next episode normally.
    private var lateResolveDeferredAtEnd = false
    private var triggered = false
    private var cancelled = false
    /// FEAT-49 Tier 1 (upstream 22c9ab20): the next episode's streams were requested silently
    /// ahead of the card. `beginSearch()` then hits the repository's request-key dedupe.
    private var preloaded = false
    /// #2150 rider: the up-next chip was dismissed with Menu (not a seek or exit cancel).
    private var dismissedByUser = false
    /// #2150 rider: the end-of-file re-arm already happened once this session.
    private var rearmedAtEnd = false
    /// Last tick seen by `onProgress`, so a dismissal can tell whether it happened at the end.
    private var lastProgress: (positionSec: Double, durationSec: Double)?
    private var selectedStream: StreamItem?
    /// A debrid resolve for the selected next-episode stream is in flight (play-time resolution),
    /// or the W3 walk is moving on to a further source after one failed.
    private var resolvingNext = false
    /// W3: the next-episode resolve walk in flight (`play(stream:next:)`), for tests to await.
    private var resolveTask: Task<Void, Never>?
    /// W3: identity of the walk in flight. `endResolveWalk()` bumps it (cancel, Menu, an episode
    /// jump, `stop()`, the viewer's own source pick), so a resolve that lands after that is dropped
    /// without touching the card or starting a play.
    private var resolveWalkGeneration = 0
    /// Stage review r5: after a pick that needs a resolve, the up-next search's watcher is kept
    /// (moved here from `streamsWatcher`, so the source list may still take the flow) and feeds
    /// `pickStreamsState` only, never a new selection. Add-ons that answer during the countdown or
    /// a resolve then reach the fallback walk. Scoped by `searchGeneration`: the list taking the
    /// flow (`loadSources`/`cancelSourceLoad` bump it) or a new search leaves it deaf, so results
    /// for another episode or an older request never land. Ended with the walk (`endPickWatch`).
    private var pickWatcher: FlowWatcher?
    /// The pick watch is on (kept beside the watcher because the test seam's watcher is nil).
    private var pickWatchActive = false
    /// The latest results of the request that made the pick, while the pick watch is on.
    private var pickStreamsState: StreamsUiState?
    /// Decision BC: emissions the pick watch has seen (the waiting walk looks again on a new one),
    /// and the search's hard deadline (uptime; nil: no search to wait for).
    private var pickEmissions = 0
    private var searchDeadlineAt: TimeInterval?
    /// The grace past the soft auto-select timeout before the search resolves with what it has.
    static let searchGraceSeconds: TimeInterval = 12

    /// Decision BC: the episode's search is still answering (add-ons loading) and its deadline has
    /// not passed. Only a pick that keeps watching its request can know; otherwise false.
    private var searchStillOpen: Bool {
        guard pickWatchActive, let state = pickStreamsState, state.isAnyLoading else { return false }
        return millisToSearchDeadline > 0
    }

    private var millisToSearchDeadline: Int64 {
        guard let deadline = searchDeadlineAt else { return 0 }
        return Int64(max(0, (deadline - hooks.now()) * 1000))
    }

    /// Decision BC: returns when the pick watch sees a new emission (true), or after `atMostMillis`
    /// (false). The caller re-checks the walk's generation (any viewer action ends the wait).
    /// Finding 2: the time left is measured against the monotonic clock after every wake, so a
    /// late wake (a busy main actor, a suspended app) never sleeps past the end.
    private func waitForPickEmission(atMostMillis: Int64) async -> Bool {
        let start = pickEmissions
        let generation = resolveWalkGeneration
        let until = hooks.now() + TimeInterval(atMostMillis) / 1000
        while true {
            let left = until - hooks.now()
            guard left > 0 else { return false }
            try? await Task.sleep(nanoseconds: UInt64(min(hooks.waitPollSeconds, left) * 1_000_000_000))
            if Task.isCancelled || generation != resolveWalkGeneration || cancelled { return false }
            if pickEmissions != start { return true }
        }
    }
    /// Latest emission from `episodeStreamsState` (the exported StateFlow has no sync `.value`).
    private var latestStreamsState: StreamsUiState?
    /// The playing title's skip intervals (post-credits included), handed in by both player
    /// screens once fetched. Drives the post-credits hold in `onProgress` (upstream 77ce8a73).
    var skipIntervals: [SkipInterval] = []

    init(context: PlaybackContext, onPlayNext: @escaping (PlaybackContext) -> Void, hooks: Hooks = .live,
         onViewerChoice: ((UUID) -> Void)? = nil, onViewerChoiceAbandoned: ViewerChoiceEndHandler? = nil) {
        self.context = UpNextEmptyEpisodesDebugKnob.apply(to: context)
        self.onPlayNext = onPlayNext
        self.hooks = hooks
        self.onViewerChoice = onViewerChoice
        self.onViewerChoiceAbandoned = onViewerChoiceAbandoned
    }

    /// Review r2: a choice of the viewer's begins (it supersedes an open one).
    private func beginViewerChoice(upNext: Bool) {
        let id = UUID()
        openChoice = id
        openChoiceIsUpNext = upNext
        onViewerChoice?(id)
    }

    /// Review r2: the open choice will not reach the screen. `onlyUpNext`: only a choice that runs
    /// through Up Next's search (a seek back cancels Up Next, not a Sources pick that resolves).
    /// Focused check 2, finding 1: `end` says how the host treats what it held for the choice
    /// (`.withdrawn` after an identity change: nothing is replayed).
    private func abandonViewerChoice(_ why: String, onlyUpNext: Bool = false, end: ViewerChoiceEnd = .abandoned) {
        guard let id = openChoice, !onlyUpNext || openChoiceIsUpNext else { return }
        openChoice = nil
        print("[UpNext] viewer choice \(end == .withdrawn ? "withdrawn" : "abandoned"): \(why)")
        onViewerChoiceAbandoned?(id, end)
    }

    /// Every hand-off goes through here: the open choice, if any, has reached the screen.
    private func handOff(_ next: PlaybackContext) {
        openChoice = nil
        onPlayNext(next)
    }

    /// Tests only: skip `prime()` (shared settings + shuffle singletons) and set the next episode
    /// and the trigger settings directly.
    func configureForTesting(nextVideo: MetaVideo?, trigger: TriggerSettings) {
        self.nextVideo = nextVideo
        self.upNextEpisode = nextVideo
        self.trigger = trigger
    }

    /// Tests only: `dismissIfVisible()` needs a live card (`phase != .hidden`), which needs
    /// `settings` (nil in tests). This reproduces its effect on a card dismissed before the end
    /// (`dismissedByUser` + sticky `cancelled`) without `cancel()`'s SharedCore teardown.
    func simulateDismissForTesting() {
        dismissedByUser = true
        cancelled = true
    }

    // MARK: - Lifecycle

    /// Wires the mpv player state's up-next hooks and resolves the next aired episode (if any).
    func start(state: MPVPlaybackState) {
        prime()
        state.upNextPlayNow = { [weak self] in self?.playNow() ?? false }
        state.upNextCancel = { [weak self] in self?.cancel() }
        state.upNextDismiss = { [weak self] in self?.dismissIfVisible() ?? false }
        state.upNextVisible = { [weak self] in self.map { $0.phase != .hidden } ?? false }
        // FEAT-49 layer 2: the in-player source list (mpv only) shares `episodeStreamsState` and
        // clears it, which throws away a preload. When the panel closes, release the list's
        // watcher so the preload guard opens again, and re-issue a preload the list clobbered.
        panelWatch = state.$panelOpen
            .dropFirst()
            .removeDuplicates()
            .receive(on: RunLoop.main)
            .sink { [weak self] open in
                guard !open else { return }
                self?.sourceListClosed()
            }
    }

    /// Only with the preload toggle on: with it off nothing waits on `sourcesWatcher`, and the
    /// list keeps today's behaviour (its watcher lives until the next `loadSources`/search).
    private func sourceListClosed() {
        guard trigger?.preloadEnabled == true, sourceListOwnsFlow else { return }
        cancelSourceLoad()
        if preloaded && !triggered {
            preloaded = false
            endPreloadRequest()
            print("[UpNext] preload invalidated by the source list — will re-issue")
        }
    }

    /// Engine-agnostic start for the native AVPlayer path: same settings watch + next-episode
    /// resolution, without the mpv-specific remote hooks (the countdown still auto-plays via
    /// `onProgress` → `onPlayNext`). See docs/tvos-hybrid-player-plan.md.
    func startNative() { prime() }

    /// The twin of mpv's `panelOpen` close sink: drops a list that owns the flow and re-arms a
    /// preload it clobbered. Insights review r4 (P2): the native transport bar no longer calls it
    /// on every hide (each raise then re-scraped the current episode and wiped a finished
    /// preload); it uses `transportBarSourcesShown`/`Hidden` instead. Kept for the engine tests.
    func noteSourceListClosed() { sourceListClosed() }

    private func prime() {
        PlayerSettingsRepository.shared.ensureLoaded()
        settingsWatcher = FlowWatcherKt.watch(PlayerSettingsRepository.shared.uiState) { [weak self] emitted in
            guard let self, let value = emitted as? PlayerSettingsUiState else { return }
            self.settings = value
            self.trigger = TriggerSettings(settings: value)
        }

        resolveNextVideo()
        fetchEpisodesIfMissing()
    }

    /// Resolves the next episode from the launch's episode list (the late one once it arrived).
    /// No list, no pick: the shuffle pick is not run over `[]` (it would record the playing episode
    /// as current with nothing to mark played, and re-offer it early once the late list arrives).
    private func resolveNextVideo() {
        guard !episodes.isEmpty else {
            nextVideo = nil
            upNextEpisode = nil
            return
        }
        nextVideo = hooks.resolveNextEpisode(context, episodes)
        upNextEpisode = nextVideo
        if let next = nextVideo {
            nextEpisodeTitle = Self.episodeTitle(next)
        }
    }

    /// The content types the stream picker fetches an episode list for (`fetchEpisodesIfNeeded`).
    private static let seriesTypes: Set<String> = ["series", "tv", "show", "tvshow"]

    /// BUG-229: a series launch that carried no episode list fetches it here, off the start path
    /// (playback never waits on it), then resolves the next episode. The trigger simply finds
    /// `nextVideo` set on a later tick, so a list that lands past the threshold still arms the card
    /// on the next tick. Offline at start, the fetch waits for the first tick that sees the path.
    /// In exactly this race the stream picker is fetching the same meta: the repository checks its
    /// cache but shares no in-flight request, so the meta is fetched twice (one extra request).
    private func fetchEpisodesIfMissing() {
        guard context.episodes.isEmpty, lateEpisodes.isEmpty, lateEpisodesTask == nil,
              context.season != nil, context.episode != nil,
              Self.seriesTypes.contains(context.contentType.lowercased()) else { return }
        guard hooks.networkSatisfied() else {
            if !lateEpisodesRetryOnReconnect {
                print("[UpNext] no episode list at start, offline — fetch waits for the path")
            }
            lateEpisodesRetryOnReconnect = true
            return
        }
        lateEpisodesRetryOnReconnect = false
        lateFetchSawOutage = false
        let type = context.contentType
        let id = context.parentMetaId
        let fetch = hooks.fetchEpisodes
        print("[UpNext] no episode list at start — fetching \(id)")
        lateEpisodesTask = Task { [weak self] in
            let result: Result<[MetaVideo], Error>
            do { result = .success(try await fetch(type, id)) } catch { result = .failure(error) }
            // `stop()` (player dismissed) cancels the task; the list is dropped, not adopted.
            guard let self, !Task.isCancelled else { return }
            self.lateEpisodesTask = nil
            self.lateEpisodesArrived(result)
        }
    }

    private func lateEpisodesArrived(_ result: Result<[MetaVideo], Error>) {
        let videos: [MetaVideo]
        switch result {
        case .failure(let error):
            print("[UpNext] episode list fetch failed: \(error)")
            if lateFetchHitOutage { lateEpisodesRetryOnReconnect = true }
            return
        case .success(let fetched):
            videos = fetched
        }
        guard !videos.isEmpty else {
            // The live fetch swallows network errors (each manifest attempt and the TMDB fallback
            // are timed out and caught in shared code) and returns no meta, so a path lost
            // mid-fetch reads as an empty success: retry it like a failure. With no outage seen,
            // an empty list is final (a slow add-on past its limit); no per-tick refetch.
            print("[UpNext] episode list fetch returned no episodes")
            if lateFetchHitOutage { lateEpisodesRetryOnReconnect = true }
            return
        }
        lateEpisodes = videos
        // No Up Next over the end screen for a list this late (see `lateResolveDeferredAtEnd`).
        if isAtEndOfFile {
            lateResolveDeferredAtEnd = true
            print("[UpNext] episode list fetched at end of file — next episode deferred")
            return
        }
        resolveLateNextVideo()
    }

    /// The fetch overlapped an outage: the path is down now, or a tick saw it down mid-flight.
    private var lateFetchHitOutage: Bool { !hooks.networkSatisfied() || lateFetchSawOutage }

    private func resolveLateNextVideo() {
        // An episode jump (from the list just published) already chose `nextVideo`: keep it.
        guard nextVideo == nil, !triggered else { return }
        resolveNextVideo()
        if let next = nextVideo {
            print("[UpNext] next episode resolved late — \(Self.episodeVideoId(metaId: context.parentMetaId, episode: next))")
        } else {
            print("[UpNext] episode list fetched — no next episode to offer")
        }
    }

    /// The live `Hooks.resolveNextEpisode`: the shuffle pick when shuffle is on for this show,
    /// else the next aired episode in order.
    static func liveNextEpisode(context: PlaybackContext, episodes: [MetaVideo]) -> MetaVideo? {
        if ShuffleNextEpisode.shared.isEnabled(contentId: context.parentMetaId, contentType: context.contentType) {
            // Shuffle is on for this show: a nil pick means nothing is left, NOT "play the next
            // one in order" (upstream keeps no sequential fallback), so up-next stays hidden.
            return ShuffleNextEpisode.shared.nextPlaybackEpisode(
                contentId: context.parentMetaId,
                contentType: context.contentType,
                videos: episodes,
                currentSeason: context.season.map { KotlinInt(int: Int32($0)) },
                currentEpisode: context.episode.map { KotlinInt(int: Int32($0)) }
            )
        }
        return resolveNextAiredEpisode(
            episodes: episodes,
            currentSeason: context.season,
            currentEpisode: context.episode
        )
    }

    func stop() {
        abandonViewerChoice("the player stopped")
        lateEpisodesTask?.cancel()
        lateEpisodesTask = nil
        lateEpisodesRetryOnReconnect = false
        lateFetchSawOutage = false
        lateResolveDeferredAtEnd = false
        sourceColumnVisible = false
        supersedeSourceSwitch()
        settingsWatcher?.cancel()
        settingsWatcher = nil
        panelWatch?.cancel()
        panelWatch = nil
        endSourceListRequest()
        endPreloadRequest()
        sourcesWatcher?.cancel()
        sourcesWatcher = nil
        sourceListOwnsFlow = false
        sourceListSettled = false
        sourcesHeldForPreload = false
        sourcesDeadlineTask?.cancel()
        sourcesDeadlineTask = nil
        tearDownSearch()
    }

    // MARK: - Manual episode jump (player panel)

    /// Jump straight to an arbitrary episode: search its streams and play the auto-selected one
    /// immediately. Reuses the autoplay search/selection machinery without the countdown.
    func jumpToEpisode(_ episode: MetaVideo) {
        guard settings != nil else { return }
        performJump(to: episode)
    }

    private func performJump(to episode: MetaVideo) {
        beginViewerChoice(upNext: true)
        // r2 P3: the Sources column beside the Episodes column must show the jump's busy line, not
        // "No alternate sources found yet.": capture whether the list is up before the teardown
        // and `cancelSourceLoad()` blank it, and set the busy state before the search starts (a
        // search that ends at once then reloads the list through `searchEnded()`).
        let listUp = sourceListOwnsFlow || sourceListSettled || sourcesBlockedBySearch
        suppressSourceReload = true
        tearDownSearch()
        suppressSourceReload = false
        cancelSourceLoad()
        supersedeSourceSwitch()   // a pending source resolve must not land on the jumped-to episode
        Self.consecutiveAutoPlays = 0
        cancelled = false
        triggered = true          // the threshold trigger must not re-fire for this session
        // The #2150 re-arm is for the automatic next episode only; after a jump `nextVideo` is the
        // jumped-to episode, so a dismissed jump must never come back at end of file.
        dismissedByUser = false
        rearmedAtEnd = true
        selectedStream = nil
        immediatePlay = true
        nextVideo = episode
        nextEpisodeTitle = Self.episodeTitle(episode)
        if listUp && sourceColumnVisible {
            sourcesBlockedBySearch = true
            sourcesBlockedByJump = true
            print("[UpNext] source list blocked: episode jump took the flow")
        }
        beginSearch()
    }

    // MARK: - Source switching (player panel)

    /// Load alternate streams for the video that's playing right now.
    func loadSources() {
        // BUG-129: the source list and an up-next search share `episodeStreamsState`, and this
        // list clears it. Opening the list mid-search used to wipe the search's results and feed
        // the list's emissions to the search as if they were the next episode's. While a search
        // owns the flow, the list is deferred (the column shows a busy line). Keyed on a live
        // watcher OR `searchOwnsFlow` (the test seam's watcher is nil), not on the phase: the
        // phase is still `.searching` when a search ends by selecting a stream (r2 P3).
        guard streamsWatcher == nil, !searchOwnsFlow, !pickHoldsList else {
            sourcesBlockedBySearch = true
            sourcesBlockedByJump = immediatePlay
            sourcesLoading = false
            if pickHoldsList { holdForPick() }
            print("[UpNext] source list deferred: up-next search in flight")
            return
        }
        sourcesBlockedBySearch = false
        sourcesBlockedByJump = false
        guard !sourcesLoading else { return }
        sourcesLoading = true
        sources = []
        sourceListSettled = false

        // Reset the shared flow *before* subscribing so the StateFlow replay is the cleared state,
        // not a previous request's results; then subscribe *before* triggering the load so no
        // emission is missed. Late emissions from a superseded request are dropped by generation.
        sourcesWatcher?.cancel()
        hooks.clearStreams()
        sourceLoadGeneration += 1
        searchGeneration += 1        // nothing from an earlier search may land after this point
        let generation = sourceLoadGeneration
        sourceListOwnsFlow = true

        // The first emission may be the cleared-state replay (empty, not loading) — don't let it
        // end the loading phase before the load has actually produced anything.
        sourceListSawActivity = false
        // W3a: the list takes the flow; a preload still waiting for its settle would clobber it.
        endPreloadRequest()
        sourcesWatcher = hooks.watchStreams { [weak self] state in
            guard let self, generation == self.sourceLoadGeneration else { return }
            // W3a: while the request waits for its settle (the one reload included), nothing it
            // shows comes from the flow.
            if self.hooks.addonRequest != nil, self.sourceListRequest.phase != .loading,
               self.sourceListRequest.phase != .finished(.loaded) { return }
            self.sources = self.listableStreams(state.groups)
            if state.isAnyLoading || !state.groups.isEmpty { self.sourceListSawActivity = true }
            if self.sourceListSawActivity, !state.isAnyLoading {
                // The list's completion point (W3a: its settling).
                guard self.sourceListResultStands(generation: generation) else { return }
                self.sourcesLoading = false
                self.sourceListSettled = !self.sources.isEmpty
                self.sourcesDeadlineTask?.cancel()
                self.sourcesDeadlineTask = nil
            }
        }

        guard let seams = hooks.addonRequest else {
            issueSourceListLoad(generation: generation)
            return
        }
        sourceListRequestTask?.cancel()
        let id = sourceListRequest.begin(token: seams.currentToken())
        awaitSourceListSettle(id, seams: seams, generation: generation)
    }

    /// The list's deadline and its load (`loadSources`; W3a: after its settle, and once more for
    /// the one reload).
    private func issueSourceListLoad(generation: Int) {
        sourcesDeadlineTask?.cancel()
        let deadline = hooks.sourceListDeadline
        sourcesDeadlineTask = Task { [weak self] in
            await deadline()
            guard let self, !Task.isCancelled, generation == self.sourceLoadGeneration,
                  self.sourcesLoading else { return }
            // The list's other completion point (W3a: its deadline).
            guard self.sourceListResultStands(generation: generation) else { return }
            self.sourcesLoading = false
            self.sourceListSettled = !self.sources.isEmpty
            print("[UpNext] source list deadline: \(self.sources.count) rows, add-ons still loading — stopped waiting")
        }

        hooks.loadStreams(
            context.contentType,
            context.videoId,
            context.season.map { KotlinInt(int: Int32($0)) },
            context.episode.map { KotlinInt(int: Int32($0)) }
        )
    }

    private func awaitSourceListSettle(_ id: UUID, seams: AddonRequestSeams, generation: Int) {
        let token = sourceListRequest.token(of: id) ?? nil
        let settle = seams.awaitSettle
        sourceListRequestTask = Task { @MainActor [weak self] in
            let result = await settle(token)
            self?.handleSourceListRequest(.settle(Task.isCancelled ? .cancelled : result), id, generation: generation)
        }
    }

    /// Every event of the source list's request; the tracker drops one for a request that is not
    /// the current one (left with `cancelSourceLoad`, superseded by a new `loadSources`).
    private func handleSourceListRequest(_ event: StreamRequestEvent, _ id: UUID, generation: Int) {
        guard hooks.addonRequest != nil else { return }
        performSourceListAction(sourceListRequest.handle(event, requestId: id), id, generation: generation)
    }

    /// The source list request's actions (from its events, or from the action point's decision).
    private func performSourceListAction(_ action: StreamRequestAction, _ id: UUID, generation: Int) {
        guard let seams = hooks.addonRequest else { return }
        switch action {
        case .ignore:
            return
        case .awaitSettle:
            print("[UpNext] source list: add-on list changed — one reload")
            beginSourceListRetry(id, seams: seams, generation: generation)
        case let .load(retry):
            guard generation == sourceLoadGeneration else { return }
            if retry { hooks.clearStreams() }
            issueSourceListLoad(generation: generation)
        case let .check(g, r):
            let token = sourceListRequest.token(of: id) ?? nil
            handleSourceListRequest(.check(seams.check(token, g, r)), id, generation: generation)
        case .finish(.loaded):
            return
        case let .finish(outcome):
            // Silent (identity changed) and failed ("nothing found") both leave an empty, settled-off
            // list: "No alternate sources found yet." for the failure, and nothing more for either.
            print("[UpNext] source list ended: \(outcome)")
            sourcesDeadlineTask?.cancel()
            sourcesDeadlineTask = nil
            sources = []
            sourcesLoading = false
            sourceListSettled = false
        }
    }

    /// Review r4 #2: the ONE start of the source list's one reload (its completion check found the
    /// list changed, or a press on its rows did): the rows go and the list reads as loading again,
    /// all together. Loading, so the Sources panel shows its loading line (not "no alternate
    /// sources"), the reload's deadline can finish it, and the FEAT-49 preload and a bar raise leave
    /// it alone (an idle-looking list would be released, and its retry cancelled, by the preload).
    private func beginSourceListRetry(_ id: UUID, seams: AddonRequestSeams, generation: Int) {
        sourcesDeadlineTask?.cancel()
        sourcesDeadlineTask = nil
        sources = []
        sourceListSawActivity = false
        sourcesLoading = true
        sourceListSettled = false
        awaitSourceListSettle(id, seams: seams, generation: generation)
    }

    /// The source list's completion point: true when its result stands. Without the W3a seams the
    /// result always stands (as before); with them, a request that is not current reports nothing.
    private func sourceListResultStands(generation: Int) -> Bool {
        guard hooks.addonRequest != nil else { return true }
        guard let id = sourceListRequest.currentId else { return false }
        if sourceListRequest.phase == .finished(.loaded) { return true }
        handleSourceListRequest(.completed, id, generation: generation)
        return sourceListRequest.isCurrent(id) && sourceListRequest.phase == .finished(.loaded)
    }

    private func endSourceListRequest() {
        sourceListRequestTask?.cancel()
        sourceListRequestTask = nil
        sourceListRequest.cancel()
    }

    // MARK: - The action point (scope identity W3a review r3 #3/#4)

    /// Which of the engine's requests an action acts on. `immediate`: a search pick the viewer is
    /// waiting on (a jump, Play Next): after a reload its new pick plays at once again.
    private enum ActionRequest {
        case sourceList
        case search(immediate: Bool)
    }

    /// The engine's ONE action point: every consumer of a stream row goes through it at the moment
    /// it acts: a pick from the in-player source list (`playSource`, partial rows included), the
    /// Up Next auto-advance (`play(stream:next:)`: after the countdown, Play Next, a jump), and each
    /// further source of its walk. It revalidates the captured request synchronously
    /// (`StreamRequestTracker.checkAction`) and performs the outcome through the request's own
    /// actions: a changed list runs its one reload, an identity change its silent end, a second
    /// change its "nothing found". Without the W3a seams (tests of other features) it proceeds.
    private func actionStands(_ request: ActionRequest, _ what: String) -> Bool {
        guard let seams = hooks.addonRequest else { return true }
        let check = seams.check
        switch request {
        case .sourceList:
            let id = sourceListRequest.currentId
            let decision = sourceListRequest.checkAction(rowsAreOwn: true) { check($0, $1, $2) }
            switch decision {
            case .proceed:
                return true
            case .ignore:
                print("[UpNext] \(what) ignored: the source list's request has no result to act on")
            case .reload:
                print("[UpNext] \(what) dropped: the add-on list changed — the source list reloads")
                if let id, sourceListOwnsFlow {
                    performSourceListAction(.awaitSettle, id, generation: sourceLoadGeneration)
                } else {
                    reopenReleasedSourceList()
                }
            case let .finish(outcome):
                print("[UpNext] \(what) dropped: source list ended \(outcome)")
                if let id { performSourceListAction(.finish(outcome), id, generation: sourceLoadGeneration) }
            case .drop:
                // Never from `checkAction` (held actions only); dropped like an ignored one.
                print("[UpNext] \(what) dropped")
            }
            return false
        case let .search(immediate):
            let id = searchRequest.currentId
            let decision = searchRequest.checkAction(rowsAreOwn: true) { check($0, $1, $2) }
            switch decision {
            case .proceed:
                return true
            case .ignore:
                print("[UpNext] \(what) ignored: the search's request has no result to act on")
            case .reload:
                print("[UpNext] \(what) dropped: the add-on list changed — the search reloads once")
                if let id, let seams = hooks.addonRequest { beginSearchRetry(id, seams: seams, immediate: immediate) }
            case let .finish(outcome):
                print("[UpNext] \(what) dropped: the search ended \(outcome)")
                if let id { performSearchAction(.finish(outcome == .loaded ? .failed : outcome), id) }
            case .drop:
                // Never from `checkAction` (held actions only); dropped like an ignored one.
                print("[UpNext] \(what) dropped")
            }
            return false
        }
    }

    /// Review r6 #1: a ticket for the search's pick at `generation` (`.none` without the W3a seams).
    private func searchTicket(generation: Int) -> StreamResolveTicket<IdentityToken?> {
        StreamResolveTicket(check: hooks.addonRequest == nil ? .none : .held(searchRequest.stamp),
                            generation: generation)
    }

    /// Where a resolved result lands (`acceptResolved`).
    private enum ResolveSite {
        /// The auto-advance's resolve walk for `next` (`immediate`: the viewer waits on it).
        case advance(next: MetaVideo, immediate: Bool)
        /// The in-player source switch of the episode `videoId`.
        case sourceSwitch(videoId: String)
    }

    /// Review r6 #1: the engine's ONE acceptance of a result that crossed a resolve since its pick
    /// (`StreamResolveTicket.acceptance`), before anything about it is acted on, remembered or
    /// shown. Gone (the walk or the switch was ended or superseded): nothing. Left (the engine moved
    /// to another episode, or Up Next was cancelled): the in-flight state the pick put up goes (the
    /// card, the pick watch, the held list). Dropped: the request's outcome is carried out (the
    /// search's one reload, its silent end or "nothing found"; the source list's reload or end) and
    /// the pick's state goes; a source switch also reports the viewer's choice abandoned.
    private func acceptResolved(_ ticket: StreamResolveTicket<IdentityToken?>, _ site: ResolveSite,
                                _ what: String) -> Bool {
        let check = hooks.addonRequest?.check ?? { _, _, _ in .ready }
        let acceptance: StreamResolveAcceptance
        switch site {
        case let .advance(next, _):
            acceptance = searchRequest.acceptResolved(ticket, ownerGeneration: resolveWalkGeneration,
                                                      ownerHere: !cancelled && nextVideo?.id == next.id,
                                                      check: { check($0, $1, $2) })
        case let .sourceSwitch(videoId):
            acceptance = sourceListRequest.acceptResolved(ticket, ownerGeneration: sourceSwitchGeneration,
                                                          ownerHere: videoId == context.videoId,
                                                          check: { check($0, $1, $2) })
        }
        switch (acceptance, site) {
        case (.accept, _):
            return true
        case (.gone, _):
            print("[UpNext] \(what) landed after the walk or switch ended — dropped")
            return false
        case (.left, .advance):
            print("[UpNext] \(what) landed after the viewer moved on — dropped")
            dropAdvance()
            return false
        case (.left, .sourceSwitch):
            print("[UpNext] \(what) landed after the viewer moved on — dropped")
            return false
        case let (.dropped(decision), .advance(_, immediate)):
            print("[UpNext] \(what) dropped: the search's list no longer stands (\(decision))")
            let id = searchRequest.currentId
            switch decision {
            case .reload:
                if let id, let seams = hooks.addonRequest {
                    beginSearchRetry(id, seams: seams, immediate: immediate)
                } else {
                    dropAdvance()
                }
            case let .finish(outcome):
                if let id {
                    performSearchAction(.finish(outcome == .loaded ? .failed : outcome), id)
                } else {
                    dropAdvance()
                }
            case .drop(.identityChanged):
                endSearchSilently()
            case .proceed, .ignore, .drop:
                dropAdvance()
            }
            return false
        case let (.dropped(decision), .sourceSwitch):
            print("[UpNext] \(what) dropped: the source list it came from no longer stands (\(decision))")
            let id = sourceListRequest.currentId
            // Focused check 2, finding 1: read before the outcome below moves the tracker on.
            let end = decision.choiceEnd(phaseAfter: sourceListRequest.phase)
            switch decision {
            case .reload:
                if let id, sourceListOwnsFlow {
                    performSourceListAction(.awaitSettle, id, generation: sourceLoadGeneration)
                } else {
                    reopenReleasedSourceList()
                }
            case let .finish(outcome):
                if let id { performSourceListAction(.finish(outcome), id, generation: sourceLoadGeneration) }
            case .proceed, .ignore, .drop:
                break
            }
            abandonViewerChoice(end == .withdrawn ? "the identity changed while the source resolved"
                                                  : "the add-on list changed while the source resolved",
                                end: end)
            return false
        }
    }

    /// Review r6 #1: an advance whose resolved result was dropped: the walk ends and the card goes
    /// down, the pick watch stops and a held source list loads (the existing "moved on" cleanup).
    private func dropAdvance() {
        endResolveWalk()
        endPickWatch()
        selectedStream = nil
        if !cancelled { phase = .hidden }
        releasePickHold(reload: true)
    }

    /// Review r3 #4 / r4 #2: a change found on rows kept after the list released the flow to the
    /// preload: the kept rows go (one place for the flags), and a fresh list loads, or, while the
    /// next-episode preload still owns the flow, the list is held on its busy line exactly as a bar
    /// raise holds it (`transportBarSourcesShown`), so the retry never clears the preload.
    private func reopenReleasedSourceList() {
        sourceListRequest.cancel()
        sources = []
        sourcesLoading = false
        sourceListSettled = false
        if preloadPending {
            holdSourceListForPreload()
            return
        }
        loadSources()
    }

    /// Bumps `sourceSwitchGeneration` (a resolve that lands later is dropped) and cancels the
    /// ytId resolve in flight, if any (review r2 P3-3).
    private func supersedeSourceSwitch() {
        sourceSwitchGeneration += 1
        sourceSwitchResolveTask?.cancel()
        sourceSwitchResolveTask = nil
    }

    private func cancelSourceLoad() {
        endSourceListRequest()
        sourceLoadGeneration += 1
        searchGeneration += 1
        sourcesWatcher?.cancel()
        sourcesWatcher = nil
        sourceListOwnsFlow = false
        sources = []
        sourcesLoading = false
        sourceListSettled = false
        sourcesDeadlineTask?.cancel()
        sourcesDeadlineTask = nil
    }

    /// Insights review r4 (P2): an idle (finished) source list gives the shared streams flow to the
    /// FEAT-49 preload. Unlike `cancelSourceLoad` the rows stay: they are the current episode's and
    /// still right, so the Sources menu keeps them and nothing reloads. The generation bump drops
    /// every later emission, so the preload's next-episode streams never land in the list.
    private func releaseIdleSourceList() {
        guard sourceListOwnsFlow else { return }
        // Review r3 #4: the kept rows are still checked at a press, so a loaded request keeps its
        // record (its generation and revision); only its settle wait goes.
        sourceListRequestTask?.cancel()
        sourceListRequestTask = nil
        if sourceListRequest.phase != .finished(.loaded) { sourceListRequest.cancel() }
        sourceLoadGeneration += 1
        sourcesWatcher?.cancel()
        sourcesWatcher = nil
        sourceListOwnsFlow = false
        print("[UpNext] idle source list released to the preload (rows kept)")
    }

    /// Switch the current video to a different stream (position resumes via saved watch progress).
    /// Returns false when the stream can't be played at all; true means "handled" — a debrid
    /// stream resolves asynchronously first (the panel may dismiss; playback switches when the
    /// link lands, ~1s for cached torrents, and a failed resolve leaves playback untouched).
    func playSource(_ stream: StreamItem) -> Bool {
        // Scope identity W3a review r3 #4: a row of the source list, through the action point. A
        // dropped press changes nothing on screen but what its outcome shows (the list reloading,
        // or ending); the panel stays open (false).
        guard actionStands(.sourceList, "source pick") else { return false }
        let stamp = sourceListRequest.stamp
        // Review r6 #1: the pick's ticket (made below, once the switch supersedes the one before).
        // W4 review r1: the viewer's own pick, told to the host before any resolve starts.
        beginViewerChoice(upNext: false)
        supersedeSourceSwitch()
        // W3: the viewer picked a source for this episode while the next episode's auto pick was
        // still resolving (or walking on to a further source): Up Next stops for this playback, as
        // a seek back does, so the walk can never replace the viewer's own pick. Not `cancel()`:
        // its teardown clears the shared streams flow the source list may be showing.
        if resolvingNext {
            print("[UpNext] source picked while the next episode resolved — Up Next stopped")
            endResolveWalk()
            endPickWatch()
            cancelled = true
            immediatePlay = false
            phase = .hidden
            releasePickHold(reload: true)
        }
        let generation = sourceSwitchGeneration
        let ticket = StreamResolveTicket<IdentityToken?>(check: hooks.addonRequest == nil ? .none : .held(stamp),
                                                         generation: generation)
        let videoId = context.videoId
        let direct: String? = stream.playableDirectUrl
        if let direct, !direct.isEmpty, let url = URL(string: direct) {
            switchToSource(stream: stream, url: url, listed: stream, stamp: stamp)
            return true
        }
        // Batch D U2 (upstream 94976222): a ytId-only source resolves on the device first, like a
        // debrid one — the tab closes now and playback switches when the link lands. Review r1: a
        // failed resolve leaves playback untouched but SAYS so (`sourceSwitchFailure`), and a
        // result that lands after the viewer moved on (another pick, the next episode) is dropped.
        // The async export: the shared resolver maps failures to nil and rethrows only
        // cancellation, which `try?` also turns into nil — hence the `Task.isCancelled` check
        // before calling a nil a failure.
        if StreamPickerView.isYouTubeResolved(stream) {
            sourceSwitchResolveTask = Task { @MainActor [weak self] in
                let resolved: StreamItem? = try? await YouTubeStreamResolver.shared.resolve(stream: stream)
                guard !Task.isCancelled, let self else { return }
                guard self.acceptResolved(ticket, .sourceSwitch(videoId: videoId), "YouTube source switch") else { return }
                let resolvedUrl: String? = resolved?.playableDirectUrl
                guard let resolved, let resolvedUrl, !resolvedUrl.isEmpty, let url = URL(string: resolvedUrl) else {
                    print("[UpNext] YouTube source switch: no playable link")
                    self.reportSourceSwitchFailure(StreamPickerView.youTubeResolveFailedMessage)
                    self.abandonViewerChoice("YouTube resolve failed")
                    return
                }
                self.switchToSource(stream: resolved, url: url, listed: stream, stamp: stamp)
            }
            return true
        }
        guard hooks.resolvesThroughDebrid(stream) else {
            abandonViewerChoice("the source cannot play on this device")
            return false
        }
        let season = context.season.map { KotlinInt(int: Int32($0)) }
        let episode = context.episode.map { KotlinInt(int: Int32($0)) }
        // The `@Throws` twin (`hooks.resolveDebrid`): a Kotlin exception out of the plain suspend
        // export aborts the process.
        let resolveDeadline = hooks.resolveDeadline
        let resolveDebrid = hooks.resolveDebrid
        sourceSwitchDebridTask = Task { @MainActor [weak self] in
            let result: DirectDebridPlayableResult?
            var timedOut = false
            do {
                // Review r6: bounded like every automatic resolve; running out abandons the
                // viewer's choice (the host then routes what it held for it).
                result = try await AutoResolveDeadline.run(seconds: resolveDeadline, {
                    try await resolveDebrid(stream, season, episode)
                })
                timedOut = result == nil
            } catch {
                print("[UpNext] source switch resolve threw: \(error)")
                result = nil
            }
            guard let self else { return }
            guard self.acceptResolved(ticket, .sourceSwitch(videoId: videoId), "debrid source switch") else { return }
            guard let success = result as? DirectDebridPlayableResult.Success else {
                self.abandonViewerChoice(timedOut ? "the source's debrid resolve timed out"
                                                  : "the source's debrid resolve failed")
                return
            }
            let resolved: String? = success.stream.playableDirectUrl
            guard let resolved, !resolved.isEmpty, let url = URL(string: resolved) else {
                self.abandonViewerChoice("the source resolved without a playable link")
                return
            }
            self.switchToSource(stream: success.stream, url: url, listed: stream, stamp: stamp)
        }
        return true
    }

    /// Publishes `sourceSwitchFailure` for ~4 s (the picker's toast duration), then clears it; a
    /// newer failure restarts the clock.
    private func reportSourceSwitchFailure(_ message: String) {
        sourceSwitchFailureTask?.cancel()
        sourceSwitchFailure = message
        sourceSwitchFailureTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            guard let self, !Task.isCancelled else { return }
            self.sourceSwitchFailure = nil
        }
    }

    /// `listed` is the stream as the source list showed it (pre-resolve): its key is what a failure
    /// is remembered under. The viewer chose it, so the context is `.manual`.
    /// `stamp` (review r4 #1): the source list's request at the pick's action point.
    private func switchToSource(stream: StreamItem, url: URL, listed: StreamItem,
                                stamp: StreamRequestStamp<IdentityToken?>?) {
        Self.consecutiveAutoPlays = 0
        supersedeSourceSwitch()

        var switched = PlaybackContext(
            url: url,
            title: context.title,
            contentType: context.contentType,
            parentMetaId: context.parentMetaId,
            videoId: context.videoId,
            season: context.season,
            episode: context.episode,
            poster: context.poster,
            background: context.background,
            providerName: stream.addonName,
            providerAddonId: stream.addonId,
            streamTitle: stream.streamLabel,
            streamSubtitle: { let s: String? = stream.description_; return s }(),
            externalSubtitles: (stream.externalSubtitles).map { sub in
                SubtitleFile(url: sub.url, language: sub.language, name: { let n: String? = sub.name; return n }())
            },
            bingeGroup: { let bg: String? = stream.behaviorHints.bingeGroup; return bg }(),
            episodes: episodes,
            synopsis: context.synopsis,
            episodeStill: context.episodeStill,
            logo: context.logo,
            meta: context.meta,
            fileSizeBytes: { let n: Int64? = stream.behaviorHints.videoSize?.int64Value; return n }(),
            streamFilename: { let f: String? = stream.behaviorHints.filename; return f }(),
            videoHash: { let h: String? = stream.behaviorHints.videoHash; return h }(),
            streamAudioDelayMs: { let n: Int? = stream.behaviorHints.audioDelayMs?.intValue; return n }(),
            requestHeaders: StreamModelsKt.sanitizePlaybackHeaders(
                headers: stream.behaviorHints.proxyHeaders?.request),
            launchSource: .manual,
            streamKey: listed.playbackStreamKey,
            listedStream: listed,
            // Batch D U2: a link resolved from a ytId expires within hours — session-only.
            sessionOnlySourceUrl: StreamPickerView.isYouTubeResolved(listed)
        )
        switched.requestStamp = stamp
        handOff(switched)
    }

    private func tearDownSearch() {
        endSearchRequest()
        endResolveWalk()
        endPickWatch()
        searchFromOfflineCard = false
        if phase == .offlineDeferred { phase = .hidden }
        searchGeneration += 1
        streamsWatcher?.cancel()
        streamsWatcher = nil
        searchOwnsFlow = false
        countdownTask?.cancel()
        countdownTask = nil
        timeoutTask?.cancel()
        timeoutTask = nil
        hideTask?.cancel()
        hideTask = nil
        // r2 P3: clear BEFORE `searchEnded()`, which may reload the Sources list on this flow; a
        // clear after it cancelled the job the list had just started. The clear also wipes a
        // list that owned the flow (a cancel after the search already ended): that list is
        // dropped and reloaded too, instead of being left on an empty, not-loading state.
        let listWasLive = sourceListOwnsFlow
        hooks.clearStreams()
        // The repository's collector was stopped; the next search for the same episode joins its
        // shared session (W4, a replay of what already arrived, then the rest), so nothing here
        // relies on a fresh fetch. `preloaded` gates only the FEAT-49 preload trigger.
        preloaded = false
        endPreloadRequest()
        if listWasLive { cancelSourceLoad() }
        searchEnded(listWiped: listWasLive)
    }

    // MARK: - Trigger

    /// Called on every player position tick; fires the search once near the end of playback.
    /// The threshold math lives in `NextEpisodeTriggerPolicy` (unchanged from the inline version).
    func onProgress(positionSec: Double, durationSec: Double) {
        lastProgress = (positionSec, durationSec)
        // BUG-229: the start-time episode fetch was deferred offline; the path is back.
        if lateEpisodesRetryOnReconnect, hooks.networkSatisfied() { fetchEpisodesIfMissing() }
        if lateEpisodesTask != nil, !hooks.networkSatisfied() { lateFetchSawOutage = true }
        if lateResolveDeferredAtEnd, !isAtEndOfFile {
            lateResolveDeferredAtEnd = false
            resolveLateNextVideo()
        }
        guard nextVideo != nil, durationSec > 0, let trigger else { return }
        if cancelled {
            rearmIfEndedAfterDismiss(positionSec: positionSec, durationSec: durationSec)
            return
        }
        // The fork's engine has no network observer of its own: the position ticks are the
        // reactive signal for the offline card (the path monitor is read on each one).
        if phase == .offlineDeferred {
            resumeOrEndOfflineDeferral(atEnd: isAtEndOfFile)
            return
        }
        guard !triggered else { return }

        let holdUntilSec = postCreditsHoldUntilSec(durationSec: durationSec)
        let reachesNow = NextEpisodeTriggerPolicy.reachesThreshold(
            positionSec: positionSec, durationSec: durationSec, trigger: trigger,
            holdUntilSec: holdUntilSec, endOfFileSlack: Self.endOfFileSlack
        )

        // FEAT-49 Tier 1 (upstream 22c9ab20): request the next episode's streams one lead window
        // before the card would appear, silently: no phase change, no watcher, no timeout, no
        // subtitle prefetch (the subtitle repository is single-slot and would swap the panel's
        // subs early). Never while the in-player source list is still loading on the shared
        // streams flow; an idle (finished) list hands the flow over and keeps its rows
        // (Insights review r4, `releaseIdleSourceList`).
        // Review r5 (P2): a seek back out of the lead window drops a preload nobody used yet, so a
        // native Sources list held for it loads on the next bar raise and the preload re-fires on
        // the way back in (the repository replays a matching request key, so that costs little).
        if !reachesNow, preloaded, !triggered, trigger.preloadEnabled {
            let lead = NextEpisodeTriggerPolicy.preloadLeadSeconds(timeoutSeconds: trigger.autoPlayTimeoutSeconds)
            if !NextEpisodeTriggerPolicy.reachesThreshold(
                positionSec: positionSec + lead, durationSec: durationSec, trigger: trigger,
                holdUntilSec: holdUntilSec, endOfFileSlack: Self.endOfFileSlack
            ) {
                preloaded = false
                endPreloadRequest()
                if sourcesHeldForPreload {
                    sourcesHeldForPreload = false
                    sourcesBlockedBySearch = false
                    sourcesBlockedByJump = false
                    // Review r6: the seek usually raised the bar, so the Sources menu is on screen;
                    // load it now (as `searchEnded` does) rather than fall to the false empty state.
                    if sourceColumnVisible { loadSources() }
                }
                print("[UpNext] left the preload lead window (pos=\(Int(positionSec))s) — preload dropped")
            }
        }
        if !reachesNow, trigger.preloadEnabled, !preloaded, !(sourceListOwnsFlow && sourcesLoading),
           !WatchingPoliciesKt.isShortPlaceholderDuration(durationMs: Int64(durationSec * 1000)) {
            let lead = NextEpisodeTriggerPolicy.preloadLeadSeconds(timeoutSeconds: trigger.autoPlayTimeoutSeconds)
            if NextEpisodeTriggerPolicy.reachesThreshold(
                positionSec: positionSec + lead, durationSec: durationSec, trigger: trigger,
                holdUntilSec: holdUntilSec, endOfFileSlack: Self.endOfFileSlack
            ) {
                preloadNextEpisodeStreams(positionSec: positionSec, durationSec: durationSec, leadSec: lead)
            }
        }

        if reachesNow {
            triggered = true
            beginAutoSearch()
        }
    }

    /// Upstream 77ce8a73: never over a post-credits scene. When the last outro is followed by one
    /// (only when the provider reports an explicit post-credits segment), the shared hold REPLACES
    /// the threshold — it is already max(scene end, user threshold). Within `endOfFileSlack` of
    /// the end still counts as reached (see `NextEpisodeTriggerPolicy.reachesThreshold`).
    private func postCreditsHoldUntilSec(durationSec: Double) -> Double? {
        guard let settings else { return nil }
        guard let hold = PostCreditsHoldKt.nextEpisodeHoldUntilMs(
            intervals: skipIntervals,
            durationMs: Int64(durationSec * 1000),
            thresholdMode: settings.nextEpisodeThresholdMode,
            thresholdPercent: settings.nextEpisodeThresholdPercent,
            thresholdMinutesBeforeEnd: settings.nextEpisodeThresholdMinutesBeforeEnd
        ) else { return nil }
        return Double(hold.int64Value) / 1000.0
    }

    /// Same type / video id / season / episode as `beginSearch()`, so the repository's request
    /// key matches and the later search is a no-op that replays these results.
    private func preloadNextEpisodeStreams(positionSec: Double, durationSec: Double, leadSec: Double) {
        guard let next = nextVideo else { return }
        // Offline: skip without marking the preload as triggered, so a later tick retries once
        // the path is satisfied again (upstream bb94cb1c1).
        guard hooks.networkSatisfied() else { return }
        releaseIdleSourceList()
        preloaded = true
        let videoId = Self.episodeVideoId(metaId: context.parentMetaId, episode: next)
        print("[UpNext] preload begin — \(videoId) lead=\(Int(leadSec))s pos=\(Int(positionSec))/\(Int(durationSec))s")
        guard let seams = hooks.addonRequest else {
            hooks.loadStreams(context.contentType, videoId, next.season, next.episode)
            return
        }
        // W3a: the preload waits for the settle under its own token, then loads; a search for the
        // same episode is checked against the read it made (`preloadRead`).
        endPreloadRequest()
        let id = preloadRequest.begin(token: seams.currentToken())
        let token = preloadRequest.token(of: id) ?? nil
        let settle = seams.awaitSettle
        let type = context.contentType
        preloadRequestTask = Task { @MainActor [weak self] in
            let result = await settle(token)
            guard let self else { return }
            let action = self.preloadRequest.handle(.settle(Task.isCancelled ? .cancelled : result), requestId: id)
            guard case .load = action, case let .settled(g, r) = result else {
                if action != .ignore { print("[UpNext] preload skipped: \(action)") }
                return
            }
            self.preloadRead = (videoId, g, r)
            self.hooks.loadStreams(type, videoId, next.season, next.episode)
        }
    }

    private func endPreloadRequest() {
        preloadRequestTask?.cancel()
        preloadRequestTask = nil
        preloadRequest.cancel()
        preloadRead = nil
    }

    // MARK: - #2150 rider: autoplay at end of file after a dismissed card
    //
    // DELIBERATE REVERSAL (Christian, 2026-10-02). tvOS used to keep a Menu dismissal sticky for
    // the whole playback session, modelled on upstream #858 (4026ec92). Upstream #2150 (f0f980b3)
    // changed that: a dismissed card no longer blocks autoplay once the episode really ends. This
    // block adopts #2150. It re-arms once per session (`rearmedAtEnd`), so Menu on the re-armed
    // card sticks; seek/exit cancels never re-arm (only `dismissIfVisible` sets
    // `dismissedByUser`). Gated on `nextVideo != nil` (aired-filtered), not on
    // `streamAutoPlayNextEpisodeEnabled`, which tvOS never reads.
    //
    // To revert to the sticky dismissal, delete: `dismissedByUser`, `rearmedAtEnd` and
    // `lastProgress` (properties), the `if cancelled { … }` block at the top of `onProgress`
    // (restore `!cancelled` to its guard), `rearmIfEndedAfterDismiss`, `isAtEndOfFile`, the
    // `dismissedByUser =` line in `dismissIfVisible`, the two rider lines in `jumpToEpisode`,
    // and `NextEpisodeTriggerPolicy.shouldRearmAfterDismiss` with its tests.
    private func rearmIfEndedAfterDismiss(positionSec: Double, durationSec: Double) {
        // a Menu during the final resolve must not race a second search
        guard !resolvingNext, NextEpisodeTriggerPolicy.shouldRearmAfterDismiss(
            positionSec: positionSec, durationSec: durationSec,
            dismissedByUser: dismissedByUser, alreadyRearmed: rearmedAtEnd,
            endOfFileSlack: Self.endOfFileSlack
        ) else { return }
        rearmedAtEnd = true
        dismissedByUser = false
        cancelled = false
        triggered = true
        selectedStream = nil
        print("[UpNext] re-armed at end of file after a dismissed card")
        beginAutoSearch()
    }

    // MARK: - Offline card (upstream bb94cb1c1)

    /// Path back: start the deferred search (an automatic start, so the countdown and the
    /// Still Watching gate apply). Still offline at end of file: drop the card to `.hidden`, so
    /// the post-play screen, gated on `.hidden` on both engines, takes over instead of the player
    /// sitting on the last frame under a card. Dropping (rather than letting the cover gate treat
    /// `.offlineDeferred` as hidden) leaves no live deferral under the cover: a Replay from it
    /// would otherwise carry one whose reconnect tick starts a search mid-replay, and a search
    /// that starts pulls the cover away. Otherwise the card stays up.
    private func resumeOrEndOfflineDeferral(atEnd: Bool) {
        guard phase == .offlineDeferred, !cancelled else { return }
        if hooks.networkSatisfied() {
            print("[UpNext] path is back — starting the deferred search")
            startSearchFromOfflineCard(pressed: false)
        } else if atEnd {
            print("[UpNext] still offline at end of file — offline card dropped for post-play")
            phase = .hidden
        }
    }

    /// Both players call this when the item plays to its end (mpv `isEnded`, native
    /// `didPlayToEnd`), so the offline card resolves even when no tick landed inside
    /// `endOfFileSlack`. A no-op unless the offline card is up.
    func playbackEnded() {
        resumeOrEndOfflineDeferral(atEnd: true)
    }

    /// `pressed`: the viewer's go (play as soon as a stream resolves, as a jump does) versus the
    /// reconnect tick (an automatic start: countdown, Still Watching gate). The phase moves to
    /// `.searching` here, before `beginSearch()`, so a second press is not read as another
    /// offline-card press.
    private func startSearchFromOfflineCard(pressed: Bool) {
        searchFromOfflineCard = true
        immediatePlay = pressed
        if pressed { Self.consecutiveAutoPlays = 0 }
        sourceName = nil
        phase = .searching
        beginSearch()
    }

    /// True when the last tick sat within `endOfFileSlack` of the end.
    private var isAtEndOfFile: Bool {
        guard let last = lastProgress, last.durationSec > 0 else { return false }
        return last.positionSec >= last.durationSec - Self.endOfFileSlack
    }

    /// See the post-credits hold in `onProgress`.
    private static let endOfFileSlack: Double = 1.5

    // MARK: - User actions (wired into the Siri-remote handler via MPVPlaybackState)

    /// Down-press while the card is up: play immediately when a stream is ready. Also confirms
    /// the "Still watching?" prompt. Returns true when consumed (so the skip pill doesn't fire).
    func playNow() -> Bool {
        // Offline card (upstream bb94cb1c1): no stream was ever searched for. The press is the
        // viewer's go, so start the search now and play as soon as a stream resolves, as a jump
        // does. Deliberately not gated on the path (the monitor can lag a reconnect): a press
        // that is really offline ends with no stream and goes back to the offline card
        // (`finishWithoutStream`), so a press after reconnect can still retry.
        if phase == .offlineDeferred, selectedStream == nil, nextVideo != nil, !cancelled {
            print("[UpNext] offline card pressed — starting the search")
            beginViewerChoice(upNext: true)
            startSearchFromOfflineCard(pressed: true)
            return true
        }
        guard let stream = selectedStream, let next = nextVideo else { return false }
        switch phase {
        case .counting, .stillWatching:
            countdownTask?.cancel()
            Self.consecutiveAutoPlays = 0
            beginViewerChoice(upNext: true)
            play(stream: stream, next: next, immediate: true)
            return true
        default:
            return false
        }
    }

    /// Backward seek / exit: abandon autoplay (or an in-flight jump) for this playback session.
    func cancel() {
        // Review r2: a jump or Play Next still searching or resolving is abandoned with it.
        abandonViewerChoice("Up Next cancelled", onlyUpNext: true)
        guard triggered || phase != .hidden else { return }
        cancelled = true
        immediatePlay = false
        phase = .hidden
        tearDownSearch()
    }

    /// Menu/back while the up-next chip is up (any non-hidden phase: "Finding source…", the
    /// offline card, the countdown, "Still watching?", or the no-stream toast): dismiss it for the rest of this
    /// playback session — the sticky `cancelled` flag keeps the threshold from re-firing, which is
    /// the state half of upstream 4026ec92 (#858) tvOS already had; this is the gesture half it
    /// lacked (Menu used to exit the whole player straight through the chip). Returns true when
    /// the press was consumed so the caller does NOT also exit; false when nothing is showing, so
    /// Menu falls through to its normal exit. `.stillWatching` → `.hidden` lets the mpv post-play
    /// cover appear at EOF exactly as after a seek-cancel. Exception since 2026-10-02: the #2150
    /// rider re-arms once at end of file after a dismissal (see `rearmIfEndedAfterDismiss`).
    func dismissIfVisible() -> Bool {
        guard phase != .hidden else { return false }
        // A press is proof someone's watching (the native path has no other reset point).
        Self.consecutiveAutoPlays = 0
        // #2150 rider: only a card dismissed BEFORE the end re-arms at end of file (upstream's
        // effect is keyed on isEnded changing, so a dismissal at EOF stays dismissed), and never
        // "Still watching?" — Menu there means stop, and a re-arm would skip the gate.
        // Only the live card counts: dismissing the no-stream toast must not arm a re-arm. The
        // offline card is a live card (online by the end, the re-arm searches; still offline,
        // `beginAutoSearch()` shows no card at end of file, so no spinner comes back).
        switch phase {
        case .searching, .offlineDeferred, .counting: dismissedByUser = !isAtEndOfFile
        default: dismissedByUser = false
        }
        cancel()
        return true
    }

    // MARK: - Search + selection

    /// The two AUTOMATIC search starts (the threshold and the #2150 re-arm). Upstream bb94cb1c1
    /// gates only these (`launchPlayerNextEpisodeAutoPlay`) and the preload; a manual episode
    /// jump and a card press are user actions and reach `beginSearch()` ungated.
    /// Offline, the fan-out is skipped but the card still shows (upstream keeps
    /// `showNextEpisodeCard = true`) in its own phase, `.offlineDeferred`: no spinner, since no
    /// search is running, and a caption that says a press does something. The search starts on a
    /// press or on the first tick that sees the path back (`resumeOrEndOfflineDeferral`).
    /// Offline AT end of file (an offline re-arm, or a threshold held to the end) shows no card:
    /// the post-play screen takes over. beginSearch() is synchronous on tvOS (no deferred
    /// launch), so upstream's second in-launch check has no counterpart.
    private func beginAutoSearch() {
        guard hooks.networkSatisfied() else {
            sourceName = nil
            if isAtEndOfFile {
                print("[UpNext] auto-play search skipped — offline at end of file; no card")
                phase = .hidden
            } else {
                print("[UpNext] auto-play search skipped — offline; offline card up")
                phase = .offlineDeferred
            }
            return
        }
        beginSearch()
    }

    private func beginSearch() {
        hooks.searchBegan()
        guard let next = nextVideo, let settings else { return }
        // The search and the source list share the repo's episodeStreamsState flow — never both.
        takeFlowFromSourceList()
        phase = .searching
        sourceName = nil

        let videoId = Self.episodeVideoId(metaId: context.parentMetaId, episode: next)
        print("[UpNext] search begin — \(videoId) s\(next.season?.stringValue ?? "?")e\(next.episode?.stringValue ?? "?") preloaded=\(preloaded)")
        // Prefetch the next episode's addon subtitles alongside the stream search — the current
        // session already side-loaded/baked its own subs, and the rebuilt player's fetch call
        // deduplicates against this one.
        hooks.prefetchSubtitles(context.contentType, videoId)
        guard let seams = hooks.addonRequest else {
            issueSearchLoad(videoId: videoId, next: next, settings: settings)
            return
        }
        // W3a (spec 9.2.6): the search owns the flow while it waits for the settle (a source list
        // asked for now is deferred, as during the search itself). A preload still waiting is
        // superseded; one that loaded stays in `preloadRead` for the hand-over.
        preloadRequestTask?.cancel()
        preloadRequestTask = nil
        preloadRequest.cancel()
        searchOwnsFlow = true
        searchVideoId = videoId
        searchRequestTask?.cancel()
        let id = searchRequest.begin(token: seams.currentToken())
        awaitSearchSettle(id, seams: seams)
    }

    private func awaitSearchSettle(_ id: UUID, seams: AddonRequestSeams) {
        let token = searchRequest.token(of: id) ?? nil
        let settle = seams.awaitSettle
        searchRequestTask = Task { @MainActor [weak self] in
            let result = await settle(token)
            self?.handleSearchRequest(.settle(Task.isCancelled ? .cancelled : result), id)
        }
    }

    /// Every event of the search's request; the tracker drops one for a request that is not the
    /// current one (torn down by cancel, Menu, a jump, `stop()`, or superseded by a new search).
    private func handleSearchRequest(_ event: StreamRequestEvent, _ id: UUID) {
        guard hooks.addonRequest != nil else { return }
        performSearchAction(searchRequest.handle(event, requestId: id), id)
    }

    /// The search request's actions (from its events, or from the action point's decision).
    private func performSearchAction(_ action: StreamRequestAction, _ id: UUID) {
        guard let seams = hooks.addonRequest else { return }
        switch action {
        case .ignore, .finish(.loaded):
            return
        case .awaitSettle:
            print("[UpNext] search: add-on list changed — one reload")
            beginSearchRetry(id, seams: seams, immediate: nil)
        case let .load(retry):
            guard let next = nextVideo, let settings, let videoId = searchVideoId else { return }
            if retry {
                // A fresh read: the repository would otherwise replay the request it already serves.
                hooks.clearStreams()
            }
            issueSearchLoad(videoId: videoId, next: next, settings: settings)
            if !retry, let read = preloadRead, read.videoId == videoId {
                // The repository replays the preload's results for this episode: check THAT read.
                searchRequest.rebase(generation: read.generation, revision: read.revision, requestId: id)
            }
        case let .check(g, r):
            let token = searchRequest.token(of: id) ?? nil
            handleSearchRequest(.check(seams.check(token, g, r)), id)
        case .finish(.silent):
            endSearchSilently()
        case .finish(.failed):
            print("[UpNext] search: add-on list never settled for this request — nothing found")
            // A pick in hand (an action point found the second change) is undone first.
            endResolveWalk()
            endPickWatch()
            selectedStream = nil
            concludeWithoutStream()
        }
    }

    /// Review r4 #4: the ONE start of the search's one reload, from its completion check or from an
    /// action point (`immediate`: the dropped advance was one the viewer waits on; nil keeps it).
    /// Everything a pick set up is undone here (its resolve walk, countdown and pick watch, the
    /// picked stream and its name), the search takes the flow back, the card stays on "Finding
    /// source…", and what this request saw is dropped before it awaits the settle again.
    private func beginSearchRetry(_ id: UUID, seams: AddonRequestSeams, immediate: Bool?) {
        endResolveWalk()
        countdownTask?.cancel()
        countdownTask = nil
        endPickWatch()
        selectedStream = nil
        sourceName = nil
        if let immediate { immediatePlay = immediate }
        takeFlowFromSourceList()
        phase = .searching
        searchGeneration += 1
        streamsWatcher?.cancel()
        streamsWatcher = nil
        timeoutTask?.cancel()
        timeoutTask = nil
        latestStreamsState = nil
        searchOwnsFlow = true
        awaitSearchSettle(id, seams: seams)
    }

    /// The search's completion point (spec 9.2.6: its list settling or its deadline), reached by
    /// every terminal of the search (a pick, "no stream"). True when the result stands. Without the
    /// W3a seams it always stands (as before); with them, a search with no current request — torn
    /// down or superseded — reports nothing.
    private func searchResultStands() -> Bool {
        guard hooks.addonRequest != nil else { return true }
        guard let id = searchRequest.currentId else { return false }
        if searchRequest.phase == .finished(.loaded) { return true }
        handleSearchRequest(.completed, id)
        return searchRequest.isCurrent(id) && searchRequest.phase == .finished(.loaded)
    }

    /// Identity changed under the search: its existing abandonment (the open choice is reported
    /// ended), no card, no "no stream" toast. Focused check 2, finding 1: reported `.withdrawn`, so
    /// the host replays nothing it held for the choice under the new identity.
    private func endSearchSilently() {
        print("[UpNext] search: identity changed — ended without a card")
        abandonViewerChoice("the identity changed", onlyUpNext: true, end: .withdrawn)
        immediatePlay = false
        selectedStream = nil
        phase = .hidden
        tearDownSearch()
    }

    private func endSearchRequest() {
        searchRequestTask?.cancel()
        searchRequestTask = nil
        searchRequest.cancel()
        searchVideoId = nil
    }

    /// The search's load, watcher and deadlines (`beginSearch`; W3a: after its settle, and once
    /// more for the one reload).
    private func issueSearchLoad(videoId: String, next: MetaVideo, settings: PlayerSettingsUiState) {
        hooks.loadStreams(context.contentType, videoId, next.season, next.episode)

        installSearchWatcher()

        // Bounded auto-select timeout (mobile default 3s, clamped 1–30).
        let timeoutSeconds = min(max(Int(settings.streamAutoPlayTimeoutSeconds), 1), 30)
        // Decision BC: the hard deadline below (soft timeout + 12 s grace) bounds the retry wait too.
        searchDeadlineAt = hooks.now() + TimeInterval(timeoutSeconds) + Self.searchGraceSeconds
        timeoutTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(timeoutSeconds) * 1_000_000_000)
            guard let self, !Task.isCancelled, self.selectedStream == nil, !self.cancelled else { return }
            // At timeout: pick from whatever has arrived so far; if nothing yet and addons are
            // still responding, let the watcher finish the job when loading completes.
            let state = self.latestStreamsState
            let groups = state?.groups ?? []
            print("[UpNext] timeout(\(timeoutSeconds)s): groups=\(groups.count) loading=\(state?.isAnyLoading ?? false)")
            if !groups.isEmpty {
                self.attemptSelection(groups: groups, settings: settings, loadFinished: !(state?.isAnyLoading ?? false),
                                      timedOut: true)
            }
            // Hard deadline: a hung addon can leave the flow "loading" forever, which used to strand
            // the card at "Finding source…" with no terminal state. Give stragglers a grace window
            // past the soft timeout, then resolve with whatever exists (or "no stream").
            try? await Task.sleep(nanoseconds: UInt64(Self.searchGraceSeconds * 1_000_000_000))
            guard !Task.isCancelled, self.selectedStream == nil, !self.cancelled else { return }
            let late = self.latestStreamsState
            print("[UpNext] hard deadline: groups=\(late?.groups.count ?? 0) loading=\(late?.isAnyLoading ?? false) — resolving")
            self.attemptSelection(groups: late?.groups ?? [], settings: settings, loadFinished: true, timedOut: true)
        }
    }

    /// Subscribes the search to the shared streams flow under a fresh `searchGeneration` (BUG-129):
    /// the watcher drops every emission once that generation has moved on.
    private func installSearchWatcher() {
        searchOwnsFlow = true
        searchGeneration += 1
        let generation = searchGeneration
        streamsWatcher = hooks.watchStreams { [weak self] state in
            guard let self, generation == self.searchGeneration else { return }
            self.handleSearchEmission(state)
        }
    }

    private func handleSearchEmission(_ state: StreamsUiState) {
        #if DEBUG
        searchEmissionsAccepted += 1
        #endif
        if pickWatchActive {
            // Stage review r5: a stream is already picked; only remember what else arrived. A
            // request's results only grow, so an empty state (a clear) never replaces them.
            if !state.groups.isEmpty { pickStreamsState = state }
            pickEmissions += 1
            print("[UpNext] streams after the pick: groups=\(state.groups.count) loading=\(state.isAnyLoading)")
            return
        }
        latestStreamsState = state
        print("[UpNext] streams: groups=\(state.groups.count) playable=\(allStreams(state.groups).count) loading=\(state.isAnyLoading)")
        guard let settings else { return }
        handleStreams(state, settings: settings)
    }

    /// r1 P3 (BUG-129, reverse race): a search that starts while the Sources list owns the flow
    /// blanks that list, so the open column flips to the busy line instead of an empty list.
    private func takeFlowFromSourceList() {
        // Insights review r4: a settled list that already handed the flow to the preload is
        // blanked here too, so it shows the busy line rather than "No alternate sources".
        if sourceListOwnsFlow || sourceListSettled {
            sourcesBlockedBySearch = true
            sourcesBlockedByJump = immediatePlay
            print("[UpNext] source list blocked: up-next search took the flow")
        }
        cancelSourceLoad()
    }

    /// The search no longer owns the shared flow: a deferred source list may load again. While the
    /// column is on screen it reloads here, in the same update, so it goes straight from the busy
    /// line to the loading list. Not when a jump's stream was just picked (the player is swapping)
    /// nor between a jump's teardown and its new search.
    /// `listWiped`: the teardown's clear dropped a list that owned the flow; reload it the same way.
    private func searchEnded(listWiped: Bool = false) {
        let wasBlocked = sourcesBlockedBySearch || listWiped
        if pickHoldsList, wasBlocked {
            // Finding 1: the pick still listens to its request on this flow; the list waits.
            holdForPick()
            sourcesBlockedBySearch = true
            print("[UpNext] source list held: the pick watch still listens to the next episode's request")
            return
        }
        sourcesHeldForPick = false
        endPickHoldBound()
        sourcesHeldForPreload = false
        sourcesBlockedBySearch = false
        sourcesBlockedByJump = false
        guard wasBlocked, sourceColumnVisible, !suppressSourceReload,
              !(selectedStream != nil && immediatePlay) else { return }
        print("[UpNext] search ended with the Sources column open: loading the list")
        loadSources()
    }

    /// The Sources column's `onAppear` / `onDisappear`.
    func sourceColumnAppeared() { sourceColumnVisible = true }
    func sourceColumnDisappeared() { sourceColumnVisible = false }

    /// A FEAT-49 preload was issued for the next episode and no up-next search has used it yet.
    private var preloadPending: Bool { preloaded && !triggered }

    /// Insights review r4 (P2): the native transport bar came up, so its Sources button is on
    /// screen. The current episode's list loads at most once per playback: bar raises (pause, seek,
    /// Select) after it settled change nothing, and the list stays when the bar hides (no
    /// `noteSourceListClosed`, which would drop it and reload it on the next raise). A list that is
    /// loading, or deferred behind an up-next search, is left alone (the search end reloads it while
    /// the bar is up; otherwise the next raise does). A pending next-episode preload is never
    /// cleared for it: the list is held with the "next episode" busy line until a search takes
    /// over or the preload goes away (the next raise then loads it). mpv keeps its own path: its
    /// Sources column calls `loadSources` on appear and `panelOpen` closing releases the list.
    func transportBarSourcesShown() {
        sourceColumnAppeared()
        if sourcesHeldForPreload, !preloadPending {
            sourcesHeldForPreload = false
            sourcesBlockedBySearch = false
            sourcesBlockedByJump = false
        }
        guard !sourcesBlockedBySearch, !sourcesLoading, !sourceListSettled else { return }
        if preloadPending {
            holdSourceListForPreload()
            return
        }
        loadSources()
    }

    /// The list waits on the "next episode" busy line while a next-episode preload owns the flow.
    private func holdSourceListForPreload() {
        sourcesHeldForPreload = true
        sourcesBlockedBySearch = true
        sourcesBlockedByJump = false
        print("[UpNext] source list held: a next-episode preload owns the flow")
    }

    /// The native transport bar went away: the list is off screen but keeps its rows and, while
    /// it loads, its watcher (the FEAT-49 preload waits for it to settle, then takes the flow).
    func transportBarSourcesHidden() { sourceColumnDisappeared() }

    #if DEBUG
    /// Tests only (BUG-129): `phase = .searching` plus `beginSearch()`'s watcher wiring, without
    /// `settings`, the stream load or the subtitle prefetch, so the guards are reachable.
    func forceSearchingForTesting(deadlineIn seconds: TimeInterval? = nil) {
        takeFlowFromSourceList()
        phase = .searching
        installSearchWatcher()
        searchDeadlineAt = seconds.map { hooks.now() + $0 }
    }

    /// Tests only (r1 P3): ends the forced search WITHOUT bumping `searchGeneration`, so a test
    /// can prove that a later guard (e.g. `loadSources`' own bump) is what drops a stale emission.
    func endForcedSearchWithoutGenerationBumpForTesting() {
        streamsWatcher = nil
        searchOwnsFlow = false
        phase = .hidden
        searchEnded()
    }

    /// Tests only (r2 P3): the live select exit, with the phase still `.searching`.
    func selectForTesting(_ stream: StreamItem) { didSelect(stream) }

    /// Tests only (r2 P3): the live no-stream exit, with the phase still `.searching`.
    func finishWithoutStreamForTesting() { finishWithoutStream() }

    /// Tests only (r2 P3): `jumpToEpisode` without its `settings` guard. `beginSearch()` still
    /// returns early (nil settings), so the search itself is not started.
    func jumpForTesting(to episode: MetaVideo) { performJump(to: episode) }

    /// Tests only (W3a): the settings `prime()` would watch, so `beginSearch()` runs.
    func configureSettingsForTesting(_ value: PlayerSettingsUiState) { settings = value }

    /// Tests only (W3a): the FEAT-49 preload for the current next episode.
    func preloadForTesting() { preloadNextEpisodeStreams(positionSec: 0, durationSec: 0, leadSec: 0) }

    /// Tests only (W3a): the request waits in flight, to await their landing.
    var searchRequestTaskForTesting: Task<Void, Never>? { searchRequestTask }
    var sourceListRequestTaskForTesting: Task<Void, Never>? { sourceListRequestTask }
    var preloadRequestTaskForTesting: Task<Void, Never>? { preloadRequestTask }
    var searchRequestPhaseForTesting: StreamRequestPhase? { searchRequest.phase }

    /// Tests only (BUG-229): `prime()`'s episode half, without the settings watcher.
    func primeEpisodesForTesting() {
        resolveNextVideo()
        fetchEpisodesIfMissing()
    }

    /// Tests only (BUG-229): the late episode fetch in flight, so a test can await its landing.
    var lateEpisodesTaskForTesting: Task<Void, Never>? { lateEpisodesTask }

    /// Tests only (BUG-229): the next-episode context `play` would hand over for `stream`.
    func nextContextForTesting(stream: StreamItem, url: URL) -> PlaybackContext? {
        guard let next = nextVideo else { return nil }
        return makeNextContext(stream: stream, url: url, next: next, listed: stream,
                               sourceFallback: PlayerSourceFallbackTried.companion.None)
    }

    /// Tests only (BUG-229): the episode the card would offer.
    var nextVideoForTesting: MetaVideo? { nextVideo }

    /// Tests only (W3): `play(stream:next:)` on the current next episode with an injected
    /// fallback pick (the live pick needs `settings`).
    /// Like `playNow`, it stops a countdown a `selectForTesting` started.
    func playForTesting(_ stream: StreamItem, unattended: Bool = false,
                        nextCandidate: @escaping (StreamItem, Set<String>, [AddonStreamGroup]) -> StreamItem?) {
        guard let next = nextVideo else { return }
        countdownTask?.cancel()
        selectedStream = stream
        play(stream: stream, next: next, unattended: unattended, candidatePicker: nextCandidate)
    }

    /// Tests only (stage review r5): the search watcher is still feeding the walk after the pick.
    var pickWatchActiveForTesting: Bool { pickWatchActive }

    /// Tests only (W3): the resolve walk in flight.
    var resolveTaskForTesting: Task<Void, Never>? { resolveTask }

    /// Tests only (focused check 2, finding 1): the source switch's debrid resolve in flight.
    var sourceSwitchDebridTaskForTesting: Task<Void, Never>? { sourceSwitchDebridTask }

    /// Tests only (W3): the card's source name while the walk retries.
    var sourceNameForTesting: String? { sourceName }
    #endif

    private func handleStreams(_ state: StreamsUiState, settings: PlayerSettingsUiState) {
        guard selectedStream == nil, !cancelled else { return }
        let groups = state.groups
        if groups.isEmpty && state.isAnyLoading { return }

        if state.isAnyLoading {
            // Early exit while still loading: only for a same-binge-group match (mobile parity).
            attemptBingeGroupOnlySelection(groups: groups, settings: settings)
            // Upstream 58864ec1 (#1825): "still loading" is judged inside the configured auto-play
            // source scope. Once every in-scope source has finished, an out-of-scope source still
            // fetching must neither delay the pick nor be picked — the selector already filters
            // by scope, so a miss here is terminal, not "wait for more". With the default
            // ALL_SOURCES scope this is exactly the old `!isAnyLoading` condition.
            guard selectedStream == nil, !cancelled else { return }
            let scope = effectiveAutoPlaySource(settings)
            if StreamAutoPlayLoadingPolicyKt.areAutoPlaySourcesLoaded(groups, source: scope, installedAddonIds: state.installedAddonIds) {
                print("[UpNext] in-scope sources loaded (\(scope)) while others still fetch — selecting now")
                attemptSelection(groups: groups, settings: settings, loadFinished: true, installedAddonIds: state.installedAddonIds)
            }
        } else {
            attemptSelection(groups: groups, settings: settings, loadFinished: true, installedAddonIds: state.installedAddonIds)
        }
    }

    /// Mobile parity: in MANUAL mode, next-episode/binge settings force first-stream selection over
    /// every source; otherwise the user's configured scope applies. Shared by the loading policy
    /// and the selector so they can never disagree about what "in scope" means.
    private func effectiveAutoPlaySource(_ settings: PlayerSettingsUiState) -> StreamAutoPlaySource {
        let manualAutoSelect = settings.streamAutoPlayMode == StreamAutoPlayMode.manual &&
            (settings.streamAutoPlayNextEpisodeEnabled || settings.streamAutoPlayPreferBingeGroup)
        return manualAutoSelect ? StreamAutoPlaySource.allSources : settings.streamAutoPlaySource
    }

    /// The streams the Up Next engine may SELECT from (`select`): direct links and debrid
    /// candidates only. Batch D U2: a ytId-only stream (`youTubeIdToResolve`) is excluded here on
    /// purpose — auto-play never resolves a YouTube video (seconds of extraction for a link that
    /// expires within hours); the viewer can still pick one from the in-player source list
    /// (`listableStreams`). Keep this filter aligned with the shared auto-play selector and the
    /// picker's `FirstPlayAutoPlayController`, which exclude it the same way.
    private func allStreams(_ groups: [AddonStreamGroup]) -> [StreamItem] {
        groups.flatMap { group in group.streams.filter { Self.isAutoPlayCandidate($0) } }
    }

    /// What the in-player source list shows (`sources`): everything `allStreams` would select from,
    /// plus ytId-only streams the viewer may pick by hand (`playSource` resolves them).
    private func listableStreams(_ groups: [AddonStreamGroup]) -> [StreamItem] {
        groups.flatMap { group in group.streams.filter { Self.isListable($0) } }
    }

    /// The debrid half of the two predicates below, injectable so the tests need no debrid
    /// settings: a torrent / clientResolve result the in-app debrid connection can resolve.
    nonisolated static func resolvesThroughDebrid(_ stream: StreamItem) -> Bool {
        DirectDebridPlaybackResolver.shared.shouldResolveToPlayableStream(stream: stream)
    }

    /// Whether the Up Next engine may auto-select `stream` (`allStreams`): a direct link, or a
    /// debrid candidate — torrent/clientResolve results carry NO direct URL and resolve to one at
    /// play time (exactly like the stream picker's click path; without this an all-debrid account
    /// always ended in "no stream found"). A ytId-only stream is NOT one (batch D U2): auto-play
    /// never resolves a YouTube video (seconds of extraction for a link that expires within
    /// hours). Keep aligned with the shared auto-play selector and the picker's
    /// `FirstPlayAutoPlayController`, which exclude it the same way.
    nonisolated static func isAutoPlayCandidate(
        _ stream: StreamItem,
        resolvesThroughDebrid: (StreamItem) -> Bool = NextEpisodeEngine.resolvesThroughDebrid
    ) -> Bool {
        let direct: String? = stream.playableDirectUrl
        if !(direct ?? "").isEmpty { return true }
        return resolvesThroughDebrid(stream)
    }

    /// Whether the in-player source list shows `stream` (`listableStreams`): every auto-play
    /// candidate, plus a ytId-only stream the viewer may pick by hand (`playSource` resolves it).
    nonisolated static func isListable(
        _ stream: StreamItem,
        resolvesThroughDebrid: (StreamItem) -> Bool = NextEpisodeEngine.resolvesThroughDebrid
    ) -> Bool {
        if isAutoPlayCandidate(stream, resolvesThroughDebrid: resolvesThroughDebrid) { return true }
        return StreamPickerView.isYouTubeResolved(stream)
    }

    /// Whether `select` restricts a MANUAL-mode auto-pick to the playing stream's binge group.
    /// Upstream f2c9b9f9 (beta.12 port): the fallback toggle joins the condition — with
    /// "Fallback when binge group fails" OFF, a manual-mode binge-group miss shows the stream
    /// picker instead of auto-selecting the first stream (default ON = legacy behavior).
    /// BUG-228 (#15, erdist's fix 1): only when the playing stream HAS a binge group, as the
    /// phone's StreamsRepository only passes `bingeGroupOnly` with a persisted group. Plugin
    /// results and many add-ons carry none, so "same binge group only" could never match, and with
    /// the defaults (MANUAL + prefer binge group, next-episode toggle off) every next-episode
    /// search ended in "no stream found" even with dozens of playable streams. With no group to
    /// stay in, the documented default applies: the first stream. Blank counts as none, trimmed
    /// like `StreamAutoPlaySelector`'s `preferredBingeGroup`.
    nonisolated static func bingeGroupOnlyManualMode(
        manualAutoSelect: Bool,
        nextEpisodeEnabled: Bool,
        fallbackEnabled: Bool,
        preferBingeGroup: Bool,
        playingBingeGroup: String?
    ) -> Bool {
        let hasBingeGroup = !(playingBingeGroup ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        return manualAutoSelect && hasBingeGroup &&
            (!nextEpisodeEnabled || !fallbackEnabled) &&
            preferBingeGroup
    }

    private func attemptBingeGroupOnlySelection(groups: [AddonStreamGroup], settings: PlayerSettingsUiState) {
        guard settings.streamAutoPlayPreferBingeGroup, context.bingeGroup != nil else { return }
        // Upstream 953938c72: the same binge group AND the next episode's filename first (the most
        // precise match), then the binge group alone.
        if let match = bingeGroupFilenameMatch(groups: groups, settings: settings) {
            print("[UpNext] binge group + filename match")
            didSelect(match)
            return
        }
        // Upstream d2cc0fb8a: then the same torrent (season packs carry no per-episode filename).
        if let match = bingeGroupInfoHashMatch(groups: groups, settings: settings) {
            print("[UpNext] binge group + infoHash match")
            didSelect(match)
            return
        }
        if let match = select(from: groups, settings: settings, bingeGroupOnly: true,
                              installedAddonIds: latestStreamsState?.installedAddonIds ?? []) {
            didSelect(match)
        }
    }

    /// `timedOut`: called from the search's soft timeout or hard deadline (`beginSearch`), where
    /// upstream 953938c72 tries the filename-only match BEFORE the full select; when the sources
    /// finished loading on their own it is only a rescue AFTER the full select found nothing
    /// (upstream's add-on collector runs `trySelectStream` before it settles).
    private func attemptSelection(groups: [AddonStreamGroup], settings: PlayerSettingsUiState, loadFinished: Bool,
                                  installedAddonIds: Set<String>? = nil, timedOut: Bool = false) {
        guard selectedStream == nil, !cancelled else { return }
        let installed = installedAddonIds ?? latestStreamsState?.installedAddonIds ?? []
        // Upstream 953938c72: binge group + filename beats everything. In upstream every
        // emission (the last one included) runs this before the settle; here the settle path
        // skips `attemptBingeGroupOnlySelection`, so it runs first here too.
        if settings.streamAutoPlayPreferBingeGroup, context.bingeGroup != nil,
           let match = bingeGroupFilenameMatch(groups: groups, settings: settings) {
            print("[UpNext] binge group + filename match")
            didSelect(match)
            return
        }
        if settings.streamAutoPlayPreferBingeGroup, context.bingeGroup != nil,
           let match = bingeGroupInfoHashMatch(groups: groups, settings: settings) {
            print("[UpNext] binge group + infoHash match")
            didSelect(match)
            return
        }
        if timedOut, let match = filenameOnlyMatch(groups: groups, settings: settings) {
            print("[UpNext] filename match (any binge group) at timeout")
            didSelect(match)
            return
        }
        if let match = select(from: groups, settings: settings, bingeGroupOnly: false, installedAddonIds: installed) {
            didSelect(match)
        } else if let match = filenameOnlyMatch(groups: groups, settings: settings) {
            print("[UpNext] filename match (any binge group) after the selector found nothing")
            didSelect(match)
        } else if loadFinished {
            finishWithoutStream()
        }
    }

    // MARK: - Filename matching (NuvioTV upstream 953938c72 / ac8d5275c / b0ca75514)

    /// The fork's "binge-group cache entry" is the playing `PlaybackContext` itself (tvOS never
    /// writes the shared `BingeGroupCacheRepository`): `bingeGroup` plus, for the filename,
    /// `listedStream` — the stream as the picker / the source list / this engine listed it, before
    /// any debrid resolve. Every launch that carries a stream sets it, a manual pick in
    /// `StreamPickerView` included, so upstream's "persist the filename on manual selection"
    /// (b0ca75514) already holds here. Its `behaviorHints.filename` is the add-on's own hint, the
    /// same field the next episode's candidates are compared on (ac8d5275c stores exactly that).
    private var playingFilename: String? {
        let filename: String? = context.listedStream?.behaviorHints.filename
        guard let filename, !filename.isEmpty else { return nil }
        return filename
    }

    /// The playing stream's torrent info hash (`p2pInfoHash`: top-level, `clientResolve`, magnet or
    /// `torrent://`), from the same `listedStream` as `playingFilename`.
    private var playingInfoHash: String? {
        let hash: String? = context.listedStream?.p2pInfoHash
        guard let hash, !hash.isEmpty else { return nil }
        return hash
    }

    /// The filename the next episode's stream carries when it is the same release, or nil.
    private func expectedNextFilename() -> String? {
        guard let next = nextVideo, let current = playingFilename else { return nil }
        return FilenameEpisodeMatcher.shared.expectedNextFilename(
            currentFilename: current,
            currentSeason: context.season.map { KotlinInt(int: Int32($0)) },
            currentEpisode: context.episode.map { KotlinInt(int: Int32($0)) },
            nextSeason: next.season,
            nextEpisode: next.episode
        )
    }

    /// What `select` and the filename matches start from: `allStreams` minus the links that failed
    /// recently for the episode about to play (Orivio batch item 2: never auto-selected again,
    /// `RejectedStreamLinks`, keyed like the picker's), and, with Auto-Play Best Source's "Cached
    /// Sources Only" on, minus every link the first-play walk and the Best Source card would refuse
    /// (`isCachedOnlyEligible`). The filename matches use it as is, NOT scoped by the auto-play
    /// source / add-on / plugin filters (upstream d293973bd: same-release reuse is not limited by
    /// those filters), but cached-only applies to them too: it says what auto-play may start.
    /// Nothing left ends in the "no stream" card; the in-player source list (`listableStreams`)
    /// still shows every link.
    private func selectableStreams(_ groups: [AddonStreamGroup], settings: PlayerSettingsUiState) -> [StreamItem] {
        let rejected: Set<String> = nextVideo.map {
            RejectedStreamLinks.rejected(for: Self.episodeVideoId(metaId: context.parentMetaId, episode: $0))
        } ?? []
        let cachedOnly = Self.cachedOnlyInEffect(mode: settings.streamAutoPlayMode,
                                                 cachedOnly: settings.streamAutoPlayCachedOnly)
        let debrid = cachedOnly ? DebridSettingsRepository.shared.snapshot() : nil
        let active: String? = debrid?.activeResolverProviderId
        return Self.selectable(allStreams(groups), rejected: rejected, cachedOnly: cachedOnly,
                               debridEnabled: debrid?.canResolvePlayableLinks ?? false,
                               activeResolverProviderId: active)
    }

    /// The pure half of `selectableStreams`: drop recently failed links, then (cached-only in
    /// effect) every link the shared cached rule refuses. A torrent the background preparer
    /// already resolved (it now carries a URL) keeps its CACHED status and stays selectable.
    nonisolated static func selectable(_ streams: [StreamItem], rejected: Set<String>, cachedOnly: Bool,
                                       debridEnabled: Bool, activeResolverProviderId: String?) -> [StreamItem] {
        streams.filter { stream in
            if !rejected.isEmpty, rejected.contains(stream.playbackStreamKey) { return false }
            return isCachedOnlyEligible(stream, cachedOnly: cachedOnly, debridEnabled: debridEnabled,
                                        activeResolverProviderId: activeResolverProviderId)
        }
    }

    /// Auto-play "Cached Sources Only" counts only in the user's own Auto-Play Best Source mode
    /// (the toggle is hidden otherwise): the gate `StreamsViewModel.liveAutoPlayCachedOnly` uses.
    /// The mobile-parity forced first stream (MANUAL + next-episode / binge-group toggles) ignores it.
    nonisolated static func cachedOnlyInEffect(mode: StreamAutoPlayMode, cachedOnly: Bool) -> Bool {
        mode == StreamAutoPlayMode.firstStream && cachedOnly
    }

    /// The first-play walk's and the Best Source card's cached-only rule, from the same shared
    /// predicate (`StreamAutoPlaySelector.isCachedDebridLink`): a cached debrid link on the active
    /// resolver, or an add-on's resolved link it marks cached for that service.
    nonisolated static func isCachedOnlyEligible(_ stream: StreamItem, cachedOnly: Bool, debridEnabled: Bool,
                                                 activeResolverProviderId: String?) -> Bool {
        guard cachedOnly else { return true }
        return StreamAutoPlaySelector.shared.isCachedDebridLink(
            stream: stream, debridEnabled: debridEnabled, activeResolverProviderId: activeResolverProviderId
        )
    }

    /// Auto-play is in effect for the next episode: the user's own mode, or MANUAL with the
    /// next-episode / binge-group toggles (mobile parity, `select`). Upstream only runs the
    /// filename match inside its auto-play flow; plain MANUAL shows the picker there and the
    /// "no stream" card here, so a filename match must not pick for it either.
    private func autoPlayInEffect(_ settings: PlayerSettingsUiState) -> Bool {
        if settings.streamAutoPlayMode != StreamAutoPlayMode.manual { return true }
        return settings.streamAutoPlayNextEpisodeEnabled || settings.streamAutoPlayPreferBingeGroup
    }

    /// Upstream `tryBingeGroupOnly`'s first step: same binge group and the expected filename.
    private func bingeGroupFilenameMatch(groups: [AddonStreamGroup], settings: PlayerSettingsUiState) -> StreamItem? {
        guard autoPlayInEffect(settings), settings.streamAutoPlayPreferBingeGroup,
              let group = context.bingeGroup, !group.isEmpty,
              let expected = expectedNextFilename() else { return nil }
        return FilenameEpisodeMatcher.shared.findMatch(
            streams: selectableStreams(groups, settings: settings), expectedFilename: expected, bingeGroup: group)
    }

    /// Upstream d2cc0fb8a: same binge group and the playing stream's info hash (a season pack serves
    /// every episode from one torrent; the debrid resolve picks the file from the episode context).
    private func bingeGroupInfoHashMatch(groups: [AddonStreamGroup], settings: PlayerSettingsUiState) -> StreamItem? {
        guard autoPlayInEffect(settings), settings.streamAutoPlayPreferBingeGroup,
              let group = context.bingeGroup, !group.isEmpty,
              let hash = playingInfoHash else { return nil }
        return FilenameEpisodeMatcher.shared.findInfoHashMatch(
            streams: selectableStreams(groups, settings: settings), infoHash: hash, bingeGroup: group)
    }

    /// Upstream `tryFilenameOnly`: the expected filename in any binge group (the add-on changed
    /// or dropped the group between episodes, or the playing stream had none).
    private func filenameOnlyMatch(groups: [AddonStreamGroup], settings: PlayerSettingsUiState) -> StreamItem? {
        guard autoPlayInEffect(settings), let expected = expectedNextFilename() else { return nil }
        return FilenameEpisodeMatcher.shared.findMatch(
            streams: selectableStreams(groups, settings: settings), expectedFilename: expected, bingeGroup: nil)
    }

    /// W4: Up Next's effective auto selection as plain values, the scope both its first pick
    /// (`select`) and every fallback (`fallbackCandidate`, the in-player episode walk through
    /// `EpisodeFallbackCandidates`) use. Mobile parity: MANUAL mode with the next-episode or
    /// binge-group toggles forces first-stream selection over every source, in list order, with no
    /// regex or add-on / plugin filter. beta.19-rc1 verdict (A, BUG-136): "Auto-Play Best Source"
    /// (the user's own FIRST_STREAM mode) ranks by quality, as the picker's first-play walk does.
    nonisolated static func autoPickScope(settings: PlayerSettingsUiState, playingBingeGroup: String?) -> StreamAutoPickScope {
        autoPickScope(mode: settings.streamAutoPlayMode,
                      source: settings.streamAutoPlaySource,
                      regex: settings.streamAutoPlayRegex,
                      selectedAddons: settings.streamAutoPlaySelectedAddons,
                      selectedPlugins: settings.streamAutoPlaySelectedPlugins,
                      nextEpisodeEnabled: settings.streamAutoPlayNextEpisodeEnabled,
                      nextEpisodeFallbackEnabled: settings.streamAutoPlayNextEpisodeFallbackEnabled,
                      preferBingeGroup: settings.streamAutoPlayPreferBingeGroup,
                      playingBingeGroup: playingBingeGroup)
    }

    /// `autoPickScope(settings:playingBingeGroup:)` on the settings fields it reads (the tests
    /// build scopes without a whole `PlayerSettingsUiState`).
    nonisolated static func autoPickScope(mode: StreamAutoPlayMode, source: StreamAutoPlaySource, regex: String,
                                          selectedAddons: Set<String>, selectedPlugins: Set<String>,
                                          nextEpisodeEnabled: Bool, nextEpisodeFallbackEnabled: Bool,
                                          preferBingeGroup: Bool, playingBingeGroup: String?) -> StreamAutoPickScope {
        let manualAutoSelect = mode == StreamAutoPlayMode.manual && (nextEpisodeEnabled || preferBingeGroup)
        let effectiveMode = manualAutoSelect ? StreamAutoPlayMode.firstStream : mode
        // Kotlin default arguments do not bridge to Swift, so the ranking is always explicit.
        let ranking: StreamAutoPlayRanking = (effectiveMode == StreamAutoPlayMode.firstStream && !manualAutoSelect)
            ? StreamAutoPlayPlatform.shared.firstStreamRanking
            : StreamAutoPlayRanking.listOrder
        let onlyGroup = bingeGroupOnlyManualMode(
            manualAutoSelect: manualAutoSelect,
            nextEpisodeEnabled: nextEpisodeEnabled,
            fallbackEnabled: nextEpisodeFallbackEnabled,
            preferBingeGroup: preferBingeGroup,
            playingBingeGroup: playingBingeGroup)
        return StreamAutoPickScope(
            mode: effectiveMode,
            regexPattern: manualAutoSelect ? "" : regex,
            source: manualAutoSelect ? StreamAutoPlaySource.allSources : source,
            selectedAddons: manualAutoSelect ? [] : selectedAddons,
            selectedPlugins: manualAutoSelect ? [] : selectedPlugins,
            preferredBingeGroup: preferBingeGroup ? playingBingeGroup : nil,
            preferBingeGroupInSelection: preferBingeGroup,
            bingeGroupOnly: onlyGroup,
            ranking: ranking)
    }

    /// Only the groups the shared repository marked as installed addons count as "addons" for the
    /// source scope; the rest are plugin groups. Previously every group was treated as an installed
    /// addon, so INSTALLED_ADDONS_ONLY let plugins through and ENABLED_PLUGINS_ONLY matched nothing.
    /// The set is authoritative — an EMPTY set is a valid plugin-only fan-out (Codex r1), not
    /// "unknown", so there is deliberately no all-groups fallback.
    private static func installedAddonNames(_ groups: [AddonStreamGroup], installedAddonIds: Set<String>) -> Set<String> {
        Set(groups.filter { installedAddonIds.contains($0.addonId) }.map { $0.addonName })
    }

    private func select(from groups: [AddonStreamGroup], settings: PlayerSettingsUiState, bingeGroupOnly: Bool,
                        installedAddonIds: Set<String>) -> StreamItem? {
        let streams = selectableStreams(groups, settings: settings)
        guard !streams.isEmpty else { return nil }
        let scope = Self.autoPickScope(settings: settings, playingBingeGroup: context.bingeGroup)
        if bingeGroupOnly && scope.preferredBingeGroup == nil { return nil }
        let debrid = DebridSettingsRepository.shared.snapshot()
        return StreamAutoPlaySelector.shared.selectAutoPlayStream(
            streams: streams,
            mode: scope.mode,
            regexPattern: scope.regexPattern,
            source: scope.source,
            installedAddonNames: Self.installedAddonNames(groups, installedAddonIds: installedAddonIds),
            selectedAddons: scope.selectedAddons,
            selectedPlugins: scope.selectedPlugins,
            preferredBingeGroup: scope.preferredBingeGroup,
            preferBingeGroupInSelection: scope.preferBingeGroupInSelection,
            bingeGroupOnly: bingeGroupOnly || scope.bingeGroupOnly,
            debridEnabled: debrid.canResolvePlayableLinks,
            activeResolverProviderId: { let id: String? = debrid.activeResolverProviderId; return id }(),
            ranking: scope.ranking
        )
    }

    /// W3/W4 (upstream ff7500fdd, candidate rule of 8fba6c71e): the source auto selection would
    /// pick next, leaving out the sources already tried and other copies of the torrent that
    /// failed from the same add-on: the shared `PlayerSourceFallback.nextCandidate` with Up Next's
    /// scope (`autoPickScope`; not the binge-group filename / info-hash matches, as upstream's
    /// fallback). `selectableStreams` also drops the links the walk has just remembered as failed.
    private func fallbackCandidate(after failed: StreamItem, tried: Set<String>,
                                   groups: [AddonStreamGroup], installedAddonIds: Set<String>,
                                   failedTorrent: Bool = true) -> StreamItem? {
        guard let settings else { return nil }
        let debrid = DebridSettingsRepository.shared.snapshot()
        return PlayerSourceFallback.shared.nextCandidate(
            streams: selectableStreams(groups, settings: settings),
            scope: Self.autoPickScope(settings: settings, playingBingeGroup: context.bingeGroup),
            triedKeys: tried,
            // Review r7: after a time-out the source is not a failed torrent: no copy rule for it.
            failedAddonId: failedTorrent ? failed.addonId : nil,
            failedInfoHash: failedTorrent ? { let hash: String? = failed.p2pInfoHash; return hash }() : nil,
            installedAddonNames: Self.installedAddonNames(groups, installedAddonIds: installedAddonIds),
            debridEnabled: debrid.canResolvePlayableLinks,
            activeResolverProviderId: { let id: String? = debrid.activeResolverProviderId; return id }()
        )
    }

    /// A stream's own playable link (no resolve needed), or nil.
    nonisolated static func directURL(_ stream: StreamItem) -> URL? {
        let direct: String? = stream.playableDirectUrl
        guard let direct, !direct.isEmpty else { return nil }
        return URL(string: direct)
    }

    /// W3: ends the next-episode resolve walk, if one is in flight. Its result is dropped when it
    /// lands (generation), and `resolvingNext` opens at once, so a jump's own play is not refused
    /// while the abandoned resolve is still out.
    private func endResolveWalk() {
        resolveWalkGeneration += 1
        resolvingNext = false
    }

    /// Stage review r5: stops the pick watch. The generation bump drops an emission already
    /// queued for the old watcher, so it can never reach `handleStreams` once the pick is cleared.
    private func endPickWatch() {
        if pickWatchActive || pickWatcher != nil { searchGeneration += 1 }
        pickWatcher?.cancel()
        pickWatcher = nil
        pickWatchActive = false
        pickStreamsState = nil
    }

    /// Finding 1: the pick watch ended at an exit that is not followed by `searchEnded()` (the
    /// walk's hand-off, the viewer moving on, the viewer's own source pick). `reload`: the player
    /// stays, so a held list loads now if its column is still up; the hand-off only clears the
    /// hold (the player is being replaced). Exits through `finishWithoutStream` and
    /// `tearDownSearch` release it in their own `searchEnded()`.
    private func releasePickHold(reload: Bool) {
        guard sourcesHeldForPick else { return }
        if reload {
            searchEnded()
        } else {
            sourcesHeldForPick = false
            endPickHoldBound()
            sourcesBlockedBySearch = false
            sourcesBlockedByJump = false
        }
    }

    /// Review r6 (finding 1): the list waits for the pick watch, never past the hold's bound: a
    /// task releases it then, whatever the pick watch is doing (the walk keeps the results it read;
    /// past the search deadline it waits for nothing).
    private func holdForPick() {
        sourcesHeldForPick = true
        sourcesListHold.begin(now: hooks.now(), searchDeadline: searchDeadlineAt)
        guard sourcesHoldReleaseTask == nil, let wait = sourcesListHold.secondsUntilRelease(now: hooks.now()) else { return }
        sourcesHoldReleaseTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000))
            guard let self, !Task.isCancelled else { return }
            self.sourcesHoldReleaseTask = nil
            guard self.sourcesHeldForPick else { return }
            print("[UpNext] source list hold reached its bound — loading the list")
            self.releasePickHold(reload: true)
        }
    }

    private func endPickHoldBound() {
        sourcesListHold.end()
        sourcesHoldReleaseTask?.cancel()
        sourcesHoldReleaseTask = nil
    }

    private func didSelect(_ stream: StreamItem) {
        guard selectedStream == nil, !cancelled, nextVideo != nil else { return }
        // W3a: a pick is the search's completion point; it stands only after the request check.
        guard searchResultStands() else { return }
        guard selectedStream == nil, !cancelled, let next = nextVideo else { return }
        print("[UpNext] selected — \(stream.addonName): \(stream.streamLabel)")
        selectedStream = stream
        sourceName = stream.addonName
        timeoutTask?.cancel()
        // Stage review r5: a pick that needs a resolve keeps listening to its own request, so a
        // failed resolve walks on over what arrived since; a direct pick never walks.
        if searchOwnsFlow, Self.directURL(stream) == nil {
            pickWatcher = streamsWatcher
            pickWatchActive = true
            pickStreamsState = latestStreamsState
        } else {
            streamsWatcher?.cancel()
        }
        streamsWatcher = nil
        searchOwnsFlow = false        // r2 P3: before `searchEnded()`, so its reload is not deferred
        searchEnded()

        // Manual episode jump: play as soon as a stream resolves — no countdown, no
        // Still Watching gate (the jump itself is user interaction).
        if immediatePlay {
            immediatePlay = false
            play(stream: stream, next: next, immediate: true)
            return
        }

        countdownTask = Task { [weak self] in
            for second in stride(from: 3, through: 1, by: -1) {
                guard let self, !Task.isCancelled, !self.cancelled else { return }
                self.phase = .counting(second)
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
            guard let self, !Task.isCancelled, !self.cancelled else { return }
            // The countdown finished untouched. If this would be the Nth unattended autoplay in
            // a row, ask instead of playing — a down-press (playNow) resumes and resets the run.
            if Self.consecutiveAutoPlays >= Self.stillWatchingThreshold - 1 {
                self.phase = .stillWatching
                // Review r6 (finding 1): the walk waits for the viewer here, so the pick stops
                // listening: its latest results are kept for a later Play Next, and a held list
                // loads now.
                if self.pickWatchActive {
                    self.latestStreamsState = self.pickStreamsState ?? self.latestStreamsState
                    self.endPickWatch()
                    self.releasePickHold(reload: true)
                }
                return
            }
            // Review r4 #3: counted in `play`, once its action point lets the advance through.
            self.play(stream: stream, next: next, unattended: true)
        }
    }

    private func finishWithoutStream() {
        guard selectedStream == nil, !cancelled else { return }
        // W3a: "no stream" is the search's completion point too (never a false "no add-ons").
        guard searchResultStands() else { return }
        concludeWithoutStream()
    }

    /// The "nothing found" completion (Up Next not armed): the toast, or back to the offline card.
    private func concludeWithoutStream() {
        guard selectedStream == nil, !cancelled else { return }
        endPickWatch()
        timeoutTask?.cancel()
        streamsWatcher?.cancel()
        streamsWatcher = nil
        searchOwnsFlow = false        // r2 P3: before `searchEnded()`, so its reload is not deferred
        // A search started from the offline card that found nothing while the path is still down
        // (a press offline, or a path that flapped) goes back to the offline card instead of
        // spending the threshold on a no-stream toast: a later press, or the reconnect tick, retries.
        // Not at end of file, where the post-play screen takes over after the toast.
        let backToOfflineCard = searchFromOfflineCard && !hooks.networkSatisfied() && !isAtEndOfFile
        searchFromOfflineCard = false
        if backToOfflineCard {
            print("[UpNext] no stream found while still offline — back to the offline card")
            abandonViewerChoice("no stream found (offline)", onlyUpNext: true)
            immediatePlay = false
            sourceName = nil
            phase = .offlineDeferred
            searchEnded()
            return
        }
        print("[UpNext] no stream found")
        abandonViewerChoice("no stream found", onlyUpNext: true)
        phase = .noStream
        searchEnded()
        hideTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 5_000_000_000)
            guard let self, !Task.isCancelled else { return }
            self.phase = .hidden
        }
    }

    /// Plays the auto-picked `stream` for `next`. A direct link plays at once. A debrid candidate
    /// resolves first; when the resolve fails (not cached, expired, an error or a throw), the next
    /// source auto selection would pick is tried, up to Sources to Try further ones (W4: the
    /// shared `PlayerSourceFallback.furtherSources` through `Hooks.furtherSources`; 0 with Try
    /// Another Source on Failure off; W3, upstream ff7500fdd). While it walks the card shows "Finding next episode…" with the source being
    /// tried; only a walk with nothing left ends on the "no stream" card. A failure that is the
    /// link's fault is remembered for eight hours (Q6, `Hooks.rememberFailedLink`, the first-play
    /// walk's rule: not while offline, not for a missing key or another provider's link). Only
    /// auto-picked streams come here; the in-player source list's own pick is `playSource`, which
    /// never falls back. Each further pick reads the request's LATEST results (`pickStreamsState`,
    /// stage review r5), so add-ons that answered after the first pick are in it. When nothing
    /// playable is known the walk ends at once, even with add-ons still loading: the first pick
    /// already had the search's deadlines, and the countdown and the resolves gave stragglers
    /// more time on top. `candidatePicker` is a test seam (the failed source, the tried keys, the
    /// groups the live pick would choose from); nil = `fallbackCandidate`.
    /// `unattended` (review r4 #3): the countdown ran out untouched; the run of unattended plays
    /// counts this one only once the action point lets the advance through.
    private func play(stream: StreamItem, next: MetaVideo, immediate: Bool = false, unattended: Bool = false,
                      candidatePicker: ((StreamItem, Set<String>, [AddonStreamGroup]) -> StreamItem?)? = nil) {
        // A walk in flight owns the hand-off: nothing else starts a play until it ends.
        guard !resolvingNext else { return }
        // Scope identity W3a review r3: the auto-advance acts on a row of the search, through the
        // action point (after the countdown, a Play Next press, or at once for a jump).
        guard actionStands(.search(immediate: immediate), "auto-advance") else { return }
        if let url = Self.directURL(stream) {
            // Review r4 #3 / r6 #4: an unattended advance counts only once it hands off.
            if unattended { Self.consecutiveAutoPlays += 1 }
            phase = .hidden
            supersedeSourceSwitch()
            // W4: nothing tried before it; the player's own fallback goes on from it (the key is
            // shared's, opaque here: review r1).
            let tried = PlayerSourceFallbackTried.companion.None.including(stream: stream)
            handOff(makeNextContext(stream: stream, url: url, next: next, listed: stream, sourceFallback: tried))
            return
        }

        resolvingNext = true
        resolveWalkGeneration += 1
        let generation = resolveWalkGeneration
        // Review r6 #1: the pick's ticket (the search's list at this pick, this walk's generation),
        // renewed at each further pick; every resolved result is accepted through it.
        let firstTicket = searchTicket(generation: generation)
        // Without a pick watch (a test seam, or a search that never owned the flow) the results
        // seen at selection are all the walk has.
        let selectionState = latestStreamsState
        // W4: Sources to Try (0 with Try Another Source on Failure off: one attempt, then the card).
        let maxFurther = hooks.furtherSources(settings)
        let walk = PlayerSourceFallbackWalk(first: stream, maxSources: Int32(maxFurther))
        let resolve = hooks.resolveDebrid
        let title = Self.episodeVideoId(metaId: context.parentMetaId, episode: next)
        print("[UpNext] resolving debrid stream — \(stream.addonName)")
        let resolveDeadline = hooks.resolveDeadline
        resolveTask = Task { @MainActor [weak self] in
            var ticket = firstTicket
            while true {
                let candidate = walk.candidate
                let outcome: FirstPlayAutoPlayController.ResolveOutcome
                var timedOut = false
                if let url = NextEpisodeEngine.directURL(candidate) {
                    // A further pick with its own link needs no resolve.
                    outcome = .playable(candidate, url)
                } else {
                    do {
                        // Review r6: the same deadline and the same meaning as first play's.
                        if let result = try await AutoResolveDeadline.run(seconds: resolveDeadline, {
                            try await resolve(candidate, next.season, next.episode)
                        }) {
                            outcome = FirstPlayAutoPlayController.outcome(from: result)
                        } else {
                            outcome = FirstPlayAutoPlayController.Policy.resolveTimedOut(after: resolveDeadline)
                            timedOut = true
                        }
                    } catch {
                        // As the first-play walk: a network error thrown by the resolve is not the
                        // link's fault and is not remembered.
                        let kind = PlaybackFailureClassifier.fromNSError(error, origin: .remote).kind
                        outcome = .failed(reason: "resolve threw (\(kind.rawValue)): \(error.localizedDescription)",
                                          rejectsLink: kind.remembersLink)
                    }
                }
                guard let self else { return }
                // Review r6 #1: the walk was ended while this resolved (cancel, Menu, an episode
                // jump, `stop()`, the viewer's own source pick: gone, touch nothing), the engine
                // now targets another episode (left: the card goes down), or the search's list no
                // longer stands (its outcome is carried out): nothing plays, nothing is remembered.
                guard self.acceptResolved(ticket, .advance(next: next, immediate: immediate),
                                          "next-episode resolve") else { return }
                switch outcome {
                case let .playable(resolved, url):
                    // Review r6 #4: counted now, as it hands off (never for an advance dropped later).
                    if unattended { Self.consecutiveAutoPlays += 1 }
                    self.endResolveWalk()
                    self.endPickWatch()
                    self.releasePickHold(reload: false)
                    print("[UpNext] resolved — playing next episode (\(walk.attempts) further source(s) tried)")
                    self.phase = .hidden
                    self.supersedeSourceSwitch()
                    // W4: the tried set (this source included) goes on into the player's fallback.
                    self.handOff(self.makeNextContext(stream: resolved, url: url, next: next, listed: candidate,
                                                         sourceFallback: walk.resolved()))
                    return
                case let .failed(reason, rejectsLink):
                    print("[UpNext] source failed (\(reason)) — \(candidate.addonName)")
                    if rejectsLink, self.hooks.networkSatisfied() {
                        self.hooks.rememberFailedLink(candidate, title, next.season, next.episode)
                    } else if rejectsLink {
                        print("[UpNext] failed link not remembered: offline")
                    }
                }
                // The request's latest results, read at each look: sources that arrived after the
                // pick (and, decision BC, during a wait) count.
                @MainActor func picker() -> (StreamItem, Set<String>) -> StreamItem? {
                    let latest = self.pickStreamsState ?? selectionState
                    let groups: [AddonStreamGroup] = latest?.groups ?? []
                    let installed: Set<String> = latest?.installedAddonIds ?? []
                    return { failed, tried in
                        if let candidatePicker { return candidatePicker(failed, tried, groups) }
                        return self.fallbackCandidate(after: failed, tried: tried, groups: groups, installedAddonIds: installed,
                                                      failedTorrent: !timedOut)
                    }
                }
                // Review r7: a time-out records the source as tried only (`passed`); every other
                // failure keeps today's rule (`failed`: its torrent is failed for its add-on).
                var nextSource = timedOut ? walk.passed(nextCandidate: picker()) : walk.failed(nextCandidate: picker())
                var further: StreamItem?
                // Decision BC: out of sources while the search is still open → wait for new ones up
                // to the search deadline (the shared policy decides; a viewer action ends it).
                decide: while true {
                    let step = PlayerSourceFallbackWaitPolicy.shared.decide(
                        next: nextSource, hasBudget: walk.hasBudget, searchOpen: self.searchStillOpen,
                        millisToDeadline: self.millisToSearchDeadline,
                        cancelled: generation != self.resolveWalkGeneration || self.cancelled)
                    switch step {
                    case let tryStep as PlayerSourceFallbackStepTry:
                        further = tryStep.stream
                        break decide
                    case let wait as PlayerSourceFallbackStepWait:
                        print("[UpNext] no further source yet — waiting up to \(wait.atMostMillis) ms for the search")
                        if self.phase != .searching { self.phase = .searching }
                        let landed = await self.waitForPickEmission(atMostMillis: wait.atMostMillis)
                        guard generation == self.resolveWalkGeneration else {
                            print("[UpNext] wait for sources ended by the viewer — dropped")
                            return
                        }
                        guard !self.cancelled, self.nextVideo?.id == next.id else {
                            print("[UpNext] wait for sources ended: the viewer moved on")
                            self.endResolveWalk()
                            self.endPickWatch()
                            self.selectedStream = nil
                            if !self.cancelled { self.phase = .hidden }
                            self.releasePickHold(reload: true)
                            return
                        }
                        print("[UpNext] wait for sources: \(landed ? "new results" : "no new results")")
                        nextSource = walk.moveOn(nextCandidate: picker())
                    default:
                        break decide
                    }
                }
                guard let further else {
                    let groups = (self.pickStreamsState ?? selectionState)?.groups.count ?? 0
                    print("[UpNext] no further source (\(walk.attempts)/\(maxFurther) tried, groups=\(groups))")
                    self.endResolveWalk()
                    self.endPickWatch()
                    self.selectedStream = nil          // reopen finishWithoutStream's guard
                    self.finishWithoutStream()
                    return
                }
                // Review r3: each further source is a row of the search too, through the action point
                // (a dropped one ends this walk; the outcome takes over).
                guard self.actionStands(.search(immediate: false), "auto-advance further source") else { return }
                ticket = self.searchTicket(generation: generation)
                print("[UpNext] falling back \(walk.attempts)/\(maxFurther) — \(further.addonName)")
                if self.phase != .searching { self.phase = .searching }
                self.sourceName = further.addonName
                self.selectedStream = further
            }
        }
    }

    /// Kotlin-bridged optional strings: blank counts as missing (addons send "" for no still).
    private static func nonEmpty(_ value: String?) -> String? {
        guard let value, !value.isEmpty else { return nil }
        return value
    }

    /// `listed` is the selected stream before any debrid resolve: its key is what a failure of the
    /// next episode is remembered under (`StreamPickerView` handles the `.nextEpisode` failure).
    /// `sourceFallback` (W4): what auto selection tried for the episode, handed to the player's
    /// in-place fallback (`PlaybackContext.sourceFallback`).
    private func makeNextContext(stream: StreamItem, url: URL, next: MetaVideo, listed: StreamItem,
                                 sourceFallback: PlayerSourceFallbackTried) -> PlaybackContext {
        var nextContext = PlaybackContext(
            url: url,
            title: Self.episodeTitle(next),
            contentType: context.contentType,
            parentMetaId: context.parentMetaId,
            videoId: Self.episodeVideoId(metaId: context.parentMetaId, episode: next),
            season: next.season?.value,
            episode: next.episode?.value,
            poster: context.poster,
            background: context.background,
            providerName: stream.addonName,
            providerAddonId: stream.addonId,
            streamTitle: stream.streamLabel,
            streamSubtitle: { let s: String? = stream.description_; return s }(),
            externalSubtitles: (stream.externalSubtitles).map { sub in
                SubtitleFile(url: sub.url, language: sub.language, name: { let n: String? = sub.name; return n }())
            },
            bingeGroup: { let bg: String? = stream.behaviorHints.bingeGroup; return bg }(),
            episodes: episodes,
            // The next episode's own still/overview only — never the previous episode's.
            synopsis: Self.nonEmpty(next.overview),
            episodeStill: Self.nonEmpty(next.thumbnail),
            logo: context.logo,   // BUG-184: the same series logo for the next episode
            meta: context.meta,
            fileSizeBytes: { let n: Int64? = stream.behaviorHints.videoSize?.int64Value; return n }(),
            streamFilename: { let f: String? = stream.behaviorHints.filename; return f }(),
            videoHash: { let h: String? = stream.behaviorHints.videoHash; return h }(),
            streamAudioDelayMs: { let n: Int? = stream.behaviorHints.audioDelayMs?.intValue; return n }(),
            requestHeaders: StreamModelsKt.sanitizePlaybackHeaders(
                headers: stream.behaviorHints.proxyHeaders?.request),
            launchSource: .nextEpisode,
            streamKey: listed.playbackStreamKey,
            listedStream: listed
        )
        nextContext.sourceFallback = sourceFallback
        // Review r4 #1: the list the stream was admitted from (the search's), for a later retry.
        nextContext.requestStamp = searchRequest.stamp
        return nextContext
    }

    // MARK: - Episode resolution (Swift port of mobile's PlayerNextEpisodeRules)

    static func resolveNextAiredEpisode(episodes: [MetaVideo], currentSeason: Int?, currentEpisode: Int?) -> MetaVideo? {
        guard let currentSeason, let currentEpisode else { return nil }
        let sorted = episodes
            .compactMap { video -> (MetaVideo, Int, Int)? in
                guard let s = video.season?.value, let e = video.episode?.value else { return nil }
                return (video, s, e)
            }
            .sorted { a, b in a.1 == b.1 ? a.2 < b.2 : a.1 < b.1 }

        guard let index = sorted.firstIndex(where: { $0.1 == currentSeason && $0.2 == currentEpisode }),
              index + 1 < sorted.count
        else { return nil }

        let next = sorted[index + 1].0
        let released: String? = next.released
        return hasAired(released) ? next : nil
    }

    /// Treats missing/unparseable dates as aired (mobile behavior). Delegates to the shared
    /// core/time parser so zoned timestamps compare as real instants and date-only values use
    /// UTC midnight — the old Swift port compared local calendar dates and mis-gated episodes
    /// around midnight/timezone boundaries (fixed upstream in v0.3.0; kept in sync here).
    static func hasAired(_ raw: String?) -> Bool {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        return EpisodeReleaseDateParserKt.isEpisodeReleaseAired(raw: raw, nowEpochMs: nowMs)?.boolValue ?? true
    }

    // MARK: - Formatting (matches EpisodesSection so watch-progress keys stay consistent)

    static func episodeVideoId(metaId: String, episode: MetaVideo) -> String {
        if let s = episode.season?.value, let e = episode.episode?.value {
            return "\(metaId):\(s):\(e)"
        }
        return episode.id
    }

    static func episodeTitle(_ episode: MetaVideo) -> String {
        if let s = episode.season?.value, let e = episode.episode?.value {
            return "S\(s)E\(e) \u{00B7} \(episode.title)"
        }
        return episode.title
    }
}

extension NextEpisodeEngine.TriggerSettings {
    init(settings: PlayerSettingsUiState) {
        self.init(
            percentageMode: settings.nextEpisodeThresholdMode == NextEpisodeThresholdMode.percentage,
            thresholdPercent: Double(settings.nextEpisodeThresholdPercent),
            thresholdMinutesBeforeEnd: Double(settings.nextEpisodeThresholdMinutesBeforeEnd),
            autoPlayTimeoutSeconds: Int(settings.streamAutoPlayTimeoutSeconds),
            preloadEnabled: settings.preloadNextEpisodeSources
        )
    }
}

/// Pure trigger decisions for `NextEpisodeEngine` (unit-tested in `NextEpisodeEngineTests`).
enum NextEpisodeTriggerPolicy {
    /// The up-next threshold, verbatim from the pre-FEAT-49 `onProgress`: percentage clamped to
    /// 97–100, minutes-before-end clamped to 0–3.5. A non-nil post-credits hold REPLACES the
    /// threshold, and within `endOfFileSlack` of the end counts as reached (upstream's
    /// `isEnded ||`: the position at EOF can sit a frame short of the duration).
    static func reachesThreshold(positionSec: Double, durationSec: Double,
                                 trigger: NextEpisodeEngine.TriggerSettings,
                                 holdUntilSec: Double?, endOfFileSlack: Double) -> Bool {
        if let holdUntilSec {
            // Compared in whole milliseconds, as the inline version did against the Kotlin Long.
            let holdMs = Int64((holdUntilSec * 1000).rounded())
            return Int64(positionSec * 1000) >= holdMs || positionSec >= durationSec - endOfFileSlack
        }
        if trigger.percentageMode {
            let percent = min(max(trigger.thresholdPercent, 97), 100)
            return positionSec / durationSec >= percent / 100.0
        }
        let minutes = min(max(trigger.thresholdMinutesBeforeEnd, 0), 3.5)
        return (durationSec - positionSec) <= minutes * 60.0
    }

    /// How far ahead of the threshold the preload fires: one auto-play timeout window (upstream),
    /// floored at 30 s. tvOS has no timeout row, so this is 30 s in practice.
    static func preloadLeadSeconds(timeoutSeconds: Int) -> Double {
        max(Double(timeoutSeconds), 30)
    }

    /// #2150 rider: re-arm once, at end of file, after a Menu dismissal.
    static func shouldRearmAfterDismiss(positionSec: Double, durationSec: Double,
                                        dismissedByUser: Bool, alreadyRearmed: Bool,
                                        endOfFileSlack: Double) -> Bool {
        guard dismissedByUser, !alreadyRearmed, durationSec > 0 else { return false }
        return positionSec >= durationSec - endOfFileSlack
    }
}

/// Review r6 (finding 1): how long the in-player Sources list may wait for a pick watch. Pure: the
/// engine passes the clock. The bound is the episode search's deadline (past it the walk waits for
/// nothing new), or `boundSeconds` when no deadline is known, so no exit can leave it busy forever.
nonisolated struct SourcesListHold: Equatable {
    static let boundSeconds: TimeInterval = 30
    private(set) var releaseAt: TimeInterval?

    var isHeld: Bool { releaseAt != nil }

    static func releaseTime(now: TimeInterval, searchDeadline: TimeInterval?) -> TimeInterval {
        searchDeadline.map { max($0, now) } ?? now + boundSeconds
    }

    /// The hold begins (a second call keeps the first bound).
    mutating func begin(now: TimeInterval, searchDeadline: TimeInterval?) {
        guard releaseAt == nil else { return }
        releaseAt = Self.releaseTime(now: now, searchDeadline: searchDeadline)
    }

    mutating func end() { releaseAt = nil }

    /// Whether a list asked for at `now` waits: only for an active pick watch, and only before the
    /// bound (the running hold's, or the one a hold starting now would get).
    func holds(pickWatchActive: Bool, now: TimeInterval, searchDeadline: TimeInterval?) -> Bool {
        guard pickWatchActive else { return false }
        return now < (releaseAt ?? Self.releaseTime(now: now, searchDeadline: searchDeadline))
    }

    func secondsUntilRelease(now: TimeInterval) -> TimeInterval? {
        releaseAt.map { max(0, $0 - now) }
    }
}

/// Review r6: an automatic resolve raced against its deadline. Returns nil when the deadline
/// passes first (the resolve's late answer is dropped); a throw passes through.
@MainActor
enum AutoResolveDeadline {
    private final class Once { var done = false }

    static func run<T>(seconds: TimeInterval, _ operation: @escaping @MainActor () async throws -> T) async throws -> T? {
        let once = Once()
        return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<T?, Error>) in
            Task { @MainActor in
                do {
                    let value = try await operation()
                    guard !once.done else { return }
                    once.done = true
                    continuation.resume(returning: value)
                } catch {
                    guard !once.done else { return }
                    once.done = true
                    continuation.resume(throwing: error)
                }
            }
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: UInt64(max(seconds, 0) * 1_000_000_000))
                guard !once.done else { return }
                once.done = true
                continuation.resume(returning: nil)
            }
        }
    }
}
