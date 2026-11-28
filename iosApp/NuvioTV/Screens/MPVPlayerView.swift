import AVFAudio
import AVFoundation
import AVKit
import Combine
import CoreMedia
import SwiftUI
import UIKit
import Libmpv
import SharedCore

// Playback models (PlaybackContext, PlayerTuning, PlayerTrack, SkipSegment/SkipPrompt,
// StreamInfoSnapshot, SubtitleFile) now live in PlaybackModels.swift so every engine shares them.

/// spec-mpv-return §3.6: set on the old queue when `mpv_terminate_destroy` returned.
final class MPVDestroyFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    func set() { lock.lock(); value = true; lock.unlock() }
    var isSet: Bool { lock.lock(); defer { lock.unlock() }; return value }
}

/// CAMetalLayer subclass that ignores degenerate drawable sizes (mirrors the iOS player's MetalLayer).
final class TVMetalLayer: CAMetalLayer {
    override var drawableSize: CGSize {
        get { super.drawableSize }
        set {
            if Int(newValue.width) > 1 && Int(newValue.height) > 1 {
                super.drawableSize = newValue
            }
        }
    }
}

/// Observable playback state the SwiftUI controls overlay binds to. The player controller polls libmpv
/// (~2x/sec) and pushes updates here on the main thread.
@MainActor
final class MPVPlaybackState: ObservableObject {
    @Published var positionSec: Double = 0
    @Published var durationSec: Double = 0
    @Published var isPaused: Bool = false
    @Published var isBuffering: Bool = true
    /// The transport bar is up. Every hidden-to-shown edge bumps `controlsSession` and resets the
    /// bar's per-raise state (focus on the track, right label back to remaining time).
    @Published var controlsVisible: Bool = false {
        didSet {
            if controlsVisible && !oldValue {
                controlsSession &+= 1
                transport.focusedPill = nil
                transport.focusedInfoPill = nil
                transport.showsEndTime = false
            }
        }
    }
    @Published private(set) var controlsSession = 0

    @Published var audioTracks: [PlayerTrack] = []
    @Published var subtitleTracks: [PlayerTrack] = []
    /// Sync Line (P5 B19): mpv's own `external-filename` for the selected subtitle track (an http(s)
    /// URL or a local temp path); nil when subtitles are Off or the selected track is embedded.
    @Published var selectedExternalSubtitleSource: String?
    /// Playback position in ms for Sync Line, read when the row is pressed.
    var captureSyncPositionMs: (() -> Int64)?
    var syncLineStripSdh: (() -> Bool)?
    /// Insights (2026-11-01): a popover or a content shelf is open (`transport.openPopover` /
    /// `openInfoPill`). Kept published under its old name: the up-next engine (FEAT-49 source list)
    /// and the panel adapter (chapter rows) watch its edges.
    @Published var panelOpen: Bool = false
    /// The panel model the popovers and shelves draw (weak: the screen owns it). The controller
    /// reads the Cast actor view from it for Menu.
    weak var panelModel: PlayerTopPanelModel?
    /// Menu inside a focused popover or shelf (SwiftUI `onExitCommand`), resolved by the controller.
    var overlayMenu: (() -> Void)?
    /// Closes the open popover or shelf (an episode jump, a source switch, a chapter seek, Play Now).
    var closeOverlay: (() -> Void)?
    /// Asks the focus engine into the open popover or shelf (the overlay calls it once it is drawn).
    var requestOverlayFocus: (() -> Void)?
    /// Play/Pause with the focus inside a popover or shelf (the controller is not in that chain).
    var togglePause: (() -> Void)?
    /// Addon subtitle fetch in flight — the picker shows "Searching…" instead of hiding the row.
    @Published var subtitleSearchInFlight: Bool = false

    /// Active skip prompt ("Skip Intro"/"Skip Outro") when playback is inside a known segment.
    @Published var skipPrompt: SkipPrompt?
    /// The fetched skip intervals (post-credits included) — the screen hands them to the up-next
    /// engine for its post-credits hold. Read on position ticks, so not published.
    var skipIntervals: [SkipInterval] = []

    /// Playback-settings panel state (speed, subtitle/audio delay, diagnostics).
    @Published var playbackSpeed: Double = 1.0
    @Published var subtitleDelaySec: Double = 0
    @Published var audioDelaySec: Double = 0
    @Published var showStreamInfo: Bool = false
    @Published var streamInfo: StreamInfoSnapshot?
    /// Player badges (upstream 344117e73): the playing media's facts from the track-list walk,
    /// refreshed when the audio track or the decoded video params change. nil until the first walk.
    @Published var badgeFacts: PlayerBadgeFacts?
    /// "Show Badges in Player", fed by the panel adapter's settings watcher. The controller does the
    /// badge reads only while it is on (`onBadgesInPlayerChange`).
    var badgesInPlayer = false {
        didSet { if badgesInPlayer != oldValue { onBadgesInPlayerChange?(badgesInPlayer) } }
    }
    var onBadgesInPlayerChange: ((Bool) -> Void)?
    /// Engine routing decision from `PlayerEngineRouter`, shown as the Stream Info "Engine" row.
    /// Diagnostic only in Phase 1 — playback still runs through libmpv regardless.
    @Published var routingNote: String = ""
    /// Which engine drives this state (set once by `MPVPlayerScreen`): the Audio tab's Atmos note and
    /// anything else engine-specific reads it here.
    var engine: PlaybackEngine = .mpv

    /// True once playback hit end-of-file (keep-open holds the last frame; drives the post-play cover).
    @Published var isEnded: Bool = false
    /// A swipe scrub is on screen (its preview card): the chips move above it.
    @Published var scrubCardUp = false
    /// P4 B24: the startup stage the loading screen shows (`MPVStartupStageReducer`), and whether
    /// playback has started. Mid-play rebuffers after the start keep the small spinner.
    @Published var startupStage: PlayerLoadingStage = .connecting
    @Published var playbackStarted = false
    /// BUG-170: the start is held paused for the TV's display-mode switch. The paused first frame
    /// already counts as "started", so the loading screen also stays up while this is true.
    @Published var displayModeHolding = false
    /// spec-mpv-return §3.5: a return start's landing is not complete yet: the loading screen stays.
    @Published var returnLandingPending = false
    /// Info tab "Seek Previews" row: frames · store MB (· process RSS in debug builds); empty until
    /// a harvest lands, or the reason the harvest is off on this device.
    @Published var previewStoreSummary: String = ""

    /// The transport bar's published state (preview playhead, mode, buffered ranges, skip spans).
    let transport = TransportBarModel()
    #if DEBUG
    let seekProbe = SeekProbe()
    #endif

    /// Wired by the controller so the SwiftUI track picker can drive libmpv.
    var selectAudio: ((Int) -> Void)?
    var selectSubtitle: ((Int) -> Void)?
    var setSpeed: ((Double) -> Void)?
    var setSubtitleDelay: ((Double) -> Void)?
    var setAudioDelay: ((Double) -> Void)?
    /// P5 B20: mpv audio effects (Boost + Audio Mode), shown in the panel's Audio tab.
    @Published var audioEffects = PlayerAudioEffectsState(boostDb: 0, mode: .off)
    var setAudioBoost: ((Int) -> Void)?
    var setAudioMode: ((PlayerAudioMode) -> Void)?
    /// P5 B23: "Remember Speed for This Show" (series only). `rememberSpeedAvailable` is set once
    /// the file has loaded, before the panel can open.
    @Published var rememberSpeed = false
    @Published var rememberSpeedAvailable = false
    /// P5 N1: Reset on the Audio Delay row (returns to the stream hint when one is active).
    var resetAudioDelay: (() -> Void)?
    var setRememberSpeed: ((Bool) -> Void)?
    /// P5 N1: the Audio Delay row's limit in seconds: 60 while a stream delay hint is active, else 10.
    @Published var audioDelayLimitSec: Double = 10
    var replay: (() -> Void)?
    var reclaimFocus: (() -> Void)?
    /// Seek to a chapter start (the Chapters tab), absolute seconds.
    var seekToChapter: ((Double) -> Void)?

    /// Wired by `NextEpisodeEngine`: down-press plays the ready next episode (returns true when
    /// consumed, so the skip pill doesn't also fire); backward seek cancels the countdown.
    var upNextPlayNow: (() -> Bool)?
    var upNextCancel: (() -> Void)?
    /// Menu while the up-next chip is visible dismisses the chip instead of exiting the player;
    /// returns true when it consumed the press. The next Menu exits as before (upstream 4026ec92).
    var upNextDismiss: (() -> Bool)?
    /// Whether the up-next chip is showing (Menu precedence reads it before dismissing).
    var upNextVisible: (() -> Bool)?
    /// Main thread. Set when a context swap (next episode, stream switch) is underway, so the
    /// outgoing controller never reports a failover for a player the viewer already left.
    var playbackFailoverSuppressed = false

    let title: String
    init(title: String) { self.title = title }

    var fraction: Double {
        durationSec > 0 ? min(max(positionSec / durationSec, 0), 1) : 0
    }
    var hasTracks: Bool { !audioTracks.isEmpty || !subtitleTracks.isEmpty }
}

/// libmpv-backed player for tvOS. Siri-remote transport: select/play-pause toggles, left/right seek
/// ±10s, down (or a down swipe) raises the bar with the text pill row focused, Menu exits. Publishes position/duration/paused/buffering and
/// track lists to `state`, and records watch progress (resume position) via `WatchProgressRepository`.
final class MPVTVPlayerViewController: UIViewController {

    private var metalLayer = TVMetalLayer()
    private var mpv: OpaquePointer?
    /// The wakeup callback's context (see `MPVWakeupRelay`). Set in `setupMpv`, never touched in
    /// `deinit`, and kept until the controller goes, which is after `destroyPlayer` unset the callback.
    private var wakeupRelay: MPVWakeupRelay?
    private var lastDrawableSize: CGSize = .zero
    private let eventQueue = DispatchQueue(label: "mpv-events", qos: .userInitiated)
    private let context: PlaybackContext
    private let state: MPVPlaybackState
    private var didLoad = false
    private var pollTimer: Timer?
    private var lastSaveUptime: TimeInterval = 0
    private var pendingResumeSec: Double?
    /// True once the resume seek has been issued (see `applyPendingResume`).
    private(set) var didResumeSeek = false
    /// P4 B24 (main thread): the startup stages behind the loading screen, and the uptime the
    /// `[Loading]` lines count from.
    private var startupStages = MPVStartupStageReducer()
    private let loadingStartUptime = ProcessInfo.processInfo.systemUptime
    /// Percentage-only entry (Simkl/Trakt rows: no stored position/duration). Resolved against
    /// mpv's real duration at file-load in `applyPendingResume`; never the show runtime.
    private var pendingResumeEntry: WatchProgressEntry?
    /// The Siri-remote transport (presses, hold/step/scan, swipe scrub, preview, commit, Menu, bar
    /// hide; `PlayerTransportInput`). Made in `viewDidLoad`; this controller is its engine and host.
    private var transportInput: PlayerTransportInput!
    private var scanWasMuted: Bool?                     // `eventQueue` only: mute before the scan
    /// `eventQueue` only: the keyframes generation whose SEEK the exact stage waits for, and what
    /// runs (on main) once it starts (`whenSeekStarted`).
    private var exactAwaitsSeekStart: (generation: Int, body: () -> Void)?
    private var bufferedReadPending = false
    /// BUG-180: uptime of the last Stream Info rebuild (`refreshState` throttles it).
    private var lastStreamInfoRefresh: TimeInterval = 0
    private static let streamInfoRefreshSec: TimeInterval = 2
    /// Where the scrub card's frames come from (the seek-preview store); nil = time only.
    var seekPreviewSource: SeekPreviewSource?
    // Seek preview harvest (P2-B): frames from the playing decode, one per ~10 s of playback.
    /// Held strongly here; created in `viewDidLoad`, replaced on a live reconnect (review r2-3),
    /// released in `destroyPlayer`.
    private var previewStore: SeekPreviewStore?
    /// The store's stream key, kept for a reconnect's fresh store.
    private var previewStoreKey = ""
    /// Main only. Everything that belongs to one preview timeline (review r3 P2 #2): the source
    /// generation, what the store can fill (GitHub #33: one decision for the harvest, the decoder
    /// and the card; harvest-only after a live reconnect, review r4 #1), the harvest scheduler
    /// (interval from `debug.harvestIntervalSec`, read in `viewDidLoad`), the decode scheduler
    /// (disabled unless the mode is `decode`), what the thumbnailer's open learned, and the
    /// playback's byte accounting. Moved to a new timeline only by `beginPreviewTimeline`.
    private var previewTimeline = SeekPreviewTimeline(capability: .none, thumbs: ThumbScheduler(enabled: false),
                                                      harvest: HarvestScheduler(intervalSec: 10))
    /// `eventQueue` only: nil = untried; false = this mpv rejected the format argument, call
    /// `screenshot-raw video` without it from now on.
    private var harvestFormatArgWorks: Bool?
    /// DEBUG `-debug.harvestSynthetic YES`: harvest a generated grey frame instead of calling
    /// `screenshot-raw` (the simulator cannot screenshot, see `viewDidLoad`). Set once in
    /// `viewDidLoad`, read on `eventQueue`.
    private var harvestSynthetic = false
    #if DEBUG
    /// DEBUG `-debug.harvestSyntheticSize WxH` (P3-F9 §4): the synthetic frame's size, so the
    /// Swift half can be measured at a real frame size (default 640 × 360).
    private var harvestSyntheticSize = (width: 640, height: 360)
    #endif
    /// P3-F9: Developer › Harvest Screenshot Path (`HarvestScreenshotPath`), read once in
    /// `viewDidLoad` in every build; on = `screenshot-sw` for SDR frames (off by default, P4-F3).
    private var harvestScreenshotSW = false
    /// `eventQueue` only: the `screenshot-sw` path last chosen (nil = none yet this file).
    private var harvestScreenshotSWApplied: Bool?
    /// `eventQueue` only (P4-F3): the software path returned no frame for this file, so the
    /// harvest stays on the renderer path until the controller goes (one `loadfile` per controller).
    private var harvestSoftwareFailed = false
    /// `eventQueue` only: `[MPVStats] vo=` printed for this file.
    private var statsVOLogged = false
    /// Crash guard around `screenshot-raw` (review r1 P2 #3); `eventQueue` arms and clears it.
    private let harvestSentinel = HarvestCrashSentinel(store: UserDefaults.standard)
    /// `eventQueue` only: the first real capture of this file flushes the armed flag to disk.
    private var harvestSentinelFlushed = false
    /// The crash guard turned the harvest off for this playback (the Info row says so).
    private var harvestCrashOff = false
    // Seek preview decode (P3): the keyframe thumbnailer fills unwatched ground (mode `decode`).
    /// Settings › Player › Seek Preview Pictures, read once in `viewDidLoad`.
    private var seekPreviewMode: SeekPreviewMode = .harvest
    /// Main only; created lazily (`shouldOpen`), closed in `destroyPlayer` or when it stops.
    private var thumbnailer: KeyframeThumbnailer?
    private var thumbOpened = false
    /// The last snapshot of the installed store (critique C1): what the scheduler reads, never the
    /// actor itself. Written only through `installPreviewStore` and `applyStoreSnapshot(_:from:)`
    /// (review r2 P3: a snapshot from any other store is dropped).
    private var storeMirror = SeekPreviewStoreMirror()
    private var thumbLastDecodeMs: Double?
    /// Cache health for the pre-warm (critique C2), from the 2 s `eventQueue` read; main only.
    private var cacheHealthSec: Double = 0
    private var cacheHealthFill: Double = 0
    private var cacheHealthEofCached = false
    private var cacheTrend = ThumbCacheTrend()
    private var cacheHealthReadPending = false
    private var lastCacheHealthRead: TimeInterval = 0
    /// What `setupMpv` applied as `demuxer-max-bytes` (150 MiB when Streaming Buffer is unset).
    private var demuxerMaxBytes: Int64 = 150 * 1024 * 1024
    private var thumbScrubWork: DispatchWorkItem?       // 50 ms: a pending scrub miss becomes due
    private var thumbReleaseWork: DispatchWorkItem?     // frees the decoder 2 s after a scrub job
    #if DEBUG
    private var loggedThumbStop = false
    #endif
    /// Clears the aspect flash 2 s after the last Aspect pill press.
    private var aspectFlashWork: DispatchWorkItem?
    /// Main: the chapter list as read at FILE_LOADED, before the end trim, and the duration the
    /// published list was last trimmed for (review r2 P3 #5).
    private var rawChapters: [TransportChapter] = []
    private var chaptersTrimDuration: Double = -1
    /// How long the aspect flash stays up; DEBUG `-debug.aspectFlashSec` lengthens it for the UI
    /// leg, so a slow simulator press cannot clear a flash mid-cycle (review r2 P3 #3).
    private var aspectFlashSec: TimeInterval = 2
    /// The resize mode the profile holds and the session-start value Stretch puts back (reset at
    /// FILE_LOADED, then moved by each write and by the settings watcher), and whether the pill
    /// moved since the last write (review r1 P2 #1, r2 P2 #1).
    private var aspectWriteback = AspectWriteback(start: .fit) {
        didSet {
            #if DEBUG
            state.transport.debugAspectStored = aspectWriteback.stored
            #endif
        }
    }
    private var aspectPillDirty = false
    // `eventQueue` only: the one-shot DEBUG cache-state logs.
    private var cacheStateLogCount = 0
    private var subtitleWatcher: FlowWatcher?
    private var subtitleLoadingWatcher: FlowWatcher?
    private var playerSettingsWatcher: FlowWatcher?
    private var playerSettings: PlayerSettingsUiState?
    private var didAutoSelectTracks = false
    /// Preferred audio-language targets in priority order, resolved once in `setupMpv()` (before
    /// `mpv_initialize`) so mpv's own first `aid=auto` resolution already honors them.
    private var preferredAudioLanguages: [String] = []
    /// True once `alang` reached mpv — as an option pre-init, or via the property re-apply.
    private var didApplyAlang = false
    /// Set by an explicit pick in selectAudio(_:); no automatic path may override it afterwards.
    /// Insurance, not a live race: there is exactly one `loadfile` per controller (SwiftUI rebuilds
    /// the player per episode via `.id(ctx.id)`), so a user pick can only ever follow the automatic
    /// selection, never race it. The flag keeps that true if the controller is ever reused.
    private var didUserSelectAudio = false
    /// The subtitle half of the auto selection is decided (it can wait for side-loads, see
    /// `MPVSubtitleAutoSelectGate`); main only.
    private var didAutoSelectSubtitles = false
    /// A forced-only plan already turned subtitles off while side-loads run; main only.
    private var didApplyAutoSubtitleOff = false
    /// Set by an explicit pick in selectSubtitle(_:); the waiting auto selection stops. Main only.
    private var didUserSelectSubtitle = false
    /// Side-load batches handed to `eventQueue` (or downloading on the credential path) that have
    /// not reached its queue yet. A walk captured before they arrive must not read "nothing left to
    /// load" (review r1 P3-2). Main only.
    private var subtitleHandoffsInFlight = 0
    private var addedSubtitleUrls = Set<String>()
    /// `eventQueue` only: subtitle side-loads, one async `sub-add` at a time (the queue stall,
    /// Batch E device pass 2026-10-18; see `MPVSubtitleSideLoadQueue`).
    private var subtitleSideLoads = MPVSubtitleSideLoadQueue()
    /// `eventQueue` only: the log ring's subtitle attribution window is open for the load in flight.
    private var subtitleLoadWindowOpen = false
    private var fileLoaded = false
    /// Main only. Live detection (`LivePlaybackPolicy`, NuvioTV b4e47d6d6/583eae818): `seekable`
    /// false once loaded, or (a live HLS stream mpv seeks inside its cache) a duration that keeps
    /// growing with the clock. Fed once per `refreshState` tick, readings before FILE_LOADED
    /// skipped. A live stream, or one whose growth is still undecided (`holdsLiveProgress`), closes
    /// its tracker sessions at 0 %; an HLS / DASH stream's resume saves also wait for it to settle
    /// (`holdsLiveResume`), and what a save overwrote anyway is put back when it turns live
    /// (`undoSessionResumeSaves`).
    private var reportsLive = false
    private var durationGrowth = LivePlaybackPolicy.DurationGrowth()
    private var isLiveStream: Bool { LivePlaybackPolicy.isLive(reportsLive: reportsLive, growth: durationGrowth) }
    private var holdsLiveProgress: Bool { LivePlaybackPolicy.holdsProgress(reportsLive: reportsLive, growth: durationGrowth) }
    private var holdsLiveResume: Bool {
        LivePlaybackPolicy.holdsResume(reportsLive: reportsLive, growth: durationGrowth,
                                       settleHold: LivePlaybackPolicy.needsSettleHold(fileFormat: cachedProps().fileFormat,
                                                                                      url: context.url))
    }
    private var savedResumeThisSession = false
    /// The local entries for this video (every parent id) when this session first saved.
    private var resumeEntriesBeforeSession: [WatchProgressEntry] = []
    /// P5 N1: main only. The audio delay's saved / stream-hint / session parts for this file.
    private var audioDelayParts = AudioDelayParts(savedMs: 0, streamMs: nil, sessionAdjustMs: 0)
    /// P5 B20: `eventQueue` only. The `af` value last handed to mpv ("" = none).
    private var lastAppliedAf = ""
    /// Trakt scrobbling (no-ops while Trakt is disconnected — the shared repo checks auth).
    private var traktScrobbleItem: TraktScrobbleItem?
    private var traktScrobbleRequested = false
    /// Set once the player is going away. `buildItem` completes asynchronously — if the user backs
    /// out before it returns, the late completion must not start a scrobble that nothing will ever
    /// stop (ME-004).
    private var traktSessionClosed = false
    /// Simkl/MDBList (every connected tracker except Trakt) — same start-once/stop-once lifecycle.
    /// Code r4-2: bound to the creation owner, so a stop deferred behind an in-flight start (also one the
    /// tracker chain keeps alive after this controller went) is refused after an identity change.
    private lazy var trackerScrobble = TrackerScrobbleSession(context: context, owner: creationOwner)
    /// Code r6-3: the Trakt start / stop pair, ordered like the other trackers and bound to the owner.
    private lazy var traktOrder = TraktScrobbleOrder(owner: creationOwner)
    /// Main: the provider fetch and the chapter-derived intervals, re-merged into `skipPlanner`,
    /// the bar spans and the up-next hold whenever either changes (`applyMergedSkipIntervals`).
    private var skipSources = SkipIntervalSources()
    /// Main: chapters + duration → chapter-derived skip intervals (`ChapterSkipFeed`).
    private var chapterSkipFeed = ChapterSkipFeed()
    /// Skip chip + auto-skip policy shared with the native engine (`SkipSegmentPlanner`).
    private var skipPlanner: SkipSegmentPlanner = {
        var planner = SkipSegmentPlanner()
        planner.autoHidesChip = true   // mpv can bring the chip back on a press (P1 §6)
        return planner
    }()
    /// Main thread: bumped for every seek the app issues (`issueSeek`); a completion is only
    /// reported to `skipPlanner` for the latest one.
    private(set) var seekGeneration = 0
    // Engine-confirmed seek completion — `eventQueue` only (see `issueSeek` / `drainEvents`).
    /// Issued to mpv, but mpv has not reported starting it yet (MPV_EVENT_SEEK).
    private var awaitingSeekStartGeneration: Int?
    /// mpv reported starting this seek; the next MPV_EVENT_PLAYBACK_RESTART confirms it. A restart
    /// without one (start of playback, track switch) is not a seek completion.
    private var startedSeekGeneration: Int?
    /// Last raw eof-reached value (edge detection for the post-play cover).
    private var lastEofFlag = false
    /// GitHub #26: the cap on live reconnects (`reconnectLiveStreamIfNeeded`). Main only.
    private var liveReconnects = LiveReconnectPolicy()
    /// A live reconnect's `loadfile` is out and its FILE_LOADED has not come back. That load is a
    /// reopen of a stream that already played: it skips the placeholder-clip check and the resume
    /// seek, and side-loads the subtitle tracks again (`loadfile replace` drops them). Main only.
    private var liveReconnectLoading = false

    // MARK: Event-driven property cache
    //
    // The main thread must NEVER call mpv_get_property: synchronous reads contend on the core
    // lock, which is busiest during the first minute of playback (demuxer cache fill, decoder
    // spin-up) — that contention was the beta-reported "player laggy at first" / "swipe-up menu
    // slow to appear" (tracker BUG-2/BUG-3). Values arrive as MPV_EVENT_PROPERTY_CHANGE payloads
    // on `eventQueue` and land in this lock-guarded snapshot; the UI timer only reads the cache.
    private struct PropSnapshot {
        var position: Double = 0
        var duration: Double = 0
        var paused = false
        var coreIdle = false
        var cacheWait = false
        var eof = false
        var videoW: Int64 = 0
        var videoH: Int64 = 0
        /// `cache-buffering-state` (0–100; −1 = not reported yet). B24's "Buffering N %".
        var cacheBufferingPct: Int64 = -1
        /// `seekable` (nil = not reported yet). False once loaded = live (`LivePlaybackPolicy`).
        var seekable: Bool?
        /// `file-format` (nil = not reported yet): HLS / DASH get the resume settle hold.
        var fileFormat: String?
    }
    private let propLock = NSLock()
    private var propSnapshot = PropSnapshot()
    /// Coalesces track-list refresh requests (many property events can arrive in a burst).
    private var trackRefreshPending = false
    /// Player badges: the selected video entry's facts and every audio entry's facts (by mpv id)
    /// from the last walk, so an `aid` change re-publishes without a second walk. `eventQueue` only.
    private var badgeVideoFacts: PlayerBadgeFacts?
    private var badgeAudioFacts: [Int: PlayerBadgeFacts] = [:]
    /// `eventQueue` copy of `MPVPlaybackState.badgesInPlayer`: off (the default) skips every badge read.
    private var badgesInPlayer = false
    #if DEBUG
    /// Elapsed playback time of the last `[Mem]` line (−1 = none yet); see `logStartupStatsIfNeeded`.
    private var lastMemLogElapsed: Double = -1
    #endif
    /// Uptime when FILE_LOADED fired — drives the first-90s `[MPVStats]` diagnostics.
    private var fileLoadedUptime: TimeInterval = 0
    /// Times playback entered paused-for-cache (buffering underruns), for diagnostics.
    private var cacheWaitCount = 0

    /// Observation ids for mpv_observe_property (arrive back as `reply_userdata`).
    private enum ObservedProp: UInt64 {
        case timePos = 1, duration, pause, coreIdle, pausedForCache, eofReached, trackCount
        case videoW, videoH, aid, cacheBuffering, seekable, fileFormat
    }

    private func cachedProps() -> PropSnapshot {
        propLock.lock(); defer { propLock.unlock() }
        return propSnapshot
    }

    private func updateProps(_ mutate: (inout PropSnapshot) -> Void) {
        propLock.lock(); defer { propLock.unlock() }
        mutate(&propSnapshot)
    }

    /// Called when the user presses Menu, so the SwiftUI cover can dismiss.
    var onExit: (() -> Void)?

    // MARK: Failover hooks (set by the host, `PlayerScreen`; all unset = today's behaviour)
    /// Fired on the main thread, at most once per player, when this engine cannot give the viewer
    /// playback: an mpv load/decode error, nothing loaded within the start budget, a placeholder
    /// clip on an auto flow, or a stream that ended long before its declared duration. Never fired
    /// after the viewer exited or a context swap began.
    var onPlaybackFailed: ((PlaybackFailure) -> Void)?
    /// Fired once, on the main thread, when `secondsPlayed` first reaches 300 — the stream has
    /// proven itself and the host can stop treating it as a failover candidate.
    var onPlaybackHealthy: ((Double) -> Void)?
    /// The native engine already failed before start, so this attempt gets the shortened budget.
    var startWatchdogShortened = false
    /// W4: the auto-picked context's start-up limit; one above the watchdog's budget extends it
    /// (`MPVStartWatchdog.limitSeconds(shortened:startupLimitSec:)`). nil for every other start.
    var startupLimitSec: Double?
    /// Seconds the engine before this one (native today) played before it fell back to this player
    /// (added to `secondsPlayed`).
    var secondsPlayedBeforeFallback: Double = 0
    /// B10 (BUG-166): the router sent a Dolby Vision profile 5 stream here, so `setupMpv` uses
    /// `gpu-next` whatever Enhanced Video Renderer says. Set by the representable right after init,
    /// before `viewDidLoad` runs `setupMpv`.
    var forcesGpuNext = false
    /// Aether W3-C: where the engine that fell back to this one was (`PlaybackHandoff.positionSec`).
    /// When > 0 it wins over the failure-alert retry position and the saved progress
    /// (`computeResumePosition`). nil / 0 for every other start.
    var handoffPositionSec: Double?

    // MARK: Return from background (spec-mpv-return-2026-11-22)
    /// The payload this controller starts from (a return, or a native / Aether transfer during one).
    /// Set by the representable before `viewDidLoad`; nil for every other start.
    var returnHandoff: PlayerReturnHandoff?
    /// `PlayerScreen`'s display-criteria lease and this controller's token in it (its mpv generation).
    var displayLease: DisplayCriteriaLease?
    var leaseToken = 0
    /// The host replaces this controller with a fresh one from the payload. The host validates the
    /// payload, calls `prepare` (this controller's `prepareForReplacement`) before it takes the lease,
    /// and answers whether it accepted. Nil: no replacement (today's behaviour).
    var onReturnReplace: ((PlayerReturnHandoff, _ prepare: () -> Void) -> Bool)?
    private lazy var ownLease = DisplayCriteriaLease()
    /// `PlayerScreen`'s tracker chain (code r3-3): a replaced controller's stops settle before the fresh
    /// one's starts. nil = a private one (no replacement possible).
    var trackerChain: TrackerReturnChain?
    private lazy var ownChain = TrackerReturnChain()
    private var chain: TrackerReturnChain { trackerChain ?? ownChain }
    /// Held from `prepareForReplacement` until this controller's teardown stops are registered.
    private var releaseTeardownHold: (@MainActor () -> Void)?
    /// `PlayerScreen`'s owner for a return-start failure when the host has no failure callback (r3-2).
    var onReturnFailed: ((PlaybackFailure) -> Void)?
    /// Code r4-3: `PlayerScreen`'s last accepted return generation; this controller's parks continue from it.
    var returnGenerationBase = 0
    /// code r3-1: on `gpu-next` a paused return loads playing and muted; the pause lands at the first frame.
    private var pauseAfterFirstFramePending = false
    private var lease: DisplayCriteriaLease { displayLease ?? ownLease }
    /// The identity at `init`; the creation owner is the payload's when there is one.
    private let initOwner: PlaybackIdentity
    private var creationOwner: PlaybackIdentity { returnHandoff?.owner ?? initOwner }
    /// Parked flag and park generation, read by `eventQueue` blocks (`MPVCommandGate`).
    private let parkBox = MPVParkBox()
    private var returnObservers: [NSObjectProtocol] = []
    /// What the controller held at the last park; nil when not parked (or after the decision).
    private var returnSnapshot: MPVReturnSnapshot?
    /// The held position at park (the snapshot's position, or the clock for a normal / live start).
    private var parkedPositionSec: Double = 0
    /// Video was turned off at park (`vid=no`): a kept controller turns it back on.
    private var parkedVideoOff = false
    private var returnDeferred = false
    /// The viewer is leaving this player (`viewWillDisappear` with `isLeavingPlayer`).
    private var isLeaving = false
    /// One flush and stop per tracking session; replaced and discard dispositions (§3.6).
    private var teardownStop = MPVTeardownStop()
    /// Main: the play/pause the viewer last asked for. The display-mode release and the live reconnect
    /// apply `pause = !desiredPlaying` (§3.3, §3.7); `togglePause`, `replay` and the start option write it.
    private var desiredPlaying = true
    /// Main: the resume target this start will seek to (or did, before it landed).
    private var resumeTargetSec: Double?
    /// Main: every app seek's outcome around a return (code review W7 r1): the newest targeted seek in
    /// flight (the park's held target), the start's resume, and the fresh start's landing check (§3.5).
    private var returnSeeks = MPVReturnSeeks()
    /// A return start has not settled yet: its failure is a return failure (§3.7).
    private var returnStartPending = false
    /// The pending restorations of the viewer's picks (§3.3).
    private var pendingAudioPick: PlayerReturnHandoff.AudioPick = .auto
    private var pendingEmbeddedSubtitle: PlayerReturnHandoff.SubtitlePick = .auto
    private var pendingSubtitlePick: MPVPendingSubtitlePick?
    /// Main: side-load sources that are not the add-on's own URL (credential path) → that URL.
    private var sideLoadOriginalBySource: [String: String] = [:]
    /// Main: the last walk's tracks by meaning and each external subtitle's source: what a viewer pick
    /// is resolved against at the moment it is made.
    private var lastAudioSemantics: [MPVTrackSemantics] = []
    private var lastSubtitleSemantics: [MPVTrackSemantics] = []
    private var lastSubtitleExternalSources: [Int: String] = [:]
    /// Code r4-1, r5-3: the position trackers, progress saves and stops report: the held start until it is
    /// reached, then the landing until the published clock caught up, then the clock.
    private lazy var reportedPosition = MPVReturnReportedPosition(heldStartSec: heldStartSec)
    /// nil: nothing trustworthy yet (a periodic save is skipped); stops and starts fall back to the clock.
    private var reportedPositionSec: Double? {
        reportedPosition.position(livePositionSec: state.positionSec, observedSec: cachedProps().position)
    }
    private var reportedOrClockSec: Double { reportedPositionSec ?? max(0, state.positionSec) }
    /// Code r6-2: a return start (the payload's, or a retry's held start) has not settled yet.
    private var returnStartUnsettled: Bool {
        returnHandoff != nil ? returnStartPending : (context.returnStart != nil && !startupStages.started)
    }
    /// The controller's held start (the payload's `.position`, else a retry's `returnStart`), nil for others.
    private var heldStartSec: Double? {
        MPVReturnReportedPosition.heldStart(payload: returnHandoff?.start, contextReturnStart: context.returnStart)
    }
    /// Code r5-4: a return start (payload or a retry's held start) ends within a bound of active time.
    private var startDeadline: MPVStartDeadline = {
        #if DEBUG
        let sec = UserDefaults.standard.double(forKey: "debug.mpvStartDeadlineSec")
        if sec > 0 { return MPVStartDeadline(limitSec: sec) }
        #endif
        return MPVStartDeadline()
    }()
    private var startDeadlineTimer: Timer?
    /// Main: what the viewer asked for (code review W7 r2): seeded from the handoff, updated at each
    /// viewer action; the park snapshot reads it, not the last finished track walk.
    private var viewerIntent = MPVViewerIntent()
    #if DEBUG
    /// Probe: progress and tracker writes this controller made (`writes=`).
    private var debugWrites = 0 {
        didSet { MPVReturnDebugLedger.shared.noteWrite() }
    }
    /// Probe: this controller's serial among the mpv controllers of the process (`ctl=`).
    private lazy var debugSerial = MPVReturnDebugLedger.shared.nextSerial()
    private var debugBackgroundCycle = DebugBackgroundCycle()
    private var debugLiveEOFForced = false
    /// The last return phase the probe showed (a press republishes it with the new intent).
    private var debugReturnPhase = "none"
    #endif

    private var startWatchdog = MPVStartWatchdog(limitSeconds: MPVStartWatchdog.defaultLimitSeconds)
    private var startWatchdogTimer: Timer?
    /// Main thread: a failure was already reported (every path shares this one-shot).
    private var failoverReported = false
    /// P4 (BUG-143): recent mpv warn/error lines, the evidence the failure classifier reads.
    private let logRing = MPVLogRing()
    /// Main thread: the viewer is leaving (or the player is torn down) — report nothing further.
    private var failoverClosed = false
    private var healthyReported = false
    /// Main thread: `ProcessInfo.systemUptime` of this file's `MPV_EVENT_FILE_LOADED`; nil until then.
    private var failoverLoadedUptime: TimeInterval?
    /// Main thread: seconds mpv actually spent playing this file (not paused, not buffering), fed
    /// from the ~0.5 s `refreshState` tick. `secondsPlayed` for a failure report and the 300 s
    /// healthy mark read this, never a wall clock since load.
    private var playClock = PlaybackHealthClock()

    init(context: PlaybackContext, state: MPVPlaybackState) {
        self.context = context
        self.state = state
        self.initOwner = PlaybackIdentity.current()
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) not implemented") }

    // MARK: - Lifecycle

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        view.layer.masksToBounds = true

        metalLayer.contentsGravity = .resizeAspect
        metalLayer.contentsScale = UIScreen.main.nativeScale
        metalLayer.framebufferOnly = true
        metalLayer.backgroundColor = UIColor.black.cgColor
        view.layer.addSublayer(metalLayer)
        layoutMetalLayer()

        // Viewer actions record their intent synchronously (code review W7 r2), then act.
        state.selectAudio = { [weak self] id in
            guard let self else { return }
            self.viewerIntent.viewerPickedAudio(id: id, tracks: self.lastAudioSemantics)
            self.selectAudio(id)
        }
        state.selectSubtitle = { [weak self] id in
            guard let self else { return }
            self.viewerIntent.viewerPickedSubtitle(id: id, tracks: self.lastSubtitleSemantics,
                                                   externalSources: self.lastSubtitleExternalSources,
                                                   originalURL: { self.sideLoadOriginalBySource[$0] ?? $0 })
            self.selectSubtitle(id)
        }
        state.setSpeed = { [weak self] speed in
            self?.viewerIntent.viewerSetSpeed(speed)
            self?.setSpeed(speed)
        }
        state.setSubtitleDelay = { [weak self] seconds in self?.setSubtitleDelay(seconds) }
        state.setAudioDelay = { [weak self] seconds in
            guard let self else { return }
            self.setAudioDelay(seconds)
            self.viewerIntent.viewerSetAudioDelay(self.state.audioDelaySec)
        }
        state.resetAudioDelay = { [weak self] in
            guard let self else { return }
            self.resetAudioDelay()
            self.viewerIntent.viewerSetAudioDelay(self.state.audioDelaySec)
        }
        state.setAudioBoost = { [weak self] db in self?.setAudioBoost(db) }
        state.setAudioMode = { [weak self] mode in self?.setAudioMode(mode) }
        state.setRememberSpeed = { [weak self] on in self?.setRememberSpeed(on) }
        state.syncLineStripSdh = { [weak self] in self?.playerSettings?.subtitleStyle.stripSdh ?? false }
        state.captureSyncPositionMs = { [weak self] in Int64(((self?.cachedProps().position) ?? 0) * 1000) }
        state.replay = { [weak self] in self?.replay() }
        state.reclaimFocus = { [weak self] in
            // Presses begun before the panel/cover took over never end here: drop them so the
            // light tap is not blocked for the rest of the session.
            self?.transportInput.resetPressesDown()
            self?.becomeFirstResponder()
        }
        // The overlay closures (Menu, close, focus, Play/Pause), the hold / scrub tuning, the
        // chapter seek and the Left/Right Click mode (`PlayerTransportInput.init`).
        transportInput = PlayerTransportInput(state: state, engine: self, host: self)
        view.accessibilityIdentifier = "player.mpv"

        // Seek preview store (P2-B): in memory, for the life of this controller.
        let previewKey = context.streamKey.isEmpty
            ? PlaybackStreamKey.make(infoHash: nil, fileIdx: nil, addonId: "local",
                                     url: context.url.absoluteString, label: context.title)
            : context.streamKey
        seekPreviewMode = SeekPreviewMode.current()
        previewStoreKey = previewKey
        let harvestSetting = HarvestScheduler.interval(
            fromSetting: UserDefaults.standard.integer(forKey: "debug.harvestIntervalSec"))
        harvestScreenshotSW = HarvestScreenshotPath.softwareEnabled()
        #if DEBUG
        harvestSynthetic = UserDefaults.standard.bool(forKey: "debug.harvestSynthetic")
        if let size = HarvestScreenshotPath.parseSize(UserDefaults.standard.string(forKey: "debug.harvestSyntheticSize")) {
            harvestSyntheticSize = size
        }
        let flashSec = UserDefaults.standard.double(forKey: "debug.aspectFlashSec")
        if flashSec > 0 { aspectFlashSec = flashSec }
        #endif
        // A capture that never returned in an earlier playback turns the harvest off on this
        // device until a value is picked in Settings › Developer (review r1 P2 #3).
        if harvestSentinel.checkAtLaunch() {
            print("[Harvest] disabled: previous capture did not return")
        }
        let sentinelDisabled = harvestSentinel.isDisabled
        if sentinelDisabled, !harvestSynthetic {
            harvestCrashOff = true
            state.previewStoreSummary = String(localized: "Off after a crash in an earlier playback")
        }
        #if targetEnvironment(simulator)
        // `screenshot-raw` aborts the app on the simulator: libplacebo's texture download asks
        // MoltenVK for a host-imported buffer and MTLSimDriver traps in `xpc_shmem_create`
        // (EXC_BREAKPOINT, `_xpc_api_misuse`). Harvest only with the synthetic DEBUG source here.
        let isSimulator = true
        #if DEBUG
        if !harvestSynthetic {
            NSLog("[Harvest] off on the simulator (screenshot-raw traps in MTLSimDriver); -debug.harvestSynthetic YES to test the plumbing")
        }
        #endif
        #else
        let isSimulator = false
        #endif
        // GitHub #33: the interval is resolved once (the synthetic source bypasses the crash guard
        // and the simulator), then the mode decides the capability: Off beats everything, the
        // DEBUG synthetic harvest included (critique C22), and Decode still fills unwatched ground
        // when the real harvest is off. The harvest, the decoder and the card all follow it.
        let harvestInterval = SeekPreviewHarvestResolution.effectiveIntervalSec(
            setting: harvestSetting, sentinelDisabled: sentinelDisabled, synthetic: harvestSynthetic,
            isSimulator: isSimulator)
        let capability = SeekPreviewCapability.mpv(mode: seekPreviewMode, effectiveHarvestIntervalSec: harvestInterval)
        previewTimeline = SeekPreviewTimeline(
            capability: capability, thumbs: ThumbScheduler(enabled: capability.fillsUnwatched),
            harvest: HarvestScheduler(intervalSec: capability.fillsWatched ? harvestInterval : 0))
        // The first timeline: the store (in memory, for the life of this controller), the source
        // for the coordinator, and the Info row (the DEBUG row exists from the start: Off mode has
        // no store events). The same path a live reconnect takes.
        beginPreviewTimeline()
        let bufferMB = UserDefaults.standard.integer(forKey: PlayerTuning.bufferMBKey)
        if bufferMB > 0 { demuxerMaxBytes = Int64(bufferMB) * 1024 * 1024 }

        state.onBadgesInPlayerChange = { [weak self] on in self?.setBadgesInPlayer(on) }
        setBadgesInPlayer(state.badgesInPlayer)

        transportInput.installGestures(on: view)

        parkBox.continueGeneration(from: returnGenerationBase)
        applyReturnHandoffAtStart()
        setupMpv()
        installReturnObservers()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        layoutMetalLayer()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        transportInput.resetPressesDown()   // a press begun under a cover never ended on this controller
        becomeFirstResponder()
        gateCoverMenuTap(enabled: false)
        // BUG-165: the Menu shield lives on the window (idempotent); armed only at the exit press.
        if let window = view.window { MenuExitShield.shared.install(on: window) }
        if !didLoad {
            didLoad = true
            computeResumePosition()
            applyRequestHeaders(context.requestHeaders)
            // Re-assert the audio-language preference on the live handle right before the load —
            // the fallback for a `setupMpv()` that ran before the settings store had hydrated.
            applyAudioLanguagePreferences()
            beginDisplayModeHoldIfNeeded()
            if let p = returnHandoff {
                print("[MPVReturn] fresh start g=\(p.returnGeneration) origin=\(p.origin) pause=\(p.startsPaused ? 1 : 0) resume=\(p.start.logToken) audio=\(p.audio.logToken) sub=\(p.subtitle.logToken) t=\(String(format: "%.3f", ProcessInfo.processInfo.systemUptime))")
            }
            command("loadfile", args: [context.url.absoluteString, "replace"])
            beginStartDeadlineIfReturnStart()
            print("[Loading] engine=mpv stage=\(startupStages.stage.logToken) t=+\(String(format: "%.2f", ProcessInfo.processInfo.systemUptime - loadingStartUptime))s")
            #if DEBUG
            if returnHandoff == nil {
                if !MPVReturnDebug.cycleUsed, debugBackgroundCycle.noteStage("loadIssued") { MPVReturnDebug.cycleUsed = true }
            }
            // `failFreshAndRetry` (r5): also fails the first local / picker retry (a held start, no payload).
            if returnHandoff == nil, context.returnStart != nil, MPVReturnDebug.fault == "failFreshAndRetry",
               !MPVReturnDebug.retryFaultUsed {
                MPVReturnDebug.retryFaultUsed = true
                // 3 s: the first alert has gone (a leg tells the two alerts apart).
                DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in
                    guard let self else { return }
                    print("[MPVReturn] DEBUG failFreshAndRetry: the retry fails")
                    self.reportPlaybackFailure(reason: "DEBUG failRetryStart", startedPlaying: false,
                                               secondsPlayed: self.failoverSecondsPlayed, verdict: .init(.noMedia))
                }
            } else if returnHandoff != nil, MPVReturnDebug.fault == "failFreshStart" || MPVReturnDebug.fault == "failFreshAndRetry",
                      !MPVReturnDebug.freshStartFaultUsed {
                MPVReturnDebug.freshStartFaultUsed = true   // once per process: a later return succeeds
                // Before the fresh start can settle (a local fixture settles in well under a second).
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
                    guard let self else { return }
                    print("[MPVReturn] DEBUG failFreshStart")
                    self.reportPlaybackFailure(reason: "DEBUG failFreshStart", startedPlaying: false,
                                               secondsPlayed: self.failoverSecondsPlayed, verdict: .init(.noMedia))
                }
            }
            #endif
            armStartWatchdog()
            startPolling()
            transportInput.flashControls()

            // Side-load subtitles fetched from installed subtitle addons (OpenSubtitles etc.).
            subtitleWatcher = FlowWatcherKt.watch(SubtitleRepository.shared.addonSubtitles) { [weak self] emitted in
                guard let self, let subs = emitted as? [AddonSubtitle] else { return }
                self.addAddonSubtitles(subs)
            }
            subtitleLoadingWatcher = FlowWatcherKt.watch(SubtitleRepository.shared.isLoading) { [weak self] emitted in
                guard let self, let loading = (emitted as? NSNumber)?.boolValue else { return }
                DispatchQueue.main.async {
                    let ended = self.state.subtitleSearchInFlight && !loading
                    self.state.subtitleSearchInFlight = loading
                    // A selection that waited on the search is decided on the next walk (an empty
                    // search adds no files, so no load would trigger one).
                    if ended, self.fileLoaded {
                        self.sideLoadCompletedAddonSubtitles()
                        self.refreshTracksAsync()
                    }
                }
            }

            // Subtitle appearance from Settings (color/size/bold/outline/background). The watcher
            // emits the current value immediately; re-apply live if the style changes mid-playback.
            PlayerSettingsRepository.shared.ensureLoaded()
            playerSettingsWatcher = FlowWatcherKt.watch(PlayerSettingsRepository.shared.uiState) { [weak self] emitted in
                guard let self, let settings = emitted as? PlayerSettingsUiState else { return }
                self.playerSettings = settings
                // Skip Intro toggled during playback (profile sync): the chapter intervals follow.
                if let enabled = self.chapterSkipFeed.skipIntroEnabled, enabled != settings.skipIntroEnabled {
                    self.updateChapterSkipIntervals(durationSec: self.cachedProps().duration)
                }
                // The profile's stored resize mode (our own write echoing back, or the phone's):
                // the baseline the Aspect pill's write-back compares against.
                self.aspectWriteback.watcherReported(.initial(syncedName: settings.resizeMode.name))
                if self.fileLoaded { self.applySubtitleStyle() }
            }
        } else if mpv != nil, pollTimer == nil {
            // Back from a full-screen cover (the post-play card, then Replay): `viewDidDisappear`
            // stopped the poll timer when the cover went up, and the play clock, the early-end
            // rule and the healthy mark all run off that tick.
            startPolling()
            // Review r2 #2: that same teardown also ended the Trakt scrobble and released the
            // display mode. Replay plays on this controller, so restore both; a real exit keeps
            // today's teardown (deliberately not gated on `isLeavingPlayer`, unproven on hardware).
            // spec-mpv-return r3-1: a new tracking session, so its own exit flushes and stops once.
            teardownStop.beginSession()
            if fileLoaded {
                applyDisplayCriteriaIfEnabled()
                startTraktScrobble()
            }
        }
        // A return decided while covered waits for the player to be in front again (§3.4 row 6).
        if returnDeferred, let snap = returnSnapshot {
            returnDeferred = false
            decideReturn(snap, at: "viewDidAppear")
        }
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        // Failure reporting stays armed while a full-screen cover (the post-play card) merely
        // covers the player: Replay comes back to this same controller.
        // Device-pass probe (review r2 #3): must read true on a Menu exit, false under the card.
        print("[Failover] viewWillDisappear isLeavingPlayer=\(isLeavingPlayer) cover=\(coverIsBeingDismissed ? 1 : 0) sinceExit=\(transportInput.sinceExitMs())ms")
        if isLeavingPlayer { closeFailover(); isLeaving = true; completeStartDeadline("leaving") }
        // The hosting cover gets its Menu recogniser back whenever the cover itself stays: a
        // full-screen cover over the player (the post-play card) and, review r1 P1-1, an in-place
        // swap of this controller inside the same cover (Up Next / failover: `StreamPickerView`'s
        // `.id(ctx.id)` moves this controller out of its parent while the cover lives on, and the
        // next `PlayerScreen`'s probe screen and the native engine both rely on that recogniser
        // for their Menu). BUG-165: not while the cover is being dismissed; re-enabling it mid-press
        // let it see the exit press's release over a view that was already leaving.
        if !coverIsBeingDismissed { gateCoverMenuTap(enabled: true) }
        // An exit inside the Aspect flash's 2 s still stores the resting mode (review r1 P2 #1).
        if aspectPillDirty {
            aspectFlashWork?.cancel()
            state.transport.aspectFlash = nil
            persistAspectIfNeeded()
        }
    }

    /// The SwiftUI full-screen cover that hosts this controller carries its own Menu press
    /// recogniser (a `UITapGestureRecognizer` for the Menu press on the `UITransitionView`). It
    /// recognises in parallel with the responder chain and cancels the press this controller
    /// consumed, so a Menu meant to hide the bar, cancel a scan or dismiss the up-next chip closed
    /// the player instead (P1 device pass 2026-10-06, steps 4 + 9; the simulator probe below
    /// showed the recogniser at state 3 on `pressesCancelled`, and `interactiveDismissDisabled`
    /// leaves it enabled). While this controller is on screen that recogniser is switched off:
    /// every Menu is decided by `MenuPrecedence`, and `.exit` dismisses through `onExit`.
    /// `UIPress.PressType.menu` is press type 5, the only entry in the recogniser's allowed set.
    private weak var coverMenuTap: UIGestureRecognizer?

    private func gateCoverMenuTap(enabled: Bool) {
        if coverMenuTap == nil, !enabled {
            var responder: UIResponder? = self
            var depth = 0
            while let r = responder, depth < 40 {
                if let v = r as? UIView, String(describing: type(of: v)) == "UITransitionView",
                   let tap = v.gestureRecognizers?.first(where: {
                       $0 is UITapGestureRecognizer
                           && $0.allowedPressTypes.map(\.intValue) == [UIPress.PressType.menu.rawValue]
                   }) {
                    coverMenuTap = tap
                    break
                }
                responder = r.next
                depth += 1
            }
        }
        coverMenuTap?.isEnabled = enabled
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if isLeavingPlayer {
            closeFailover()
            // r1 P3 #6: no job runs out its pass and no connection stays open under the next screen.
            thumbScrubWork?.cancel(); thumbScrubWork = nil
            previewTimeline.thumbs.cancel()
            previewTimeline.thumbs.stop(.modeOff)
            closeThumbnailer()
        }
        pollTimer?.invalidate()
        pollTimer = nil
        transportInput.viewDidDisappear()
        // spec-mpv-return §3.6: one flush and stop per tracking session; a replaced controller writes
        // at its held position, a discarded one (or one whose owner changed since) writes nothing.
        let teardown = teardownStop.next(.viewDidDisappear, livePositionSec: reportedOrClockSec,
                                         ownerValid: creationOwner == PlaybackIdentity.current())
        if teardownStop.disposition != .normal {
            print("[MPVReturn] teardown g=\(parkBox.generation) disposition=\(teardownStop.disposition.logToken) stop=\(teardown == .none ? 0 : 1) lease=\(lease.owner == leaseToken ? "held" : "transferred") subtitles=\(teardownStop.disposition == .discard ? "cleared" : "kept")")
        }
        if case .flushAndStop(let atSec) = teardown {
            saveProgress(flush: true, atSec: atSec)
            stopTraktScrobble(atSec: atSec)
        }
        // Code r3-3: this controller's stops (if any) now hold the chain themselves.
        releaseTeardownHold?()
        releaseTeardownHold = nil
        displayModeHoldStartedAt = nil
        state.displayModeHolding = false
        clearDisplayCriteria()
    }

    override var canBecomeFirstResponder: Bool { true }

    private func layoutMetalLayer() {
        let bounds = view.bounds
        guard bounds.width > 1, bounds.height > 1 else { return }
        let scale = UIScreen.main.nativeScale
        let drawable = CGSize(
            width: (bounds.width * scale).rounded(.toNearestOrAwayFromZero),
            height: (bounds.height * scale).rounded(.toNearestOrAwayFromZero)
        )
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        metalLayer.frame = CGRect(origin: .zero, size: bounds.size)
        metalLayer.contentsScale = scale
        if drawable != lastDrawableSize {
            metalLayer.drawableSize = drawable
            lastDrawableSize = drawable
        }
        CATransaction.commit()
    }

    // MARK: - MPV setup (proven option set from the iOS player)

    private func setupMpv() {
        // On REAL tvOS hardware no audio routes to HDMI unless the AVAudioSession is active
        // BEFORE the audio unit initializes — and with audio-fallback-to-null=yes a failed
        // audiounit init silently plays video with no sound (the simulator doesn't enforce
        // this, which is why audio worked there). The app-startup activation is async on a
        // background queue, so re-activate synchronously here (idempotent, cheap) and LOG
        // failures instead of swallowing them.
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playback, mode: .moviePlayback)
            try session.setActive(true)
        } catch {
            print("[MPV] AVAudioSession activation FAILED: \(error)")
        }

        mpv = mpv_create()
        guard mpv != nil else { print("[MPV] Failed to create mpv instance"); return }

        checkError(mpv_request_log_messages(mpv, "warn"))
        checkError(mpv_set_option(mpv, "wid", MPV_FORMAT_INT64, &metalLayer))

        // Video output: default `gpu` (stable). On REAL Apple TV hardware the user can opt into
        // `gpu-next` (libplacebo) via Settings → Playback → Enhanced Video Renderer for better HDR
        // tone-mapping (dynamic peak detection, DV/HDR10+). Never on the simulator, where
        // libplacebo's vo asserts ("vo: hit program assert").
        //
        // B10 (BUG-166; Steven's rc4 verdict, "DV colours wrong", green/magenta): `gpu` has no
        // Dolby Vision RPU processing, so a profile 5 stream (IPTPQc2, no HDR10 base layer) renders
        // as plain BT.2020 PQ. The router flags every DV P5 it sends here (`forcesGpuNext`), and
        // that forces `gpu-next` with the toggle off. Still hardware only.
        var videoOutput = "gpu"
        #if !targetEnvironment(simulator)
        if UserDefaults.standard.bool(forKey: PlayerTuning.enhancedRendererKey) {
            videoOutput = "gpu-next"
        } else if forcesGpuNext {
            videoOutput = "gpu-next"
            print("[MPV] vo=gpu-next reason=dv-p5")
        }
        #endif
        usesGpuNext = videoOutput == "gpu-next"

        let options: [(String, String)] = [
            ("vo", videoOutput),
            ("gpu-api", "vulkan"),
            ("gpu-context", "moltenvk"),
            ("hwdec", "videotoolbox"),
            // On REAL Apple TV hardware ao_audiounit fails to init entirely: its channel-layout
            // query returns kAudioUnitErr_InvalidProperty (-10879) → ao=null → silence (the sim
            // worked because the Mac's stereo output answers the query). ao_avfoundation
            // (AVSampleBufferAudioRenderer, Apple-native) doesn't need that query — use it first,
            // fall back to audiounit. Requires MPVKit >= 0.41.0-n8.1.2 (PR #73 enabled the
            // avfoundation ao for tvOS; PROVEN working on Apple TV 4K 3rd gen 2026-07-02).
            ("ao", "avfoundation,audiounit"),
            ("audio-channels", "auto"),
            ("audio-fallback-to-null", "yes"),
            // P5 B20: Boost goes up to +10 dB = 316 % on the `volume` property.
            ("volume-max", "\(PlayerAudioEffects.volumeMax)"),
            ("vulkan-swap-mode", "fifo"),
            ("vulkan-queue-count", "1"),
            ("vulkan-async-compute", "no"),
            ("vulkan-async-transfer", "no"),
            // `vulkan-disable-interop` was dropped 2026-09-07: it is not an mpv option and never was
            // (absent from `video/out/vulkan/context.c` in every tag from v0.34.0 through v0.41.0,
            // and from the bundled libmpv 0.41.0 / MPVKit 0.41.0-n8.1.2 binary). It came in with the
            // iOS bridge's option list (upstream 4476a3f5); libmpv rejected it on every launch, which
            // was the long-standing anonymous `[MPV] API error: option not found`. Nothing replaces
            // it: it never took effect, so the proven Apple TV vulkan/moltenvk behaviour is already
            // the behaviour without it. The four vulkan-* options above are still valid in 0.41.
            ("video-rotate", "no"),
            ("keep-open", "yes"),
            // Live HLS: FFmpeg's defaults give up on a channel after one failed segment download
            // (`seg_max_retry` 0) or three failed playlist reloads (`max_reload` 3), and the stream
            // then ends ("That's the end of"). Retry a little before giving up. Other demuxers
            // ignore these keys (mpv logs unused AVOptions at verbose level only).
            ("demuxer-lavf-o", "seg_max_retry=3,max_reload=10"),
            ("target-colorspace-hint", "yes"),
            ("tone-mapping", "auto"),
            ("hdr-compute-peak", "yes"),
            ("subs-fallback", "yes"),
            // Back buffer floor (P1): lets a backward step or a returned scan land inside already
            // cached media. The Streaming Buffer block below raises it, never lowers it.
            ("demuxer-max-back-bytes", "64MiB"),
        ]
        for (key, value) in options {
            let status = mpv_set_option_string(mpv, key, value)
            if status < 0 {
                print("[MPV] option rejected: \(key)=\(value) (\(String(cString: mpv_error_string(status))))")
            }
        }

        // Preferred audio language as an OPTION, before `mpv_initialize`: this is what makes mpv's
        // own first `aid=auto` resolution honor the preference, so the right track is playing from
        // the first frame instead of being switched into a beat later (the audible mid-playback
        // switch upstream 4f79bfe0 removed on mobile). The property re-apply in
        // `applyAudioLanguagePreferences()` just before `loadfile` is only the fallback for the case
        // where the settings store had not hydrated yet at this point.
        preferredAudioLanguages = resolvePreferredAudioLanguages()
        if !preferredAudioLanguages.isEmpty {
            let alangStatus = mpv_set_option_string(
                mpv, "alang", PlayerAudioLanguagePlan.alangValue(targets: preferredAudioLanguages)
            )
            if alangStatus < 0 {
                print("[MPV] option rejected: alang (\(String(cString: mpv_error_string(alangStatus))))")
            }
            didApplyAlang = true
        }
        alangTrace("targets=\(preferredAudioLanguages) applied=\(didApplyAlang)")

        // Picture fit as OPTIONS too (review r1 P3 #4): `playerSettings` was just seeded, so a
        // Fill/Zoom profile shows its first frame filled instead of snapping from Fit at
        // FILE_LOADED (where `applyAspect` publishes the mode and writes the same values again).
        let startAspect = PlayerAspectMode.initial(syncedName: playerSettings?.resizeMode.name)
        if startAspect != .fit {
            let p = startAspect.mpvProps
            for (key, value) in [("video-aspect-override", p.aspectOverride),
                                 ("panscan", String(p.panscan)), ("video-zoom", String(p.videoZoom))] {
                let status = mpv_set_option_string(mpv, key, value)
                if status < 0 {
                    print("[MPV] option rejected: \(key)=\(value) (\(String(cString: mpv_error_string(status))))")
                }
            }
        }

        // User-tunable streaming buffer (Settings > Playback > Streaming Buffer). 0 = mpv defaults.
        let bufferMB = UserDefaults.standard.integer(forKey: PlayerTuning.bufferMBKey)
        if bufferMB > 0 {
            checkError(mpv_set_option_string(mpv, "demuxer-max-bytes", "\(bufferMB)MiB"))
            checkError(mpv_set_option_string(mpv, "demuxer-max-back-bytes", "\(max(bufferMB / 2, 64))MiB"))
        }
        let readaheadSec = UserDefaults.standard.integer(forKey: PlayerTuning.readaheadSecKey)
        if readaheadSec > 0 {
            checkError(mpv_set_option_string(mpv, "cache", "yes"))
            checkError(mpv_set_option_string(mpv, "demuxer-readahead-secs", "\(readaheadSec)"))
            checkError(mpv_set_option_string(mpv, "cache-secs", "\(readaheadSec)"))
        }

        // BUG-227 (#14, erdist): subtitles duplicating on every seek back (seen with a WebVTT track
        // in an anime). mpv keeps decoded subtitle events across seeks and relies on each packet's
        // unique ReadOrder to drop the copies it re-reads after a backward seek. WebVTT tracks carry
        // no real ReadOrder, so each seek back added one more copy of every line on screen. Clearing
        // the subtitle cache on seek removes the duplicates; the cost is that a line already showing
        // at the seek target may appear from its next event instead. Set for every track, not only
        // WebVTT: a late line costs less than a stacked one.
        checkError(mpv_set_option_string(mpv, "sub-clear-on-seek", "yes"))

        // spec-mpv-return §3.3: a return start loads paused unless a press after Home asked for play.
        // An option before `mpv_initialize`, so the first frame never plays; presses during the start
        // act on mpv's own `pause` (last press wins).
        // Code r3-1: except on `gpu-next`, where a file paused before its first frame wedged the queue
        // (see `usesGpuNext`): it loads playing with audio muted, and the pause lands at the first frame.
        if let p = returnHandoff {
            switch MPVReturnStartMode.decide(usesGpuNext: usesGpuNext, startsPaused: p.startsPaused) {
            case .loadPaused:
                checkError(mpv_set_option_string(mpv, "pause", "yes"))
                updateProps { $0.paused = true }
            case .loadPlaying:
                checkError(mpv_set_option_string(mpv, "pause", "no"))
            case .pauseAfterFirstFrame:
                checkError(mpv_set_option_string(mpv, "pause", "no"))
                checkError(mpv_set_option_string(mpv, "mute", "yes"))
                pauseAfterFirstFramePending = true
                print("[MPVReturn] start mode pauseAfterFirstFrame (gpu-next)")
            }
        }

        checkError(mpv_initialize(mpv))
        // Everything the UI needs is observed with a data payload so state flows to us on the
        // event queue — the main thread never issues a synchronous property read (see PropSnapshot).
        mpv_observe_property(mpv, ObservedProp.timePos.rawValue, "time-pos", MPV_FORMAT_DOUBLE)
        mpv_observe_property(mpv, ObservedProp.duration.rawValue, "duration", MPV_FORMAT_DOUBLE)
        mpv_observe_property(mpv, ObservedProp.pause.rawValue, "pause", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, ObservedProp.coreIdle.rawValue, "core-idle", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, ObservedProp.pausedForCache.rawValue, "paused-for-cache", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, ObservedProp.eofReached.rawValue, "eof-reached", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, ObservedProp.trackCount.rawValue, "track-list/count", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, ObservedProp.videoW.rawValue, "video-params/w", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, ObservedProp.videoH.rawValue, "video-params/h", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, ObservedProp.aid.rawValue, "aid", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, ObservedProp.cacheBuffering.rawValue, "cache-buffering-state", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, ObservedProp.seekable.rawValue, "seekable", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, ObservedProp.fileFormat.rawValue, "file-format", MPV_FORMAT_STRING)

        let relay = MPVWakeupRelay(queue: eventQueue) { [weak self] in self?.drainEvents() }
        wakeupRelay = relay
        mpv_set_wakeup_callback(mpv, MPVWakeupRelay.callback, relay.context)
    }

    // MARK: - Preferred audio language

    /// Read the player settings SYNCHRONOUSLY (the same pattern the native engine uses in
    /// `NativePlaybackCoordinator.resolveLanguagePlan`) and resolve the audio-language targets in
    /// priority order. The `playerSettingsWatcher` installed in `viewDidAppear` only starts AFTER
    /// `loadfile`, far too late to steer mpv's first track pick, so the preference has to be read
    /// here. Also seeds `playerSettings`, which closes the hole where `autoSelectPreferredTracks`
    /// used to bail out (without latching) on the first track walk because settings were still nil.
    private func resolvePreferredAudioLanguages() -> [String] {
        PlayerSettingsRepository.shared.ensureLoaded()
        guard let settings = PlayerSettingsRepository.shared.uiState.value_ as? PlayerSettingsUiState else {
            return []
        }
        playerSettings = settings
        return PlayerLanguagePreferencesKt.resolvePreferredAudioLanguageTargets(
            preferredAudioLanguage: settings.preferredAudioLanguage,
            secondaryPreferredAudioLanguage: settings.secondaryPreferredAudioLanguage,
            deviceLanguages: DeviceLanguagePreferences.shared.preferredLanguageCodes(),
            contentOriginalLanguage: PlayerAudioLanguagePlan.originalLanguage(for: context)
        )
    }

    /// Property-level re-apply of the audio-language preference, mirroring upstream's
    /// `MPVPlayerBridge.applyAudioLanguagePreferences`: set `alang`, write the current numeric `aid`
    /// straight back, then hand selection to `auto` so the core re-resolves it against the new
    /// `alang`. Called once, immediately before `loadfile`.
    ///
    /// These are synchronous property calls on the main thread, which the BUG-2/BUG-3 rule
    /// documented above `refreshTracksAsync()` otherwise forbids. They are safe HERE and only here:
    /// nothing is loaded yet, so the core lock is uncontended and cannot stall. Do not move any
    /// synchronous mpv property access onto the main thread once playback has started.
    private func applyAudioLanguagePreferences() {
        guard mpv != nil, !didUserSelectAudio else { return }
        if preferredAudioLanguages.isEmpty {
            preferredAudioLanguages = resolvePreferredAudioLanguages()
        }
        guard !preferredAudioLanguages.isEmpty else { return }
        setMpvString("alang", PlayerAudioLanguagePlan.alangValue(targets: preferredAudioLanguages))
        if let currentId = getString("aid"), Int(currentId) != nil {
            setMpvString("aid", currentId)
        }
        setMpvString("aid", "auto")
        didApplyAlang = true
    }

    /// Addon-declared stream headers (`context.requestHeaders`, already sanitized by the shared
    /// `sanitizePlaybackHeaders`) → mpv's `http-header-fields`, applied to every HTTP request this
    /// handle makes (media, HLS segments, addon subtitle side-loads — matching mobile). The
    /// serialization mirrors upstream `MPVPlayerBridge.applyRequestHeaders` exactly: sorted keys,
    /// `Key: Value` pairs comma-joined, `\` and `,` escaped in values, and an explicit "" clear
    /// when there are no headers so a header-free load can never inherit a previous stream's
    /// headers should this handle ever load more than one file. Called before `loadfile`.
    /// Credential-class header names (lowercased). When the stream carries any of these, mpv's
    /// GLOBAL `http-header-fields` would also send them to every `sub-add` URL — i.e. leak the
    /// media host's credentials to unrelated subtitle providers (Codex 2026-08-20 round 4, P1).
    /// `subAdd` checks this flag and side-loads such subtitles through its own credential-free
    /// download instead of letting the core fetch them.
    private static let credentialHeaderNames: Set<String> = ["authorization", "cookie", "proxy-authorization"]
    private var streamHeadersCarryCredentials = false

    private func applyRequestHeaders(_ headers: [String: String]) {
        guard mpv != nil else { return }
        streamHeadersCarryCredentials = headers.keys.contains {
            Self.credentialHeaderNames.contains($0.lowercased())
        }
        if headers.isEmpty {
            setMpvString("http-header-fields", "")
            return
        }

        let serialized = headers
            .sorted { $0.key.localizedCaseInsensitiveCompare($1.key) == .orderedAscending }
            .map { key, value in
                let escapedValue = value
                    .replacingOccurrences(of: "\\", with: "\\\\")
                    .replacingOccurrences(of: ",", with: "\\,")
                return "\(key): \(escapedValue)"
            }
            .joined(separator: ",")
        setMpvString("http-header-fields", serialized)
    }

    // MARK: - Tracks

    private struct TrackInfo {
        let id: Int; let lang: String; let title: String; let forced: Bool; let selected: Bool
    }

    /// Schedule a track-list walk on `eventQueue`. The walk is dozens of synchronous property
    /// reads — cheap at steady state but seconds-slow while the core is starting up, so it must
    /// never run on the main thread (beta BUG-3: swipe-up menu slow to appear early in playback).
    /// Coalesced: a burst of track events settles into one walk.
    private func refreshTracksAsync() {
        eventQueue.async { [weak self] in
            guard let self, !self.trackRefreshPending, self.mpv != nil else { return }
            self.trackRefreshPending = true
            self.eventQueue.asyncAfter(deadline: .now() + 0.05) { [weak self] in
                guard let self else { return }
                self.trackRefreshPending = false
                self.walkAndPublishTracks()
            }
        }
    }

    /// Runs on `eventQueue`: one pass over track-list building both the UI rows and the raw
    /// infos the auto-selection logic needs, then publishes on main.
    private func walkAndPublishTracks() {
        guard mpv != nil else { return }
        let sideLoadActive = subtitleSideLoads.isActive
        let preferredLoadsPending = subtitleSideLoads.hasPreferredPending
        let count = getInt("track-list/count")
        var audio: [PlayerTrack] = []
        var subs: [PlayerTrack] = [PlayerTrack(id: -1, label: String(localized: "Off"), isSelected: getString("sid") == "no")]
        var audioInfos: [TrackInfo] = []
        var subInfos: [TrackInfo] = []
        var externalSource: String?
        /// spec-mpv-return §3.3: every external subtitle's source (a viewer pick and a waiting return
        /// pick both resolve add-on files by it).
        var externalSubs: [(id: Int, source: String)] = []
        var badgeVideo: PlayerBadgeFacts?
        var badgeAudio: [Int: PlayerBadgeFacts] = [:]

        for i in 0..<count {
            let type = getString("track-list/\(i)/type") ?? ""
            if badgesInPlayer, type == "video", getFlag("track-list/\(i)/selected"), !getFlag("track-list/\(i)/albumart") {
                badgeVideo = readBadgeVideo(trackIndex: i)
            }
            guard type == "audio" || type == "sub" else { continue }
            let id = getInt("track-list/\(i)/id")
            let selected = getFlag("track-list/\(i)/selected")
            let label = trackLabel(index: i, fallbackId: id)
            let info = TrackInfo(
                id: id,
                lang: getString("track-list/\(i)/lang") ?? "",
                title: getString("track-list/\(i)/title") ?? "",
                forced: getFlag("track-list/\(i)/forced"),
                selected: selected
            )
            if type == "audio" {
                audio.append(PlayerTrack(id: id, label: label, isSelected: selected))
                audioInfos.append(info)
                if badgesInPlayer { badgeAudio[id] = readBadgeAudio(trackIndex: i, lang: info.lang, selected: selected) }
            } else {
                subs.append(PlayerTrack(id: id, label: label, isSelected: selected))
                subInfos.append(info)
                if selected, getFlag("track-list/\(i)/external") {
                    externalSource = getString("track-list/\(i)/external-filename")
                }
                if getFlag("track-list/\(i)/external"),
                   let source = getString("track-list/\(i)/external-filename") {
                    externalSubs.append((id, source))
                }
            }
        }
        if badgesInPlayer {
            badgeVideoFacts = badgeVideo
            badgeAudioFacts = badgeAudio
            publishBadgeFacts(aid: audioInfos.first(where: \.selected)?.id)
        }

        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let newSubs = subs.count > 1 ? subs : []
            // Don't rebuild the lists while the picker is open — reassigning them rebuilds the
            // SwiftUI list and snaps focus back to the top. Exception: the picker is showing its
            // empty state (first open raced the walk), where populating beats focus preservation.
            // The panel diffs its rows by stable ids, so refreshing while it is open is safe.
            if self.state.audioTracks != audio { self.state.audioTracks = audio }
            if self.state.subtitleTracks != newSubs { self.state.subtitleTracks = newSubs }
            if self.state.selectedExternalSubtitleSource != externalSource {
                self.state.selectedExternalSubtitleSource = externalSource
            }
            // Hand-offs still on their way, and an add-on subtitle search still running, count as
            // loading (review r1 P3-2): their files have not reached the queue yet.
            let arriving = self.subtitleHandoffsInFlight > 0 || self.state.subtitleSearchInFlight
            // spec-mpv-return §3.3: remember the picks by meaning, and restore a return's picks
            // before the automatic selection runs (a restored pick counts as the viewer's).
            self.noteReturnWalk(audio: audioInfos.map { MPVTrackSemantics(id: $0.id, lang: $0.lang, title: $0.title) },
                                subs: subInfos.map { MPVTrackSemantics(id: $0.id, lang: $0.lang, title: $0.title) },
                                selectedAudio: audioInfos.first(where: \.selected)?.id,
                                selectedSubtitle: subInfos.first(where: \.selected)?.id,
                                selectedExternal: externalSource, externalSubs: externalSubs)
            self.autoSelectPreferredTracks(audioInfos: audioInfos, subInfos: subInfos,
                                           sideLoadActive: sideLoadActive || arriving,
                                           preferredLoadsPending: preferredLoadsPending || arriving)
        }
    }

    // MARK: - Player badges (upstream 344117e73)

    /// "Show Badges in Player" changed. Turning it on walks once, so the facts arrive without
    /// waiting for the next track event.
    private func setBadgesInPlayer(_ on: Bool) {
        eventQueue.async { [weak self] in
            guard let self, self.badgesInPlayer != on else { return }
            self.badgesInPlayer = on
            if on { self.refreshTracksAsync() }
        }
    }

    /// `eventQueue`: the selected video entry of the walk. Resolution from the demuxer (known before
    /// the first frame), HDR/bit depth from `video-params` once decoded (`refreshBadgeVideoParams`).
    private func readBadgeVideo(trackIndex i: Int) -> PlayerBadgeFacts {
        var facts = PlayerBadgeFacts()
        let w = getInt("video-params/w"), h = getInt("video-params/h")
        let demuxW = getInt("track-list/\(i)/demux-w"), demuxH = getInt("track-list/\(i)/demux-h")
        if w > 0, h > 0 { facts.videoWidth = w; facts.videoHeight = h }
        else if demuxW > 0, demuxH > 0 { facts.videoWidth = demuxW; facts.videoHeight = demuxH }
        facts.videoCodec = getString("track-list/\(i)/codec")
        let profile = getString("track-list/\(i)/codec-profile")
        let dvProfile = getInt("track-list/\(i)/dolby-vision-profile")
        facts.videoCodecString = PlayerBadgeMatch.mpvCodecString(codec: facts.videoCodec, dolbyVisionProfile: dvProfile)
        facts.hdr = PlayerBadgeMatch.mpvHDR(gamma: getString("video-params/gamma"), dolbyVisionProfile: dvProfile)
        facts.bitDepth = PlayerBadgeMatch.bitDepth(pixelFormat: badgePixelFormat(), codecProfile: profile,
                                                   codec: facts.videoCodec)
        facts.metaCandidates = PlayerBadgeMatch.metaCandidates(context)
        return facts
    }

    /// `eventQueue`: the decoded pixel format. Under hardware decoding `pixelformat` names the hardware
    /// surface (`videotoolbox`); `hw-pixelformat` holds the real one (`nv12`, `p010`).
    private func badgePixelFormat() -> String? {
        getString("video-params/hw-pixelformat") ?? getString("video-params/pixelformat")
    }

    /// `eventQueue`: one audio entry of the walk (codec, FFmpeg profile such as "Dolby Digital
    /// Plus + Dolby Atmos" and the track title, channels, language). The selected one falls back to
    /// `audio-params`.
    private func readBadgeAudio(trackIndex i: Int, lang: String, selected: Bool) -> PlayerBadgeFacts {
        var facts = PlayerBadgeFacts()
        facts.audioCodec = getString("track-list/\(i)/codec")
        facts.audioProfiles = [getString("track-list/\(i)/codec-profile"), getString("track-list/\(i)/title")]
            .compactMap { $0 }
        var channels = getInt("track-list/\(i)/demux-channel-count")
        if channels <= 0, selected { channels = getInt("audio-params/channel-count") }
        facts.audioChannels = channels > 0 ? channels : nil
        facts.languages = PlayerBadgeMatch.languageTokens(lang)
        return facts
    }

    /// `eventQueue`: the decoded video params arrived or changed (HDR transfer, bit depth, size).
    private func refreshBadgeVideoParams() {
        guard badgesInPlayer, let video = badgeVideoFacts else { return }
        badgeVideoFacts = PlayerBadgeMatch.mpvVideoParams(
            video, width: getInt("video-params/w"), height: getInt("video-params/h"),
            gamma: getString("video-params/gamma"), pixelFormat: badgePixelFormat())
        publishBadgeFacts(aid: Int(getString("aid") ?? ""))
    }

    /// `eventQueue`: the selected video facts merged with the audio entry `aid`, published on main.
    private func publishBadgeFacts(aid: Int?) {
        guard badgesInPlayer, let facts = PlayerBadgeMatch.mpvMerged(
            video: badgeVideoFacts, audio: badgeAudioFacts, aid: aid,
            metaCandidates: PlayerBadgeMatch.metaCandidates(context))
        else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self, self.state.badgeFacts != facts else { return }
            self.state.badgeFacts = facts
        }
    }

    /// Once, on first load: reconcile the audio track against the user's preferred languages, then
    /// run the shared audio-aware subtitle auto-selection plan (upstream v0.3.0 parity).
    ///
    /// Audio is now a FALLBACK here: `alang` was already handed to mpv before init (see
    /// `setupMpv()`), so the core's own pick normally satisfies the preference and this pass does
    /// nothing. It only forces `aid` when mpv's selection does not match any target — e.g. a track
    /// whose language tag mpv reads differently than the shared matcher does.
    ///
    /// Subtitles are unchanged: with "Use forced subtitles" on and the audio already in your
    /// preferred language, only a FORCED track in that language is selected (none -> subtitles
    /// off); otherwise non-forced tracks in the preferred languages are considered. No plan (e.g.
    /// forced-subs on but audio language undeterminable) -> leave mpv's own defaults untouched.
    ///
    /// Audio is decided on the first walk. The subtitle half stays open while subtitle side-loads
    /// run and nothing matched yet (`MPVSubtitleAutoSelectGate`), and is decided on a later walk:
    /// side-loads no longer finish before the first walk (the queue stall, 2026-10-18).
    private func autoSelectPreferredTracks(audioInfos: [TrackInfo], subInfos: [TrackInfo],
                                           sideLoadActive: Bool, preferredLoadsPending: Bool) {
        // `playerSettings` is now seeded synchronously in `setupMpv()`, so this guard can no longer
        // return without latching on the first walk (which used to defer the whole selection to a
        // later track-list change, or to the panel being opened).
        guard let settings = playerSettings, mpv != nil else { return }
        guard !audioInfos.isEmpty || !subInfos.isEmpty else { return }
        let firstWalk = !didAutoSelectTracks
        didAutoSelectTracks = true
        guard firstWalk || (!didAutoSelectSubtitles && !didUserSelectSubtitle) else { return }

        let deviceLanguages = DeviceLanguagePreferences.shared.preferredLanguageCodes()
        let audioTargets = PlayerLanguagePreferencesKt.resolvePreferredAudioLanguageTargets(
            preferredAudioLanguage: settings.preferredAudioLanguage,
            secondaryPreferredAudioLanguage: settings.secondaryPreferredAudioLanguage,
            deviceLanguages: deviceLanguages,
            contentOriginalLanguage: PlayerAudioLanguagePlan.originalLanguage(for: context)
        )

        // Audio: only worth switching when there's more than one option, and only when mpv's own
        // pick misses. `alang` already steered that pick, so re-poking `aid` whenever a target
        // merely matches would switch the track after the first frame — exactly the audible switch
        // the proactive `alang` exists to eliminate. `trackToForce` returns nil when a matching
        // track is already selected.
        var pickedAudioId: Int?
        if firstWalk, !didUserSelectAudio, audioInfos.count > 1,
           let id = PlayerAudioLanguagePlan.trackToForce(
               targets: audioTargets,
               tracks: audioInfos.map { (id: $0.id, lang: $0.lang, selected: $0.selected) }
           ) {
            eventQueue.async { [weak self] in self?.setMpvInt("aid", Int64(id)) }
            pickedAudioId = id
        }

        // The audio the viewer will actually hear: picked above, else mpv's selection, else first.
        let effectiveAudio = audioInfos.first { $0.id == pickedAudioId }
            ?? audioInfos.first { $0.selected }
            ?? audioInfos.first
        let effectiveAudioTrack: AudioTrack? = effectiveAudio.map { info in
            AudioTrack(
                index: 0,
                id: String(info.id),
                label: info.title.isEmpty ? info.lang : info.title,
                language: info.lang.isEmpty ? nil : info.lang,
                isSelected: true
            )
        }

        // Subtitles: shared plan decides targets + forced/normal mode.
        guard !didAutoSelectSubtitles, !didUserSelectSubtitle else { return }
        // spec-mpv-return §3.3: a return's add-on pick waits for its file; the automatic choice waits too.
        if pendingSubtitlePick?.isPending == true { return }
        // FEAT-84 Off stays Off: no fallback subtitle language while Subtitles is Off (the shared
        // resolver would return it). See `SubtitleFallbackGuard`.
        let subTargets = PlayerLanguagePreferencesKt.resolvePreferredSubtitleLanguageTargets(
            preferredSubtitleLanguage: settings.preferredSubtitleLanguage,
            secondaryPreferredSubtitleLanguage: SubtitleFallbackGuard.effectiveSecondary(
                primary: settings.preferredSubtitleLanguage,
                secondary: settings.secondaryPreferredSubtitleLanguage
            ),
            deviceLanguages: deviceLanguages
        )
        guard !subInfos.isEmpty else {
            if !sideLoadActive { didAutoSelectSubtitles = true }
            return
        }
        guard let plan = PlayerTrackSelectionKt.resolveSubtitleAutoSelectionPlan(
                  selectedAudioTrack: effectiveAudioTrack,
                  preferredAudioTargets: audioTargets,
                  preferredSubtitleTargets: subTargets,
                  useForcedSubtitles: settings.subtitleStyle.useForcedSubtitles
              )
        else {
            // "Use forced subtitles" on, audio language unknown (BUG-171): subtitles off, as
            // upstream's runtime does. Leaving mpv's own pick meant ANY track (`subs-fallback=yes`).
            didAutoSelectSubtitles = true
            if !didApplyAutoSubtitleOff {
                didApplyAutoSubtitleOff = true
                eventQueue.async { [weak self] in self?.setMpvString("sid", "no") }
            }
            return
        }

        let sharedSubs = subInfos.enumerated().map { index, info in
            SubtitleTrack(
                index: Int32(index),
                id: String(info.id),
                label: info.title.isEmpty ? info.lang : info.title,
                language: info.lang.isEmpty ? nil : info.lang,
                isSelected: info.selected,
                isForced: info.forced
            )
        }
        let match = PlayerTrackSelectionKt.findPreferredSubtitleTrackIndex(
            tracks: sharedSubs, targets: plan.targets, mode: plan.mode, selectedAudioTrack: effectiveAudioTrack
        )
        let matchId = match >= 0 ? Int64(subInfos[Int(match)].id) : nil
        // Final = later loads cannot change the pick (`MPVSubtitleAutoSelectGate`): the match is in
        // the top language, that language has no pt/es variant tie-break, and it is not a forced
        // track a full one arriving later would replace.
        var matchIsFinal = false
        if match >= 0, let top = plan.targets.first {
            let normalizedTop = SubtitleLanguageMatching.shared.normalizeLanguageCode(lang: top)
            let topOnly = PlayerTrackSelectionKt.findPreferredSubtitleTrackIndex(
                tracks: sharedSubs, targets: [top], mode: plan.mode, selectedAudioTrack: effectiveAudioTrack
            )
            matchIsFinal = topOnly == match
                && !["pt", "pt-br", "es", "es-419"].contains(normalizedTop)
                && (plan.mode == .forcedOnly || !subInfos[Int(match)].forced)
        }
        switch MPVSubtitleAutoSelectGate.decide(matchId: matchId, matchIsFinal: matchIsFinal,
                                                forcedOnly: plan.mode == .forcedOnly,
                                                preferredLoadsPending: preferredLoadsPending,
                                                sideLoadActive: sideLoadActive,
                                                noTargets: plan.targets.isEmpty) {
        case .select(let sid):
            didAutoSelectSubtitles = true
            eventQueue.async { [weak self] in self?.setMpvInt("sid", sid) }
        case .off(let final):
            // Forced-only plan with no forced track in that language, or no target language at
            // all ("No subtitles", BUG-171): keep subtitles off.
            if final { didAutoSelectSubtitles = true }
            guard !didApplyAutoSubtitleOff else { break }
            didApplyAutoSubtitleOff = true
            eventQueue.async { [weak self] in self?.setMpvString("sid", "no") }
        case .wait:
            break
        case .done:
            didAutoSelectSubtitles = true
        }
    }

    private func trackLabel(index: Int, fallbackId: Int) -> String {
        let lang = (getString("track-list/\(index)/lang") ?? "").trimmingCharacters(in: .whitespaces)
        let title = (getString("track-list/\(index)/title") ?? "").trimmingCharacters(in: .whitespaces)
        let codec = (getString("track-list/\(index)/codec") ?? "").trimmingCharacters(in: .whitespaces)
        var parts = [lang, title].filter { !$0.isEmpty }
        var label = parts.isEmpty ? String(localized: "Track \(fallbackId)") : parts.joined(separator: " \u{00B7} ")
        if !codec.isEmpty { label += " (\(codec))" }
        return label
    }

    private func selectAudio(_ id: Int) {
        didUserSelectAudio = true
        guard mpv != nil else { return }
        eventQueue.async { [weak self] in
            guard let self, let mpv = self.mpv else { return }
            var v = Int64(id)
            mpv_set_property(mpv, "aid", MPV_FORMAT_INT64, &v)
        }
        refreshTracksAsync()
    }

    /// Once the file is loaded: side-load stream-provided subtitles and kick off an addon subtitle fetch.
    private func onFileLoaded() {
        guard !fileLoaded else { return }
        fileLoaded = true
        // Restore any subtitle delay saved for this exact video (per title/episode, per profile —
        // beta.15 §B2). `setSubtitleDelay` re-saves the same value, which is a harmless no-op.
        if let storedMs = PlayerTrackPreferenceStorage.shared.loadSubtitleDelayMs(videoId: context.videoId) {
            setSubtitleDelay(Double(storedMs.intValue) / 1000.0)
        }
        // Audio delay persists the same way (per title/episode, per profile). P5 N1: a stream's
        // `behaviorHints.audioDelayMs` becomes the base and is applied WITHOUT saving.
        let storedAudioMs = PlayerTrackPreferenceStorage.shared.loadAudioDelayMs(videoId: context.videoId)
        audioDelayParts = AudioDelayParts(
            savedMs: Int32(storedAudioMs?.intValue ?? 0),
            streamMs: context.streamAudioDelayMs.map { KotlinInt(int: Int32($0)) },
            sessionAdjustMs: 0
        )
        if storedAudioMs != nil || context.streamAudioDelayMs != nil {
            let totalMs = Int(StreamAudioDelay.shared.totalMs(parts: audioDelayParts))
            print("[AudioDelay] base=\(context.streamAudioDelayMs != nil ? "stream" : "saved") total=\(totalMs)")
            setMpvDouble("audio-delay", Double(totalMs) / 1000.0)
            state.audioDelaySec = Double(totalMs) / 1000.0
        }
        state.audioDelayLimitSec = Double(StreamAudioDelay.shared.uiLimitMs(parts: audioDelayParts)) / 1000.0
        // P5 B20: restore Boost (the Audio Mode filter is applied on MPV_EVENT_AUDIO_RECONFIG).
        let fx = PlayerAudioEffects.storedState()
        state.audioEffects = fx
        if fx.boostDb > 0 { setMpvDouble("volume", PlayerAudioEffects.volumePercent(boostDb: fx.boostDb)) }
        // P5 B23: a remembered speed for this show (series only; movies never load or show it).
        if context.season != nil || context.episode != nil {
            state.rememberSpeedAvailable = true
            if let saved = PlayerTrackPreferenceStorage.shared.loadPlaybackSpeed(parentMetaId: context.parentMetaId)?.doubleValue {
                state.rememberSpeed = true
                setSpeed(saved)
            }
        }
        for sub in returnExternalSubtitles {
            subAdd(url: sub.url, title: sub.name ?? sub.language, lang: sub.language, rank: 0)
        }
        context.fetchAddonSubtitlesForPlayback()
        // A stream-picker prefetch may already have completed (the fetch call above then no-ops,
        // and the flow watcher's replay fired before fileLoaded was set) — side-load what's there.
        // Key check: never side-load a lingering list that belongs to a different title.
        sideLoadCompletedAddonSubtitles()
        applySubtitleStyle()
        // Picture fit from the synced resize mode (the phone shares it); Stretch never persists.
        let startAspect = PlayerAspectMode.initial(syncedName: playerSettings?.resizeMode.name)
        aspectWriteback = AspectWriteback(start: startAspect)
        applyAspect(startAspect)
        if displayModeHoldStartedAt != nil {
            print("[DisplayMode] params poll start")
            awaitVideoParamsThenSwitchDisplayMode()
        } else {
            applyDisplayCriteriaIfEnabled()
        }
        fetchSkipSegments()
        #if DEBUG
        applySmokeSkipInterval()
        #endif
        // Code r3-3: a return-started controller starts its sessions only after the replaced one's
        // stops settled (one stop at the held position, then this session's start).
        // (Every controller of the screen, r4 re-read: a local retry may follow a replaced controller
        // whose stops are still settling; an idle chain runs it at once.)
        chain.whenIdle { [weak self] in self?.startTrackingSessions() }
        applyReturnTuningAfterLoad()
        armReturnSubtitleDeadline()
    }

    // MARK: - Match content frame rate (AVDisplayManager)

    // The window's display criteria go through `lease` (spec-mpv-return §3.6, M9): it records the
    // window and the owner, and a controller clears only what it owns.

    /// Ask tvOS to switch the display mode to the content's native frame rate (and dynamic range,
    /// when mpv reports BT.2020/PQ/HLG). Public-API path for non-AVAsset players: build a
    /// `CMVideoFormatDescription` from mpv's reported params and use
    /// `AVDisplayCriteria(refreshRate:formatDescription:)`. Requires the user's tvOS
    /// Settings > Video and Audio > Match Content to allow frame-rate matching.
    private func applyDisplayCriteriaIfEnabled() {
        guard UserDefaults.standard.bool(forKey: PlayerTuning.matchFrameRateKey) else { return }
        // Poll (off-main, the hold's poll without the hold) until the decoder reports its colour
        // params, then set the criteria once. A one-shot read at FILE_LOADED comes back with no
        // primaries or gamma, so an HDR title asked for an SDR mode: the queue-stall fix
        // (2026-10-18) made that read prompt on gpu-next, where nothing holds the start, and the
        // TV stayed SDR (`criteria … primaries=- gamma=-`). Before, the stalled queue had delayed
        // the read until the params happened to be there. Its 20 s are the whole window: the
        // latch stops the hold's late retry from adding 20 s more (review r2 P3).
        lateParamsPollStarted = true
        awaitVideoParamsThenSwitchDisplayMode(deadline: ProcessInfo.processInfo.systemUptime + 20)
    }

    @discardableResult
    private func applyDisplayCriteria(
        fps: Double, width: Int, height: Int, codecName: String, primaries: String, gamma: String
    ) -> Bool {
        guard fps > 10, let window = view.window else { return false }
        guard width > 0, height > 0 else { return false }

        let codecType: CMVideoCodecType =
            (codecName.contains("hevc") || codecName.contains("265")) ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264

        var extensions: [CFString: Any] = [:]
        if primaries.contains("2020") {
            extensions[kCMFormatDescriptionExtension_ColorPrimaries] = kCMFormatDescriptionColorPrimaries_ITU_R_2020
            extensions[kCMFormatDescriptionExtension_YCbCrMatrix] = kCMFormatDescriptionYCbCrMatrix_ITU_R_2020
        }
        if gamma.contains("pq") {
            extensions[kCMFormatDescriptionExtension_TransferFunction] = kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ
        } else if gamma.contains("hlg") {
            extensions[kCMFormatDescriptionExtension_TransferFunction] = kCMFormatDescriptionTransferFunction_ITU_R_2100_HLG
        }

        var formatDescription: CMFormatDescription?
        let status = CMVideoFormatDescriptionCreate(
            allocator: kCFAllocatorDefault,
            codecType: codecType,
            width: Int32(width),
            height: Int32(height),
            extensions: extensions.isEmpty ? nil : extensions as CFDictionary,
            formatDescriptionOut: &formatDescription
        )
        guard status == noErr, let formatDescription else { return false }

        lease.apply(AVDisplayCriteria(refreshRate: Float(fps), formatDescription: formatDescription),
                    window: window, token: leaseToken)
        print("[DisplayMode] criteria fps=\(String(format: "%.3f", fps)) \(width)x\(height) codec=\(codecName) primaries=\(primaries.isEmpty ? "-" : primaries) gamma=\(gamma.isEmpty ? "-" : gamma)")
        return true
    }

    // MARK: - BUG-170: hold the start for the display-mode switch
    //
    // Steven (rc5, mpv): films started SDR and switched to HDR ~10 s in. The criteria used to be
    // set once at FILE_LOADED, before the first frame decoded, so `video-params/primaries`/`gamma`
    // were still empty: tvOS switched to SDR at the frame rate, and HDR only arrived later through
    // mpv's own colour hint, as a second mode switch mid-playback. Now, with Match Content on, the
    // file loads PAUSED, the criteria wait for the first decoded frame's real colour params, and
    // playback starts once tvOS reports the switch finished (or a cap passes). The loading overlay
    // stays up throughout (the hold counts as buffering). `debug.displayModeHoldOff` = old behaviour.

    /// `systemUptime` the hold began; nil when not holding (never started, released, or the user
    /// took over with Play/Pause).
    private var displayModeHoldStartedAt: TimeInterval?
    /// Set in `setupMpv`. On `gpu-next` a file held paused before its first frame wedged this
    /// player's mpv queue (Batch E device pass 10-18, DV P5 MP4: no stats, criteria or harvest
    /// after the release), so there is no hold there: the criteria follow the colour params mid-play
    /// as before BUG-170.
    private var usesGpuNext = false

    private func beginDisplayModeHoldIfNeeded() {
        // spec-mpv-return §3.6: a fresh controller that took the old one's criteria already has the
        // TV in its mode: no hold (and the same criteria are applied again later, no switch).
        if lease.holdsCriteria, lease.owner == leaseToken {
            print("[DisplayMode] hold skipped: criteria held from the replaced controller")
            return
        }
        guard UserDefaults.standard.bool(forKey: PlayerTuning.matchFrameRateKey),
              !UserDefaults.standard.bool(forKey: "debug.displayModeHoldOff"),
              !usesGpuNext,
              let window = view.window,
              window.avDisplayManager.isDisplayCriteriaMatchingEnabled else { return }
        displayModeHoldStartedAt = ProcessInfo.processInfo.systemUptime
        state.displayModeHolding = true
        setFlag("pause", true)
        print("[DisplayMode] hold begin")
        // A hard cap on the whole hold, independent of FILE_LOADED and the params poll: a DV P5 MP4
        // on gpu-next sat paused on the loading screen indefinitely (Batch E device pass 10-18,
        // Dune WEB-DL "Dolby Vision TV"; no release line, no file-loaded work). Params (3 s) +
        // switch (6 s) fit inside it.
        let started = displayModeHoldStartedAt
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.displayModeHoldCapSeconds) { [weak self] in
            guard let self, let started, self.displayModeHoldStartedAt == started else { return }
            self.releaseDisplayModeHold(reason: "hold-cap fileLoaded=\(self.fileLoaded ? 1 : 0)")
        }
    }

    static let displayModeHoldCapSeconds: TimeInterval = 10

    /// Bumped by `clearDisplayCriteria` (teardown, a cover): a params poll started before it must
    /// not set the window's criteria again afterwards (review r1 P3).
    private var displayCriteriaEpoch = 0

    /// After FILE_LOADED: wait (off-main) for the decoder's colour params, then set the criteria
    /// once with everything known. Holding: up to 3 s, then the start is released and the poll
    /// keeps going WITHOUT the hold (up to 20 s more), so a slow first frame (a remote 4K remux with
    /// a resume seek) still gets its mode, just mid-play like before (review r1 P2).
    private func awaitVideoParamsThenSwitchDisplayMode(deadline: TimeInterval? = nil, epoch: Int? = nil) {
        let deadline = deadline ?? ProcessInfo.processInfo.systemUptime + 3
        let epoch = epoch ?? displayCriteriaEpoch
        eventQueue.asyncAfter(deadline: .now() + 0.1) { [weak self] in
            guard let self, self.mpv != nil else { return }
            let width = self.getInt("video-params/w")
            let gamma = (self.getString("video-params/gamma") ?? "").lowercased()
            let ready = width > 0 && !gamma.isEmpty
            #if DEBUG
            // Only the outcome: a tick line every 100 ms drowned the log (review r2 P3).
            if ready || ProcessInfo.processInfo.systemUptime >= deadline {
                NSLog("[MPVQueue] params poll read w=%d gamma=%@ ready=%d", width, gamma, ready ? 1 : 0)
            }
            #endif
            if !ready && ProcessInfo.processInfo.systemUptime < deadline {
                self.awaitVideoParamsThenSwitchDisplayMode(deadline: deadline, epoch: epoch)
                return
            }
            let fps = self.getDouble("container-fps")
            let height = self.getInt("video-params/h")
            let codecName = (self.getString("video-codec") ?? "").lowercased()
            let primaries = (self.getString("video-params/primaries") ?? "").lowercased()
            DispatchQueue.main.async {
                guard epoch == self.displayCriteriaEpoch, self.fileLoaded, self.mpv != nil else {
                    print("[DisplayMode] params poll dropped epoch=\(epoch == self.displayCriteriaEpoch ? 1 : 0) fileLoaded=\(self.fileLoaded ? 1 : 0)")
                    return
                }
                guard ready else {
                    // Params missed the hold's window: play now, keep polling for the mode.
                    self.releaseDisplayModeHold(reason: "no-params")
                    if !self.lateParamsPollStarted {
                        self.lateParamsPollStarted = true
                        self.awaitVideoParamsThenSwitchDisplayMode(
                            deadline: ProcessInfo.processInfo.systemUptime + 20, epoch: epoch)
                    }
                    return
                }
                let applied = self.applyDisplayCriteria(fps: fps, width: width, height: height,
                                                        codecName: codecName, primaries: primaries, gamma: gamma)
                guard self.displayModeHoldStartedAt != nil else { return }   // user took over, or late poll
                guard applied else { self.releaseDisplayModeHold(reason: "no-criteria"); return }
                self.waitForDisplayModeSwitch(appliedAt: ProcessInfo.processInfo.systemUptime, sawSwitch: false)
            }
        }
    }

    /// One late (non-holding) params poll per controller.
    private var lateParamsPollStarted = false

    /// Main thread. A switch may take a moment to start; give it 0.6 s to show up, then hold until
    /// it ends. Capped at 6 s so a TV that never reports can't stall playback.
    private func waitForDisplayModeSwitch(appliedAt: TimeInterval, sawSwitch: Bool) {
        guard displayModeHoldStartedAt != nil else { return }
        let elapsed = ProcessInfo.processInfo.systemUptime - appliedAt
        let switching = view.window?.avDisplayManager.isDisplayModeSwitchInProgress ?? false
        if elapsed >= 6 { releaseDisplayModeHold(reason: "cap"); return }
        if !switching && (sawSwitch || elapsed >= 0.6) {
            releaseDisplayModeHold(reason: sawSwitch ? "switched" : "no-switch")
            return
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
            self?.waitForDisplayModeSwitch(appliedAt: appliedAt, sawSwitch: sawSwitch || switching)
        }
    }

    private func releaseDisplayModeHold(reason: String) {
        guard let started = displayModeHoldStartedAt else { return }
        displayModeHoldStartedAt = nil
        state.displayModeHolding = false
        print("[DisplayMode] release reason=\(reason) held=\(Int((ProcessInfo.processInfo.systemUptime - started) * 1000))ms")
        guard mpv != nil else { return }
        // spec-mpv-return §3.3: the hold releases to what the viewer last asked for (a return start
        // that is paused stays paused); checked on the queue against a park (M7).
        let pause = !desiredPlaying
        updateProps { $0.paused = pause }
        gatedOnQueue(.unpause, site: "release", pausing: pause) { $0.setFlag("pause", pause) }
        refreshState()
    }

    private func clearDisplayCriteria() {
        displayCriteriaEpoch &+= 1
        // Only what this controller owns: after a replacement's transfer the fresh one owns it.
        lease.clear(token: leaseToken)
    }

    // MARK: - Trakt scrobbling
    //
    // Simplified vs. mobile: scrobble "start" once when the file loads, "stop" once with the final
    // progress when the player goes away (Trakt marks the item watched at >= 80%). The shared repo
    // resolves IMDB/TMDB ids itself and silently no-ops when Trakt isn't connected.

    private func startTraktScrobble() {
        guard !traktScrobbleRequested else { return }
        // Error/placeholder clips (debrid cache-sync stubs, error videos) must not
        // open a Trakt session — mirrors the shared short-placeholder guard.
        if WatchingPoliciesKt.isShortPlaceholderDuration(durationMs: Int64(state.durationSec * 1000)) { return }
        traktScrobbleRequested = true
        TraktScrobbleRepository.shared.buildItem(
            contentType: context.contentType,
            parentMetaId: context.parentMetaId,
            videoId: context.videoId,
            title: context.title,
            seasonNumber: context.season.map { KotlinInt(int: Int32($0)) },
            episodeNumber: context.episode.map { KotlinInt(int: Int32($0)) },
            episodeTitle: nil,
            releaseInfo: nil
        ) { [weak self] item, _ in
            // Suspend completions can land off-main; hop before touching controller state.
            DispatchQueue.main.async {
                guard let self, let item, !self.traktSessionClosed else { return }
                // spec-mpv-return §3.6: a parked controller, or one whose creation owner is no longer
                // the current identity, starts nothing.
                guard self.parkBox.allows(.trackerWrite, issuedGeneration: self.parkBox.generation),
                      self.returnHandoff == nil || self.creationOwner == PlaybackIdentity.current() else {
                    print("[MPVReturn] trakt start refused parked=\(self.parkBox.parked ? 1 : 0)")
                    return
                }
                #if DEBUG
                self.debugWrites += 1
                #endif
                self.traktScrobbleItem = item
                // Code r6-3: through the order, so a stop never overtakes this start.
                self.traktOrder.start(percent: self.currentProgressPercent()) { percent, done in
                    TraktScrobbleRepository.shared.scrobbleStart(
                        profileId: ActiveProfileProvider.shared.activeProfileId, item: item, progressPercent: percent
                    ) { _ in Task { @MainActor in done() } }
                }
            }
        }
    }

    /// `atSec`: the position the teardown latch chose (the held one when replaced, r3-3); every stop
    /// below uses it, never `state.positionSec` directly.
    /// Trakt and the other trackers, after `onFileLoaded` (a return start: once the chain is idle).
    private func startTrackingSessions() {
        guard mpv != nil, !traktSessionClosed else { return }
        startTraktScrobble()
        // spec-mpv-return §3.6: the tracker start runs only for an unparked controller whose creation
        // owner is the current identity.
        if parkBox.allows(.trackerWrite, issuedGeneration: parkBox.generation),
           returnHandoff == nil || creationOwner == PlaybackIdentity.current() {
            trackerScrobble.start(positionSec: reportedOrClockSec, durationSec: state.durationSec)
        } else {
            print("[MPVReturn] tracker start refused parked=\(parkBox.parked ? 1 : 0)")
        }
    }

    private func stopTraktScrobble(atSec: Double) {
        // The other trackers close on the same two teardown paths (viewDidDisappear + deinit);
        // idempotent, and independent of whether a Trakt item was ever built. Code r3-3: a replaced
        // controller's stops hold the chain (which keeps the tracker session alive) until they settle.
        let replaced: Bool = { if case .replaced = teardownStop.disposition { return true }; return false }()
        let tracker = trackerScrobble
        let trackerSettled: (@MainActor () -> Void)? = replaced
            ? chain.hold(tracker, onAbandon: { tracker.abandonDeferredStop() }) : nil
        trackerScrobble.stop(positionSec: atSec, durationSec: state.durationSec, isLive: holdsLiveProgress,
                             settled: trackerSettled)
        traktSessionClosed = true
        let item = traktScrobbleItem
        traktScrobbleItem = nil
        #if DEBUG
        if item != nil { debugWrites += 1 }
        #endif
        // A session can open before a placeholder's short duration is known, or before the stream
        // reads live: close it at 0% so Trakt never marks the stub or the live stream watched.
        // Code r6-3: through the order (deferred behind an in-flight start, owner re-checked there);
        // a replaced controller's stop holds the chain, which keeps the order alive, until it completed.
        let percent = Float(TrackerScrobblePolicy.stopPercent(positionSec: atSec, durationSec: state.durationSec,
                                                              isLive: holdsLiveProgress))
        let send: TraktScrobbleOrder.Send? = item.map { item in
            { percent, done in
                TraktScrobbleRepository.shared.scrobbleStop(
                    profileId: ActiveProfileProvider.shared.activeProfileId, item: item, progressPercent: percent
                ) { _ in Task { @MainActor in done() } }
            }
        }
        let order = traktOrder
        order.stop(percent: percent, send: send,
                   settled: replaced ? chain.hold(order, onAbandon: { order.abandonDeferredStop() }) : nil)
    }

    private func currentProgressPercent() -> Float {
        let duration = state.durationSec
        guard duration > 0 else { return 0 }
        return Float(min(100, max(0, reportedOrClockSec / duration * 100)))
    }

    // MARK: - Subtitle appearance (mirrors the mobile libmpv mapping)

    /// Push the user's subtitle style into libmpv. Colors are `SubtitleColor` argb longs (0xAARRGGBB);
    /// the size/outline/border-style formulas match `PlayerEngine.android`'s `applySubtitleStyle`.
    private func applySubtitleStyle() {
        guard mpv != nil, let style = playerSettings?.subtitleStyle else { return }
        setMpvString("sub-ass-override", "no")
        setMpvString("sub-color", mpvColorString(style.textColor))
        setMpvString("sub-back-color", mpvColorString(style.backgroundColor))
        setMpvString("sub-outline-color", mpvColorString(style.outlineColor))
        setMpvString("sub-border-color", mpvColorString(style.outlineColor))
        setMpvString("sub-border-style", subtitleBorderStyle(style))
        setMpvString("sub-bold", style.bold ? "yes" : "no")
        setMpvInt("sub-font-size", subtitleFontSize(style))
        let outline = subtitleOutlineSize(style)
        setMpvInt("sub-outline-size", outline)
        setMpvInt("sub-border-size", outline)
        setMpvInt("sub-pos", Int64(max(0, min(100, 100 - Int(style.bottomOffset) / 10))))
        setMpvString("sub-filter-sdh", style.stripSdh ? "yes" : "no")
        setMpvString("sub-filter-sdh-harder", style.stripSdh ? "yes" : "no")
    }

    private func mpvColorString(_ argb: Int64) -> String {
        let a = (argb >> 24) & 0xFF, r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF
        return String(format: "#%02X%02X%02X%02X", a, r, g, b)
    }

    private func subtitleFontSize(_ s: SubtitleStyleState) -> Int64 {
        let scaled = Int(Double(s.fontSizeSp) * (55.0 / 18.0))
        return Int64(max(36, min(122, scaled)))
    }

    private func subtitleOutlineSize(_ s: SubtitleStyleState) -> Int64 {
        guard s.outlineEnabled else { return 0 }
        return Int64(max(1, Int(Double(s.outlineWidth) * 1.5)))
    }

    private func subtitleBorderStyle(_ s: SubtitleStyleState) -> String {
        if s.outlineEnabled { return "outline-and-shadow" }
        let backgroundAlpha = (s.backgroundColor >> 24) & 0xFF
        return backgroundAlpha > 0 ? "opaque-box" : "outline-and-shadow"
    }

    #if DEBUG
    /// Sim-harness trace for the proactive `alang` audio preference (`debug.mpvAlangTrace`).
    private func alangTrace(_ message: @autoclosure () -> String) {
        guard UserDefaults.standard.bool(forKey: "debug.mpvAlangTrace") else { return }
        print("[MPVAlang] \(message())")
    }
    #else
    private func alangTrace(_ message: @autoclosure () -> String) {}
    #endif

    private func setMpvString(_ name: String, _ value: String) {
        guard let mpv else { return }
        checkError(mpv_set_property_string(mpv, name, value))
    }

    private func setMpvInt(_ name: String, _ value: Int64) {
        guard let mpv else { return }
        var v = value
        mpv_set_property(mpv, name, MPV_FORMAT_INT64, &v)
    }

    /// Fetch intro/recap/outro segments for a series episode, or IntroDB credits/post-credits
    /// segments for a movie (upstream cbe4dc0a). Works for anime out of the box (AniSkip/AnimeSkip);
    /// other content needs an `INTRO_DB_URL` configured. `requireSkipIntroEnabled: false` bypasses
    /// the mobile settings gate. The full list is kept — `post-credits` intervals never get a chip
    /// but are skip targets and drive the up-next hold.
    private func fetchSkipSegments() {
        if let season = context.season, let episode = context.episode {
            SkipIntroRepository.shared.getSkipIntervalsForContentId(
                // Routes kitsu:/mal: anime ids to the anime providers; everything else keeps the
                // IMDB path. parentMetaId carries the prefix for addon-sourced anime.
                contentId: context.parentMetaId,
                season: Int32(season),
                episode: Int32(episode),
                // Respect the Settings > Playback "Skip Intro" toggle (skipIntroEnabled).
                requireSkipIntroEnabled: true
            ) { [weak self] intervals, _ in
                guard let intervals else { return }
                DispatchQueue.main.async { self?.applyApiSkipIntervals(intervals) }
            }
        } else if context.contentType.lowercased() == "movie" {
            SkipIntroRepository.shared.getMovieSkipIntervals(
                contentId: context.parentMetaId,
                videoId: context.videoId,
                requireSkipIntroEnabled: true
            ) { [weak self] intervals, _ in
                guard let intervals else { return }
                DispatchQueue.main.async { self?.applyApiSkipIntervals(intervals) }
            }
        }
    }

    /// Main: the provider fetch answered.
    private func applyApiSkipIntervals(_ intervals: [SkipInterval]) {
        skipSources.api = intervals
        applyMergedSkipIntervals()
    }

    /// Main: the chapter list or the duration was published. Recomputes the chapter-derived
    /// intervals only when the pair changed (`ChapterSkipFeed`), and re-merges only when they did.
    private func updateChapterSkipIntervals(durationSec: Double) {
        let settings = playerSettings ?? PlayerSettingsRepository.shared.uiState.value_ as? PlayerSettingsUiState
        guard let next = chapterSkipFeed.update(chapters: state.transport.chapters, durationSec: durationSec,
                                                skipIntroEnabled: settings?.skipIntroEnabled ?? false) else { return }
        skipSources.chapters = next
        applyMergedSkipIntervals()
    }

    private func applyMergedSkipIntervals() {
        applySkipIntervals(skipSources.merged(isMovie: SkipIntervalSources.isMovie(contentType: context.contentType)))
    }

    #if DEBUG
    /// `debug.mpvSmokeSkipInterval` = "start,end,type" (smoke harness only): one synthetic interval.
    private var smokeSkipActive = false
    private func applySmokeSkipInterval() {
        guard UserDefaults.standard.string(forKey: "debug.mpvSmokeURL") != nil,
              let raw = UserDefaults.standard.string(forKey: "debug.mpvSmokeSkipInterval") else { return }
        let parts = raw.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }
        guard parts.count == 3, let start = Double(parts[0]), let end = Double(parts[1]) else { return }
        smokeSkipActive = true
        applySkipIntervals([SkipInterval(startTime: start, endTime: end, type: parts[2], provider: "smoke")], isSmoke: true)
    }
    #endif

    /// The one sink for the merged list: planner, up-next hold (`state.skipIntervals`) and bar spans.
    private func applySkipIntervals(_ intervals: [SkipInterval], isSmoke: Bool = false) {
        #if DEBUG
        // The smoke interval stands: neither the real fetch's (empty) answer nor a chapter
        // re-merge may replace it.
        if smokeSkipActive, !isSmoke { return }
        #endif
        skipPlanner.setIntervals(intervals)
        // A visible chip may point at an interval the re-merge moved or removed: re-evaluate now
        // (keyed timer kept) instead of leaving a stale target up until the next tick.
        if state.skipPrompt != nil {
            let snap = cachedProps()
            updateSkipPrompt(position: snap.position, duration: snap.duration, paused: snap.paused)
        }
        state.skipIntervals = intervals
        state.transport.skipSpans = intervals.compactMap { interval in
            // Post-credits intervals are skip targets only, never drawn on the bar.
            guard interval.type.trimmingCharacters(in: .whitespaces).lowercased() != "post-credits" else { return nil }
            return TransportSpan(start: interval.startTime, end: interval.endTime, kind: interval.type)
        }
    }

    /// The repository's add-on list for THIS title, side-loaded (`addedSubtitleUrls` dedupes). Key
    /// check: never side-load a lingering list that belongs to a different title. W3 (5a): also run
    /// when the search ends after the file loaded, so files that arrived before `FILE_LOADED` are
    /// not lost when no later list emission follows.
    private func sideLoadCompletedAddonSubtitles() {
        guard (SubtitleRepository.shared.completedRequest.value_ as? String)
                == SubtitleRepository.shared.requestKey(type: context.contentType, videoId: context.videoId)
        else { return }
        let subs = SubtitleRepository.shared.addonSubtitles.value_ as? [AddonSubtitle] ?? []
        let kept = subs.isEmpty ? [] : addAddonSubtitles(subs)
        // spec-mpv-return §3.3: the completed list is what this controller will load (the stream's
        // own files too); a return pick missing from it falls back to the automatic choice.
        if fileLoaded, pendingSubtitlePick?.isPending == true {
            resolvePendingSubtitlePick(.searchEnded(urls: Set(kept).union(returnExternalSubtitles.map(\.url))))
        }
    }

    @discardableResult
    private func addAddonSubtitles(_ subs: [AddonSubtitle]) -> [String] {
        guard fileLoaded else { return [] }
        // "Show only preferred languages": same shared filter the native path and the mobile
        // runtime apply, so the setting isn't engine-dependent.
        let kept = playerSettings.map {
            PlayerTrackSelectionKt.filterAddonSubtitlesForSettings(subtitles: subs, settings: $0)
        } ?? subs
        // Preferred-language files load first: they are what the auto selection looks for, and
        // it waits for them while they load (`MPVSubtitleAutoSelectGate`).
        let targets = playerSettings.map { PlayerTrackSelectionKt.preferredSubtitleTargetsForSettings(settings: $0) } ?? []
        subAdd(kept.map { sub in
            MPVSubtitleSideLoadQueue.Job(
                source: sub.url, title: sub.display, lang: sub.language,
                rank: targets.firstIndex { SubtitleLanguageMatching.shared.matchesLanguageCode(language: sub.language, target: $0) }
            )
        })
        return kept.map(\.url)
    }

    private func subAdd(url: String, title: String, lang: String, rank: Int?) {
        subAdd([MPVSubtitleSideLoadQueue.Job(source: url, title: title, lang: lang, rank: rank)])
    }

    /// Main. Hands the new files to the side-load queue on `eventQueue`, which runs `sub-add`
    /// asynchronously, one file at a time (`MPVSubtitleSideLoadQueue`): a synchronous `sub-add`
    /// downloads the file before it returns and held the queue for minutes on a long add-on list.
    private func subAdd(_ jobs: [MPVSubtitleSideLoadQueue.Job]) {
        guard mpv != nil else { return }
        var direct: [MPVSubtitleSideLoadQueue.Job] = []
        for job in jobs where !addedSubtitleUrls.contains(job.source) {
            addedSubtitleUrls.insert(job.source)
            let url = job.source
            // Credential leak guard (Codex round 4, P1): with credential-class stream headers set
            // globally on this handle, an in-core `sub-add <http url>` would send them to the
            // subtitle host. Download the file ourselves WITHOUT those headers and hand mpv a local
            // path instead. Only this rare credential case takes the new path — header-free and
            // benign-header (Referer/UA) streams keep the exact in-core behavior below.
            if streamHeadersCarryCredentials,
               let remote = URL(string: url), remote.scheme == "http" || remote.scheme == "https" {
                subtitleHandoffsInFlight += 1
                URLSession.shared.dataTask(with: remote) { [weak self] data, _, error in
                    guard let self else { return }
                    guard let data, error == nil, !data.isEmpty else {
                        NSLog("[MPVPlayer] credential-scoped subtitle fetch failed — skipping side-load")
                        DispatchQueue.main.async {
                            self.resolvePendingSubtitlePick(.sideLoadFailed(originalURL: url))
                            self.subtitleHandoffArrived()
                        }
                        return
                    }
                    let ext = remote.pathExtension.isEmpty ? "srt" : remote.pathExtension
                    let local = FileManager.default.temporaryDirectory
                        .appendingPathComponent("mpv-sub-\(UUID().uuidString).\(ext)")
                    do {
                        try data.write(to: local)
                    } catch {
                        NSLog("[MPVPlayer] credential-scoped subtitle write failed — skipping side-load")
                        DispatchQueue.main.async {
                            self.resolvePendingSubtitlePick(.sideLoadFailed(originalURL: url))
                            self.subtitleHandoffArrived()
                        }
                        return
                    }
                    let localJob = MPVSubtitleSideLoadQueue.Job(source: local.path, title: job.title,
                                                                 lang: job.lang, rank: job.rank, originalSource: url)
                    self.handOffSubtitleSideLoads([localJob], counted: true)
                }.resume()
                continue
            }
            direct.append(job)
        }
        guard !direct.isEmpty else { return }
        subtitleHandoffsInFlight += 1
        handOffSubtitleSideLoads(direct, counted: true)
    }

    /// Any thread. Queues the jobs on `eventQueue`, then (when `counted`) settles the hand-off
    /// counter on main once they are in the queue, where the next walk sees them.
    private func handOffSubtitleSideLoads(_ jobs: [MPVSubtitleSideLoadQueue.Job], counted: Bool) {
        #if DEBUG
        let delay = MPVReturnDebug.subtitleSideLoadDelaySec
        #else
        let delay = 0.0
        #endif
        eventQueue.asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self else { return }
            if self.mpv != nil {
                for job in jobs { self.subtitleSideLoads.enqueue(job) }
                self.pumpSubtitleSideLoads()
            }
            // Strong hop to main (critique C13): `deinit` can never run on `eventQueue`.
            if counted { DispatchQueue.main.async { self.subtitleHandoffArrived() } }
        }
    }

    /// Main. A hand-off reached the queue (or was dropped): when it was the last one, walk once so
    /// a selection that waited on it can be decided.
    private func subtitleHandoffArrived() {
        subtitleHandoffsInFlight = max(0, subtitleHandoffsInFlight - 1)
        if subtitleHandoffsInFlight == 0, fileLoaded { refreshTracksAsync() }
    }

    /// `eventQueue` only, never from inside `drainEvents` (it drains). Closes the finished load's
    /// attribution window and issues the next `sub-add`, unless one is still in flight.
    private func pumpSubtitleSideLoads() {
        guard mpv != nil else { return }
        // r2 P3: the fetch's FFmpeg lines (URL-less `tcp:` / `tls:` lines) are buffered while
        // the command runs; drain them before closing its window, so a timed-out subtitle fetch
        // never reads as main-stream network evidence. r3 P3: the same drain also runs BEFORE the
        // next window opens, so lines queued before the command are judged as the main stream's;
        // the window then holds only what that `sub-add` produced. (Same windows as the old
        // synchronous chain: drain, open, command, drain, close.)
        drainEvents()
        guard subtitleSideLoads.inFlight == nil else { return }
        if subtitleLoadWindowOpen {
            subtitleLoadWindowOpen = false
            logRing.subtitleLoadDrained()
        }
        guard let next = subtitleSideLoads.start(now: ProcessInfo.processInfo.systemUptime) else { return }
        subtitleLoadWindowOpen = true
        logRing.subtitleLoadBegan()
        let status = commandAsync(replyId: next.id, "sub-add", args: [next.job.source, "auto", next.job.title, next.job.lang])
        #if DEBUG
        let n = subtitleSideLoads.finished + 1
        if n <= 3 || next.job.preferred || n % MPVSubtitleSideLoadQueue.walkEvery == 0 {
            NSLog("[SubLoad] start n=%ld pref=%d pending=%ld status=%d", n, next.job.preferred ? 1 : 0,
                  subtitleSideLoads.pending.count, status)
        }
        #endif
        if status < 0 {
            // Refused outright (already logged): no reply will come, so move on. The last job
            // still gets its final walk (review r1 P3-1).
            subtitleSideLoads.abandonInFlight()
            if !subtitleSideLoads.isActive { refreshTracksAsync() }
            eventQueue.async { [weak self] in self?.pumpSubtitleSideLoads() }
        }
    }

    /// `eventQueue` only, from `drainEvents`: the side-load in flight finished (or failed).
    private func finishSubtitleSideLoad(replyId: UInt64, error: CInt) {
        guard let finish = subtitleSideLoads.finish(replyId: replyId, now: ProcessInfo.processInfo.systemUptime) else { return }
        checkError(error)
        #if DEBUG
        let n = subtitleSideLoads.finished
        if n <= 3 || finish.job.preferred || n % MPVSubtitleSideLoadQueue.walkEvery == 0 || !subtitleSideLoads.isActive {
            NSLog("[SubLoad] done n=%ld pref=%d took=%ldms err=%d pending=%ld", n, finish.job.preferred ? 1 : 0,
                  Int(finish.tookSec * 1000), error, subtitleSideLoads.pending.count)
        }
        #endif
        if finish.walkTracks { refreshTracksAsync() }
        // spec-mpv-return §3.3: the add-on URL behind the loaded source, and whether it failed.
        let source = finish.job.source, original = finish.job.original, failed = error < 0
        DispatchQueue.main.async {
            if source != original { self.sideLoadOriginalBySource[source] = original }
            if failed { self.resolvePendingSubtitlePick(.sideLoadFailed(originalURL: original)) }
        }
        eventQueue.async { [weak self] in self?.pumpSubtitleSideLoads() }
    }

    private func selectSubtitle(_ id: Int) {
        didUserSelectSubtitle = true
        resolvePendingSubtitlePick(.userPicked)
        guard mpv != nil else { return }
        eventQueue.async { [weak self] in
            guard let self, let mpv = self.mpv else { return }
            if id < 0 {
                self.checkError(mpv_set_property_string(mpv, "sid", "no"))
            } else {
                var v = Int64(id)
                mpv_set_property(mpv, "sid", MPV_FORMAT_INT64, &v)
            }
        }
        refreshTracksAsync()
    }

    // MARK: - Playback speed & A/V-subtitle timing

    private func setSpeed(_ speed: Double) {
        guard mpv != nil else { return }
        if case .scanning = transportInput.mode { return }
        setMpvDouble("speed", speed)
        state.playbackSpeed = speed
        if state.rememberSpeed {
            PlayerTrackPreferenceStorage.shared.savePlaybackSpeed(parentMetaId: context.parentMetaId, speed: speed)
        }
    }

    /// P5 B23: toggles "Remember Speed for This Show". On saves the current speed; off forgets it.
    private func setRememberSpeed(_ on: Bool) {
        guard context.season != nil || context.episode != nil else { return }
        state.rememberSpeed = on
        if on {
            PlayerTrackPreferenceStorage.shared.savePlaybackSpeed(parentMetaId: context.parentMetaId, speed: state.playbackSpeed)
        } else {
            PlayerTrackPreferenceStorage.shared.clearPlaybackSpeed(parentMetaId: context.parentMetaId)
        }
    }

    /// Single source of truth for subtitle re-timing on the mpv path: applies to the running core,
    /// updates the UI state, and persists per title/profile (beta.15 §B1/B2). Called both for user
    /// chip presses and for the persisted-value replay in `onFileLoaded()` — the redundant save on
    /// replay is a same-value no-op.
    private func setSubtitleDelay(_ seconds: Double) {
        guard mpv != nil else { return }
        setMpvDouble("sub-delay", seconds)
        state.subtitleDelaySec = seconds
        let delayMs = Int32((seconds * 1000).rounded())
        PlayerTrackPreferenceStorage.shared.saveSubtitleDelayMs(videoId: context.videoId, delayMs: delayMs)
    }

    /// P5 N1: the user's new total delay. With a stream hint active the change is a session tweak
    /// on top of the hint and is never saved; without one it persists per episode as before.
    private func setAudioDelay(_ seconds: Double) {
        guard mpv != nil else { return }
        audioDelayParts = StreamAudioDelay.shared.applyUserTotal(parts: audioDelayParts, newTotalMs: Int32((seconds * 1000).rounded()))
        let totalSec = Double(StreamAudioDelay.shared.totalMs(parts: audioDelayParts)) / 1000.0
        setMpvDouble("audio-delay", totalSec)
        state.audioDelaySec = totalSec
        state.audioDelayLimitSec = Double(StreamAudioDelay.shared.uiLimitMs(parts: audioDelayParts)) / 1000.0
        if let persist = StreamAudioDelay.shared.persistableMs(parts: audioDelayParts) {
            PlayerTrackPreferenceStorage.shared.saveAudioDelayMs(videoId: context.videoId, delayMs: persist.int32Value)
        }
    }

    /// P5 N1 (product call): with a stream hint active, Reset returns to the hint (drops only the
    /// session tweak), not to 0 s. Without a hint it is the old "set 0" and persists as before.
    private func resetAudioDelay() {
        guard mpv != nil else { return }
        guard let hint = audioDelayParts.streamMs else {
            if StreamAudioDelay.shared.totalMs(parts: audioDelayParts) != 0 { setAudioDelay(0) }
            return
        }
        audioDelayParts = AudioDelayParts(savedMs: audioDelayParts.savedMs, streamMs: hint, sessionAdjustMs: 0)
        let totalSec = Double(StreamAudioDelay.shared.totalMs(parts: audioDelayParts)) / 1000.0
        setMpvDouble("audio-delay", totalSec)
        state.audioDelaySec = totalSec
    }

    // MARK: - Audio effects (P5 B20)

    /// Main. Boost in dB on mpv's `volume` property (volume-max is 320). Persisted device-wide.
    private func setAudioBoost(_ db: Int) {
        guard mpv != nil else { return }
        let boost = PlayerAudioEffects.clampBoost(db)
        UserDefaults.standard.set(boost, forKey: PlayerTuning.boostDbKey)
        setMpvDouble("volume", PlayerAudioEffects.volumePercent(boostDb: boost))
        state.audioEffects.boostDb = boost
    }

    /// Main. Persists the mode, publishes it, and re-applies the `af` filter on `eventQueue`.
    private func setAudioMode(_ mode: PlayerAudioMode) {
        guard mpv != nil else { return }
        UserDefaults.standard.set(mode.rawValue, forKey: PlayerTuning.audioModeKey)
        state.audioEffects.mode = mode
        eventQueue.async { [weak self] in self?.applyAudioFilter() }
    }

    /// `eventQueue` only. Builds the `af` value from the stored mode and the live output layout and
    /// sets it when it differs from the last one applied (the gate also stops an AUDIO_RECONFIG loop).
    private func applyAudioFilter() {
        guard let mpv else { return }
        let mode = PlayerAudioEffects.storedState().mode
        let value = PlayerAudioEffects.afValue(
            mode: mode,
            channels: getString("audio-params/channels"),
            channelCount: getInt("audio-params/channel-count")
        )
        guard value != lastAppliedAf else { return }
        let rc = mpv_set_property_string(mpv, "af", value)
        if rc >= 0 { lastAppliedAf = value }
        print("[AudioFx] af=\(value) rc=\(rc)")
    }

    private func setMpvDouble(_ name: String, _ value: Double) {
        guard mpv != nil else { return }
        var v = value
        mpv_set_property(mpv, name, MPV_FORMAT_DOUBLE, &v)
    }

    // MARK: - Stream info (diagnostics overlay)

    /// Runs on `eventQueue` (many synchronous property reads). `engine` is passed in because
    /// `state` is main-actor.
    private func buildStreamInfo(engine: String, subtitleDelaySec: Double) -> StreamInfoSnapshot {
        var info = StreamInfoSnapshot()
        // Append the active subtitle delay to the Engine row so a device pass can read it without
        // opening the panel (beta.15 §B2) — e.g. "mpv · subs +1.50 s".
        if subtitleDelaySec != 0 {
            let suffix = String(format: "subs %+.2f s", subtitleDelaySec)
            info.engine = engine.isEmpty ? suffix : "\(engine) \u{00B7} \(suffix)"
        } else {
            info.engine = engine
        }
        let w = getInt("video-params/w"), h = getInt("video-params/h")
        if w > 0, h > 0 { info.resolution = "\(w)\u{00D7}\(h)" }
        info.videoCodec = getString("video-codec") ?? ""
        let fps = getDouble("container-fps")
        if fps > 0 { info.fps = String(format: "%.3f fps", fps) }
        info.hwdec = getString("hwdec-current") ?? ""
        let vbr = getDouble("video-bitrate")
        if vbr > 0 { info.videoBitrate = Self.streamInfoRate(vbr / 1_000_000, unit: "Mbps") }
        let audioCodec = getString("audio-codec-name") ?? ""
        let channels = getInt("audio-params/channel-count")
        let sampleRate = getInt("audio-params/samplerate")
        var audioParts = [audioCodec]
        if channels > 0 { audioParts.append("\(channels)ch") }
        if sampleRate > 0 { audioParts.append("\(sampleRate / 1000) kHz") }
        info.audio = audioParts.filter { !$0.isEmpty }.joined(separator: " \u{00B7} ")
        var cacheParts: [String] = []
        let cacheSec = getDouble("demuxer-cache-duration")
        if cacheSec > 0 { cacheParts.append(String(format: "%.0fs buffered", cacheSec.rounded())) }
        let cacheSpeed = getDouble("cache-speed")
        if cacheSpeed > 0 { cacheParts.append(Self.streamInfoRate(cacheSpeed / 1_000_000, unit: "MB/s")) }
        info.cache = cacheParts.joined(separator: " \u{00B7} ")
        return info
    }

    /// BUG-180: rates are rounded before they reach the snapshot, so the equality gate in
    /// `refreshStreamInfoAsync` holds on small wobble: one decimal below 10, whole numbers above.
    nonisolated static func streamInfoRate(_ value: Double, unit: String) -> String {
        value >= 10 ? String(format: "%.0f %@", value.rounded(), unit) : String(format: "%.1f %@", value, unit)
    }

    // MARK: - Watch progress (resume + save)

    private func computeResumePosition() {
        // spec-mpv-return §3.3: a return start (the payload's, or a return-failure retry's) is read
        // first: `.position(p)` resumes exactly at p (0 and <= 10 s included, no saved-progress read),
        // `.live` skips the resume, `.normalStart` is today's rule below.
        switch PlayerReturnResume.decide(returnHandoff?.start ?? context.returnStart) {
        case .at(let p):
            print("[MPVReturn] resume at the held start \(String(format: "%.1f", p)) s")
            pendingResumeSec = p
            resumeTargetSec = p
            return
        case .none:
            return
        case .normal:
            break
        }
        defer { resumeTargetSec = pendingResumeSec }
        // Aether W3-C: an engine that fell back to this one hands over where it was.
        if let p = handoffPositionSec, p.isFinite, p > 0 {
            print("[Failover] mpv resumes at the engine handoff position \(String(format: "%.1f", p)) s")
            pendingResumeSec = p
            return
        }
        // A failure-alert retry resumes where the failed attempt stopped.
        if let s = context.resumeAtSec, s > 10 { pendingResumeSec = s; return }
        // Start Over: play from 0 whatever progress is saved. Not after a native fallback that
        // already played: that session's own saved progress is the point to continue from.
        if context.startFromBeginning, secondsPlayedBeforeFallback <= 0 {
            print("[Failover] start over: ignoring saved progress")
            return
        }
        guard let entry = WatchProgressRepository.shared.progressForVideo(
            videoId: context.videoId,
            parentMetaId: context.parentMetaId,
            seasonNumber: context.season.map { KotlinInt(int: Int32($0)) },
            episodeNumber: context.episode.map { KotlinInt(int: Int32($0)) }
        ), !entry.isCompleted else { return }
        if entry.lastPositionMs > 0 {
            let seconds = Double(entry.lastPositionMs) / 1000.0
            if seconds > 10 { pendingResumeSec = seconds }
        } else if entry.progressFraction > 0 {
            pendingResumeEntry = entry
        }
    }

    private lazy var session = WatchProgressPlaybackSession(
        profileId: ActiveProfileProvider.shared.activeProfileId,
        contentType: context.contentType,
        parentMetaId: context.parentMetaId,
        parentMetaType: context.contentType,
        videoId: context.videoId,
        title: context.title,
        logo: nil,
        poster: context.poster,
        background: context.background,
        seasonNumber: context.season.map { KotlinInt(int: Int32($0)) },
        episodeNumber: context.episode.map { KotlinInt(int: Int32($0)) },
        episodeTitle: nil,
        episodeThumbnail: nil,
        providerName: context.providerName,
        providerAddonId: context.providerAddonId,
        lastStreamTitle: context.streamTitle,
        lastStreamSubtitle: context.streamSubtitle,
        pauseDescription: nil,
        lastSourceUrl: context.persistedSourceUrl
    )

    /// `atSec` nil: the periodic save at the live position, refused while parked (M7). A teardown's
    /// flush passes the latch's position (`MPVTeardownStop`), which may be the held one.
    private func saveProgress(flush: Bool = false, atSec: Double? = nil) {
        guard mpv != nil else { return }
        if atSec == nil, !parkBox.allows(.progressWrite, issuedGeneration: parkBox.generation) { return }
        #if DEBUG
        debugWrites += 1
        #endif
        let duration = state.durationSec
        // r6-1: a periodic save with nothing trustworthy to report writes nothing.
        guard let position = atSec ?? reportedPositionSec else { return }
        // BUG-231: with Trakt as the progress source the resume position lives on Trakt, which
        // learns it from this session's stop. Keep the position as a provisional pending stop
        // (throttled in the outbox, nothing is sent) so a crash or force-quit still leaves one for
        // the next launch. Before the resume gate on purpose: a stream that turns out live (or a
        // placeholder clip) reports 0 here, which makes the outbox drop what this session wrote.
        if let item = traktScrobbleItem {
            TraktScrobbleRepository.shared.noteSessionProgress(
                profileId: ActiveProfileProvider.shared.activeProfileId,
                item: item,
                progressPercent: Float(TrackerScrobblePolicy.stopPercent(positionSec: position, durationSec: duration,
                                                                         isLive: holdsLiveProgress))
            ) { _, _ in }
        }
        guard LivePlaybackPolicy.shouldSaveResume(isLive: holdsLiveResume, positionSec: position, durationSec: duration) else { return }
        if !savedResumeThisSession {
            savedResumeThisSession = true
            resumeEntriesBeforeSession = WatchProgressRepository.shared.localEntriesForVideo(videoId: context.videoId)
        }

        let snapshot = PlayerPlaybackSnapshot(
            isLoading: false,
            isPlaying: !state.isPaused,
            isEnded: false,
            durationMs: Int64(duration * 1000),
            positionMs: Int64(position * 1000),
            bufferedPositionMs: Int64(position * 1000),
            playbackSpeed: Float(state.playbackSpeed),
            videoWidth: Int32(truncatingIfNeeded: cachedProps().videoW),
            videoHeight: Int32(truncatingIfNeeded: cachedProps().videoH)
        )
        if flush {
            WatchProgressRepository.shared.flushPlaybackProgress(session: session, snapshot: snapshot, syncRemote: false)
        } else {
            WatchProgressRepository.shared.upsertPlaybackProgress(session: session, snapshot: snapshot, syncRemote: false)
        }
    }

    /// The stream turned live after this session saved resume (a stall or pause outlasted the
    /// settle hold): no Continue Watching row for it. Puts this video's local entries back as they
    /// were before the session (by videoId alone: the save stored the provider-normalised parent id),
    /// own timestamps kept, no watched cascade, and never a tracker's remote progress.
    private func undoSessionResumeSaves() {
        savedResumeThisSession = false
        WatchProgressRepository.shared.restoreLocalEntriesForVideo(videoId: context.videoId,
                                                                   entries: resumeEntriesBeforeSession)
    }

    // MARK: - State polling

    private func startPolling() {
        pollTimer?.invalidate()
        let timer = Timer(timeInterval: 0.5, repeats: true) { [weak self] _ in
            self?.refreshState()
        }
        RunLoop.main.add(timer, forMode: .common)
        pollTimer = timer
    }

    private func refreshState() {
        guard mpv != nil else { return }
        // Cached values only — the mpv core is never touched from the main thread (BUG-2/BUG-3:
        // synchronous reads stall for seconds while the core fills its cache early in playback).
        let snap = cachedProps()

        // Equality-gated: `@Published` fires on equal writes, and this runs every tick, so a
        // paused player would otherwise re-render the overlay and transport bar twice a second.
        let position = max(snap.position, 0)
        if state.durationSec != snap.duration { state.durationSec = snap.duration }
        let wasLive = isLiveStream
        if LivePlaybackPolicy.reportsLive(seekable: fileLoaded ? snap.seekable : nil) {
            reportsLive = true
        }
        durationGrowth = LivePlaybackPolicy.nextDurationGrowth(durationGrowth, mediaKey: context.url.absoluteString,
                                                               durationSec: snap.duration,
                                                               nowSec: ProcessInfo.processInfo.systemUptime,
                                                               fromRequestedMedia: fileLoaded)
        if !wasLive, isLiveStream {
            print("[Live] mpv: live (reported=\(reportsLive) grew=\(durationGrowth.grew)): no resume or tracker progress")
            if savedResumeThisSession { undoSessionResumeSaves() }
        }
        if state.positionSec != position { state.positionSec = position }
        reportedPosition.clockSample(position)
        #if DEBUG
        debugReturnTick(positionSec: position)
        #endif
        // Paused → playing without input (the pause-card-off rule left no hide timer armed):
        // re-arm the hide so the bar does not stay up until the next press.
        if state.isPaused && !snap.paused && state.controlsVisible { transportInput.scheduleHide() }
        if state.isPaused != snap.paused { state.isPaused = snap.paused }
        // BUG-170: the display-mode hold reads as buffering, so the loading overlay stays up and
        // the paused start never shows the pause card.
        let buffering = snap.cacheWait || (snap.coreIdle && !snap.paused) || displayModeHoldStartedAt != nil
        if state.isBuffering != buffering { state.isBuffering = buffering }
        samplePlayClock(snap)
        if !startupStages.started {
            // B24: a percentage only while mpv is really waiting on its cache; the position
            // advancing > 1 s while playing is the start backstop (spec §8.1).
            var changed = startupStages.bufferingPercent(
                snap.cacheWait && snap.cacheBufferingPct >= 0 ? Int(snap.cacheBufferingPct) : nil)
            changed = startupStages.tick(positionSec: snap.position, paused: snap.paused) || changed
            if changed { publishStartupStage() }
        }

        // Seek preview harvest (P2-B): playback time only, never while the transport moves.
        let harvestNow = ProcessInfo.processInfo.systemUptime
        if previewTimeline.harvest.tick(now: harvestNow,
                        playing: fileLoaded && !snap.paused && !snap.cacheWait && !snap.coreIdle && !snap.eof && snap.videoW > 0,
                        transportIdle: !transportInput.mode.isActive,
                        seekInFlight: skipPlanner.seekInFlight != nil,
                        recentInput: harvestNow - transportInput.lastClickUptime < HarvestScheduler.recentInputSec,
                        overlayUp: playerOverlayUp),
           previewTimeline.thumbs.inFlight == nil {
            // One heavy thing at a time: the tick stays due until a decode is not in flight.
            startHarvest()
        }
        if seekPreviewMode.allowsDecode {
            if harvestNow - lastCacheHealthRead >= 2 { refreshCacheHealthAsync() }
            driveThumbs()
        }

        // Transport bar mirror + preview model inputs (P1).
        transportInput.noteDuration(snap.duration)
        if state.transport.durationSec != snap.duration { state.transport.durationSec = snap.duration }
        // The published chapter list is re-derived from the untrimmed one whenever the duration
        // moves: end markers drop once the duration is known (review r1 P2 #2), and come back if a
        // growing duration passes them (review r2 P3 #5).
        if snap.duration != chaptersTrimDuration {
            chaptersTrimDuration = snap.duration
            if let next = PlayerChapters.republished(raw: rawChapters, published: state.transport.chapters,
                                                     durationSec: snap.duration) {
                state.transport.chapters = next
            }
            // The last chapter runs to the duration: chapter skip intervals follow it.
            updateChapterSkipIntervals(durationSec: snap.duration)
        }
        if state.transport.positionSec != position { state.transport.positionSec = position }
        if state.transport.isPaused != snap.paused { state.transport.isPaused = snap.paused }
        if state.transport.playbackSpeed != state.playbackSpeed { state.transport.playbackSpeed = state.playbackSpeed }
        transportInput.noteScanTick(positionSec: snap.position, eof: snap.eof)
        if state.controlsVisible || transportInput.mode.isActive { refreshBufferedAsync() }
        #if DEBUG
        transportInput.updateSeekProbe(paused: snap.paused)
        #endif

        // Rising-edge detection: eof-reached STAYS true while keep-open holds the last frame, so
        // only propagate transitions — otherwise a dismissed post-play cover re-presents each tick.
        if snap.eof != lastEofFlag {
            lastEofFlag = snap.eof
            if snap.eof, reconnectLiveStreamIfNeeded() {
                // Live: reopened at the live edge instead of "That's the end of".
            } else if !(snap.eof && handleEarlyEndOfFile(snap)) {
                state.isEnded = snap.eof
            }
        }

        // BUG-180 (Steven rc7): only while someone can see the rows — the Stream Info overlay, or
        // the Info shelf (its rows and chips). Every other shelf or popover skipped a dozen mpv
        // reads and a publish twice a second. At most once every 2 s: diagnostics, not a meter.
        if state.showStreamInfo || state.transport.openInfoPill == .info,
           harvestNow - lastStreamInfoRefresh >= Self.streamInfoRefreshSec {
            lastStreamInfoRefresh = harvestNow
            refreshStreamInfoAsync()
        }

        let now = ProcessInfo.processInfo.systemUptime
        if !snap.paused, now - lastSaveUptime > 5 {
            lastSaveUptime = now
            saveProgress()
            logStartupStatsIfNeeded()
            reportHealthyIfNeeded()
        }

        updateSkipPrompt(position: snap.position, duration: snap.duration, paused: snap.paused)
    }

    /// First-90s diagnostics for the beta "laggy at first" report: one `[MPVStats]` line per
    /// progress-save tick (~5s) covering cache fill, network draw, and dropped frames. Reads run
    /// on `eventQueue`; grep the sysdiagnose/console output for `[MPVStats]`.
    private func logStartupStatsIfNeeded() {
        guard fileLoadedUptime > 0 else { return }
        let elapsed = ProcessInfo.processInfo.systemUptime - fileLoadedUptime
        #if DEBUG
        // One `[Mem]` line a minute for the whole playback (device rig 2026-10-15: the Info row's RSS
        // is unreadable by the rig on HDR titles and hidden in Off mode, so the comparison between
        // Seek Preview modes needs a logged number).
        // The first line comes from the `< 0` arm (first tick, ~+5 s), then one every 60 s.
        if lastMemLogElapsed < 0 || elapsed - lastMemLogElapsed >= 60 {
            lastMemLogElapsed = elapsed
            let snap = storeMirror.snapshot
            print(String(format: "[Mem] +%.0fs rss=%ld MB mode=%@ store=%ld harvest=%ld decode=%ld",
                         elapsed, ProcessMemory.footprintMB(), seekPreviewMode.rawValue,
                         snap.count, snap.harvest, snap.decode))
            // Review P2: nothing else rebuilds the Info row in Off mode (no harvest, no decode), and
            // its RSS would otherwise only refresh on store events; rebuild it on the same cadence.
            rebuildPreviewSummary()
        }
        #endif
        guard elapsed < 90 else { return }
        let underruns = cacheWaitCount
        #if DEBUG
        let queuedAt = ProcessInfo.processInfo.systemUptime
        NSLog("[MPVQueue] stats queued +%.0fs", elapsed)
        #endif
        eventQueue.async { [weak self] in
            guard let self, self.mpv != nil else { return }
            #if DEBUG
            NSLog("[MPVQueue] stats ran lag=%dms", Int((ProcessInfo.processInfo.systemUptime - queuedAt) * 1000))
            #endif
            if !self.statsVOLogged {
                // P3-F9 step 0: which VO this file runs on (`gpu` or `gpu-next`); the two take the
                // screenshot readback through different code.
                self.statsVOLogged = true
                print("[MPVStats] vo=\(self.getString("current-vo") ?? "-")")
            }
            let cacheSec = self.getDouble("demuxer-cache-duration")
            let cacheSpeed = self.getDouble("cache-speed")
            #if DEBUG
            NSLog("[MPVQueue] stats read cache done")
            #endif
            let voDropped = self.getInt("frame-drop-count")
            let decDropped = self.getInt("decoder-frame-drop-count")
            #if DEBUG
            NSLog("[MPVQueue] stats read drops done")
            #endif
            print(String(
                format: "[MPVStats] +%.0fs cache=%.1fs net=%.1f MB/s dropped=vo:%d dec:%d underruns=%d",
                elapsed, cacheSec, cacheSpeed / 1_000_000, voDropped, decDropped, underruns
            ))
        }
    }

    /// Rebuilds the Stream Info panel rows off-main (it reads a dozen mpv properties).
    private func refreshStreamInfoAsync() {
        let engine = state.routingNote
        let subtitleDelaySec = state.subtitleDelaySec
        eventQueue.async { [weak self] in
            guard let self, self.mpv != nil else { return }
            let info = self.buildStreamInfo(engine: engine, subtitleDelaySec: subtitleDelaySec)
            DispatchQueue.main.async {
                if info != self.state.streamInfo { self.state.streamInfo = info }
            }
        }
    }

    /// Show a skip prompt while the playhead is inside a segment (leaving a 1s tail so the button
    /// disappears cleanly at the end), and auto-skip the segment types chosen in Settings. Cached
    /// values only (called from `refreshState`).
    private func updateSkipPrompt(position: Double, duration: Double, paused: Bool) {
        // Auto-skip also requires Skip Intro (the fetch already returns nothing without it).
        var autoSkipTypes: [AutoSkipSegmentType]? = playerSettings.flatMap { $0.skipIntroEnabled ? Array($0.autoSkipSegmentTypes) : nil }
        // No auto-skip mid-scan: the user is deliberately moving through the file.
        if case .scanning = transportInput.mode { autoSkipTypes = nil }
        let decision = skipPlanner.evaluate(positionSec: position, durationSec: duration,
                                            isPlaying: fileLoaded && !paused, autoSkipTypes: autoSkipTypes,
                                            now: ProcessInfo.processInfo.systemUptime)
        if let target = decision.autoSkipTargetSec { seekAbsolute(target, kind: .auto) }
        if decision.prompt != state.skipPrompt { state.skipPrompt = decision.prompt }
        #if DEBUG
        state.seekProbe.chip = state.skipPrompt != nil
        #endif
    }

    // MARK: - Buffered ranges (P1)

    /// One coalesced `demuxer-cache-state` read on `eventQueue` (never the main thread). mpv prints
    /// node properties as JSON when read as a string; when that yields nothing, falls back to one
    /// span `[time-pos, demuxer-cache-time]`.
    private func refreshBufferedAsync() {
        guard !bufferedReadPending, fileLoaded else { return }
        bufferedReadPending = true
        eventQueue.async { [weak self] in
            guard let self, self.mpv != nil else { return }
            let raw = self.getString("demuxer-cache-state")
            var ranges = raw.map { TransportPreview.parseSeekableRanges($0) } ?? []
            var fallback = false
            if ranges.isEmpty {
                fallback = true
                let pos = self.getDouble("time-pos")
                let cacheTime = self.getDouble("demuxer-cache-time")
                if cacheTime > pos { ranges = [BufferedRange(start: pos, end: cacheTime)] }
            }
            #if DEBUG
            let sinceLoad = ProcessInfo.processInfo.systemUptime - self.fileLoadedUptime
            if self.cacheStateLogCount == 0 || (self.cacheStateLogCount == 1 && sinceLoad >= 10) {
                self.cacheStateLogCount += 1
                print("[Transport] cache-state raw=\(raw.map { String($0.prefix(300)) } ?? "nil") ranges=\(ranges.count) fallback=\(fallback ? 1 : 0) +\(Int(sinceLoad))s")
            }
            #endif
            DispatchQueue.main.async {
                self.bufferedReadPending = false
                self.publishBuffered(ranges)
            }
        }
    }

    private func publishBuffered(_ raw: [BufferedRange]) {
        let merged = BufferedRange.merge(raw, gapSec: 5, durationSec: cachedProps().duration)
        transportInput.setSeekableRanges(merged)
        let old = state.transport.bufferedRanges
        var changed = old.count != merged.count
        if !changed {
            for (a, b) in zip(old, merged) where abs(a.start - b.start) > 0.5 || abs(a.end - b.end) > 0.5 {
                changed = true
                break
            }
        }
        if changed { state.transport.bufferedRanges = merged }
    }

    // MARK: - Seek preview harvest (P2)

    /// Main. Grabs the current decoded frame on `eventQueue` (`screenshot-raw`, the heaviest mpv
    /// call in this file), then scales, encodes and stores it on a utility queue.
    private func startHarvest() {
        guard let store = previewStore else { return }
        previewTimeline.harvest.noteStarted()
        eventQueue.async { [weak self] in
            guard let self else { return }
            guard self.mpv != nil else {
                // Strong hop to main (critique C13): this block's release is never the last one.
                DispatchQueue.main.async { self.harvestCaptured(nil, at: .nan, tookMs: 0, into: store) }
                return
            }
            let t0 = DispatchTime.now().uptimeNanoseconds
            let sec = self.getDouble("time-pos")
            // P3-F9 hygiene: capture AND scale here, inside one autorelease pool, so only the
            // ~171 KB thumbnail leaves `eventQueue` (no 11 MB frame copy per capture). `took=`
            // now includes the scale (a few ms).
            let capture = autoreleasepool { self.captureHarvestFrame() }
            let tookMs = Double(DispatchTime.now().uptimeNanoseconds - t0) / 1e6
            #if DEBUG
            NSLog("%@", String(format: "[Harvest] took=%.1fms size=%dx%d fmt=%@ at=%.1f src=%@", tookMs,
                               capture?.width ?? 0, capture?.height ?? 0, capture?.format ?? "-", sec,
                               self.harvestSynthetic ? "synthetic" : "mpv"))
            #endif
            // Strong hop to main (critique C13, the `refreshBufferedAsync` shape): `deinit` can
            // never run on `eventQueue`.
            DispatchQueue.main.async { self.harvestCaptured(capture, at: sec, tookMs: tookMs, into: store) }
        }
    }

    /// `eventQueue` only. `screenshot-raw video bgr0`; if this mpv rejects the format argument,
    /// retries once without it (the default is `bgr0`) and keeps that form for the session.
    /// Returns the scaled thumbnail (P3-F9 hygiene), never the full frame.
    private func captureHarvestFrame() -> MPVHarvestCapture? {
        if harvestSynthetic {
            #if DEBUG
            let size = harvestSyntheticSize
            #else
            let size = (width: 640, height: 360)
            #endif
            let frame = Self.syntheticHarvestFrame(at: getDouble("time-pos"), width: size.width, height: size.height)
            return MPVHarvestCapture(width: frame.width, height: frame.height, format: frame.format,
                                     thumb: PreviewFrameScaler.makeThumbnail(frame))
        }
        #if targetEnvironment(simulator)
        return nil
        #else
        applyHarvestScreenshotPath()
        // Armed for the length of the native call: if it takes the process down, the next player
        // open finds the flag still set and turns the harvest off (review r1 P2 #3).
        harvestSentinel.arm()
        if !harvestSentinelFlushed {
            harvestSentinelFlushed = true
            CFPreferencesAppSynchronize(kCFPreferencesCurrentApplication)
        }
        defer { harvestSentinel.clear() }
        if harvestScreenshotSWApplied == true {
            // Software path: a failure here says nothing about the format argument (P4-F3), so
            // `harvestFormatArgWorks` is left alone.
            let frame = screenshotRaw(withFormat: harvestFormatArgWorks != false)
            guard HarvestScreenshotPath.fallsBackToRenderer(onSoftware: true, frame: frame) else { return frame }
            // On the Apple TV (VideoToolbox frames) `screenshot-sw` returns no usable node: move
            // this file to the renderer and take the capture there now, so it is not lost.
            harvestSoftwareFailed = true
            harvestFormatArgWorks = nil
            applyHarvestScreenshotPath()
            print("[Harvest] sw returned no frame → vo for this file")
        }
        return captureHarvestFrameOnRenderer()
        #endif
    }

    /// `eventQueue` only, real captures on the renderer path (`screenshot-sw=no`). Only a failure
    /// here may flip `harvestFormatArgWorks`.
    private func captureHarvestFrameOnRenderer() -> MPVHarvestCapture? {
        if harvestFormatArgWorks != false {
            if let frame = screenshotRaw(withFormat: true) {
                harvestFormatArgWorks = true
                return frame
            }
            guard harvestFormatArgWorks == nil else { return nil }
            harvestFormatArgWorks = false
            #if DEBUG
            NSLog("[Harvest] screenshot-raw video bgr0 failed; retrying without the format argument")
            #endif
        }
        let frame = screenshotRaw(withFormat: false)
        if frame == nil, harvestFormatArgWorks == false {
            // Neither form worked yet: try the format argument again next time.
            harvestFormatArgWorks = nil
        }
        return frame
    }

    /// `eventQueue` only, real captures. P3-F9 fix candidate (i): `screenshot-sw=yes` for SDR
    /// frames, the video renderer's readback otherwise (`HarvestScreenshotPath`). Written only on
    /// change; logged once per change.
    private func applyHarvestScreenshotPath() {
        let gamma = getString("video-params/gamma")
        let matrix = getString("video-params/colormatrix")
        let software = HarvestScreenshotPath.useSoftware(enabled: harvestScreenshotSW && !harvestSoftwareFailed,
                                                         gamma: gamma, colormatrix: matrix)
        guard software != harvestScreenshotSWApplied else { return }
        // mpv's default is `no`: only write it once `yes` has been written.
        if software || harvestScreenshotSWApplied == true { setMpvString("screenshot-sw", software ? "yes" : "no") }
        harvestScreenshotSWApplied = software
        print("[Harvest] path=\(software ? "sw" : "vo") gamma=\(gamma ?? "-") matrix=\(matrix ?? "-") switch=\(harvestScreenshotSW ? "sw" : "vo")\(harvestSoftwareFailed ? " swFailed=1" : "")")
    }

    /// A `bgr0` frame (640 × 360 unless `debug.harvestSyntheticSize`) whose grey level follows
    /// `sec` (DEBUG plumbing tests only).
    private static func syntheticHarvestFrame(at sec: Double, width w: Int = 640, height h: Int = 360) -> MPVRawFrame {
        let stride = w * 4
        let level = UInt8(truncatingIfNeeded: Int(sec.isFinite ? sec : 0) * 4)
        return MPVRawFrame(width: w, height: h, stride: stride, format: "bgr0",
                           bytes: Data(repeating: level, count: stride * h))
    }

    /// Main. The mpv side is done: free the scheduler, then scale + encode + insert on a utility
    /// queue that carries only the frame bytes, the store and the (main-actor) state object.
    /// `store`: the one the capture started with; a live reconnect may have replaced it since, and
    /// then the insert lands in the discarded store and reaches nothing (review r2-3).
    private func harvestCaptured(_ capture: MPVHarvestCapture?, at sec: Double, tookMs: Double,
                                 into store: SeekPreviewStore) {
        if previewTimeline.harvest.noteFinished(tookMs: capture == nil ? nil : tookMs) {
            #if DEBUG
            NSLog("%@", String(format: "[Harvest] slow (%.1fms > %.0fms): interval now %.0fs for this file",
                               tookMs, HarvestScheduler.slowHarvestMs, previewTimeline.harvest.intervalSec))
            #endif
        }
        guard let capture, sec.isFinite, previewStore === store else { return }
        // Built on main (the controller is alive here); the utility work holds this closure.
        let publish: @MainActor @Sendable (SeekPreviewInsertResult) -> Void = { [weak self] result in
            guard let self, self.previewStore === store else { return }
            self.applyStoreSnapshot(result.snapshot, from: store)
            #if DEBUG
            NSLog("%@", "[Harvest] stored n=\(result.snapshot.count) bytes=\(result.snapshot.bytes) outcome=\(result.outcome.rawValue) rss=\(ProcessMemory.footprintMB())")
            #endif
            // GitHub #33 (best-effort): a stationary card near this frame turns into a picture.
            if result.outcome == .stored || result.outcome == .replaced {
                self.transportInput.previewSourceContentChanged(atSec: sec)
            }
        }
        guard let thumb = capture.thumb else {
            #if DEBUG
            NSLog("%@", "[Harvest] unsupported frame format \(capture.format)")
            #endif
            return
        }
        // The thumbnail was scaled on `eventQueue`; this queue only encodes (inside the store's
        // insert) and inserts.
        DispatchQueue.global(qos: .utility).async {
            // BUG-181 device pass (2026-10-18): a near-black frame (a film's opening, a fade) is
            // no preview; it was the only frame stored and the fallback showed it as a black card.
            if HarvestFrameFilter.isNearlyBlack(thumb) {
                #if DEBUG
                NSLog("%@", String(format: "[Harvest] skipped dark frame at=%.1f", sec))
                #endif
                return
            }
            Task {
                let result = await store.insert(thumb, at: sec, origin: .harvest)
                await publish(result)
            }
        }
    }

    // MARK: - Seek preview decode (P3)

    /// Main. The one place store state reaches the controller (critique C1): the scheduler's
    /// mirror, the probe's `thumbs=`, and the Info row, for harvest and decode inserts and
    /// `setKeyframeSpacing` alike. `origin` is the store that produced `snapshot`: one a live
    /// reconnect replaced (or any after teardown) is dropped here (review r2 P3), and an older
    /// snapshot landing after a newer one is too (review r1 P2 #4: it would drop a stamp from the
    /// mirror and the scheduler would re-decode that slot).
    private func applyStoreSnapshot(_ snapshot: SeekPreviewSnapshot, from origin: SeekPreviewStore) {
        guard storeMirror.apply(snapshot, from: ObjectIdentifier(origin)) else { return }
        state.transport.previewFrames = snapshot.count
        rebuildPreviewSummary()
    }

    /// Main. Installs `store` (first load, live reconnect) or none (teardown) as the preview store
    /// and the card's source; the mirror starts empty and accepts only that store's snapshots.
    private func installPreviewStore(_ store: SeekPreviewStore?) {
        previewStore = store
        seekPreviewSource = store
        storeMirror.install(store.map { ObjectIdentifier($0) })
    }

    /// The Info tab's "Seek Previews" row (one builder, critique C26).
    private func rebuildPreviewSummary() {
        let snap = storeMirror.snapshot
        var parts: [String] = []
        if snap.count == 0, harvestCrashOff {
            parts.append(String(localized: "Off after a crash in an earlier playback"))
        } else if snap.count > 0 {
            parts.append("\(snap.count) · \(String(format: "%.1f", Double(snap.bytes) / 1_048_576)) MB")
        }
        if seekPreviewMode.allowsDecode {
            if let ms = thumbLastDecodeMs {
                parts.append(String(format: String(localized: "last decode %ld ms"), Int(ms.rounded())))
            }
            if thumbBytesCharged > 0 {
                // r2 P3 #3: the budget's charge (an upper bound on the wire), not what a proxy counts.
                parts.append(String(format: String(localized: "%@ MB used"),
                                    String(format: "%.1f", Double(thumbBytesCharged) / 1_048_576)))
            }
            if let reason = previewTimeline.thumbs.stopped ?? previewTimeline.thumbs.prewarmStopped, let words = Self.thumbStopWords(reason) {
                parts.append(String(format: String(localized: "decode off: %@"), words))
            }
        }
        #if DEBUG
        // Debug builds keep the row in Off mode (and before the first harvest) so the RSS stays
        // readable; release builds hide an empty row as before.
        if parts.isEmpty { parts.append(seekPreviewMode.allowsHarvest ? "—" : String(localized: "off")) }
        #else
        guard !parts.isEmpty else { return }
        #endif
        var text = parts.joined(separator: " · ")
        #if DEBUG
        // Jargon: debug builds only (review r1 P3 #9).
        text += " · RSS \(ProcessMemory.footprintMB()) MB · h \(snap.harvest) / d \(snap.decode)"
        #endif
        state.previewStoreSummary = text
    }

    /// Plain words for the Info row; nil for reasons the viewer does not need to see.
    private static func thumbStopWords(_ reason: ThumbStopReason) -> String? {
        switch reason {
        case .noIndex: return String(localized: "no seek index")
        case .httpRefused: return String(localized: "the server refused")
        case .byteBudget: return String(localized: "budget used")
        case .storeFull, .frameCap: return String(localized: "store full")
        case .dvProfile5: return String(localized: "Dolby Vision profile 5")
        case .container, .openFailed, .stalled: return String(localized: "not supported for this file")
        case .modeOff, .reconnected: return nil
        }
    }

    /// Main. Opens the thumbnailer when the scheduler asks, starts the next job, and frees the
    /// decoder when a pre-warm pass ends. Called every UI tick, after each finished job (passes run
    /// back to back), after the open, and 50 ms after a scrub miss.
    private func driveThumbs() {
        // A live reconnect stops decoding for good (`ThumbStopReason.reconnected`): no open races it.
        guard seekPreviewMode.allowsDecode, mpv != nil, fileLoaded, previewStore != nil else { return }
        let inputs = thumbInputs()
        if previewTimeline.thumbs.shouldOpen(inputs) { openThumbnailer() }
        if let job = previewTimeline.thumbs.next(inputs) {
            startThumbJob(job)
        } else if previewTimeline.thumbs.inFlight == nil, previewTimeline.thumbs.takePassEnded() {       // r1 P3 #5: in flight first
            thumbnailer?.releaseDecoder()
        }
        if previewTimeline.thumbs.stopped != nil, thumbnailer != nil {
            closeThumbnailer()
        } else if let t = thumbnailer, thumbOpened, thumbReleaseWork == nil,
                  previewTimeline.thumbs.idleCloseWanted(now: inputs.now, previewActive: transportInput.previewActive,
                                         requestLeftOpen: t.lastRequestLeftOpen) {
            // Review r1 P1, r2 P2 #1: the pre-warm stopped and nothing is pending: drop the
            // connection now if the host may still be sending, else after a minute with no scrub.
            #if DEBUG
            NSLog("%@", String(format: "[Thumbs] idle close reason=%@ leftOpen=%ld charged=%.1fMB",
                               previewTimeline.thumbs.prewarmStopped?.rawValue ?? "-", t.lastRequestLeftOpen ? 1 : 0,
                               Double(thumbBytesCharged) / 1_048_576))
            #endif
            closeThumbnailer()
            previewTimeline.thumbs.noteIdleClosed()
        }
    }

    /// BUG-180 (Steven rc7): the transport bar, a popover or a shelf is on screen. Seek-preview
    /// harvest and decode pre-warm wait while it is (both compete with the overlay over a 4K/HDR
    /// frame); a scrub's own decode is not gated. `presentedViewController` covers the Sync Line
    /// sheet and the post-play cover.
    private var playerOverlayUp: Bool {
        state.controlsVisible || state.transport.overlayOpen || presentedViewController != nil
    }

    /// What the byte budget has charged across every thumbnailer of this file (review r1 P1).
    private var thumbBytesCharged: Int64 { previewTimeline.bytesCharged(openThumbnailer: thumbnailer?.bytesCharged) }

    private func thumbInputs() -> ThumbScheduler.Inputs {
        let snap = cachedProps()
        let now = ProcessInfo.processInfo.systemUptime
        let position = max(snap.position, 0)
        return ThumbScheduler.Inputs(
            now: now, positionSec: position, durationSec: snap.duration, paused: snap.paused,
            cacheWait: snap.cacheWait, cacheSec: cacheHealthSec, cacheTrendSec: cacheTrend.trendSec(now: now),
            cacheReachesEnd: cacheHealthEofCached
                || ThumbScheduler.cacheReachesEnd(positionSec: position, cacheSec: cacheHealthSec, durationSec: snap.duration),
            cacheFill: cacheHealthFill, seekInFlight: skipPlanner.seekInFlight != nil,
            previewActive: transportInput.previewActive,
            recentInput: now - transportInput.lastClickUptime < HarvestScheduler.recentInputSec, harvestInFlight: previewTimeline.harvest.inFlight,
            store: storeMirror.snapshot, bytesRead: thumbBytesCharged, byteBudget: previewTimeline.byteBudget,
            scrubCeiling: ThumbScheduler.scrubCeiling(budget: previewTimeline.byteBudget), opened: thumbOpened,
            overlayUp: playerOverlayUp)
    }

    /// A preview lookup missed (or landed more than 5 s off): ask for the keyframe at `target`
    /// after the 50 ms debounce, and start the open now if this is the first ask.
    private func noteThumbScrubMiss(target: Double) {
        guard seekPreviewMode.allowsDecode else { return }
        previewTimeline.thumbs.noteScrubMiss(target: target, now: ProcessInfo.processInfo.systemUptime)
        driveThumbs()
        thumbScrubWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.thumbScrubWork = nil
            self.driveThumbs()
        }
        thumbScrubWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + ThumbScheduler.Config().scrubDebounceSec + 0.005, execute: work)
    }

    /// Same URL and headers mpv uses (`context.requestHeaders`, sanitized): the thumbnailer talks
    /// to the media host itself, so the credentials go too (spec §5, not the `subAdd` path).
    private func openThumbnailer() {
        guard thumbnailer == nil, let scheme = context.url.scheme?.lowercased() else { return }
        // r1 P3 #7: a playlist (HLS, DASH) is refused before avformat fetches it and probes a
        // segment; anything else still goes through the open's container check.
        let ext = context.url.pathExtension.lowercased()
        guard ["http", "https", "file"].contains(scheme), !["m3u8", "m3u", "mpd"].contains(ext) else {
            previewTimeline.thumbs.stop(.container)
            rebuildPreviewSummary()
            return
        }
        let t = KeyframeThumbnailer(url: context.url, headers: context.requestHeaders, knownFacts: previewTimeline.facts)
        thumbnailer = t
        Task { @MainActor [weak self] in
            let result = await t.open()
            guard let self, self.thumbnailer === t else { return }
            switch result {
            case .ready(let facts):
                self.thumbOpened = true
                var budget = ThumbScheduler.byteBudget(fileSize: facts.sizeBytes)
                #if DEBUG
                let overrideMB = UserDefaults.standard.integer(forKey: "debug.thumbBudgetMB")
                if overrideMB > 0 { budget = Int64(overrideMB) * ThumbScheduler.mib }
                #endif
                // The first open of the playback fixes the budget; the first of a timeline learns
                // its index (an idle reopen on the same timeline already has both).
                guard self.previewTimeline.opened(facts, budget: budget) else {
                    self.driveThumbs()
                    return
                }
                if let store = self.previewStore {
                    let gap = ThumbScheduler.medianGap(facts.keyframeIndex)
                    Task { @MainActor [weak self] in
                        let snapshot = await store.setKeyframeSpacing(gap)
                        self?.applyStoreSnapshot(snapshot, from: store)   // dropped if a reconnect replaced it
                    }
                }
                self.rebuildPreviewSummary()
                self.driveThumbs()          // a pending scrub runs now, not at the next tick (C14)
            case .refused(let reason):
                self.previewTimeline.thumbs.stop(reason)
                self.closeThumbnailer()
                self.rebuildPreviewSummary()
            }
        }
    }

    private func closeThumbnailer() {
        thumbReleaseWork?.cancel(); thumbReleaseWork = nil
        if let t = thumbnailer { previewTimeline.noteThumbnailerClosed(charged: t.bytesCharged) }
        thumbnailer?.close()
        thumbnailer = nil
        thumbOpened = false
    }

    private func startThumbJob(_ job: ThumbScheduler.Job) {
        guard let t = thumbnailer, let store = previewStore else { return }
        previewTimeline.thumbs.noteStarted(job, now: ProcessInfo.processInfo.systemUptime)
        if job.isScrub { thumbReleaseWork?.cancel(); thumbReleaseWork = nil }
        let generation = previewTimeline.generation
        Task { @MainActor [weak self] in
            let result = await t.frame(at: job.sec, urgent: job.isScrub)
            // Review r3 P2 #2: a job from a closed thumbnailer or from before a reconnect neither
            // inserts nor counts (the reconnect forgot it: nothing waits for its finish).
            guard let self, self.decodeBelongs(generation: generation, thumbnailer: t) else { return }
            var outcome = ThumbScheduler.Outcome.failed
            switch result {
            case .frame(let image, let kf, let took, let dec, let tm, let bytes):
                let inserted = await store.insert(image, at: kf, origin: .decode)
                // The same test after the insert: a reconnect meanwhile leaves this frame in the
                // store it replaced, where nothing reads it, and the scheduler never hears of it.
                guard self.decodeBelongs(generation: generation, thumbnailer: t) else { return }
                self.applyStoreSnapshot(inserted.snapshot, from: store)
                outcome = ThumbScheduler.Outcome(insert: inserted.outcome, keyframeSec: kf)
                self.thumbLastDecodeMs = took
                #if DEBUG
                NSLog("%@", String(format: "[Thumbs] decode at=%.1f kf=%.1f took=%.0fms dec=%.0fms tm=%.1fms charged=%lldKB job=%@ outcome=%@",
                                   job.sec, kf, took, dec, tm, bytes / 1024, job.name, inserted.outcome.rawValue))
                #endif
                // GitHub #33: a card whose target is near this keyframe asks again, a stationary hold,
                // scrub or click card included, and a pre-warm keyframe as much as a scrub's own job.
                self.transportInput.previewSourceContentChanged(atSec: kf)
            case .failed(let reason):
                if let reason { self.previewTimeline.thumbs.stop(reason) }
                #if DEBUG
                NSLog("%@", "[Thumbs] decode at=\(String(format: "%.1f", job.sec)) failed job=\(job.name) stop=\(reason?.rawValue ?? "-")")
                #endif
            case .aborted:
                outcome = .aborted
            }
            self.previewTimeline.thumbs.noteFinished(job, result: outcome, now: ProcessInfo.processInfo.systemUptime)
            self.state.transport.decodedFrames = self.previewTimeline.thumbs.decoded
            #if DEBUG
            if let reason = self.previewTimeline.thumbs.stopped ?? self.previewTimeline.thumbs.prewarmStopped, !self.loggedThumbStop {
                self.loggedThumbStop = true
                NSLog("%@", String(format: "[Thumbs] stop reason=%@ decoded=%ld read=%.1fMB charged=%.1fMB", reason.rawValue,
                                   self.previewTimeline.thumbs.decoded, Double(t.bytesRead) / 1_048_576,
                                   Double(self.thumbBytesCharged) / 1_048_576))
            }
            #endif
            self.rebuildPreviewSummary()
            if job.isScrub { self.scheduleThumbRelease() }
            self.driveThumbs()
        }
    }

    /// `SeekPreviewTimeline.decodeBelongs` for a job started on `generation` by `thumbnailer`.
    private func decodeBelongs(generation: Int, thumbnailer job: KeyframeThumbnailer) -> Bool {
        SeekPreviewTimeline.decodeBelongs(jobGeneration: generation, jobThumbnailer: ObjectIdentifier(job),
                                          currentGeneration: previewTimeline.generation,
                                          currentThumbnailer: thumbnailer.map { ObjectIdentifier($0) })
    }

    /// Frees a 4K decoder's frame pools 2 s after the last scrub job (pre-warm passes release
    /// theirs when they end, `driveThumbs`).
    private func scheduleThumbRelease() {
        thumbReleaseWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.thumbReleaseWork = nil
            if self.previewTimeline.thumbs.inFlight == nil { self.thumbnailer?.releaseDecoder() }
            self.driveThumbs()                  // r1 P1: an idle close waits for this release
        }
        thumbReleaseWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 2, execute: work)
    }

    /// One coalesced cache-health read on `eventQueue` every 2 s in decode mode (critique C2,
    /// C15): `demuxer-cache-state`'s `fw-bytes` / `eof-cached` and `demuxer-cache-duration`. Both
    /// paths end with a strong hop to main (`deinit` can never run on `eventQueue`).
    private func refreshCacheHealthAsync() {
        guard !cacheHealthReadPending, fileLoaded else { return }
        cacheHealthReadPending = true
        lastCacheHealthRead = ProcessInfo.processInfo.systemUptime
        eventQueue.async { [weak self] in
            guard let self else { return }
            guard self.mpv != nil else {
                DispatchQueue.main.async { self.cacheHealthReadPending = false }
                return
            }
            let raw = self.getString("demuxer-cache-state")
            let cacheSec = self.getDouble("demuxer-cache-duration")
            var fwBytes: Int64 = 0
            var eofCached = false
            if let raw, let data = raw.data(using: .utf8),
               let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
                fwBytes = (obj["fw-bytes"] as? NSNumber)?.int64Value ?? 0
                eofCached = (obj["eof-cached"] as? Bool) ?? false
            }
            DispatchQueue.main.async {
                self.cacheHealthReadPending = false
                self.applyCacheHealth(sec: cacheSec, forwardBytes: fwBytes, eofCached: eofCached)
            }
        }
    }

    private func applyCacheHealth(sec: Double, forwardBytes: Int64, eofCached: Bool) {
        let now = ProcessInfo.processInfo.systemUptime
        cacheHealthSec = sec.isFinite ? max(sec, 0) : 0
        cacheHealthFill = ThumbScheduler.cacheFill(forwardBytes: forwardBytes, maxBytes: demuxerMaxBytes)
        cacheHealthEofCached = eofCached
        cacheTrend.record(now: now, cacheSec: cacheHealthSec)
    }

    // MARK: - Siri-remote transport

    override func pressesBegan(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        if !transportInput.pressesBegan(presses) { super.pressesBegan(presses, with: event) }
    }

    override func pressesEnded(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        if !transportInput.pressesEnded(presses) { super.pressesEnded(presses, with: event) }
    }

    override func pressesCancelled(_ presses: Set<UIPress>, with event: UIPressesEvent?) {
        if !transportInput.pressesCancelled(presses) { super.pressesCancelled(presses, with: event) }
    }

    // MARK: - Chapters and aspect (P2-C)

    /// `eventQueue` (from `drainEvents`' FILE_LOADED): mpv's `chapter-list` as JSON through the
    /// string path (the one `demuxer-cache-state` proved), else the indexed sub-properties; then
    /// published on main.
    private func readChapters() {
        guard mpv != nil else { return }
        let raw = getString("chapter-list")
        var chapters = raw.map { PlayerChapters.parse(json: $0) } ?? []
        var source = "json"
        if chapters.isEmpty {
            let n = getInt("chapters")
            if n > 0 {
                chapters = PlayerChapters.parseIndexed(count: n,
                                                       title: { self.getString("chapter-list/\($0)/title") },
                                                       time: { self.getDouble("chapter-list/\($0)/time") })
                source = "indexed"
            }
        }
        // A marker at or past the end would make a chapter click seek to EOF (review r1 P2 #2).
        // The untrimmed list is kept so a growing duration can bring late chapters back (r2 P3 #5).
        let duration = getDouble("duration")
        let rawList = chapters
        chapters = PlayerChapters.trimmed(chapters, durationSec: duration)
        #if DEBUG
        NSLog("[Chapters] n=%ld dropped=%ld dur=%.1f src=%@ raw=%@", chapters.count, rawList.count - chapters.count,
              duration, source, String((raw ?? "nil").prefix(200)))
        #endif
        DispatchQueue.main.async {
            self.rawChapters = rawList
            self.chaptersTrimDuration = duration
            self.state.transport.chapters = chapters
            self.updateChapterSkipIntervals(durationSec: duration)
        }
    }

    /// Main: publish the mode, then write all three mpv properties on `eventQueue`.
    private func applyAspect(_ mode: PlayerAspectMode) {
        state.transport.aspectMode = mode
        let p = mode.mpvProps
        eventQueue.async { [weak self] in
            guard let self else { return }
            if self.mpv != nil {
                self.setMpvString("video-aspect-override", p.aspectOverride)
                self.setMpvDouble("panscan", p.panscan)
                self.setMpvDouble("video-zoom", p.videoZoom)
            }
            #if DEBUG
            let read = self.mpv != nil ? (self.getString("video-aspect-override") ?? "nil") : "nil"
            #endif
            // Strong hop to main (critique C13, review r1 P3 #5): this block's release is never
            // the last one, so `deinit` cannot run on `eventQueue`.
            DispatchQueue.main.async {
                _ = self
                #if DEBUG
                NSLog("[Aspect] %@ override=%@ panscan=%.2f zoom=%.2f read=%@", mode.rawValue, p.aspectOverride,
                      p.panscan, p.videoZoom, read)
                #endif
            }
        }
    }

    /// The Aspect pill: next mode and flash its name for 2 s. The synced resize mode (the phone
    /// follows, C23) is written once, when the flash clears or the player closes: Fit/Fill/Zoom
    /// write themselves, Stretch (session-only, C9) puts the session-start value back, and a mode
    /// only cycled through is never stored (review r1 P2 #1, r2 P2 #1).
    func cycleAspect() {
        let mode = state.transport.aspectMode.next
        applyAspect(mode)
        aspectPillDirty = true
        state.transport.aspectFlash = mode.label
        aspectFlashWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.state.transport.aspectFlash = nil
            self.persistAspectIfNeeded()
        }
        aspectFlashWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + aspectFlashSec, execute: work)
    }

    /// Main. Writes the resting Aspect mode to the synced resize mode when the pill moved and the
    /// result differs from what the profile holds (`AspectWriteback`).
    private func persistAspectIfNeeded() {
        guard aspectPillDirty else { return }
        aspectPillDirty = false
        let resting = state.transport.aspectMode
        guard let mode = aspectWriteback.valueToPersist(resting: resting) else {
            #if DEBUG
            NSLog("[Aspect] persist none resting=%@ stored=%@ start=%@", resting.rawValue,
                  aspectWriteback.stored.rawValue, aspectWriteback.sessionStart.rawValue)
            #endif
            return
        }
        let synced: PlayerResizeMode
        switch mode {
        case .fit, .stretch: synced = .fit
        case .fill: synced = .fill
        case .zoom: synced = .zoom
        }
        aspectWriteback.didPersist(mode)
        PlayerSettingsRepository.shared.setResizeMode(mode: synced)
        #if DEBUG
        state.transport.debugAspectWrites += 1
        NSLog("[Aspect] persist %@ resting=%@", mode.rawValue, resting.rawValue)
        #endif
    }

    func togglePause() {
        guard mpv != nil else { return }
        // spec-mpv-return §3.7: a press after park changes nothing in mpv; it flips the snapshot's
        // intent, which becomes the payload's (last press wins).
        if parkBox.parked, returnSnapshot != nil {
            returnSnapshot?.notePress()
            print("[MPVReturn] press after park g=\(parkBox.generation) intent=\(returnSnapshot?.intent == .play ? "play" : "pause")")
            debugPublishReturnProbe()
            return
        }
        // Code r3-1: during a gpu-next paused start the press only moves the intent; the first frame
        // applies it. (After the park check, r4 re-read: a parked controller records the press there.)
        if pauseAfterFirstFramePending {
            desiredPlaying.toggle()
            print("[MPVReturn] press during the first-frame window intent=\(desiredPlaying ? "play" : "pause")")
            debugPublishReturnProbe()
            return
        }
        // BUG-170: Play/Pause during the display-mode hold takes over from it.
        if displayModeHoldStartedAt != nil {
            displayModeHoldStartedAt = nil
            state.displayModeHolding = false
            print("[DisplayMode] release reason=user")
        }
        let target = !cachedProps().paused
        desiredPlaying = !target
        if returnHandoff != nil { debugPublishReturnProbe() }
        // Optimistic UI: reflect the new state immediately; the pause property event confirms it.
        updateProps { $0.paused = target }
        gatedOnQueue(.unpause, site: "toggle", pausing: target) { $0.setFlag("pause", target) }
        refreshState()
    }

    /// Post-play "Play Again": back to the start and resume playing.
    private func replay() {
        guard mpv != nil else { return }
        transportInput.cancelExactStage()
        seekAbsolute(0, kind: .replay)   // intro/outro auto-skip arms again for the second viewing
        desiredPlaying = true
        // On the queue (spec-mpv-return §3.7, M17: no new main-thread libmpv call), gated against a park.
        gatedOnQueue(.unpause, site: "replay") { $0.setFlag("pause", false) }
        state.isEnded = false
        transportInput.flashControls()
        becomeFirstResponder()
    }

    @discardableResult
    private func seekAbsolute(_ seconds: Double, kind: SkipSegmentPlanner.SeekKind) -> Int {
        issueSeek(kind: kind, targetSec: seconds, args: [String(format: "%.3f", seconds), "absolute"])
    }

    /// Every seek the app issues goes through here. Main thread: the skip planner is told first,
    /// so no tick can act on the pre-seek position. `eventQueue`: the command runs off-main (held-
    /// arrow timers must not park the main thread on the core lock) and the seek is tracked for its
    /// engine-confirmed completion (MPV_EVENT_SEEK, then MPV_EVENT_PLAYBACK_RESTART — `drainEvents`).
    @discardableResult
    private func issueSeek(kind: SkipSegmentPlanner.SeekKind, targetSec: Double?, fromSec: Double? = nil,
                           args: [String?], planner: Bool = true, role: MPVReturnSeeks.Kind = .viewer,
                           onRejected: (() -> Void)? = nil) -> Int {
        guard mpv != nil else { return seekGeneration }
        if planner {
            skipPlanner.beginSeek(kind: kind, targetSec: targetSec, fromSec: fromSec,
                                  now: ProcessInfo.processInfo.systemUptime)
        }
        seekGeneration += 1
        let generation = seekGeneration
        // spec-mpv-return §3.2 + code review W7 r1: one decision for every seek's outcome.
        applyReturnSeekOutcome(returnSeeks.issued(role, generation: generation, targetSec: targetSec))
        #if DEBUG
        // `stallReturnSeek` (r5-4): the payload's resume is accepted and never restarts or errors.
        if role == .resume, returnHandoff != nil, MPVReturnDebug.fault == "stallReturnSeek" {
            print("[MPVReturn] DEBUG stallReturnSeek: the resume seek never completes")
            return generation
        }
        #endif
        let issued = parkBox.generation
        eventQueue.async { [weak self] in
            guard let self else { return }
            guard self.parkBox.allows(.seek, issuedGeneration: issued) else {
                print("[MPVReturn] queued seek refused g=\(issued)")
                // Refused like a rejection: nothing in flight may outlive it.
                DispatchQueue.main.async { self.returnSeekFinished(generation: generation, result: .rejected) }
                return
            }
            self.awaitingSeekStartGeneration = generation
            // An older seek's restart is not this one's completion.
            self.startedSeekGeneration = nil
            let status = self.command("seek", args: args)
            #if DEBUG
            NSLog("[SeekProbe] seek gen=%ld args=%@ status=%d", generation,
                  args.compactMap { $0 }.joined(separator: " "), status)
            #endif
            guard status < 0 else { return }
            // Rejected: no SEEK/PLAYBACK_RESTART will follow, and a later mpv-internal seek (e.g.
            // an audio-track switch refresh) must not pass for this one's completion.
            self.awaitingSeekStartGeneration = nil
            DispatchQueue.main.async {
                onRejected?()
                self.returnSeekFinished(generation: generation, result: .rejected)
                guard generation == self.seekGeneration else { return }
                self.skipPlanner.seekInterrupted()
            }
        }
        return generation
    }

    // MARK: - Failover signals
    //
    // Everything here runs on the main thread and is inert while `onPlaybackFailed` is nil, so a
    // host that wires nothing sees exactly the player it always had. Every failure path funnels
    // through `reportPlaybackFailure`, which is one-shot per player. Greppable: `[Failover]`.

    /// Seconds of real playback for a failure report: what `playClock` accumulated while mpv was
    /// actually playing (paused and buffering time does not count) plus whatever the native engine
    /// played before falling back to this player. 0 until a file has loaded (nothing played yet,
    /// whatever the other engine did).
    private var failoverSecondsPlayed: Double {
        guard failoverLoadedUptime != nil else { return 0 }
        return playClock.seconds + secondsPlayedBeforeFallback
    }

    /// One `refreshState` tick into the play clock. Nothing counts before `MPV_EVENT_FILE_LOADED`
    /// (the property cache's defaults read as "playing"). "Playing" is the same definition the
    /// buffering spinner uses: not paused, not waiting on the cache, core not idle (a seek or a
    /// stall), and not parked at the end of the file by keep-open.
    private func samplePlayClock(_ snap: PropSnapshot) {
        guard failoverLoadedUptime != nil else { return }
        let playing = !snap.paused && !snap.cacheWait && !snap.coreIdle && !snap.eof
        playClock.note(playing: playing, at: ProcessInfo.processInfo.systemUptime)
    }

    /// GitHub #26. A live stream has no end: an `eof-reached` on one means FFmpeg's HLS demuxer
    /// gave up on it, and mpv parks on the last frame. Before this, that raised the post-play card
    /// ("That's the end of") in the middle of a channel. Reopen the same URL instead, which lands
    /// at the live edge again; `LiveReconnectPolicy` decides and caps it, so a channel that has
    /// really gone off air still ends. The reopen is watched like the first load: a load that
    /// never answers goes to the start watchdog, one that fails to the end-file report.
    /// Returns true when a reconnect was issued (the caller must not raise the post-play card).
    private func reconnectLiveStreamIfNeeded() -> Bool {
        let duration = state.durationSec
        let inputs = LiveReconnectPolicy.Inputs(
            reportsLive: reportsLive,
            growthLatched: durationGrowth.grew,
            growthUndecided: durationGrowth.undecided,
            growthSettled: durationGrowth.resumeSettled,
            adaptiveFormat: LivePlaybackPolicy.needsSettleHold(fileFormat: cachedProps().fileFormat, url: context.url),
            durationKnown: duration.isFinite && duration > 0,
            filmOrEpisode: context.contentType == "movie" || context.contentType == "series",
            fileLoaded: fileLoaded,
            closingOrSwapping: failoverClosed || state.playbackFailoverSuppressed,
            secondsPlayed: failoverSecondsPlayed)
        switch liveReconnects.decide(inputs, nowSec: ProcessInfo.processInfo.systemUptime) {
        case .notEligible:
            return false
        case .capReached(let reconnects):
            print("[Live] end of stream after \(reconnects) reconnects that did not bring the channel back, ending")
            return false
        case .reconnect(let attempt):
            print("[Live] end of stream on a live channel, reconnect \(attempt)/\(LiveReconnectPolicy.limit)")
            liveReconnectLoading = true
            // Review r2-3, r3 P2 #2, r4 #1: the reopen may restart the timeline. After teardown
            // (no store) there is nothing to replace.
            if previewStore != nil { beginPreviewTimeline() }
            // Off the main thread: this runs inside the 0.5 s `refreshState` tick, and the mpv core
            // is never called from there (BUG-2/BUG-3). The request headers are a property of the
            // handle and still hold from the first load.
            let url = context.url.absoluteString
            // spec-mpv-return r2-6: the reopen keeps what the viewer last asked for (a returned paused
            // live player is never unpaused by it), and a parked or stale controller loads nothing.
            let pause = !desiredPlaying
            gatedOnQueue(.load, site: "reconnect") { c in
                c.command("loadfile", args: [url, "replace"])
                // `keep-open` paused the player when it reached the end, and a pause outlives
                // `loadfile`: without this the reopened channel sits on its first frame, paused.
                // (Nobody can reach an end-of-file while paused, so this never undoes a viewer's pause.)
                c.setFlag("pause", pause)
            }
            armStartWatchdog()
            return true
        }
    }

    /// The one owner of a preview timeline's start (review r2-3, r3 P2 #2): the first load and a
    /// live reconnect, which may restart the stream's timeline so that an old timestamp names a
    /// different picture. On a reconnect, in one main-thread turn: the thumbnailer closes for the
    /// rest of the playback (its bytes stay charged; review r4 #1, owner's call: Whole Video stops
    /// reading unwatched parts, `SeekPreviewTimeline.liveReconnected`), a fresh store (same key and
    /// caps) is installed for the harvest, and the coordinator gets the harvest-only capability
    /// under the new generation. A late harvest lands in the store it started with; a late decode
    /// fails `decodeBelongs`. On the first load no store exists yet: the coordinator sees the
    /// mode's capability at generation 0.
    private func beginPreviewTimeline() {
        thumbScrubWork?.cancel(); thumbScrubWork = nil
        if previewStore != nil {
            closeThumbnailer()
            previewTimeline.liveReconnected()
            #if DEBUG
            if seekPreviewMode.allowsDecode, previewTimeline.thumbs.stopped == .reconnected {
                NSLog("%@", String(format: "[Thumbs] stop reason=%@ decoded=%ld charged=%.1fMB",
                                   ThumbStopReason.reconnected.rawValue, previewTimeline.thumbs.decoded,
                                   Double(thumbBytesCharged) / 1_048_576))
            }
            #endif
        }
        installPreviewStore(makePreviewStore())
        state.transport.previewFrames = 0
        transportInput.setPreviewSource(capability: previewTimeline.capability, generation: previewTimeline.generation)
        rebuildPreviewSummary()
    }

    private func makePreviewStore() -> SeekPreviewStore {
        let caps = SeekPreviewStore.caps(for: seekPreviewMode)
        return SeekPreviewStore(streamKey: previewStoreKey, maxEntries: caps.maxEntries, maxBytes: caps.maxBytes)
    }

    /// The FILE_LOADED of a live reconnect: `loadfile replace` dropped every side-loaded subtitle
    /// track, so hand them to mpv again (the same sources `onFileLoaded` adds). The viewer's pick
    /// among them is not restored (best-effort, rare on a live channel): the tracks are back in
    /// the list to choose from.
    private func restoreSideLoadedSubtitlesAfterLiveReconnect() {
        addedSubtitleUrls.removeAll()
        for sub in context.externalSubtitles {
            subAdd(url: sub.url, title: sub.name ?? sub.language, lang: sub.language, rank: 0)
        }
        sideLoadCompletedAddonSubtitles()
    }

    /// (d) `eof-reached` just rose (keep-open holds the last frame). A stream that ran dry well
    /// before its declared end is a failure for the failover to handle, not a finished movie
    /// (`PlaybackEndPolicy`). Returns true when the caller must NOT raise the post-play card: the
    /// host was told now, or was told before and is already swapping or closing this player (a
    /// card on top of that would fight the dismissal). False means a normal end — also when the
    /// report was refused because the viewer is leaving or a context swap is underway, so the
    /// player never sits at the end of the file with nothing on screen to act on.
    private func handleEarlyEndOfFile(_ snap: PropSnapshot) -> Bool {
        guard onPlaybackFailed != nil else { return false }
        let played = failoverSecondsPlayed
        guard PlaybackEndPolicy.isEarlyEndFailure(
            position: snap.position, duration: snap.duration,
            secondsPlayed: played, launchSource: context.launchSource) else { return false }
        // A dropped connection also ends a stream early: network evidence in the ring wins.
        let ringVerdict = PlaybackFailureClassifier.fromMpvLog(logRing.snapshot, endFileError: nil, watchdogFired: false)
        let earlyVerdict = ringVerdict.kind == .network || ringVerdict.kind == .http
            ? ringVerdict : PlaybackFailureClassifier.Verdict(.endedEarly)
        if reportPlaybackFailure(
            reason: "stream ended early at \(Int(snap.position))/\(Int(snap.duration)) s",
            startedPlaying: true, secondsPlayed: played, positionSec: snap.position, verdict: earlyVerdict) {
            return true
        }
        return failoverReported
    }

    /// The single exit for every failover signal. Returns true when the host was told.
    @discardableResult
    private func reportPlaybackFailure(reason: String, startedPlaying: Bool, secondsPlayed: Double,
                                       positionSec: Double? = nil,
                                       verdict: PlaybackFailureClassifier.Verdict) -> Bool {
        // Code r3-2: a return start's failure always has an owner (the host's callback, else PlayerScreen's).
        // r5-4/5: every start PlayerScreen creates has an owner (its alert when the host has no callback).
        let owner = PlayerReturnFailureOwner.decide(hostHasCallback: self.onPlaybackFailed != nil,
                                                    localOwnerAvailable: onReturnFailed != nil)
        let handler: ((PlaybackFailure) -> Void)?
        switch owner {
        case .host: handler = self.onPlaybackFailed
        case .local: handler = onReturnFailed
        case .none: handler = nil
        }
        guard let onPlaybackFailed = handler else { return false }
        guard !failoverReported, !failoverClosed, !state.playbackFailoverSuppressed else {
            print("[Failover] mpv failure suppressed (\(reason)) reported=\(failoverReported) closed=\(failoverClosed) swapped=\(state.playbackFailoverSuppressed)")
            return false
        }
        failoverReported = true
        completeStartDeadline("failure")
        startWatchdog.noteCancelled()
        stopStartWatchdogTimer()
        var position = positionSec ?? cachedProps().position
        if !position.isFinite || position < 0 { position = max(0, state.positionSec) }
        // BUG-143: no usable network path at the moment of failure → offline, whatever was seen.
        let v = PlaybackFailureClassifier.applyingPath(verdict, pathSatisfied: NetworkPathMonitor.shared.isSatisfied)
        // spec-mpv-return §3.7: a return start that fails before it settled reports the held start
        // from the payload (independent of this controller's clock); the host routes it to the
        // return alert with a retry there.
        // Code r6-2: the payload's or a retry's held start, until a start settles (both owners).
        let recovery = PlayerReturnFailureOwner.recoveryStart(payloadStart: returnHandoff?.start,
                                                              contextReturnStart: context.returnStart,
                                                              settled: !returnStartUnsettled)
        if let recovery {
            if case .position(let held) = recovery { position = held }
            returnStartPending = false
            state.returnLandingPending = false
            print("[MPVReturn] return start failed g=\(returnHandoff?.returnGeneration ?? parkBox.generation) reason=\(PlaybackFailureClassifier.applyingPath(verdict, pathSatisfied: true).kind.rawValue) -> returnAlert start=\(recovery.logToken)")
        }
        print("[Failover] mpv failure: \(reason) pos=\(Int(position)) played=\(Int(secondsPlayed)) started=\(startedPlaying)"
              + " kind=\(v.kind.rawValue) http=\(v.httpStatus.map(String.init) ?? "-")")
        var failure = PlaybackFailure(reason: reason, positionSec: position,
                                      secondsPlayed: secondsPlayed, startedPlaying: startedPlaying,
                                      kind: v.kind, httpStatus: v.httpStatus)
        failure.returnRecovery = recovery
        onPlaybackFailed(failure)
        return true
    }

    /// (a) `MPV_END_FILE_REASON_ERROR`: mpv could not open or keep decoding the stream.
    private func reportEndFileError(_ message: String, logs: [String]) {
        let wasLiveReconnect = liveReconnectLoading
        liveReconnectLoading = false
        let told = reportPlaybackFailure(reason: "mpv: \(message)", startedPlaying: failoverLoadedUptime != nil,
                                         secondsPlayed: failoverSecondsPlayed,
                                         verdict: PlaybackFailureClassifier.fromMpvLog(logs, endFileError: message, watchdogFired: false))
        // GitHub #26: a live reconnect whose reopen failed (the channel is gone). With no host to
        // take the failure, or one that refused it, end the stream as it ended before reconnects
        // existed, so the player never sits on a frozen frame with nothing on screen to act on.
        if wasLiveReconnect, !told, !failoverReported {
            print("[Live] reconnect failed (\(message)), ending")
            state.isEnded = true
        }
    }

    /// (b) Arm the start watchdog when `loadfile` is issued: nothing loading within the budget is a
    /// failure (a dead host or stalled handshake makes mpv go quiet, not report an error).
    private func armStartWatchdog() {
        // Code r3-2: armed on every return start (its failure has an owner whatever the host).
        guard onPlaybackFailed != nil || onReturnFailed != nil else { return }
        startWatchdog = MPVStartWatchdog(limitSeconds: MPVStartWatchdog.limitSeconds(
            shortened: startWatchdogShortened, startupLimitSec: startupLimitSec))
        startWatchdog.noteLoadStarted(at: ProcessInfo.processInfo.systemUptime)
        print("[Failover] mpv start watchdog armed: \(Int(startWatchdog.limitSeconds)) s")
        startWatchdogTimer?.invalidate()
        let timer = Timer(timeInterval: 1, repeats: true) { [weak self] _ in
            self?.tickStartWatchdog()
        }
        RunLoop.main.add(timer, forMode: .common)
        startWatchdogTimer = timer
    }

    private func tickStartWatchdog() {
        switch startWatchdog.poll(now: ProcessInfo.processInfo.systemUptime) {
        case .waiting:
            break
        case .inactive:
            stopStartWatchdogTimer()
        case .fired:
            stopStartWatchdogTimer()
            // GitHub #26: the watchdog is re-armed for a live reconnect. A channel that played
            // and then failed to reopen is not a link that never started: report what it played,
            // as the end-file path does (nil / 0 on the first load, as before).
            reportPlaybackFailure(reason: "no media within \(Int(startWatchdog.limitSeconds)) s",
                                  startedPlaying: failoverLoadedUptime != nil, secondsPlayed: failoverSecondsPlayed,
                                  verdict: PlaybackFailureClassifier.fromMpvLog(logRing.snapshot, endFileError: nil,
                                                                                watchdogFired: true))
        }
    }

    private func stopStartWatchdogTimer() {
        startWatchdogTimer?.invalidate()
        startWatchdogTimer = nil
    }

    /// `MPV_EVENT_FILE_LOADED` (main thread): media is flowing, the watchdog stands down.
    private func noteMediaLoaded(at uptime: TimeInterval) {
        if failoverLoadedUptime == nil { failoverLoadedUptime = uptime }
        startWatchdog.noteFileLoaded()
        stopStartWatchdogTimer()
    }

    /// (c) A stub clip (debrid cache-sync placeholder, "service unavailable" video) on an auto flow:
    /// report it and stop playback. Manual picks never take this path — the viewer chose that
    /// stream. Returns true when the clip was rejected, so the caller skips the normal file-loaded
    /// work (resume seek, scrobble start, addon-subtitle fetch).
    private func rejectPlaceholderClip(durationSec: Double) -> Bool {
        guard onPlaybackFailed != nil, context.launchSource != .manual, durationSec.isFinite else { return false }
        guard WatchingPoliciesKt.isShortPlaceholderDuration(durationMs: Int64(durationSec * 1000)) else { return false }
        let seconds = Int(durationSec.rounded())
        print("[Failover] mpv placeholder clip rejected: \(seconds) s on an auto flow")
        reportPlaybackFailure(reason: "placeholder clip (\(seconds)s)", startedPlaying: true, secondsPlayed: 0,
                              verdict: .init(.placeholder))
        eventQueue.async { [weak self] in self?.command("stop") }
        return true
    }

    /// Fire `onPlaybackHealthy` once, when the play clock first reaches 300 s
    /// (`PlaybackFailoverPolicy.healthySeconds`). Called from the ~5 s progress-save tick in
    /// `refreshState`.
    private func reportHealthyIfNeeded() {
        guard !healthyReported, let onPlaybackHealthy, failoverLoadedUptime != nil else { return }
        let played = failoverSecondsPlayed
        guard played >= PlaybackFailoverPolicy.healthySeconds else { return }
        healthyReported = true
        print("[Failover] mpv healthy after \(Int(played)) s")
        onPlaybackHealthy(played)
    }

    /// True while this controller is actually going away: it, or anything above it in the
    /// containment chain, is being dismissed or removed from its parent. A full-screen cover
    /// presented over the player (the post-play card) also fires `viewWillDisappear`, but none of
    /// these flags are set then. Only meaningful from inside `viewWillDisappear`/`viewDidDisappear`.
    private var isLeavingPlayer: Bool {
        var node: UIViewController? = self
        while let current = node {
            if current.isBeingDismissed || current.isMovingFromParent { return true }
            node = current.parent
        }
        return false
    }

    /// BUG-165 / review r1 P1-1: the presentation this controller sits in is going away (an
    /// ancestor `isBeingDismissed`), as opposed to this controller being swapped out of a parent
    /// that stays (`isMovingFromParent` alone, the Up Next / failover `.id` swap).
    private var coverIsBeingDismissed: Bool {
        var node: UIViewController? = self
        while let current = node {
            if current.isBeingDismissed { return true }
            node = current.parent
        }
        return false
    }

    /// The viewer is leaving or the player is going away: no failure may be reported from here on.
    private func closeFailover() {
        failoverClosed = true
        startWatchdog.noteCancelled()
        stopStartWatchdogTimer()
    }

    // MARK: - Teardown

    deinit {
        pollTimer?.invalidate()
        startWatchdogTimer?.invalidate()
        startDeadlineTimer?.invalidate()
        transportInput?.invalidate()
        subtitleWatcher?.cancel()
        subtitleLoadingWatcher?.cancel()
        playerSettingsWatcher?.cancel()
        // Idempotent final scrobble stop — normally a no-op after viewDidDisappear, but covers
        // teardown paths where the disappearance callback never ran (ME-004). spec-mpv-return §3.6:
        // through the latch (the stop half only; `deinit` writes no progress).
        for observer in returnObservers { NotificationCenter.default.removeObserver(observer) }
        let inputs = deinitTeardownInputs()
        let teardown = teardownStop.next(.deinitialize, livePositionSec: inputs.positionSec, ownerValid: inputs.ownerValid)
        if case .flushAndStop(let atSec) = teardown { stopTraktScrobble(atSec: atSec) }
        releaseTeardownHold?()
        // The fresh controller owns the shared repository after a replacement (M11).
        if case .replaced = teardownStop.disposition {} else { SubtitleRepository.shared.clear() }
        destroyPlayer()
    }

    /// `deinit`'s latch inputs, read now (the identity immediately before the stop, r3-2).
    private func deinitTeardownInputs() -> (positionSec: Double, ownerValid: Bool) {
        (reportedOrClockSec, creationOwner == PlaybackIdentity.current())
    }

    private func destroyPlayer() {
        transportInput?.invalidate()
        // P3: the thumbnailer never touches mpv; closing first starts its abort while mpv shuts
        // down. Plain property writes (no weak reference formed in deinit).
        thumbScrubWork?.cancel()
        thumbReleaseWork?.cancel()
        previewTimeline.thumbs.cancel()
        thumbnailer?.close()
        thumbnailer = nil
        guard let ctx = mpv else { return }
        mpv = nil
        // mpv invokes the wakeup callback under the lock this call takes, so once it returns no
        // callback is running and none can start: shutdown's last wakeup never reaches the relay
        // (and the relay already turns one that slips in earlier into a no-op).
        mpv_set_wakeup_callback(ctx, nil, nil)
        // BUG-165 (rc4 verdict): `mpv_terminate_destroy` tears the Vulkan/Metal VO down and waits
        // for mpv's threads. It used to run on the main thread in this controller's deinit; the
        // device pass measured it at 76–132 ms there (Steven's ~6 s of black on exit is NOT this
        // call), but a main-thread stall of any length between the exit press and the picker is a
        // window in which remote presses queue up and land on whatever is under the cover. The
        // destroy now runs on `eventQueue` (serial: every queued mpv call drains first, and nothing
        // enqueues after `mpv` went nil above). The Metal layer is mpv's `wid`, so the block keeps it
        // alive until the VO has let go of it, and hands its last reference back to main (review r1
        // P3-2: a CALayer should not deallocate on a background queue).
        let layerRef = Unmanaged.passRetained(metalLayer)   // +1 held across the destroy, released on main
        let started = ProcessInfo.processInfo.systemUptime
        // spec-mpv-return §3.6 (M14): a replaced controller's destroy is timed and a stuck one logged;
        // nothing waits for it.
        let replaced = teardownStop.disposition != .normal
        let generation = parkBox.generation
        let done = MPVDestroyFlag()
        eventQueue.async {
            mpv_terminate_destroy(ctx)
            let took = Int((ProcessInfo.processInfo.systemUptime - started) * 1000)
            NSLog("[MPV] terminate_destroy took=%dms", took)
            done.set()
            if replaced { print("[MPVReturn] old destroy took=\(took)ms g=\(generation)") }
            DispatchQueue.main.async { layerRef.release() }
        }
        if replaced {
            DispatchQueue.main.asyncAfter(deadline: .now() + 10) {
                if !done.isSet { print("[MPVReturn] old destroy still pending g=\(generation)") }
            }
        }
        // Plain property writes (no weak reference formed): the store goes with the controller. The
        // mirror then accepts no store's snapshot.
        installPreviewStore(nil)
    }

    // MARK: - Event loop

    /// Runs on `eventQueue`: `MPVWakeupRelay` hops here for every mpv wakeup, so the controller is
    /// only ever loaded off mpv's own threads (see the relay). Drains every queued event.
    private func drainEvents() {
        guard let mpv = self.mpv else { return }
        while true {
            guard let ev = mpv_wait_event(mpv, 0) else { break }
            let id = ev.pointee.event_id
            if id == MPV_EVENT_NONE { break }
            if id == MPV_EVENT_SHUTDOWN { return }
            if id == MPV_EVENT_FILE_LOADED {
                self.fileLoadedUptime = ProcessInfo.processInfo.systemUptime
                let loadedAt = self.fileLoadedUptime
                self.alangTrace("file-loaded alang=\(self.getString("alang") ?? "-") aid=\(self.getString("aid") ?? "-")")
                // Read on eventQueue (never the main thread — see the property-cache note).
                let loadedDuration = self.getDouble("duration")
                DispatchQueue.main.async {
                    self.noteMediaLoaded(at: loadedAt)
                    // GitHub #26: a live reconnect reopened a stream that already played. Its
                    // window is short by nature (never a placeholder clip) and it has no resume.
                    if self.liveReconnectLoading {
                        self.liveReconnectLoading = false
                        self.restoreSideLoadedSubtitlesAfterLiveReconnect()
                        return
                    }
                    // Auto flows: a stub clip is a failed source, not an episode — no resume,
                    // no scrobble, no subtitle fetch.
                    if self.rejectPlaceholderClip(durationSec: loadedDuration) { return }
                    let resumeGeneration = self.applyPendingResume(actualDurationSec: loadedDuration)
                    // B24: buffering until the restart that completes this resume seek (or any
                    // restart when there is none). Before `onFileLoaded`, so the stage leads.
                    if self.startupStages.fileLoaded(resumeGeneration: resumeGeneration) { self.publishStartupStage() }
                    self.onFileLoaded()
                }
                self.refreshTracksAsync()
                self.readChapters()
            }
            // Engine-confirmed seek completion for `skipPlanner` (see `issueSeek`): our seek
            // started (SEEK), then playback restarted after it (PLAYBACK_RESTART). A restart
            // with no seek of ours started — start of playback, a track switch — is ignored.
            if id == MPV_EVENT_SEEK, let generation = self.awaitingSeekStartGeneration {
                self.awaitingSeekStartGeneration = nil
                self.startedSeekGeneration = generation
                if let waiting = self.exactAwaitsSeekStart, waiting.generation == generation {
                    self.exactAwaitsSeekStart = nil
                    DispatchQueue.main.async { waiting.body() }
                }
            }
            if id == MPV_EVENT_PLAYBACK_RESTART {
                // B24: which of our seeks (if any) this restart completes, read before the block
                // below clears it. Strong hop (the BUG-141 rule); a few per file, never per frame.
                let completes = self.startedSeekGeneration
                DispatchQueue.main.async {
                    if self.startupStages.playbackRestart(completesSeek: completes) { self.publishStartupStage() }
                }
            }
            if id == MPV_EVENT_PLAYBACK_RESTART, let generation = self.startedSeekGeneration {
                self.startedSeekGeneration = nil
                // Read on eventQueue (never the main thread — see the property-cache note).
                var timePos = Double.nan
                let ok = mpv_get_property(mpv, "time-pos", MPV_FORMAT_DOUBLE, &timePos) >= 0
                let landed = ok ? timePos : .nan
                #if DEBUG
                NSLog("[SeekProbe] restart gen=%ld landed=%.3f", generation, landed)
                #endif
                DispatchQueue.main.async {
                    // spec-mpv-return §3.5: a return start's landing is checked first (own generation).
                    self.returnSeekFinished(generation: generation, result: .landed(atSec: landed.isFinite ? landed : nil))
                    if landed.isFinite { self.reportedPosition.seekLanded(atSec: landed) }
                    // The preview playhead hands back to the real position on a commit's first
                    // landing, whether or not the planner guard below passes.
                    self.transportInput.seekLandedForCommit(generation: generation)
                    // A newer seek was issued meanwhile: this is not its completion.
                    guard generation == self.seekGeneration else { return }
                    self.previewTimeline.harvest.noteSeekLanded(now: ProcessInfo.processInfo.systemUptime)
                    self.previewTimeline.thumbs.noteSeekLanded(now: ProcessInfo.processInfo.systemUptime)
                    self.skipPlanner.seekCompleted(atSec: landed, now: ProcessInfo.processInfo.systemUptime)
                    // Keyframes landed: show that picture first, then run the exact stage.
                    self.transportInput.seekLandedForExact(generation: generation)
                    // The cache may still hold the pre-seek position (its property-change event
                    // can trail this one): the next UI tick must see where the seek landed.
                    // Written HERE, after the planner heard the completion (a lock-guarded cache
                    // write, no mpv call): a UI tick between an earlier eventQueue write and
                    // this block would evaluate the landing before it is marked deliberate.
                    if landed.isFinite { self.updateProps { $0.position = landed } }
                }
            }
            if id == MPV_EVENT_PROPERTY_CHANGE, let data = ev.pointee.data {
                let prop = UnsafePointer<mpv_event_property>(OpaquePointer(data)).pointee
                self.handlePropertyChange(userdata: ev.pointee.reply_userdata, prop: prop)
            }
            if id == MPV_EVENT_COMMAND_REPLY, MPVSubtitleSideLoadQueue.isReply(ev.pointee.reply_userdata) {
                self.finishSubtitleSideLoad(replyId: ev.pointee.reply_userdata, error: ev.pointee.error)
            }
            if id == MPV_EVENT_AUDIO_RECONFIG {
                // P5 B20: the output layout is known (or changed): rebuild the Dialogue filter.
                self.applyAudioFilter()
            }
            if id == MPV_EVENT_START_FILE {
                // r1 P3: the ring is evidence about the file being loaded now (event order).
                self.logRing.clear()
            }
            if id == MPV_EVENT_END_FILE, let data = ev.pointee.data {
                let endFile = UnsafePointer<mpv_event_end_file>(OpaquePointer(data)).pointee
                if endFile.reason == MPV_END_FILE_REASON_ERROR {
                    let message = String(cString: mpv_error_string(endFile.error))
                    print("[MPV] End file error: \(message)")
                    // This block runs on `eventQueue`; the report is a main-thread affair. The log
                    // ring is copied here, in event order, so later lines cannot blur the evidence.
                    let logs = self.logRing.snapshot
                    DispatchQueue.main.async { [weak self] in
                        self?.reportEndFileError(message, logs: logs)
                    }
                }
            }
            if id == MPV_EVENT_LOG_MESSAGE,
               let msg = UnsafeMutablePointer<mpv_event_log_message>(OpaquePointer(ev.pointee.data)) {
                let level = String(cString: msg.pointee.level!)
                let text = String(cString: msg.pointee.text!)
                print("[MPV] \(level): \(text)", terminator: "")
                if level == "warn" || level == "error" || level == "fatal" {
                    let prefix = msg.pointee.prefix.map { String(cString: $0) } ?? "mpv"
                    self.logRing.append(prefix: prefix, text: text.trimmingCharacters(in: .whitespacesAndNewlines))
                }
                #if DEBUG
                NSLog("[MPV] %@: %@", level, text.trimmingCharacters(in: .newlines))   // reaches `log stream`
                #endif
            }
        }
    }

    /// Runs on `eventQueue`. Folds a property-change payload into the snapshot; only a
    /// track-count change escalates to the (also off-main) track-list walk.
    private func handlePropertyChange(userdata: UInt64, prop: mpv_event_property) {
        guard let observed = ObservedProp(rawValue: userdata) else { return }

        func asDouble() -> Double? {
            guard prop.format == MPV_FORMAT_DOUBLE, let d = prop.data else { return nil }
            return d.assumingMemoryBound(to: Double.self).pointee
        }
        func asFlag() -> Bool? {
            guard prop.format == MPV_FORMAT_FLAG, let d = prop.data else { return nil }
            return d.assumingMemoryBound(to: Int32.self).pointee != 0
        }
        func asInt() -> Int64? {
            guard prop.format == MPV_FORMAT_INT64, let d = prop.data else { return nil }
            return d.assumingMemoryBound(to: Int64.self).pointee
        }

        switch observed {
        case .timePos:
            if let v = asDouble() { updateProps { $0.position = v } }
        case .duration:
            if let v = asDouble() { updateProps { $0.duration = v } }
        case .pause:
            if let v = asFlag() { updateProps { $0.paused = v } }
        case .coreIdle:
            if let v = asFlag() { updateProps { $0.coreIdle = v } }
        case .pausedForCache:
            if let v = asFlag() {
                var rising = false
                updateProps { rising = v && !$0.cacheWait; $0.cacheWait = v }
                if rising { cacheWaitCount += 1 }
            }
        case .eofReached:
            if let v = asFlag() { updateProps { $0.eof = v } }
        case .trackCount:
            // While side-loads run, each one adds a track: `finishSubtitleSideLoad` decides which
            // of those walks are worth it (a 100-track walk per load is not).
            if !subtitleSideLoads.isActive { refreshTracksAsync() }
        case .videoW:
            if let v = asInt() { updateProps { $0.videoW = v } }
        case .videoH:
            if let v = asInt() {
                updateProps { $0.videoH = v }
                if v > 0 { refreshBadgeVideoParams() }
            }
        case .aid:
            if let v = asInt() {
                alangTrace("aid changed -> \(v)")
                publishBadgeFacts(aid: Int(v))
            }
        case .cacheBuffering:
            if let v = asInt() { updateProps { $0.cacheBufferingPct = v } }
        case .seekable:
            if let v = asFlag() { updateProps { $0.seekable = v } }
        case .fileFormat:
            if prop.format == MPV_FORMAT_STRING, let d = prop.data,
               let c = d.assumingMemoryBound(to: UnsafePointer<CChar>?.self).pointee {
                let v = String(cString: c)
                updateProps { $0.fileFormat = v }
            }
        }
    }

    /// THE resume seek (user-initiated for skip logic: an intro interval this lands inside must
    /// not be auto-skipped). Sets `didResumeSeek` so later code can identify it.
    /// Returns the resume seek's generation (nil = no resume seek), for the B24 startup stages.
    @discardableResult
    private func applyPendingResume(actualDurationSec: Double) -> Int? {
        if let seconds = pendingResumeSec {
            pendingResumeSec = nil
            didResumeSeek = true
            // spec-mpv-return §3.5: a payload's `.position` start is an exact seek with its landing checked.
            if let p = returnHandoff, case .position = p.start {
                returnSeeks.beginReturnLanding(targetSec: seconds, durationAtIssue: actualDurationSec)
                state.returnLandingPending = true
                return issueSeek(kind: .resume, targetSec: seconds,
                                 args: [String(format: "%.3f", seconds), "absolute+exact"], role: .resume)
            }
            return issueSeek(kind: .resume, targetSec: seconds, args: [String(format: "%.3f", seconds), "absolute"],
                             role: .resume)
        }
        guard let entry = pendingResumeEntry else { return nil }
        pendingResumeEntry = nil
        if actualDurationSec > 0 {
            let seconds = Double(entry.resolveResumePosition(actualDurationMs: Int64(actualDurationSec * 1000))) / 1000.0
            guard seconds > 10 else { return nil }
            didResumeSeek = true
            return issueSeek(kind: .resume, targetSec: seconds, args: [String(format: "%.3f", seconds), "absolute"],
                             role: .resume)
        } else {
            // Duration unknown (some HLS): let mpv resolve the percentage itself.
            let pct = Double(entry.progressFraction) * 100
            guard pct > 0 else { return nil }
            didResumeSeek = true
            return issueSeek(kind: .resume, targetSec: nil, args: [String(format: "%.3f", pct), "absolute-percent"],
                             role: .resume)
        }
    }

    /// B24 (main thread): mirror the reducer's stage into the screen state and log the change.
    private func publishStartupStage() {
        let stage = startupStages.stage
        state.startupStage = stage
        if stage.isStarted {
            state.playbackStarted = true
            returnSeeks.startupCompleted()
            if !returnSeeks.hasLanding {
                reportedPosition.reached(.unknown)   // the resume restart's landing follows (seekLanded)
                completeStartDeadline("started")
            }
            applyPauseAfterFirstFrameIfPending()
            returnStartedNoted()
        }
        let t = ProcessInfo.processInfo.systemUptime - loadingStartUptime
        print("[Loading] engine=mpv stage=\(stage.logToken) t=+\(String(format: "%.2f", t))s")
    }

    // MARK: - libmpv C-interop helpers

    /// Returns mpv's status (< 0 = error, already logged; also < 0 when there is no player).
    @discardableResult
    private func command(_ command: String, args: [String?] = []) -> CInt {
        guard mpv != nil else { return -1 }
        var strArgs = args
        strArgs.insert(command, at: 0)
        strArgs.append(nil)
        var cargs = strArgs.map { $0.flatMap { UnsafePointer<CChar>(strdup($0)) } }
        defer { for ptr in cargs where ptr != nil { free(UnsafeMutablePointer(mutating: ptr!)) } }
        let status = mpv_command(mpv, &cargs)
        checkError(status)
        return status
    }

    /// `mpv_command_async`: returns at once (< 0 = refused, already logged); the result arrives as
    /// MPV_EVENT_COMMAND_REPLY carrying `replyId`.
    @discardableResult
    private func commandAsync(replyId: UInt64, _ command: String, args: [String?] = []) -> CInt {
        guard mpv != nil else { return -1 }
        var strArgs = args
        strArgs.insert(command, at: 0)
        strArgs.append(nil)
        var cargs = strArgs.map { $0.flatMap { UnsafePointer<CChar>(strdup($0)) } }
        defer { for ptr in cargs where ptr != nil { free(UnsafeMutablePointer(mutating: ptr!)) } }
        let status = mpv_command_async(mpv, replyId, &cargs)
        checkError(status)
        return status
    }

    /// `eventQueue` only. Runs `args` through `mpv_command_ret`, hands the result node to `read`
    /// while it is valid, then frees it. `read` must copy out anything it keeps.
    private func withCommandResult<T>(_ args: [String], _ read: (mpv_node) -> T?) -> T? {
        guard let mpv else { return nil }
        var cargs: [UnsafePointer<CChar>?] = args.map { UnsafePointer(strdup($0)) } + [nil]
        defer { for p in cargs where p != nil { free(UnsafeMutablePointer(mutating: p!)) } }
        var result = mpv_node()
        let status = mpv_command_ret(mpv, &cargs, &result)
        guard status >= 0 else { checkError(status); return nil }
        defer { mpv_free_node_contents(&result) }
        return read(result)
    }

    /// `eventQueue` only. `screenshot-raw video [bgr0]`: the decoded frame without subtitles or
    /// OSD, scaled to the store's thumbnail straight from the node's bytes before the node is
    /// freed (P3-F9 hygiene: no 11 MB copy per capture).
    private func screenshotRaw(withFormat: Bool) -> MPVHarvestCapture? {
        let args = withFormat ? ["screenshot-raw", "video", "bgr0"] : ["screenshot-raw", "video"]
        return withCommandResult(args) { node in
            guard node.format == MPV_FORMAT_NODE_MAP, let list = node.u.list else { return nil }
            var w = 0, h = 0, stride = 0, fmt = "", bytes: UnsafeRawBufferPointer?
            for i in 0..<Int(list.pointee.num) {
                guard let k = list.pointee.keys?[i] else { continue }
                let v = list.pointee.values[i]
                switch String(cString: k) {
                case "w": w = Int(v.u.int64)
                case "h": h = Int(v.u.int64)
                case "stride": stride = Int(v.u.int64)
                case "format": if v.format == MPV_FORMAT_STRING, let s = v.u.string { fmt = String(cString: s) }
                case "data":
                    if v.format == MPV_FORMAT_BYTE_ARRAY, let ba = v.u.ba, let p = ba.pointee.data {
                        // Borrowed: valid only inside this closure (the node is freed after it).
                        bytes = UnsafeRawBufferPointer(start: p, count: ba.pointee.size)
                    }
                default: break
                }
            }
            guard w > 0, h > 0, stride >= w * 4, let bytes, bytes.count >= stride * h else { return nil }
            let thumb = PreviewFrameScaler.makeThumbnail(width: w, height: h, stride: stride, format: fmt, bytes: bytes)
            return MPVHarvestCapture(width: w, height: h, format: fmt, thumb: thumb)
        }
    }

    private func getDouble(_ name: String) -> Double {
        guard mpv != nil else { return 0 }
        var data = Double()
        mpv_get_property(mpv, name, MPV_FORMAT_DOUBLE, &data)
        return data
    }

    private func getInt(_ name: String) -> Int {
        guard mpv != nil else { return 0 }
        var data = Int64()
        mpv_get_property(mpv, name, MPV_FORMAT_INT64, &data)
        return Int(data)
    }

    private func getString(_ name: String) -> String? {
        guard mpv != nil else { return nil }
        guard let cstr = mpv_get_property_string(mpv, name) else { return nil }
        let str = String(cString: cstr)
        mpv_free(cstr)
        return str
    }

    private func getFlag(_ name: String) -> Bool {
        guard mpv != nil else { return false }
        var data = Int64()
        mpv_get_property(mpv, name, MPV_FORMAT_FLAG, &data)
        return data > 0
    }

    private func setFlag(_ name: String, _ flag: Bool) {
        guard mpv != nil else { return }
        var data: Int = flag ? 1 : 0
        mpv_set_property(mpv, name, MPV_FORMAT_FLAG, &data)
    }

    private func checkError(_ status: CInt) {
        if status < 0 {
            print("[MPV] API error: \(String(cString: mpv_error_string(status)))")
        }
    }
}

// MARK: - Transport seam (Aether Phase 1, W2-B)
//
// Each member wraps the code the transport ran inline before the seam, unchanged: the same mpv
// commands and arguments on the same queue, the same cached reads (never a main-thread
// `mpv_get_property`). The class is `final`, so these are direct calls.

extension MPVTVPlayerViewController: PlayerTransportEngine {
    var canTransport: Bool { mpv != nil }
    var mediaLoaded: Bool { fileLoaded }
    var transportPositionSec: Double { cachedProps().position }
    var transportDurationSec: Double { cachedProps().duration }
    var transportIsPaused: Bool { cachedProps().paused }

    /// Builds the `seek` arguments the transport passed inline: `%.3f` seconds and mpv's flags.
    @discardableResult
    func issueSeek(kind: SkipSegmentPlanner.SeekKind, targetSec: Double?, fromSec: Double?,
                   mode: TransportSeekMode, planner: Bool, onRejected: (() -> Void)?) -> Int {
        let args: [String?]
        switch mode {
        case .relative(let deltaSec): args = [String(format: "%.3f", deltaSec), "relative"]
        case .absolute: args = [String(format: "%.3f", targetSec ?? 0), "absolute"]
        case .absoluteKeyframes: args = [String(format: "%.3f", targetSec ?? 0), "absolute+keyframes"]
        case .absoluteExact: args = [String(format: "%.3f", targetSec ?? 0), "absolute+exact"]
        }
        return issueSeek(kind: kind, targetSec: targetSec, fromSec: fromSec, args: args,
                         planner: planner, onRejected: onRejected)
    }

    /// The keyframes stage has not landed within 1.5 s (slow uncached seek). Stacking the exact
    /// seek before mpv has even started the keyframes one would misattribute that SEEK event to
    /// the exact stage, so `body` waits for it: `drainEvents` runs it as soon as mpv reports it.
    func whenSeekStarted(generation: Int, _ body: @escaping () -> Void) {
        eventQueue.async { [weak self] in
            guard let self else { return }
            if self.awaitingSeekStartGeneration == generation {
                self.exactAwaitsSeekStart = (generation, body)
            } else {
                DispatchQueue.main.async { body() }
            }
        }
    }

    var hasSeekInFlight: Bool { skipPlanner.seekInFlight != nil }
    var seekInFlightTargetSec: Double? { skipPlanner.seekInFlight?.targetSec }
    /// A click goes to mpv as a relative seek (`issueSeek` above).
    var seekLandingSemantics: SeekLandingSemantics { .mpvRelative }

    func noteTransportInput(now: TimeInterval) -> Bool {
        skipPlanner.noteInput(now: now)
    }

    func refreshSkipPrompt() {
        let snap = cachedProps()
        updateSkipPrompt(position: snap.position, duration: snap.duration, paused: snap.paused)
    }

    func refineSkipSeek(targetSec: Double, fromSec: Double, now: TimeInterval) {
        skipPlanner.refineSeek(targetSec: targetSec, fromSec: fromSec, now: now)
    }

    func recordUserSpan(fromSec: Double, toSec: Double) {
        skipPlanner.recordUserSpan(fromSec: fromSec, toSec: toSec)
    }

    func beginScan(rate: Int) {
        eventQueue.async { [weak self] in
            guard let self, self.mpv != nil else { return }
            // eventQueue read and store, never main: `endScan`'s block runs after this one.
            self.scanWasMuted = self.getFlag("mute")
            self.setFlag("mute", true)
            _ = self.command("set", args: ["audio-pitch-correction", "no"])
            self.setMpvDouble("speed", Double(rate))
        }
    }

    func setScanRate(_ rate: Int) {
        eventQueue.async { [weak self] in self?.setMpvDouble("speed", Double(rate)) }
    }

    func endScan(restoreSpeed: Double) {
        // Code r4-4: the unmute goes through the gate (a parked player stays muted; a kept one is
        // unmuted by `keepAfterReturn`). Speed and pitch are restored either way.
        eventQueue.async { [weak self] in
            guard let self, self.mpv != nil else { return }
            self.setMpvDouble("speed", restoreSpeed)
            _ = self.command("set", args: ["audio-pitch-correction", "yes"])
        }
        gatedOnQueue(.unpause, site: "scan unmute") { c in
            c.setFlag("mute", c.scanWasMuted ?? false)
            c.scanWasMuted = nil
        }
    }

    func previewRequestsEnded(now: TimeInterval) {
        thumbScrubWork?.cancel(); thumbScrubWork = nil
        previewTimeline.thumbs.noteScrubEnded(now: now)
    }

    /// P3: no frame, or one more than 5 s off: ask the thumbnailer for the keyframe there. Reads
    /// the tolerance-bounded match (BUG-181 leaves the refine rule as it was).
    func previewLookupMissed(targetSec: Double, matchSec: Double?) {
        if previewTimeline.thumbs.lookupWantsRefine(target: targetSec, matchSec: matchSec) {
            noteThumbScrubMiss(target: targetSec)
        }
    }
}

extension MPVTVPlayerViewController: PlayerTransportHost {
    var pauseCardEnabled: Bool { playerSettings?.pauseOverlayEnabled != false }
    var isLeavingPlayerForLog: Bool { isLeavingPlayer }
    func prepareTracksForPanel() { refreshTracksAsync() }
    func exitPlayer() {
        closeFailover()
        onExit?()
    }
}

extension MPVTVPlayerViewController: ChromePlayerController {}

/// Builds the player controller for `engine` (any `ChromePlayerController`) and hands it the
/// screen's hooks. Read once, when the controller is made: a presenter that switches engines must
/// give each engine its own screen identity (a different `switch` case or `.id(engine)`), or this
/// never runs again.
private struct MPVPlayerRepresentable: UIViewControllerRepresentable {
    let context: PlaybackContext
    let state: MPVPlaybackState
    /// Which controller to build: `.aether` builds the Aether controller (W3-A), every other engine mpv.
    let engine: PlaybackEngine
    let onExit: () -> Void
    /// Failover hooks, handed straight to the controller (see its doc comments).
    let onPlaybackFailed: ((PlaybackFailure) -> Void)?
    let onPlaybackHealthy: ((Double) -> Void)?
    /// The Aether controller's handoff to mpv; unused by the mpv controller.
    let onFallback: ((PlaybackHandoff) -> Void)?
    let startWatchdogShortened: Bool
    let secondsPlayedBeforeFallback: Double
    /// B10 (BUG-166): see `MPVTVPlayerViewController.forcesGpuNext`.
    let forcesGpuNext: Bool
    /// Aether W3-C: see `MPVTVPlayerViewController.handoffPositionSec`.
    let handoffPositionSec: Double?
    /// W4: see `MPVTVPlayerViewController.startupLimitSec` (Aether has the same property).
    let startupLimitSec: Double?
    /// spec-mpv-return: the return payload, the host's lease and token, the replacement hook (mpv only).
    var returnHandoff: PlayerReturnHandoff? = nil
    var displayLease: DisplayCriteriaLease? = nil
    var leaseToken = 0
    var onReturnReplace: ((PlayerReturnHandoff, () -> Void) -> Bool)? = nil
    var trackerChain: TrackerReturnChain? = nil
    var onReturnFailed: ((PlaybackFailure) -> Void)? = nil
    var returnGenerationBase = 0

    func makeUIViewController(context ctx: Context) -> UIViewController {
        let controller: ChromePlayerController
        switch engine {
        case .aether:
            let aether = AetherTVPlayerViewController(context: context, state: state)
            aether.onFallback = onFallback
            aether.failureDecider = AetherFailurePolicy()   // W3-C: the ladder incl. the 10 s interruption window
            aether.startupLimitSec = startupLimitSec
            controller = aether
        default:
            let mpv = MPVTVPlayerViewController(context: context, state: state)
            // Before anything touches `controller.view`: `viewDidLoad` runs `setupMpv`, which reads it.
            mpv.forcesGpuNext = forcesGpuNext
            mpv.handoffPositionSec = handoffPositionSec
            mpv.startupLimitSec = startupLimitSec
            mpv.returnHandoff = returnHandoff
            mpv.displayLease = displayLease
            mpv.leaseToken = leaseToken
            mpv.onReturnReplace = onReturnReplace
            mpv.trackerChain = trackerChain
            mpv.onReturnFailed = onReturnFailed
            mpv.returnGenerationBase = returnGenerationBase
            controller = mpv
        }
        controller.onExit = onExit
        controller.onPlaybackFailed = onPlaybackFailed
        controller.onPlaybackHealthy = onPlaybackHealthy
        controller.startWatchdogShortened = startWatchdogShortened
        controller.secondsPlayedBeforeFallback = secondsPlayedBeforeFallback
        return controller
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}

/// SwiftUI host for the libmpv player + transport overlay; presented full-screen over the stream
/// picker. When `onPlayNext` is provided and the context carries the series episode list, a
/// next-episode autoplay card appears near the end of playback (`NextEpisodeEngine`).
///
/// NOTE for presenters: when swapping contexts for autoplay, apply `.id(context.id)` so SwiftUI
/// rebuilds this screen (and the libmpv controller) for the new episode.
struct MPVPlayerScreen: View {
    let context: PlaybackContext
    var onPlayNext: ((PlaybackContext) -> Void)? = nil
    /// Phase 1 routing diagnostic (from `PlayerEngineRouter`) surfaced in Stream Info; playback is
    /// unaffected — this screen always renders via libmpv.
    var routingNote: String? = nil
    /// Failover hooks, set by `PlayerScreen` (all unset = today's behaviour). See
    /// `MPVTVPlayerViewController` for when each fires.
    var onPlaybackFailed: ((PlaybackFailure) -> Void)? = nil
    var onPlaybackHealthy: ((Double) -> Void)? = nil
    /// The native engine already failed before start: give this attempt the shortened start budget.
    var startWatchdogShortened = false
    /// Seconds the native engine played before falling back to this screen.
    var nativeSecondsPlayedBeforeFallback: Double = 0
    /// B10 (BUG-166): a Dolby Vision profile 5 stream routed to mpv renders with `gpu-next`
    /// (`EngineDecision.prefersGpuNext`). Read once, when the controller is made.
    var forcesGpuNext = false
    /// Aether W3-C: the position the engine that fell back to this screen was at; mpv resumes there
    /// (read once, when the controller is made).
    var handoffPositionSec: Double? = nil
    /// P5 B22: set by presenters that can push a Detail page after the player closes; enables the
    /// post-play More Like This row.
    var onOpenTitle: ((MetaPreview) -> Void)? = nil
    /// Which player controller this screen hosts (read once, when it is made): `.aether` hosts the
    /// Aether controller, every other value mpv.
    var engine: PlaybackEngine = .mpv
    /// The Aether controller's handoff to mpv; never fired by mpv.
    var onFallback: ((PlaybackHandoff) -> Void)? = nil
    /// W4: the auto-picked context's start-up limit, handed to the controller's start watchdog
    /// (read once, when the controller is made). nil for every other start.
    var startupLimitSec: Double? = nil
    /// W4: the first frame showed (`state.playbackStarted` became true). `PlayerScreen` forwards
    /// it once per context to the host.
    var onPlaybackStarted: (() -> Void)? = nil
    /// W4 review r1: the viewer made a choice of their own in this player (`NextEpisodeEngine`'s
    /// Sources pick, episode jump, Play Next), before any resolve. Read once, when the engine is made.
    var onViewerChoice: ((UUID) -> Void)? = nil
    /// Review r2: that choice will not reach the screen (same id).
    var onViewerChoiceAbandoned: ViewerChoiceEndHandler? = nil
    /// spec-mpv-return: see `MPVTVPlayerViewController.returnHandoff` (read once, when the controller is made).
    var returnHandoff: PlayerReturnHandoff? = nil
    var displayLease: DisplayCriteriaLease? = nil
    var leaseToken = 0
    var onReturnReplace: ((PlayerReturnHandoff, () -> Void) -> Bool)? = nil
    var trackerChain: TrackerReturnChain? = nil
    var onReturnFailed: ((PlaybackFailure) -> Void)? = nil
    var returnGenerationBase = 0

    @StateObject private var state: MPVPlaybackState
    @StateObject private var upNext: NextEpisodeEngine
    @StateObject private var moreLikeThisLoader = PostPlayMoreLikeThisLoader()
    @Environment(\.dismiss) private var dismiss
    /// `pauseOverlayEnabled` (the shared Pause Info Card setting), read once in `onAppear`.
    @State private var pauseCardEnabled = true
    @StateObject private var panelModel: PlayerTopPanelModel
    @State private var panelAdapter: MPVPlayerPanelAdapter?
    /// P4 B24: Settings › Playback › Loading Screen, read in `init` (critique C17).
    @State private var loadingOverlayOn: Bool

    /// Up-next chip label (the native screen's `UpNextAction` for the same phase); nil = no chip.
    /// The offline card offers Play Next too: D-pad Down starts the deferred search (`playNow`).
    private var upNextChipAction: String? { UpNextAction(phase: upNext.phase)?.title }

    /// The transport pill row. Episodes reads the engine's list (BUG-229: it may arrive after start).
    private func updateTransportPills() {
        var pills = PillKind.visible(
            isSeries: context.contentType == "series", canSwitchStreams: onPlayNext != nil,
            hasEpisodes: !upNext.episodes.isEmpty)
        // Aether Phase 1 (plan section 14): the Aspect pill is mpv's picture fit; hidden on Aether.
        if engine == .aether { pills.removeAll { $0 == .aspect } }
        state.transport.pills = pills
        // A popover whose disc left the row (Sources/Episodes) cannot stay open without its anchor.
        if let open = state.transport.openPopover, !state.transport.pills.contains(open) {
            state.closeOverlay?()
        }
    }

    init(context: PlaybackContext, onPlayNext: ((PlaybackContext) -> Void)? = nil, routingNote: String? = nil,
         onPlaybackFailed: ((PlaybackFailure) -> Void)? = nil,
         onPlaybackHealthy: ((Double) -> Void)? = nil,
         startWatchdogShortened: Bool = false,
         nativeSecondsPlayedBeforeFallback: Double = 0,
         forcesGpuNext: Bool = false,
         handoffPositionSec: Double? = nil,
         onOpenTitle: ((MetaPreview) -> Void)? = nil,
         engine: PlaybackEngine = .mpv,
         onFallback: ((PlaybackHandoff) -> Void)? = nil,
         startupLimitSec: Double? = nil,
         onPlaybackStarted: (() -> Void)? = nil,
         onViewerChoice: ((UUID) -> Void)? = nil,
         onViewerChoiceAbandoned: ViewerChoiceEndHandler? = nil,
         returnHandoff: PlayerReturnHandoff? = nil,
         displayLease: DisplayCriteriaLease? = nil,
         leaseToken: Int = 0,
         onReturnReplace: ((PlayerReturnHandoff, () -> Void) -> Bool)? = nil,
         trackerChain: TrackerReturnChain? = nil,
         onReturnFailed: ((PlaybackFailure) -> Void)? = nil,
         returnGenerationBase: Int = 0) {
        self.context = context
        self.returnGenerationBase = returnGenerationBase
        self.trackerChain = trackerChain
        self.onReturnFailed = onReturnFailed
        self.returnHandoff = returnHandoff
        self.displayLease = displayLease
        self.leaseToken = leaseToken
        self.onReturnReplace = onReturnReplace
        self.startupLimitSec = startupLimitSec
        self.onPlaybackStarted = onPlaybackStarted
        self.onViewerChoice = onViewerChoice
        self.onViewerChoiceAbandoned = onViewerChoiceAbandoned
        self.onOpenTitle = onOpenTitle
        self.engine = engine
        self.onFallback = onFallback
        self.onPlayNext = onPlayNext
        self.routingNote = routingNote
        self.forcesGpuNext = forcesGpuNext
        self.handoffPositionSec = handoffPositionSec
        self.onPlaybackFailed = onPlaybackFailed
        self.onPlaybackHealthy = onPlaybackHealthy
        self.startWatchdogShortened = startWatchdogShortened
        self.nativeSecondsPlayedBeforeFallback = nativeSecondsPlayedBeforeFallback
        _loadingOverlayOn = State(initialValue: PlayerLoadingOverlaySetting.enabled)
        let playbackState = MPVPlaybackState(title: context.title)
        playbackState.engine = engine
        _state = StateObject(wrappedValue: playbackState)
        _upNext = StateObject(wrappedValue: NextEpisodeEngine(
            context: context,
            onPlayNext: { [weak playbackState] next in
                // A context swap is underway: the outgoing player must not report a failover.
                guard let onPlayNext else { return }
                playbackState?.playbackFailoverSuppressed = true
                onPlayNext(next)
            },
            onViewerChoice: onViewerChoice,
            onViewerChoiceAbandoned: onViewerChoiceAbandoned
        ))
        _panelModel = StateObject(wrappedValue: PlayerTopPanelModel(
            info: PlayerPanelInfo(header: NativeInfoHeader(context: context))))
    }

    /// Chip insets: above the pill row while the bar shows, the plain edge padding otherwise.
    private var chipBottomInset: CGFloat {
        if state.scrubCardUp { return PlayerChipStyle.scrubCardBottomInset }   // above the scrub card
        return state.controlsVisible ? PlayerChipStyle.barUpBottomInset : PlayerChipStyle.edgePadding
    }
    private var chipTrailingInset: CGFloat {
        state.controlsVisible ? PlayerChipStyle.barUpTrailingInset : PlayerChipStyle.edgePadding
    }
    private var pauseCardVisible: Bool {
        state.isPaused && !state.controlsVisible && !state.isBuffering && pauseCardEnabled
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            MPVPlayerRepresentable(
                context: context, state: state, engine: engine,
                onExit: { dismiss() },
                onPlaybackFailed: onPlaybackFailed,
                onPlaybackHealthy: onPlaybackHealthy,
                onFallback: onFallback,
                startWatchdogShortened: startWatchdogShortened,
                secondsPlayedBeforeFallback: nativeSecondsPlayedBeforeFallback,
                forcesGpuNext: forcesGpuNext,
                handoffPositionSec: handoffPositionSec,
                startupLimitSec: startupLimitSec,
                returnHandoff: returnHandoff,
                displayLease: displayLease,
                leaseToken: leaseToken,
                onReturnReplace: onReturnReplace,
                trackerChain: trackerChain,
                onReturnFailed: onReturnFailed,
                returnGenerationBase: returnGenerationBase
            )
            .ignoresSafeArea()

            // B24: before the start the loading screen says what is happening; this spinner is
            // the mid-play rebuffer only (and the whole startup again with the screen off).
            if state.isBuffering && (state.playbackStarted || !loadingOverlayOn)
                && !(loadingOverlayOn && (state.displayModeHolding || state.returnLandingPending)) {
                ProgressView()
                    .scaleEffect(1.6)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }

            PlayerTransportBar(model: state.transport, state: state)

            // Insights: the disc popovers and the text pills' shelves, over the bar (never
            // presented; the video keeps playing). See `MPVPlayerOverlay`.
            MPVPlayerOverlay(model: state.transport, state: state, panelModel: panelModel, engine: upNext,
                             canSwitchStreams: onPlayNext != nil)

            #if DEBUG
            SeekProbeLabel(probe: state.seekProbe)
            #endif

            PlayerAspectFlashHost(model: state.transport)

            // B24: the loading screen until the first PLAYBACK_RESTART after the resume seek. Above
            // the transport bar, which `viewDidAppear` raises at load: the startup frame is the
            // overlay, not the bar over a black picture. Never on a mid-play rebuffer.
            if loadingOverlayOn && (!state.playbackStarted || state.displayModeHolding || state.returnLandingPending) {
                PlayerLoadingOverlay(context: context, stage: state.startupStage)
                    .transition(.opacity)
            }

            // Metadata card after a sustained pause (Android TV PauseOverlay parity).
            // It waits for the bar's fade (0.25 s) before fading in; any press raises the bar,
            // which removes it.
            if pauseCardVisible {
                PauseInfoCard(context: context, positionSec: state.positionSec, durationSec: state.durationSec)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                    .padding(60)
                    .transition(.opacity.animation(.easeInOut(duration: 0.25).delay(0.25)))
            }

            // Clock (Settings → player.showClock) above the live diagnostics, one trailing stack;
            // the clock fades with the bar.
            let showsClock = state.transport.showsClock
            if showsClock || (state.showStreamInfo && state.streamInfo != nil) {
                VStack(alignment: .trailing, spacing: Theme.Spacing.md) {
                    if showsClock {
                        PlayerTransportClock()
                            .opacity(state.controlsVisible ? 1 : 0)
                            .animation(.easeInOut(duration: 0.25), value: state.controlsVisible)
                    }
                    // Live diagnostics, toggled from the playback-settings panel.
                    if state.showStreamInfo, let info = state.streamInfo {
                        StreamInfoOverlayView(info: info)
                            .transition(.opacity)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                .padding(60)
            }

            // Transient prompts, bottom-trailing — same chip family as the native screen's
            // contextual actions (PlayerChipStyle). libmpv owns the remote, so these are drawn
            // non-focusable and fire on D-pad Down (see `pressesBegan`); up-next wins over a skip.
            if let caption = upNext.phase.chipCaption(nextTitle: upNext.nextEpisodeTitle) {
                VStack(alignment: .trailing, spacing: Theme.Spacing.sm) {
                    PlayerChipCaption(text: caption.text, symbol: caption.symbol, showsProgress: caption.progress)
                    if let action = upNextChipAction {
                        PlayerActionChip(label: action, symbol: PlayerChipStyle.nextSymbol, showsPressHint: true)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                .padding(.bottom, chipBottomInset)
                .padding(.trailing, chipTrailingInset)
                .transition(.opacity)
            } else if let prompt = state.skipPrompt {
                PlayerActionChip(label: prompt.label, symbol: PlayerChipStyle.skipSymbol, showsPressHint: true)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                    .padding(.bottom, chipBottomInset)
                    .padding(.trailing, chipTrailingInset)
                    .transition(.opacity)
            } else if let failure = upNext.sourceSwitchFailure {
                // Batch D review r1: a source switch from the Sources tab that could not start (a
                // ytId source whose resolve failed). One-shot; the engine clears it. Review r2
                // P3-1: anything that carries the D-pad Down action (up-next, then the skip
                // prompt) draws over this caption, which carries none — `pressesBegan` performs
                // the skip whether or not its chip is visible, so the chip must be.
                PlayerChipCaption(text: failure, symbol: "exclamationmark.circle")
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                    .padding(.bottom, chipBottomInset)
                    .padding(.trailing, chipTrailingInset)
                    .transition(.opacity)
            }
        }
        .animation(PlayerChipStyle.animation, value: state.skipPrompt)
        .animation(PlayerChipStyle.animation, value: upNext.phase)
        .animation(PlayerChipStyle.animation, value: upNext.sourceSwitchFailure)
        .animation(PlayerChipStyle.animation, value: state.controlsVisible)
        .animation(.easeInOut(duration: 0.25), value: state.showStreamInfo)
        .animation(.easeInOut(duration: 0.25), value: state.playbackStarted)
        #if DEBUG
        // Every published value (not `onChange`: FILE_LOADED and the first restart often land in
        // one main-thread turn, and `onChange` would only see `started`).
        .onReceive(state.$startupStage) { stage in
            PlayerLoadingHistory.shared.note(stage, contextID: context.id)
        }
        #endif
        // W4: every published value, so a start that lands in the same turn as another change is
        // still seen. `PlayerScreen.noteStarted` forwards it once per context.
        .onReceive(state.$playbackStarted.removeDuplicates()) { started in
            if started { onPlaybackStarted?() }
        }
        .fullScreenCover(
            isPresented: Binding(
                get: { state.isEnded && upNext.phase == .hidden },
                set: { if !$0 { state.isEnded = false } }
            ),
            onDismiss: { state.reclaimFocus?() }
        ) {
            PostPlayView(
                title: context.title,
                poster: context.poster,
                onReplay: { state.replay?() },
                onExit: { dismiss() },
                moreLikeThis: moreLikeThisLoader.items,
                onOpenTitle: onOpenTitle
            )
        }
        .onChange(of: upNext.episodes.isEmpty) { _, _ in
            // BUG-229: a launch with no episode list gains the Episodes pill once the engine's
            // own fetch lands.
            updateTransportPills()
        }
        .onChange(of: state.playbackStarted) { _, started in
            // P5 B22 review r1 (P3-2): load once playback runs, not while the stream opens.
            if started, onOpenTitle != nil {
                moreLikeThisLoader.load(type: context.contentType, id: context.parentMetaId)
            }
        }
        .onAppear {
            if let routingNote { state.routingNote = routingNote }
            // Transport bar feeds (P1): lockup text, pill row, clock, pause-card setting.
            let header = NativeInfoHeader(context: context)
            state.transport.title = context.title
            state.transport.metaLine = [header.subtitle, context.providerName]
                .compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ")
            updateTransportPills()
            state.transport.showsClock = UserDefaults.standard.bool(forKey: PlayerTuning.showClockKey)
            let playerSettings = PlayerSettingsRepository.shared.uiState.value_ as? PlayerSettingsUiState
            pauseCardEnabled = playerSettings?.pauseOverlayEnabled != false
            // W3 (upstream 637b21aa0): read once per player like the pause card; mpv and Aether both
            // draw this bar. A missing state reads as the default (On).
            state.transport.showsChapterTitle = playerSettings?.chapterTitleEnabled != false
            if panelAdapter == nil {
                let adapter = MPVPlayerPanelAdapter(state: state, model: panelModel, context: context)
                // The Up Next pill plays through the engine, which needs a presenter that can swap
                // contexts.
                if onPlayNext != nil { adapter.attachUpNext(engine: upNext) }
                panelAdapter = adapter
            }
            // Start the orchestration whenever a presenter can swap contexts — autoplay needs
            // episodes, but source switching works for movies too (the engine no-ops the rest).
            if onPlayNext != nil {
                upNext.start(state: state)
            }
            // libmpv renders into a bare Metal layer, so tvOS doesn't know video is playing and
            // its idle timer fires the screensaver mid-movie (device report). Hold the idle timer
            // while playback is active — mirroring AVPlayerViewController, which does this
            // automatically — and release it on pause (screen protection) and on dismiss.
            UIApplication.shared.isIdleTimerDisabled = !state.isPaused
        }
        .onChange(of: routingNote) { _, note in state.routingNote = note ?? "" }
        .onDisappear {
            upNext.stop()
            UIApplication.shared.isIdleTimerDisabled = false
            // BUG-165: the cover is gone; Menu presses go back to whatever is under it.
            MenuExitShield.shared.disarm(reason: "player screen gone")
        }
        .onChange(of: state.positionSec) { _, position in
            upNext.skipIntervals = state.skipIntervals
            upNext.onProgress(positionSec: position, durationSec: state.durationSec)
        }
        // An offline Up Next card drops to `.hidden` at EOF, so the post-play cover (gated on
        // `.hidden`) can come up even when no tick landed inside the end-of-file slack.
        .onChange(of: state.isEnded) { _, ended in
            if ended { upNext.playbackEnded() }
        }
        .onChange(of: state.isPaused) { _, paused in
            // Paused → let the idle timer run again (a long-paused frame should be allowed to
            // hand off to the screensaver, same as the native player); playing → hold it.
            UIApplication.shared.isIdleTimerDisabled = !paused
        }
    }
}

/// Top-trailing live diagnostics card (codec, resolution, fps, hwdec, bitrate, audio, cache).
private struct StreamInfoOverlayView: View {
    let info: StreamInfoSnapshot

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("Stream Info")
                .font(Theme.Font.meta)
                .foregroundStyle(.white.opacity(0.7))
            ForEach(info.rows, id: \.0) { row in
                HStack(alignment: .top, spacing: 12) {
                    Text(row.0)
                        .foregroundStyle(.white.opacity(0.6))
                        .frame(width: 190, alignment: .leading)
                    Text(row.1)
                        .foregroundStyle(.white)
                        .lineLimit(2)
                }
                .font(Theme.Font.caption.monospacedDigit())
            }
        }
        .padding(24)
        .frame(maxWidth: 560, alignment: .leading)
        // BUG-180 (Steven rc7): solid player surface, not glass + shadow (see PlayerSurfaceStyle).
        .playerSurface(in: RoundedRectangle(cornerRadius: 14))
    }
}


/// Observes the transport model directly (the screen observes only `MPVPlaybackState`), so the
/// aspect flash appears and fades on its own publishes.
private struct PlayerAspectFlashHost: View {
    @ObservedObject var model: TransportBarModel

    var body: some View {
        ZStack {
            if let text = model.aspectFlash {
                PlayerAspectFlash(text: text)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .allowsHitTesting(false)
        .animation(.easeInOut(duration: 0.2), value: model.aspectFlash)
    }
}


// MARK: - Return from background (spec-mpv-return-2026-11-22)
//
// Park at didEnterBackground (best-effort: pause + `vid=no` on the queue, main never waits), then at
// didBecomeActive the pure `MPVReturnPlan` decides; on replace `PlayerScreen` builds a fresh mpv
// controller from the payload and this one is torn down in replaced mode. `[MPVReturn]` lines print
// in every build and carry no URL or token.

extension MPVTVPlayerViewController {

    /// `viewDidLoad`, before `setupMpv`: take over what the payload carries.
    fileprivate func applyReturnHandoffAtStart() {
        guard let p = returnHandoff else { return }
        returnStartPending = true
        desiredPlaying = !p.startsPaused
        viewerIntent = MPVViewerIntent(handoff: p)
        if p.origin == .mpvReturn {
            // The old controller's seconds already include the engines before it.
            secondsPlayedBeforeFallback = p.playedSec
            healthyReported = p.healthyReported
        }
        // The next park continues the generation this payload was accepted under.
        parkBox.continueGeneration(from: p.returnGeneration)
        pendingAudioPick = p.audio
        switch p.subtitle {
        case .addon(let url, _, _):
            pendingSubtitlePick = MPVPendingSubtitlePick(originalURL: url)
        case .auto:
            break
        case .off, .embedded:
            pendingEmbeddedSubtitle = p.subtitle
        }
        debugPublishReturnProbe("starting")
    }

    fileprivate func installReturnObservers() {
        let center = NotificationCenter.default
        // One `Task.yield()` hop each, as on Aether: the observers of the notification run first.
        returnObservers.append(center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil,
                                                  queue: .main) { [weak self] _ in
            Task { @MainActor in
                await Task.yield()
                self?.parkForBackground()
            }
        })
        returnObservers.append(center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil,
                                                  queue: .main) { [weak self] _ in
            Task { @MainActor in
                await Task.yield()
                self?.returnBecameActive()
            }
        })
    }

    // MARK: Park (§3.2, best-effort)

    private func parkForBackground() {
        guard mpv != nil, !isLeaving, teardownStop.disposition == .normal else { return }
        let parkStarted = ProcessInfo.processInfo.systemUptime
        #if DEBUG
        if MPVReturnDebug.ownerFlip == "beforeHome" { MPVReturnDebug.flipIdentity(reason: "beforeHome") }
        #endif
        let generation = parkBox.park()
        let terminal = state.isEnded || failoverReported
        let live = isLiveStream || reportsLive
        let held = cachedProps().position
        let start = MPVReturnPlan.start(isLive: live, started: startupStages.started,
                                        positionSec: held.isFinite ? held : state.positionSec,
                                        seekInFlightTargetSec: returnSeeks.inFlight?.targetSec,
                                        ownReturnStart: returnHandoff?.start, resumeTargetSec: resumeTargetSec)
        if case .position(let p) = start { parkedPositionSec = p } else { parkedPositionSec = max(0, state.positionSec) }
        let current = PlaybackIdentity.current()
        // Code review W7 r2: picks and tuning from the viewer's intent (the handoff's until changed),
        // observed state only where it is silent.
        let parked = viewerIntent.parked(observedSpeed: state.playbackSpeed,
                                         observedAudioDelaySec: fileLoaded ? state.audioDelaySec : nil,
                                         carriedPlayedSec: secondsPlayedBeforeFallback,
                                         ownPlayedSec: failoverLoadedUptime != nil ? playClock.seconds : 0)
        returnSnapshot = MPVReturnSnapshot(
            owner: creationOwner, ownerValidAtPark: creationOwner == current, contextID: context.id,
            streamKey: context.streamKey, start: start, audio: parked.audio, subtitle: parked.subtitle,
            playedSec: parked.playedSec, healthyReported: healthyReported,
            audioDelaySec: parked.audioDelaySec, speed: parked.speed,
            generation: generation, terminalAtPark: terminal)
        returnDeferred = false
        print("[MPVReturn] park g=\(generation) start=\(start.logToken) owner=\(creationOwner == current ? "ok" : "changed") fileLoaded=\(fileLoaded ? 1 : 0) terminal=\(terminal ? 1 : 0) t=\(String(format: "%.3f", parkStarted))")
        // Stand down: no failure, watchdog, tick (progress saves, harvest), thumbs or display work
        // from this controller while it is away.
        closeFailover()
        // r5-4: no deadline time while away or parked.
        startDeadline.suspend(now: ProcessInfo.processInfo.systemUptime)
        pollTimer?.invalidate()
        pollTimer = nil
        thumbScrubWork?.cancel(); thumbScrubWork = nil
        previewTimeline.thumbs.cancel()
        displayCriteriaEpoch &+= 1
        if displayModeHoldStartedAt != nil {
            displayModeHoldStartedAt = nil
            state.displayModeHolding = false
        }
        // A player at its end (post-play) or failed is only paused: plan row 4 keeps it (§8.4).
        let videoOff = !terminal
        parkedVideoOff = videoOff
        #if DEBUG
        let slow = MPVReturnDebug.fault == "slowPark"
        #else
        let slow = false
        #endif
        eventQueue.async { [weak self] in
            guard let self, self.mpv != nil else { return }
            if slow { Thread.sleep(forTimeInterval: 2) }
            guard self.parkBox.parked, self.parkBox.generation == generation else { return }
            self.setFlag("pause", true)
            if videoOff { self.setMpvString("vid", "no") }
            print("[MPVReturn] parked g=\(generation) took=\(Int((ProcessInfo.processInfo.systemUptime - parkStarted) * 1000))ms vid=\(videoOff ? "no" : "kept")")
        }
        #if DEBUG
        if MPVReturnDebug.ownerFlip == "away" { MPVReturnDebug.flipIdentity(reason: "away") }
        MPVReturnDebugLedger.shared.noteParked()
        #endif
        debugPublishReturnProbe("parked")
    }

    // MARK: Return (§3.4, invariant)

    private func returnBecameActive() {
        guard let snap = returnSnapshot, !returnDeferred else { return }
        print("[MPVReturn] becameActive g=\(snap.generation) t=\(String(format: "%.3f", ProcessInfo.processInfo.systemUptime))")
        decideReturn(snap, at: "becameActive")
    }

    fileprivate func decideReturn(_ snap: MPVReturnSnapshot, at point: String) {
        let presence: PlayerPresence = isLeaving ? .leaving : (view.window == nil ? .covered : .front)
        let facts = MPVReturnFacts(currentIdentity: PlaybackIdentity.current(), presence: presence,
                                   terminal: state.isEnded || failoverReported,
                                   contextSwapPending: state.playbackFailoverSuppressed)
        let decision = MPVReturnPlan.decide(snapshot: snap, facts: facts)
        print("[MPVReturn] plan g=\(snap.generation) at=\(point) -> \(decision.logToken)")
        switch decision {
        case .nothing:
            keepAfterReturn()
        case .abandon:
            abandonAfterReturn()
        case .deferUntilFront:
            returnDeferred = true
            debugPublishReturnProbe("deferred")
        case .replace(let payload):
            replaceAfterReturn(payload)
        }
    }

    /// `.nothing`: this controller stays. Unparked; video comes back if the park turned it off.
    private func keepAfterReturn() {
        returnSnapshot = nil
        parkBox.unpark()
        if parkedVideoOff {
            parkedVideoOff = false
            gatedOnQueue(.load, site: "video back") { $0.setMpvString("vid", "auto") }
        }
        // A scan's mute restore issued before the park was refused (below): no kept player stays muted.
        if !pauseAfterFirstFramePending {
            gatedOnQueue(.unpause, site: "unmute after keep") { $0.setFlag("mute", false) }
        }
        // The park closed failure reporting; a controller that stays (post-play) reports again.
        if !isLeaving, !state.playbackFailoverSuppressed { failoverClosed = false }
        startDeadline.resume(now: ProcessInfo.processInfo.systemUptime)
        if view.window != nil, pollTimer == nil, !isLeaving { startPolling() }
        debugPublishReturnProbe("kept")
    }

    /// `.abandon`: the owner changed (before Home or while away). Nothing is written; the player exits.
    private func abandonAfterReturn() {
        returnSnapshot = nil
        teardownStop.prepare(.discard)
        lease.clearAll()
        debugPublishReturnProbe("abandoned")
        onExit?()
    }

    /// `.replace`: the host validates the payload (identity, context, generation), calls `prepare`,
    /// takes the lease for the fresh controller and rebuilds the mpv screen. Refused: abandon (a
    /// payload the host will not take must not leave a parked player with no video).
    private func replaceAfterReturn(_ payload: PlayerReturnHandoff) {
        guard creationOwner == PlaybackIdentity.current() else { abandonAfterReturn(); return }
        let held = parkedPositionSec
        guard let host = onReturnReplace else {
            print("[MPVReturn] payload discarded reason=noHost g=\(payload.returnGeneration)")
            keepAfterReturn()
            return
        }
        let accepted = host(payload) { [weak self] in self?.prepareForReplacement(heldPositionSec: held) }
        if !accepted { abandonAfterReturn() }
    }

    /// One main turn with the host's replacement: from here the normal removal runs under `.replaced`.
    private func prepareForReplacement(heldPositionSec: Double) {
        returnSnapshot = nil
        // Code r3-3: the fresh controller's starts wait until this one's stops are registered and settled.
        releaseTeardownHold = chain.hold()
        displayCriteriaEpoch &+= 1
        teardownStop.prepare(.replaced(positionSec: heldPositionSec))
        #if DEBUG
        if MPVReturnDebug.fault == "stuckOldQueue" {
            print("[MPVReturn] DEBUG stuckOldQueue: the old queue is held 12 s")
            eventQueue.async { Thread.sleep(forTimeInterval: 12) }
        }
        #endif
        debugPublishReturnProbe("replaced")
    }

    // MARK: Fresh start settle (§3.5)

    /// Main: a seek of ours ended (its restart landed, or mpv rejected or the gate refused it).
    fileprivate func returnSeekFinished(generation: Int, result: MPVReturnSeeks.Result) {
        applyReturnSeekOutcome(returnSeeks.finished(generation: generation, result: result,
                                                    durationNow: cachedProps().duration))
    }

    /// Carries out the pure decision's outcome (code review W7 r1): every path ends with the loading
    /// screen dismissed (settled, offTarget, cancelled, or a rejected resume completing the start).
    fileprivate func applyReturnSeekOutcome(_ out: MPVReturnSeeks.Outcome) {
        let g = returnHandoff?.returnGeneration ?? 0
        if out.startupResumeRejected {
            print("[MPVReturn] resume seek rejected g=\(g): the start completes where it is")
            if startupStages.resumeSeekRejected() { publishStartupStage() }
        }
        if let target = out.correctToSec {
            print("[MPVReturn] landing g=\(g) verdict=correct target=\(String(format: "%.2f", target))")
            issueSeek(kind: .resume, targetSec: target, args: [String(format: "%.3f", target), "absolute+exact"],
                      role: .correction)
        }
        if let completion = out.completion {
            returnStartPending = false
            switch completion {
            case .settled(let x): reportedPosition.reached(.at(x))
            // r6-1: a rejected seek or an unread landing is never the held target.
            case .offTarget(let x): reportedPosition.reached(x.map { .at($0) } ?? .unknown)
            case .cancelled: reportedPosition.reached(returnSeeks.inFlight.map { .at($0.targetSec) } ?? .unknown)
            }
            completeStartDeadline("landing")
            let t = ProcessInfo.processInfo.systemUptime
            switch completion {
            case .settled(let landed):
                print("[MPVReturn] settled g=\(g) landed=\(String(format: "%.2f", landed)) verdict=confirmed t=+\(String(format: "%.2f", t - loadingStartUptime))s uptime=\(String(format: "%.3f", t))")
                debugPublishReturnProbe("settled")
            case .offTarget(let landed):
                let target = returnSeeks.landing?.targetSec ?? 0
                print("[MPVReturn] offTarget g=\(g) landed=\(landed.map { String(format: "%.2f", $0) } ?? "-") target=\(String(format: "%.2f", target)) t=+\(String(format: "%.2f", t - loadingStartUptime))s")
                debugPublishReturnProbe("offTarget")
            case .cancelled(let by):
                print("[MPVReturn] landing cancelled g=\(g) by viewer seek \(by)")
                debugPublishReturnProbe("cancelled")
            }
        }
        if state.returnLandingPending != returnSeeks.landingPending { state.returnLandingPending = returnSeeks.landingPending }
    }

    /// Code r5-4: a return start (a payload, or a retry's held start) runs a bounded deadline from its load
    /// until it is complete; its timeout is a failure for the start's owner.
    fileprivate func beginStartDeadlineIfReturnStart() {
        guard returnHandoff != nil || context.returnStart != nil, onPlaybackFailed != nil || onReturnFailed != nil else { return }
        startDeadline.begin(now: ProcessInfo.processInfo.systemUptime)
        let timer = Timer(timeInterval: 1, repeats: true) { [weak self] _ in self?.tickStartDeadline() }
        RunLoop.main.add(timer, forMode: .common)
        startDeadlineTimer = timer
        print("[MPVReturn] start deadline armed: \(Int(startDeadline.limitSec)) s")
    }

    private func tickStartDeadline() {
        guard startDeadline.poll(now: ProcessInfo.processInfo.systemUptime) else {
            if startDeadline.phase == .done { startDeadlineTimer?.invalidate(); startDeadlineTimer = nil }
            return
        }
        startDeadlineTimer?.invalidate(); startDeadlineTimer = nil
        print("[MPVReturn] start deadline fired: the start did not complete within \(Int(startDeadline.limitSec)) s")
        reportPlaybackFailure(reason: "start did not complete within \(Int(startDeadline.limitSec)) s",
                              startedPlaying: failoverLoadedUptime != nil, secondsPlayed: failoverSecondsPlayed,
                              verdict: PlaybackFailureClassifier.fromMpvLog(logRing.snapshot, endFileError: nil, watchdogFired: true))
    }

    fileprivate func completeStartDeadline(_ why: String) {
        guard startDeadline.phase != .done, startDeadline.phase != .idle else { return }
        startDeadline.complete()
        startDeadlineTimer?.invalidate(); startDeadlineTimer = nil
    }

    /// Code r4-4: every write that can unpause, unmute, load or bring video back goes through here: the
    /// issuing park generation is captured on main and `MPVCommandGate` is checked on the queue at
    /// execution, for the whole body. `pausing`: a write that only pauses is always allowed.
    fileprivate func gatedOnQueue(_ command: MPVCommandGate.Command, site: String, pausing: Bool = false,
                                  _ body: @escaping (MPVTVPlayerViewController) -> Void) {
        let issued = parkBox.generation
        eventQueue.async { [weak self] in
            guard let self, self.mpv != nil else { return }
            guard pausing || self.parkBox.allows(command, issuedGeneration: issued) else {
                print("[MPVReturn] queued \(site) refused g=\(issued)")
                return
            }
            body(self)
        }
    }

    /// Code r3-1: the first frame of a gpu-next paused start: pause (unless a press asked for play),
    /// then unmute, in one queue block.
    fileprivate func applyPauseAfterFirstFrameIfPending() {
        guard pauseAfterFirstFramePending else { return }
        pauseAfterFirstFramePending = false
        let step = MPVReturnStartMode.atFirstFrame(desiredPlaying: desiredPlaying)
        updateProps { $0.paused = step.pause }
        print("[MPVReturn] first frame: pause=\(step.pause ? 1 : 0) unmute=1")
        // One guarded operation (r4-4): after a park, neither the unpause nor the unmute happens.
        gatedOnQueue(.unpause, site: "first frame") { c in
            c.setFlag("pause", step.pause)
            if step.unmute { c.setFlag("mute", false) }
        }
    }

    /// The start stage reached `.started`: `.live` and `.normalStart` returns settle here.
    fileprivate func returnStartedNoted() {
        guard returnStartPending, !returnSeeks.hasLanding, let p = returnHandoff else { return }
        returnStartPending = false
        let t = ProcessInfo.processInfo.systemUptime
        print("[MPVReturn] settled g=\(p.returnGeneration) landed=- verdict=started start=\(p.start.logToken) t=+\(String(format: "%.2f", t - loadingStartUptime))s uptime=\(String(format: "%.3f", t))")
        debugPublishReturnProbe("settled")
    }

    // MARK: Picks by meaning (§3.3, best-effort)

    /// Main, after every walk, before the automatic selection.
    fileprivate func noteReturnWalk(audio: [MPVTrackSemantics], subs: [MPVTrackSemantics], selectedAudio: Int?,
                                    selectedSubtitle: Int?, selectedExternal: String?,
                                    externalSubs: [(id: Int, source: String)]) {
        lastAudioSemantics = audio
        lastSubtitleSemantics = subs
        lastSubtitleExternalSources = Dictionary(externalSubs.map { ($0.id, $0.source) }, uniquingKeysWith: { a, _ in a })
        let g = returnHandoff?.returnGeneration ?? 0
        if case .picked = pendingAudioPick, !audio.isEmpty {
            let pick = pendingAudioPick
            pendingAudioPick = .auto
            switch MPVSelectionRestore.choose(pick, tracks: audio) {
            case .select(let id)?:
                didUserSelectAudio = true
                print("[MPVReturn] audio pick g=\(g) -> select(\(id))")
                if id != selectedAudio { eventQueue.async { [weak self] in self?.setMpvInt("aid", Int64(id)) } }
            case .notFound?, nil:
                print("[MPVReturn] audio pick g=\(g) -> notFound (auto)")
            }
        }
        switch pendingEmbeddedSubtitle {
        case .off:
            pendingEmbeddedSubtitle = .auto
            didUserSelectSubtitle = true
            print("[MPVReturn] subtitle pick g=\(g) -> off")
            eventQueue.async { [weak self] in self?.setMpvString("sid", "no") }
        case .embedded where !subs.isEmpty:
            let pick = pendingEmbeddedSubtitle
            pendingEmbeddedSubtitle = .auto
            if case .select(let id)? = MPVSelectionRestore.choose(pick, tracks: subs) {
                didUserSelectSubtitle = true
                print("[MPVReturn] subtitle pick g=\(g) -> select(\(id))")
                if id != selectedSubtitle { eventQueue.async { [weak self] in self?.setMpvInt("sid", Int64(id)) } }
            } else {
                print("[MPVReturn] subtitle pick g=\(g) -> notFound (auto)")
            }
        default:
            break
        }
        if pendingSubtitlePick?.isPending == true {
            for ext in externalSubs {
                let original = sideLoadOriginalBySource[ext.source] ?? ext.source
                resolvePendingSubtitlePick(.trackAppeared(originalURL: original, trackID: ext.id))
                if pendingSubtitlePick?.isPending != true { break }
            }
        }
    }

    /// Feeds the pending add-on pick; acts on its outcome once.
    fileprivate func resolvePendingSubtitlePick(_ event: MPVPendingSubtitlePick.Event) {
        guard var pick = pendingSubtitlePick, let outcome = pick.handle(event) else { return }
        pendingSubtitlePick = pick
        print("[MPVReturn] subtitle pick g=\(returnHandoff?.returnGeneration ?? 0) -> \(outcome.logToken)")
        switch outcome {
        case .select(let id):
            didUserSelectSubtitle = true
            eventQueue.async { [weak self] in self?.setMpvInt("sid", Int64(id)) }
            refreshTracksAsync()
        case .fallbackAuto:
            // The automatic choice was waiting: the next walk decides it.
            refreshTracksAsync()
        case .dropped:
            break
        }
    }

    /// 20 s after `FILE_LOADED`, a pick still waiting for its file goes to the automatic choice.
    fileprivate func armReturnSubtitleDeadline() {
        guard pendingSubtitlePick?.isPending == true else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + MPVPendingSubtitlePick.deadlineSec) { [weak self] in
            self?.resolvePendingSubtitlePick(.deadline)
        }
    }

    /// The stream's own subtitle files. DEBUG `-debug.mpvReturnDropExternalSubs YES` (leg M10b): a
    /// return-started controller loads none, so a pick of one is missing from its list.
    fileprivate var returnExternalSubtitles: [SubtitleFile] {
        #if DEBUG
        if returnHandoff != nil, UserDefaults.standard.bool(forKey: "debug.mpvReturnDropExternalSubs") { return [] }
        #endif
        return context.externalSubtitles
    }

    /// `onFileLoaded`, after the per-video restores: the payload's speed and audio delay.
    fileprivate func applyReturnTuningAfterLoad() {
        guard let p = returnHandoff else { return }
        if p.speed.isFinite, p.speed > 0, abs(p.speed - state.playbackSpeed) > 0.001 { setSpeed(p.speed) }
        if let delay = p.audioDelaySec, delay.isFinite, abs(delay - state.audioDelaySec) > 0.0005 { setAudioDelay(delay) }
    }

    // MARK: Probe (DEBUG)

    fileprivate func debugPublishReturnProbe(_ phase: String? = nil) {
        #if DEBUG
        let phase = phase ?? debugReturnPhase
        debugReturnPhase = phase
        var held = "-"
        if case .position(let p)? = returnHandoff?.start { held = String(format: "%.2f", p) }
        state.seekProbe.ret = "ctl=\(debugSerial) ret=\(phase) crit=\(lease.holdsCriteria ? 1 : 0) writes=\(debugWrites) held=\(held) intent=\((returnSnapshot.map { $0.intent == .play } ?? desiredPlaying) ? "play" : "pause")"
        MPVReturnDebugLedger.shared.note(phase: phase, controller: debugSerial)
        #endif
    }

    #if DEBUG
    /// The refresh tick: the DEBUG background cycle (never from a return-started controller, so a
    /// position trigger does not fire again on the fresh one) and the forced live reconnect.
    fileprivate func debugReturnTick(positionSec: Double) {
        // Once per process: a retry player (no payload) must not run the cycle again.
        if returnHandoff == nil, !MPVReturnDebug.cycleUsed, debugBackgroundCycle.noteTick(positionSec: positionSec) {
            MPVReturnDebug.cycleUsed = true
        }
        if returnHandoff != nil, !debugLiveEOFForced, let at = MPVReturnDebug.liveForceEOFAtSec, fileLoaded,
           ProcessInfo.processInfo.systemUptime - fileLoadedUptime >= at, isLiveStream {
            debugLiveEOFForced = true
            print("[MPVReturn] DEBUG forced live reconnect paused=\(cachedProps().paused ? 1 : 0)")
            _ = reconnectLiveStreamIfNeeded()
        }
    }
    #endif
}
