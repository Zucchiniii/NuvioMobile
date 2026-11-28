import AVKit
import Combine
import XCTest
@testable import NuvioTV
import SharedCore

/// Unit tests for the up-next trigger in `Screens/NextEpisodeAutoPlay.swift`: the threshold math
/// (`NextEpisodeTriggerPolicy`, unchanged from the inline version), the FEAT-49 Tier 1 preload
/// (upstream 22c9ab20) through the engine's `Hooks.loadStreams` seam, and the #2150 end-of-file
/// re-arm decision. The engine is driven with `configureForTesting`, so no SharedCore singleton
/// (settings, streams, shuffle) is touched; `settings` stays nil, so `beginSearch()` returns right
/// after the `Hooks.searchBegan` signal (the offline gate sits before that call, in the engine's
/// two automatic start paths).
@MainActor
final class NextEpisodeEngineTests: XCTestCase {

    private static let duration: Double = 2400
    private static let slack: Double = 1.5

    // MARK: - Fixtures

    private struct LoadCall: Equatable {
        let type: String
        let videoId: String
        let season: Int?
        let episode: Int?
    }

    private final class Recorder {
        var calls: [LoadCall] = []
        var searchBegan = 0
        var clears = 0
        var watches = 0
        /// Every callback handed to `Hooks.watchStreams`, in order (the seam returns no watcher).
        var callbacks: [(StreamsUiState) -> Void] = []
        /// r2 P3: every flow operation in call order (`clear`, `watch`, `load:<videoId>`), so a
        /// test can see a clear that lands after the list's load (it cancels that load on device).
        var log: [String] = []
        /// W3: every `onPlayNext` hand-off, and every `Hooks.rememberFailedLink` call as
        /// `<streamKey>@<title>` (the spy keeps the live store and resolver cache untouched).
        var played: [PlaybackContext] = []
        var remembered: [String] = []
        /// W4 review r1: `onViewerChoice` calls (the host's walk invalidation), and (review r2)
        /// the ids begun and abandoned, in order.
        var viewerChoices = 0
        var choiceIds: [UUID] = []
        var abandoned: [UUID] = []
        /// Focused check 2, finding 1: how each reported choice ended, in order.
        var ends: [ViewerChoiceEnd] = []
    }

    private func makeContext(episodes: [MetaVideo] = []) -> PlaybackContext {
        var context = PlaybackContext(
            url: URL(string: "https://cdn.example.com/s1e1.mkv")!, title: "S1E1", contentType: "series",
            parentMetaId: "tt1", videoId: "tt1:1:1",
            season: 1, episode: 1, poster: nil, background: nil, providerName: nil, providerAddonId: nil,
            streamTitle: nil, streamSubtitle: nil, externalSubtitles: []
        )
        context.episodes = episodes
        return context
    }

    private func episode(season: Int32, episode: Int32) -> MetaVideo {
        MetaVideo(
            id: "tt1:\(season):\(episode)", title: "Episode \(episode)", released: nil, available: true,
            thumbnail: nil, seasonPoster: nil,
            season: KotlinInt(int: season), episode: KotlinInt(int: episode),
            overview: nil, runtime: nil, rating: nil, streams: []
        )
    }

    private func trigger(percentageMode: Bool = true, percent: Double = 99, minutes: Double = 2,
                         timeout: Int = 3, preload: Bool = false) -> NextEpisodeEngine.TriggerSettings {
        NextEpisodeEngine.TriggerSettings(
            percentageMode: percentageMode,
            thresholdPercent: percent,
            thresholdMinutesBeforeEnd: minutes,
            autoPlayTimeoutSeconds: timeout,
            preloadEnabled: preload
        )
    }

    private func stream(url: String? = nil, ytId: String? = nil, infoHash: String? = nil) -> StreamItem {
        StreamItem(
            name: "1080p", title: nil, description: nil, url: url, infoHash: infoHash, fileIdx: nil,
            externalUrl: nil, ytId: ytId, sources: [], sourceName: nil, addonName: "Add-on", addonId: "addon:x",
            addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false
        )
    }

    // MARK: - Source predicates (batch D U2)

    func testYouTubeOnlyStreamIsListableButNeverAnAutoPlayCandidate() {
        // The debrid half is injected as "never" so no debrid settings are read.
        let never: (StreamItem) -> Bool = { _ in false }
        let yt = stream(ytId: "dQw4w9WgXcQ")
        XCTAssertFalse(NextEpisodeEngine.isAutoPlayCandidate(yt, resolvesThroughDebrid: never),
                       "auto-play never spends seconds resolving a YouTube video")
        XCTAssertTrue(NextEpisodeEngine.isListable(yt, resolvesThroughDebrid: never),
                      "the viewer may still pick it from the in-player source list")

        let direct = stream(url: "https://cdn.example.com/s1e2.mkv")
        XCTAssertTrue(NextEpisodeEngine.isAutoPlayCandidate(direct, resolvesThroughDebrid: never))
        XCTAssertTrue(NextEpisodeEngine.isListable(direct, resolvesThroughDebrid: never))

        let torrent = stream(infoHash: "feedface")
        XCTAssertFalse(NextEpisodeEngine.isAutoPlayCandidate(torrent, resolvesThroughDebrid: never))
        XCTAssertFalse(NextEpisodeEngine.isListable(torrent, resolvesThroughDebrid: never),
                       "a torrent with no debrid connection is neither")
        XCTAssertTrue(NextEpisodeEngine.isAutoPlayCandidate(torrent, resolvesThroughDebrid: { _ in true }))
        XCTAssertTrue(NextEpisodeEngine.isListable(torrent, resolvesThroughDebrid: { _ in true }))
    }

    // MARK: - Auto-play Cached Sources Only (GitHub #23, Codex r4)

    func testCachedOnlyGateMatchesThePickersAutoPlayBestSourceGate() {
        XCTAssertTrue(NextEpisodeEngine.cachedOnlyInEffect(mode: .firstStream, cachedOnly: true))
        XCTAssertFalse(NextEpisodeEngine.cachedOnlyInEffect(mode: .firstStream, cachedOnly: false))
        XCTAssertFalse(NextEpisodeEngine.cachedOnlyInEffect(mode: .manual, cachedOnly: true),
                       "the forced first stream of MANUAL mode never had the toggle")
        XCTAssertFalse(NextEpisodeEngine.cachedOnlyInEffect(mode: .regexMatch, cachedOnly: true))
    }

    func testUpNextCachedOnlyUsesTheFirstPlayWalksRule() {
        typealias Policy = FirstPlayAutoPlayController.Policy
        func named(_ name: String) -> StreamItem {
            StreamItem(
                name: name, title: nil, description: nil, url: "https://cdn.example.com/s1e2.mkv", infoHash: nil,
                fileIdx: nil, externalUrl: nil, ytId: nil, sources: [], sourceName: nil, addonName: "Torrentio",
                addonId: "addon:t", addonLogo: nil, streamType: nil,
                behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                                   filename: nil, proxyHeaders: nil, audioDelayMs: nil),
                clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false
            )
        }
        let cases: [(StreamItem, String)] = [
            (named("[TB+] Torrentio 1080p"), "torbox"),
            (named("[RD+] Torrentio 1080p"), "torbox"),
            (named("1080p \u{26A1}"), "torbox"),
            (named("[TB download] Torrentio 1080p"), "torbox"),
            (stream(url: "https://cdn.example.com/plain.mkv"), "torbox"),
        ]
        for (item, active) in cases {
            XCTAssertEqual(
                NextEpisodeEngine.isCachedOnlyEligible(item, cachedOnly: true, debridEnabled: true,
                                                       activeResolverProviderId: active),
                Policy.isCachedDebridLink(item, debridEnabled: true, activeResolverProviderId: active),
                item.name ?? ""
            )
        }
        XCTAssertTrue(NextEpisodeEngine.isCachedOnlyEligible(named("[TB+] Torrentio 1080p"), cachedOnly: true,
                                                             debridEnabled: true, activeResolverProviderId: "torbox"))
        XCTAssertFalse(NextEpisodeEngine.isCachedOnlyEligible(stream(url: "https://cdn.example.com/plain.mkv"),
                                                              cachedOnly: true, debridEnabled: true,
                                                              activeResolverProviderId: "torbox"),
                       "an unmarked plain link is not auto-played under cached-only")
        XCTAssertTrue(NextEpisodeEngine.isCachedOnlyEligible(stream(url: "https://cdn.example.com/plain.mkv"),
                                                             cachedOnly: false, debridEnabled: true,
                                                             activeResolverProviderId: "torbox"))
    }

    func testUpNextCachedOnlyKeepsAPreparedCachedTorrent() {
        // Codex r6: the background preparer gave the cached torrent a URL; it must stay selectable.
        let status = StreamDebridCacheStatus(providerId: "torbox", providerName: "TorBox", state: .cached,
                                             cachedName: nil, cachedSize: nil)
        let prepared = StreamItem(
            name: "2160p", title: nil, description: nil, url: "https://torbox.example/dl/abc.mkv", infoHash: "feedface",
            fileIdx: nil, externalUrl: nil, ytId: nil, sources: [], sourceName: nil, addonName: "Torrentio",
            addonId: "addon:t", addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: status, externalSubtitles: [], badges: [], debridResolved: false
        )
        let plain = stream(url: "https://cdn.example.com/plain.mkv")
        XCTAssertTrue(NextEpisodeEngine.isAutoPlayCandidate(prepared, resolvesThroughDebrid: { _ in false }))

        let torbox = NextEpisodeEngine.selectable([prepared, plain], rejected: [], cachedOnly: true,
                                                  debridEnabled: true, activeResolverProviderId: "torbox")
        XCTAssertEqual(torbox.map(\.url), [prepared.url], "the prepared cached torrent is the only pick")
        let premiumize = NextEpisodeEngine.selectable([prepared, plain], rejected: [], cachedOnly: true,
                                                      debridEnabled: true, activeResolverProviderId: "premiumize")
        XCTAssertTrue(premiumize.isEmpty, "cached on another service than the active one")
        let off = NextEpisodeEngine.selectable([prepared, plain], rejected: [], cachedOnly: false,
                                               debridEnabled: true, activeResolverProviderId: "torbox")
        XCTAssertEqual(off.count, 2)
    }

    // MARK: - BUG-228: binge-group-only needs a binge group

    /// The defaults (MANUAL, prefer binge group on, next-episode toggle off) restrict the pick to
    /// the playing stream's binge group only when it has one; a plugin stream with none falls back
    /// to the first stream instead of "no stream found".
    func testBingeGroupOnlyWithTheDefaultsNeedsAPlayingBingeGroup() {
        func restricted(_ group: String?) -> Bool {
            NextEpisodeEngine.bingeGroupOnlyManualMode(
                manualAutoSelect: true, nextEpisodeEnabled: false, fallbackEnabled: true,
                preferBingeGroup: true, playingBingeGroup: group)
        }
        XCTAssertTrue(restricted("debrid|1080p"), "a stream with a binge group stays in it")
        XCTAssertFalse(restricted(nil), "a stream with no binge group could never match")
        XCTAssertFalse(restricted(""), "an empty binge group is no binge group")
        XCTAssertFalse(restricted("  \n"), "a whitespace-only binge group is no binge group (trimmed like the selector)")
    }

    /// The other inputs keep their upstream f2c9b9f9 meaning when a binge group is present.
    func testBingeGroupOnlyTruthTableWithABingeGroup() {
        func restricted(manual: Bool = true, next: Bool, fallback: Bool, prefer: Bool = true) -> Bool {
            NextEpisodeEngine.bingeGroupOnlyManualMode(
                manualAutoSelect: manual, nextEpisodeEnabled: next, fallbackEnabled: fallback,
                preferBingeGroup: prefer, playingBingeGroup: "g")
        }
        XCTAssertFalse(restricted(next: true, fallback: true), "next-episode + fallback picks any source")
        XCTAssertTrue(restricted(next: true, fallback: false), "fallback off keeps the binge group")
        XCTAssertTrue(restricted(next: false, fallback: false))
        XCTAssertFalse(restricted(next: false, fallback: true, prefer: false), "no preference, no restriction")
        XCTAssertFalse(restricted(manual: false, next: false, fallback: true), "outside MANUAL auto-select")
    }

    private func makeEngine(trigger: NextEpisodeEngine.TriggerSettings, recorder: Recorder,
                            network: @escaping () -> Bool = { true },
                            sourceListDeadline: (@MainActor () async -> Void)? = nil,
                            resolveDebrid: (@MainActor (StreamItem, KotlinInt?, KotlinInt?) async throws -> DirectDebridPlayableResult)? = nil,
                            furtherSources: Int? = nil, waitPoll: TimeInterval? = nil,
                            clock: (() -> TimeInterval)? = nil,
                            resolveDeadline: TimeInterval? = nil) -> NextEpisodeEngine {
        var hooks = NextEpisodeEngine.Hooks(loadStreams: { type, videoId, season, episode in
            recorder.calls.append(LoadCall(type: type, videoId: videoId, season: season?.value, episode: episode?.value))
            recorder.log.append("load:\(videoId)")
        }, searchBegan: { recorder.searchBegan += 1 },
        networkSatisfied: network,
        clearStreams: { recorder.clears += 1; recorder.log.append("clear") },
        watchStreams: { callback in
            recorder.watches += 1
            recorder.log.append("watch")
            recorder.callbacks.append(callback)
            return nil
        })
        if let sourceListDeadline { hooks.sourceListDeadline = sourceListDeadline }
        if let resolveDebrid { hooks.resolveDebrid = resolveDebrid }
        if let furtherSources { hooks.furtherSources = { _ in furtherSources } }
        if let waitPoll { hooks.waitPollSeconds = waitPoll }
        if let clock { hooks.now = clock }
        if let resolveDeadline { hooks.resolveDeadline = resolveDeadline }
        hooks.rememberFailedLink = { listed, title, _, _ in
            recorder.remembered.append("\(listed.playbackStreamKey)@\(title)")
        }
        let engine = NextEpisodeEngine(context: makeContext(), onPlayNext: { recorder.played.append($0) }, hooks: hooks,
                                       onViewerChoice: { id in recorder.viewerChoices += 1; recorder.choiceIds.append(id) },
                                       onViewerChoiceAbandoned: { id, end in recorder.abandoned.append(id); recorder.ends.append(end) })
        engine.configureForTesting(nextVideo: episode(season: 1, episode: 2), trigger: trigger)
        return engine
    }

    private func reaches(_ position: Double, _ trigger: NextEpisodeEngine.TriggerSettings,
                         hold: Double? = nil, duration: Double = NextEpisodeEngineTests.duration) -> Bool {
        NextEpisodeTriggerPolicy.reachesThreshold(
            positionSec: position, durationSec: duration, trigger: trigger,
            holdUntilSec: hold, endOfFileSlack: Self.slack
        )
    }

    // MARK: - Policy: percentage

    func testNinetyNinePercentOf2400FiresAt2376Not2375() {
        let t = trigger(percent: 99)
        XCTAssertFalse(reaches(2375, t))
        XCTAssertTrue(reaches(2376, t))
    }

    func testPercentBelow97ClampsTo97() {
        let t = trigger(percent: 50)
        XCTAssertFalse(reaches(1200, t))
        XCTAssertFalse(reaches(2327, t))   // 96.96 %
        XCTAssertTrue(reaches(2328, t))    // 97 %
    }

    func testHundredPercentFiresOnlyAtTheEnd() {
        let t = trigger(percent: 100)
        XCTAssertFalse(reaches(2399, t))
        XCTAssertTrue(reaches(2400, t))
    }

    // MARK: - Policy: minutes before end

    func testTwoMinutesFiresAtDurationMinus120() {
        let t = trigger(percentageMode: false, minutes: 2)
        XCTAssertFalse(reaches(2279, t))
        XCTAssertTrue(reaches(2280, t))
    }

    func testTenMinutesClampsToThreeAndAHalf() {
        let t = trigger(percentageMode: false, minutes: 10)
        XCTAssertFalse(reaches(2189, t))
        XCTAssertTrue(reaches(2190, t))    // D − 210
    }

    func testZeroMinutesFiresAtTheEnd() {
        let t = trigger(percentageMode: false, minutes: 0)
        XCTAssertFalse(reaches(2399.9, t))
        XCTAssertTrue(reaches(2400, t))
    }

    // MARK: - Policy: post-credits hold

    func testHoldReplacesTheThreshold() {
        let t = trigger(percent: 99)       // would fire at 2376 without a hold
        XCTAssertFalse(reaches(2380, t, hold: 2390))
        XCTAssertTrue(reaches(2390, t, hold: 2390))
    }

    func testEndOfFileSlackFiresEvenWithAHoldBeyondTheEnd() {
        let t = trigger(percent: 99)
        XCTAssertFalse(reaches(2398.4, t, hold: 2500))
        XCTAssertTrue(reaches(2398.5, t, hold: 2500))   // D − 1.5
    }

    // MARK: - Policy: preload lead

    func testPreloadLeadIsTheTimeoutFlooredAtThirtySeconds() {
        XCTAssertEqual(NextEpisodeTriggerPolicy.preloadLeadSeconds(timeoutSeconds: 3), 30)
        XCTAssertEqual(NextEpisodeTriggerPolicy.preloadLeadSeconds(timeoutSeconds: 30), 30)
        XCTAssertEqual(NextEpisodeTriggerPolicy.preloadLeadSeconds(timeoutSeconds: 45), 45)
    }

    // MARK: - Engine: preload ticks

    func testPreloadOnIssuesOneSilentLoadThirtySecondsAhead() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder)

        engine.onProgress(positionSec: 2340, durationSec: Self.duration)
        XCTAssertTrue(recorder.calls.isEmpty)

        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [LoadCall(type: "series", videoId: "tt1:1:2", season: 1, episode: 2)])
        XCTAssertEqual(engine.phase, .hidden)

        engine.onProgress(positionSec: 2350, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls.count, 1)
        XCTAssertEqual(engine.phase, .hidden)
    }

    func testCancelInsideTheLeadWindowIsANoOpAndDoesNotReissue() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder)

        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls.count, 1)

        engine.cancel()                     // a backward seek before the card: nothing to cancel
        XCTAssertEqual(engine.phase, .hidden)

        engine.onProgress(positionSec: 2360, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls.count, 1)
        XCTAssertEqual(engine.phase, .hidden)
    }

    func testPreloadOffIssuesNothingBeforeTheThreshold() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: false), recorder: recorder)

        for position in [2340.0, 2346, 2350, 2360, 2375] {
            engine.onProgress(positionSec: position, durationSec: Self.duration)
        }
        XCTAssertTrue(recorder.calls.isEmpty)
        XCTAssertEqual(engine.phase, .hidden)
    }

    /// Upstream bb94cb1c1: offline, the preload skips without marking itself triggered, so the
    /// first tick after connectivity returns issues it.
    func testOfflinePreloadSkipsThenRetriesOnceTheNetworkReturns() {
        let recorder = Recorder()
        var online = false
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder,
                                network: { online })

        engine.onProgress(positionSec: 2346, durationSec: Self.duration)   // inside the lead window
        engine.onProgress(positionSec: 2350, durationSec: Self.duration)
        XCTAssertTrue(recorder.calls.isEmpty, "preload hit the network while offline")
        XCTAssertEqual(engine.phase, .hidden)

        online = true
        engine.onProgress(positionSec: 2352, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [LoadCall(type: "series", videoId: "tt1:1:2", season: 1, episode: 2)])

        engine.onProgress(positionSec: 2356, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls.count, 1, "preload re-issued after it succeeded")
    }

    func testMinutesModePreloadFiresAtThresholdMinusLead() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percentageMode: false, minutes: 2, preload: true), recorder: recorder)

        engine.onProgress(positionSec: 2249, durationSec: Self.duration)
        XCTAssertTrue(recorder.calls.isEmpty)

        engine.onProgress(positionSec: 2250, durationSec: Self.duration)   // D − 150
        XCTAssertEqual(recorder.calls, [LoadCall(type: "series", videoId: "tt1:1:2", season: 1, episode: 2)])
        XCTAssertEqual(engine.phase, .hidden)
    }

    // MARK: - Engine: search trigger and #2150 rider
    //
    // `settings` is nil in tests, so `beginSearch()` returns right after `searchBegan`; phase stays
    // `.hidden`, which is why the dismissal is simulated (`simulateDismissForTesting`) instead of
    // calling `dismissIfVisible()`. Not exercised here: the `preloaded` reset after teardown, the
    // resolve-race guard (both need a live search / debrid resolve, i.e. SharedCore singletons), and
    // the `dismissIfVisible` phase switch (fix #3: `.noStream`/`.stillWatching` never arm the re-arm;
    // `.searching`/`.counting` arm it only when not at end of file), which
    // `simulateDismissForTesting()` bypasses.

    func testNoSearchBeforeTheThresholdThenOneAtIt() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder)

        for position in [2000.0, 2350, 2375] {
            engine.onProgress(positionSec: position, durationSec: Self.duration)
        }
        XCTAssertEqual(recorder.searchBegan, 0)

        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1)
        engine.onProgress(positionSec: 2377, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1)
    }

    /// Upstream bb94cb1c1: offline at the threshold, the auto-play search is skipped before
    /// `beginSearch()` runs (no `searchBegan`, no clear, no load, no watcher), but the card still
    /// shows (upstream keeps `showNextEpisodeCard = true`) in its own phase, `.offlineDeferred`
    /// (no spinner: nothing is searching), and the threshold stays spent.
    func testOfflineThresholdSkipsTheSearchButStillShowsTheCard() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { false })

        engine.onProgress(positionSec: 2376, durationSec: Self.duration)

        XCTAssertEqual(recorder.searchBegan, 0, "the offline threshold entered beginSearch()")
        XCTAssertTrue(recorder.calls.isEmpty, "the search loaded streams while offline")
        XCTAssertEqual(recorder.clears, 0)
        XCTAssertEqual(recorder.watches, 0)
        XCTAssertEqual(engine.phase, .offlineDeferred, "the offline card must stay up, without a spinner")
        XCTAssertTrue(engine.searchDeferredOffline)

        engine.onProgress(positionSec: 2377, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 0, "the threshold re-fired")
        XCTAssertEqual(engine.phase, .offlineDeferred)
    }

    /// Offline card, then the path returns: one press starts the next episode's search through
    /// `playNow()`, and it plays as soon as a stream resolves (`immediatePlay`).
    func testPressAfterReconnectStartsTheSearchFromTheOfflineCard() {
        let recorder = Recorder()
        var online = false
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { online })

        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertEqual(engine.phase, .offlineDeferred)
        XCTAssertEqual(recorder.searchBegan, 0)

        online = true
        XCTAssertTrue(engine.playNow(), "the press was not consumed by the offline card")
        // `settings` is nil in tests, so `beginSearch()` returns right after this signal and the
        // `loadStreams` call behind it is unreachable here; `searchBegan` is the observable.
        XCTAssertEqual(recorder.searchBegan, 1)
        XCTAssertEqual(engine.phase, .searching, "the pressed search shows the searching card")
        XCTAssertFalse(engine.searchDeferredOffline)
        XCTAssertFalse(engine.playNow(), "a second press must not start a second search")
        XCTAssertEqual(recorder.searchBegan, 1)
    }

    /// Menu on the offline card dismisses it and drops the deferral, so a later press cannot
    /// start a search for a card nobody sees.
    func testDismissingTheOfflineCardDropsTheDeferral() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { false })
        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertTrue(engine.dismissIfVisible())
        XCTAssertEqual(engine.phase, .hidden)
        XCTAssertFalse(engine.searchDeferredOffline)
        XCTAssertFalse(engine.playNow())
        XCTAssertEqual(recorder.searchBegan, 0)
    }

    /// Offline, the #2150 end-of-file re-arm is gated like the threshold, and since it only ever
    /// fires at end of file it shows no card at all: no search, no spinner, the post-play screen
    /// (gated on `.hidden`) takes over.
    func testOfflineRearmAtEndOfFileShowsNoCard() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { false })
        engine.onProgress(positionSec: 2380, durationSec: Self.duration)
        engine.simulateDismissForTesting()
        engine.onProgress(positionSec: 2398.5, durationSec: Self.duration)

        XCTAssertEqual(recorder.searchBegan, 0)
        XCTAssertEqual(engine.phase, .hidden, "an offline re-arm at end of file put a card back up")
        XCTAssertFalse(engine.searchDeferredOffline)
    }

    /// Offline card still up at end of file (the cover path): the tick inside the end-of-file
    /// slack drops it to `.hidden`, the post-play cover's gate on both engines, and nothing
    /// resurrects it afterwards, not even the path coming back or a press.
    func testOfflineCardDropsToHiddenAtEndOfFileForThePostPlayCover() {
        let recorder = Recorder()
        var online = false
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { online })
        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertEqual(engine.phase, .offlineDeferred)

        engine.onProgress(positionSec: 2398.6, durationSec: Self.duration)
        XCTAssertEqual(engine.phase, .hidden, "the offline card blocked the post-play cover")
        XCTAssertFalse(engine.searchDeferredOffline)

        online = true
        engine.onProgress(positionSec: 2399.5, durationSec: Self.duration)
        XCTAssertFalse(engine.playNow())
        XCTAssertEqual(recorder.searchBegan, 0, "a dropped offline card came back as a search")
        XCTAssertEqual(engine.phase, .hidden)
    }

    /// The players' end signal (mpv `isEnded`, native `didPlayToEnd`) drops the offline card
    /// even when no tick landed inside the slack; with the path back, it starts the search instead.
    func testPlaybackEndedResolvesTheOfflineCard() {
        let recorder = Recorder()
        let offline = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { false })
        offline.onProgress(positionSec: 2376, durationSec: Self.duration)
        offline.onProgress(positionSec: 2390, durationSec: Self.duration)
        XCTAssertEqual(offline.phase, .offlineDeferred)
        offline.playbackEnded()
        XCTAssertEqual(offline.phase, .hidden)
        XCTAssertEqual(recorder.searchBegan, 0)

        var online = false
        let back = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { online })
        back.onProgress(positionSec: 2376, durationSec: Self.duration)
        online = true
        back.playbackEnded()
        XCTAssertEqual(recorder.searchBegan, 1, "the end signal with the path back did not search")
        XCTAssertEqual(back.phase, .searching)

        // Not the offline card: the end signal is a no-op.
        let hidden = makeEngine(trigger: trigger(percent: 99), recorder: recorder)
        hidden.playbackEnded()
        XCTAssertEqual(hidden.phase, .hidden)
        XCTAssertEqual(recorder.searchBegan, 1)
    }

    /// The ticks are the reactive signal: the first one that sees the path back starts the
    /// deferred search by itself, once.
    func testReconnectTickStartsTheDeferredSearch() {
        let recorder = Recorder()
        var online = false
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { online })
        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        engine.onProgress(positionSec: 2377, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 0)

        online = true
        engine.onProgress(positionSec: 2378, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1, "the reconnect tick did not start the search")
        XCTAssertEqual(engine.phase, .searching)
        XCTAssertFalse(engine.searchDeferredOffline)

        engine.onProgress(positionSec: 2379, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1, "a second tick started a second search")
    }

    /// A press while the path is still down runs the search (the monitor may lag a reconnect);
    /// when it ends with no stream, still offline, the offline card comes back instead of the
    /// no-stream toast, so a later press, or the reconnect tick, can retry.
    func testPressWhileOfflineKeepsTheDeferral() {
        let recorder = Recorder()
        var online = false
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { online })
        engine.onProgress(positionSec: 2376, durationSec: Self.duration)

        XCTAssertTrue(engine.playNow())
        XCTAssertEqual(recorder.searchBegan, 1)
        XCTAssertEqual(engine.phase, .searching)
        engine.finishWithoutStreamForTesting()
        XCTAssertEqual(engine.phase, .offlineDeferred, "an offline press spent the threshold")
        XCTAssertTrue(engine.searchDeferredOffline)

        XCTAssertTrue(engine.playNow(), "a second offline press was not consumed")
        XCTAssertEqual(recorder.searchBegan, 2)
        engine.finishWithoutStreamForTesting()
        XCTAssertEqual(engine.phase, .offlineDeferred)

        online = true
        engine.onProgress(positionSec: 2380, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 3, "the reconnect tick did not retry after the offline press")
        engine.finishWithoutStreamForTesting()
        XCTAssertEqual(engine.phase, .noStream, "online, a search with no stream ends in the toast")
        XCTAssertFalse(engine.searchDeferredOffline)
        engine.cancel()
    }

    /// Menu on the offline card clears it; the #2150 re-arm at end of file then shows no card
    /// while still offline (no spinner, so no second Menu), and searches once the path is back.
    func testMenuDismissClearsTheOfflineCardAndTheRearmBringsNoSpinner() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { false })
        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertTrue(engine.dismissIfVisible())
        XCTAssertEqual(engine.phase, .hidden)
        XCTAssertFalse(engine.searchDeferredOffline)
        engine.onProgress(positionSec: 2390, durationSec: Self.duration)
        engine.onProgress(positionSec: 2398.5, durationSec: Self.duration)   // re-arm, offline
        XCTAssertEqual(engine.phase, .hidden, "the re-arm brought the card back offline")
        XCTAssertEqual(recorder.searchBegan, 0)
        XCTAssertFalse(engine.dismissIfVisible(), "a second Menu was needed")

        var online = false
        let back = makeEngine(trigger: trigger(percent: 99), recorder: recorder, network: { online })
        back.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertTrue(back.dismissIfVisible())
        online = true
        back.onProgress(positionSec: 2398.5, durationSec: Self.duration)     // re-arm, online
        XCTAssertEqual(recorder.searchBegan, 1, "#2150: a dismissed offline card did not re-arm online")
    }

    /// Both engines offer Play Next on the offline card (native contextual action, mpv Down
    /// chip), with a caption of its own: no spinner, not the searching copy.
    func testOfflineCardActionAndCaption() {
        XCTAssertEqual(UpNextAction(phase: .offlineDeferred), .playNext)
        XCTAssertEqual(UpNextAction(phase: .counting(2)), .playNext)
        XCTAssertEqual(UpNextAction(phase: .stillWatching), .continueWatching)
        XCTAssertNil(UpNextAction(phase: .searching))
        XCTAssertNil(UpNextAction(phase: .hidden))
        XCTAssertNil(UpNextAction(phase: .noStream))

        let offline = NextEpisodeEngine.Phase.offlineDeferred.chipCaption(nextTitle: "S1E2")
        let searching = NextEpisodeEngine.Phase.searching.chipCaption(nextTitle: "S1E2")
        XCTAssertNotNil(offline)
        XCTAssertEqual(offline?.progress, false, "the offline card shows a spinner")
        XCTAssertEqual(offline?.symbol, "wifi.slash")
        XCTAssertNotEqual(offline?.text, searching?.text)
        XCTAssertEqual(searching?.progress, true)
    }

    /// A manual episode jump is a user action and is never gated on the path (upstream gates only
    /// the automatic launch and the preload): offline, it still reaches `beginSearch()`, keeps its
    /// busy-line flags, and is not mistaken for the offline card.
    func testOfflineManualJumpStillBeginsTheSearch() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, network: { false })
        engine.sourceColumnAppeared()
        engine.loadSources()

        engine.jumpForTesting(to: episode(season: 1, episode: 5))

        XCTAssertEqual(recorder.searchBegan, 1, "the offline gate swallowed the manual jump")
        XCTAssertFalse(engine.searchDeferredOffline)
        XCTAssertTrue(engine.sourcesBlockedBySearch)
        XCTAssertTrue(engine.sourcesBlockedByJump)

        engine.finishWithoutStreamForTesting()
        XCTAssertFalse(engine.sourcesBlockedBySearch, "the jump's block was left stuck")
        engine.cancel()
    }

    func testDismissedCardRearmsOnceAtEndOfFileThenSticks() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99), recorder: recorder)

        engine.onProgress(positionSec: 2380, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1)

        engine.simulateDismissForTesting()
        engine.onProgress(positionSec: 2390, durationSec: Self.duration)     // dismissed, not at EOF
        XCTAssertEqual(recorder.searchBegan, 1)

        engine.onProgress(positionSec: 2398.5, durationSec: Self.duration)   // D - 1.5: re-arm
        XCTAssertEqual(recorder.searchBegan, 2)
        engine.onProgress(positionSec: 2399, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 2)

        engine.simulateDismissForTesting()                                   // second dismissal sticks
        engine.onProgress(positionSec: 2399.5, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 2)
    }

    // MARK: - #2150 rider policy

    func testRearmTruthTable() {
        func rearm(_ position: Double, dismissed: Bool, rearmed: Bool, duration: Double = Self.duration) -> Bool {
            NextEpisodeTriggerPolicy.shouldRearmAfterDismiss(
                positionSec: position, durationSec: duration,
                dismissedByUser: dismissed, alreadyRearmed: rearmed, endOfFileSlack: Self.slack
            )
        }
        // Dismissed by the user, first time, at the end → re-arm.
        XCTAssertTrue(rearm(2400, dismissed: true, rearmed: false))
        XCTAssertTrue(rearm(2398.5, dismissed: true, rearmed: false))
        // Not yet at the end.
        XCTAssertFalse(rearm(2398.4, dismissed: true, rearmed: false))
        XCTAssertFalse(rearm(2000, dismissed: true, rearmed: false))
        // A seek/exit cancel (not a dismissal) never re-arms.
        XCTAssertFalse(rearm(2400, dismissed: false, rearmed: false))
        // Once per session.
        XCTAssertFalse(rearm(2400, dismissed: true, rearmed: true))
        // No duration yet.
        XCTAssertFalse(rearm(0, dismissed: true, rearmed: false, duration: 0))
    }

    // MARK: - BUG-129: the Sources tab vs the up-next search

    private func nonEmptyState() -> StreamsUiState {
        let group = AddonStreamGroup(addonName: "Addon", addonId: "addon", streams: [], isLoading: false, error: nil)
        return StreamsUiState(
            requestToken: "t", groups: [group], activeAddonIds: [], installedAddonIds: ["addon"],
            selectedFilter: nil, isAnyLoading: false, emptyStateReason: nil, autoPlayStream: nil,
            autoPlayCandidates: [], isDirectAutoPlayFlow: false, showDirectAutoPlayOverlay: false,
            overlayMessage: nil
        )
    }

    /// (1) Busy guard: the list never clears or subscribes while a search owns the flow.
    func testSourcesDeferredWhileSearching() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.forceSearchingForTesting()
        let watchesBefore = recorder.watches

        engine.loadSources()

        XCTAssertTrue(engine.sourcesBlockedBySearch)
        XCTAssertFalse(engine.sourcesBlockedByJump)
        XCTAssertFalse(engine.sourcesLoading)
        XCTAssertEqual(recorder.clears, 0, "the list cleared the search's results")
        XCTAssertEqual(recorder.watches, watchesBefore, "the list subscribed during the search")
        XCTAssertTrue(recorder.calls.isEmpty, "the list issued a load during the search")
    }

    /// (2) Generation guard: an emission from a torn-down search is dropped.
    func testLateEmissionAfterTearDownIsDropped() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.forceSearchingForTesting()
        let staleCallback = recorder.callbacks.last!

        engine.cancel()                         // tearDownSearch
        XCTAssertEqual(engine.phase, .hidden)
        XCTAssertFalse(engine.sourcesBlockedBySearch)

        staleCallback(nonEmptyState())
        XCTAssertEqual(engine.searchEmissionsAccepted, 0, "a torn-down search consumed an emission")
        XCTAssertEqual(engine.phase, .hidden)

        // Control: the live search's own emission is accepted.
        engine.forceSearchingForTesting()
        recorder.callbacks.last!(nonEmptyState())
        XCTAssertEqual(engine.searchEmissionsAccepted, 1)
    }

    /// (2b) A source list opened after a search ended drops that search's late emissions too.
    /// The search ends through a seam that does NOT bump the generation, so only `loadSources`'
    /// own bump can drop the stale callback (r1 P3: `cancel()` bumped it first and hid the line).
    func testSearchEmissionAfterSourceListIsDropped() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.forceSearchingForTesting()
        let staleCallback = recorder.callbacks.last!
        engine.endForcedSearchWithoutGenerationBumpForTesting()
        engine.loadSources()
        staleCallback(nonEmptyState())
        XCTAssertEqual(engine.searchEmissionsAccepted, 0, "loadSources did not move the search generation on")
    }

    /// Control for (2b): the seam itself leaves the generation alone, so without `loadSources`
    /// the same stale callback is accepted.
    func testGenerationSeamDoesNotBump() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.forceSearchingForTesting()
        let staleCallback = recorder.callbacks.last!
        engine.endForcedSearchWithoutGenerationBumpForTesting()
        staleCallback(nonEmptyState())
        XCTAssertEqual(engine.searchEmissionsAccepted, 1)
    }

    /// (2c) r1 P3, reverse race: a search that starts while the Sources list is open shows the
    /// busy line instead of an emptied list.
    func testSearchStartingUnderOpenListShowsBusyLine() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertFalse(engine.sourcesBlockedBySearch)

        engine.forceSearchingForTesting()
        XCTAssertTrue(engine.sourcesBlockedBySearch, "the open list was blanked with no busy line")
        XCTAssertFalse(engine.sourcesLoading)
    }

    /// (2d) r1 P3: when the search ends with the column still up, the list reloads by itself, so
    /// the column never falls through to "No alternate sources found yet.".
    func testSearchEndReloadsVisibleSourceList() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        let current = LoadCall(type: "series", videoId: "tt1:1:1", season: 1, episode: 1)
        engine.sourceColumnAppeared()
        engine.forceSearchingForTesting()
        engine.loadSources()                    // deferred: busy line
        XCTAssertTrue(engine.sourcesBlockedBySearch)
        XCTAssertFalse(recorder.calls.contains(current))

        let mark = recorder.log.count
        engine.cancel()                         // the search ends
        XCTAssertFalse(engine.sourcesBlockedBySearch)
        XCTAssertTrue(engine.sourcesLoading, "busy line fell through to the empty-list copy")
        XCTAssertEqual(recorder.calls.filter { $0 == current }.count, 1)
        assertListReloadIsLast(recorder, since: mark)
    }

    /// r2 P3: after an exit, the list's own `clear → watch → load` is the LAST thing on the flow.
    /// A clear after the load (the old `tearDownSearch` order) cancels the load on device.
    private func assertListReloadIsLast(_ recorder: Recorder, since mark: Int,
                                        file: StaticString = #filePath, line: UInt = #line) {
        let tail = Array(recorder.log[mark...])
        XCTAssertEqual(Array(tail.suffix(3)), ["clear", "watch", "load:tt1:1:1"],
                       "the list did not reload last: \(tail)", file: file, line: line)
    }

    private func directStream() -> StreamItem {
        StreamItem(
            name: "S", title: nil, description: nil, url: "https://cdn.example.com/s1e2.mkv",
            infoHash: nil, fileIdx: nil, externalUrl: nil, ytId: nil, sources: [], sourceName: nil,
            addonName: "Addon", addonId: "addon", addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false
        )
    }

    /// (2d-select) r2 P3: the common exit. The search picks a stream while the phase is still
    /// `.searching`; the deferred list must load then, not be deferred a second time.
    func testSelectExitReloadsVisibleSourceList() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.sourceColumnAppeared()
        engine.forceSearchingForTesting()
        engine.loadSources()
        XCTAssertTrue(engine.sourcesBlockedBySearch)
        XCTAssertEqual(engine.phase, .searching)

        let mark = recorder.log.count
        engine.selectForTesting(directStream())
        XCTAssertFalse(engine.sourcesBlockedBySearch, "busy line stayed up after the pick")
        XCTAssertTrue(engine.sourcesLoading, "the list was deferred again on the select exit")
        assertListReloadIsLast(recorder, since: mark)
        engine.cancel()
    }

    /// (2d-noStream) r2 P3: the search ends with no stream; the deferred list loads.
    func testNoStreamExitReloadsVisibleSourceList() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.sourceColumnAppeared()
        engine.forceSearchingForTesting()
        engine.loadSources()

        let mark = recorder.log.count
        engine.finishWithoutStreamForTesting()
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertFalse(engine.sourcesBlockedBySearch)
        XCTAssertTrue(engine.sourcesLoading, "the list was deferred again on the no-stream exit")
        assertListReloadIsLast(recorder, since: mark)
        engine.cancel()
    }

    /// (2d-jump) r2 P3: an episode jump while the Sources column is up shows the jump's busy line,
    /// and a jump that finds nothing reloads the list.
    func testEpisodeJumpShowsBusyLineThenReloads() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertTrue(engine.sourcesLoading)

        engine.jumpForTesting(to: episode(season: 1, episode: 5))
        XCTAssertTrue(engine.sourcesBlockedBySearch, "the jump blanked the list with no busy line")
        XCTAssertTrue(engine.sourcesBlockedByJump)
        XCTAssertFalse(engine.sourcesLoading)

        let mark = recorder.log.count
        engine.finishWithoutStreamForTesting()
        XCTAssertFalse(engine.sourcesBlockedBySearch)
        XCTAssertTrue(engine.sourcesLoading, "a jump with no stream left the column empty")
        assertListReloadIsLast(recorder, since: mark)
        engine.cancel()
    }

    /// (2d-wiped) r2 P3: a cancel after the search already ended (list reloaded and live) wipes
    /// the flow; the list is reloaded after the wipe instead of being left empty.
    func testCancelAfterReloadKeepsListAlive() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.sourceColumnAppeared()
        engine.forceSearchingForTesting()
        engine.loadSources()
        engine.selectForTesting(directStream())   // list reloads; the countdown is pending
        XCTAssertTrue(engine.sourcesLoading)

        let mark = recorder.log.count
        engine.cancel()
        XCTAssertTrue(engine.sourcesLoading, "the cancel's clear left the list empty")
        assertListReloadIsLast(recorder, since: mark)
    }

    /// (2e) Column gone: a search end does not load a list nobody sees.
    func testSearchEndWithColumnClosedDoesNotReload() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.sourceColumnAppeared()
        engine.forceSearchingForTesting()
        engine.loadSources()
        engine.sourceColumnDisappeared()
        engine.cancel()
        XCTAssertFalse(engine.sourcesBlockedBySearch)
        XCTAssertFalse(engine.sourcesLoading)
        XCTAssertTrue(recorder.calls.isEmpty)
    }

    /// (3) Without a search the list clears once, subscribes and loads the current video.
    func testSourcesLoadWithoutSearch() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)

        engine.loadSources()

        XCTAssertFalse(engine.sourcesBlockedBySearch)
        XCTAssertTrue(engine.sourcesLoading)
        XCTAssertEqual(recorder.clears, 1)
        XCTAssertEqual(recorder.watches, 1)
        XCTAssertEqual(recorder.calls, [LoadCall(type: "series", videoId: "tt1:1:1", season: 1, episode: 1)])
    }

    /// (4) Closing the native panel's source list re-arms the FEAT-49 preload it clobbered; the
    /// re-issue happens on the next tick past the lead.
    func testNativePanelCloseReissuesPreloadOnNextTick() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder)
        let next = LoadCall(type: "series", videoId: "tt1:1:2", season: 1, episode: 2)

        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls.filter { $0 == next }.count, 1)

        engine.loadSources()                    // the list clears the preload's results
        engine.onProgress(positionSec: 2348, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls.filter { $0 == next }.count, 1, "preload re-issued while the list owns the flow")

        engine.noteSourceListClosed()
        XCTAssertEqual(recorder.calls.filter { $0 == next }.count, 1, "closing only invalidates")

        engine.onProgress(positionSec: 2350, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls.filter { $0 == next }.count, 2, "the next tick must re-issue the preload")
        XCTAssertEqual(engine.phase, .hidden)
    }

    // MARK: - Insights review r4 (P2): native transport-bar Sources list vs the FEAT-49 preload

    private let currentLoad = LoadCall(type: "series", videoId: "tt1:1:1", season: 1, episode: 1)
    private let nextLoad = LoadCall(type: "series", videoId: "tt1:1:2", season: 1, episode: 2)

    private func listState(_ streams: [StreamItem], loading: Bool = false) -> StreamsUiState {
        let group = AddonStreamGroup(addonName: "Addon", addonId: "addon", streams: streams, isLoading: loading, error: nil)
        return StreamsUiState(
            requestToken: "t", groups: [group], activeAddonIds: [], installedAddonIds: ["addon"],
            selectedFilter: nil, isAnyLoading: loading, emptyStateReason: nil, autoPlayStream: nil,
            autoPlayCandidates: [], isDirectAutoPlayFlow: false, showDirectAutoPlayOverlay: false,
            overlayMessage: nil
        )
    }

    /// Bar show/hide cycles (pause, seek, Select) load the current episode's list once: neither
    /// while it loads nor after it settled does a raise clear the flow or scrape again.
    func testTransportBarCyclesLoadTheSourceListOnce() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)

        engine.transportBarSourcesShown()
        XCTAssertEqual(recorder.calls, [currentLoad])
        engine.transportBarSourcesHidden()
        engine.transportBarSourcesShown()      // still loading
        XCTAssertEqual(recorder.calls, [currentLoad])

        recorder.callbacks.last?(listState([directStream()]))
        XCTAssertFalse(engine.sourcesLoading)
        XCTAssertEqual(engine.sources.count, 1)
        for _ in 0..<3 {
            engine.transportBarSourcesHidden()
            engine.transportBarSourcesShown()
        }
        XCTAssertEqual(recorder.calls, [currentLoad], "a bar raise re-scraped the current episode")
        XCTAssertEqual(recorder.clears, 1)
        XCTAssertEqual(engine.sources.count, 1, "hiding the bar dropped the rows")
    }

    /// Review r5 (P3): an empty (or all-error) answer does not latch: the next raise asks again,
    /// while a list with rows still loads once (`testTransportBarCyclesLoadTheSourceListOnce`).
    func testTransportBarRetriesAnEmptyList() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.transportBarSourcesShown()
        recorder.callbacks.last?(nonEmptyState())    // a group with no listable streams
        XCTAssertFalse(engine.sourcesLoading)
        engine.transportBarSourcesHidden()
        engine.transportBarSourcesShown()
        XCTAssertEqual(recorder.calls, [currentLoad, currentLoad], "an empty answer was latched")
        recorder.callbacks.last?(listState([directStream()]))
        engine.transportBarSourcesHidden()
        engine.transportBarSourcesShown()
        XCTAssertEqual(recorder.calls, [currentLoad, currentLoad], "a list with rows loaded again")
        XCTAssertEqual(engine.sources.count, 1)
    }

    /// Review r5 (P2): a seek back out of the lead window drops the unused preload, so a list
    /// held for it loads on the next raise, and the preload fires again on the way back in.
    func testSeekBackOutOfTheLeadWindowReleasesAHeldList() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder)
        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        engine.transportBarSourcesShown()
        XCTAssertTrue(engine.sourcesBlockedBySearch, "held behind the preload")
        engine.transportBarSourcesHidden()

        engine.onProgress(positionSec: 1200, durationSec: Self.duration)   // seek back
        XCTAssertFalse(engine.sourcesBlockedBySearch, "the hold outlived the seek back")
        engine.transportBarSourcesShown()
        XCTAssertEqual(recorder.calls, [nextLoad, currentLoad], "the next raise did not load the list")
        recorder.callbacks.last?(listState([directStream()]))
        engine.transportBarSourcesHidden()

        engine.onProgress(positionSec: 1201, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [nextLoad, currentLoad], "outside the window: no preload")
        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [nextLoad, currentLoad, nextLoad], "the preload did not re-fire")
        XCTAssertEqual(engine.sources.count, 1, "the re-fired preload blanked the list")
    }

    /// Review r7: a jump that ends without a stream leaves the Up Next pill on the real next
    /// episode (its Play then jumps there), not on the episode that just failed.
    func testFailedJumpKeepsUpNextOnTheResolvedNextEpisode() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        XCTAssertEqual(engine.upNextEpisode?.id, "tt1:1:2")
        engine.jumpForTesting(to: episode(season: 1, episode: 5))
        XCTAssertEqual(engine.nextVideoForTesting?.id, "tt1:1:5", "the jump searches its own target")
        XCTAssertEqual(engine.upNextEpisode?.id, "tt1:1:2", "the jump took over the Up Next pill")
        engine.finishWithoutStreamForTesting()
        XCTAssertEqual(engine.upNextEpisode?.id, "tt1:1:2", "the failed jump's episode is on the pill")
    }

    /// Review r6: the seek back lands with the bar still up (the seek raised it), so the held list
    /// loads right then instead of falling to "No alternate sources found yet.".
    func testSeekBackWithTheBarUpLoadsTheHeldListAtOnce() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder)
        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        engine.transportBarSourcesShown()
        XCTAssertTrue(engine.sourcesBlockedBySearch, "held behind the preload")

        engine.onProgress(positionSec: 1200, durationSec: Self.duration)   // seek back, bar up
        XCTAssertEqual(recorder.calls, [nextLoad, currentLoad], "the visible held list did not load")
        XCTAssertFalse(engine.sourcesBlockedBySearch)
        XCTAssertTrue(engine.sourcesLoading)
        XCTAssertNotEqual(NativeTransportMenus.sourcesState(engine).0, .empty, "the menu fell to the empty state")
        recorder.callbacks.last?(listState([directStream()]))
        XCTAssertEqual(engine.sources.count, 1)
        engine.transportBarSourcesShown()
        XCTAssertEqual(recorder.calls, [nextLoad, currentLoad], "a later raise loaded it again")
    }

    /// Review r5 (P3): stands in for `Hooks.sourceListDeadline`; returns when the test fires it.
    private final class DeadlineGate {
        private var continuation: CheckedContinuation<Void, Never>?
        var waiting: Bool { continuation != nil }
        func wait() async { await withCheckedContinuation { continuation = $0 } }
        func fire() { continuation?.resume(); continuation = nil }
    }

    /// Review r5 (P3): a hung add-on (the flow never stops "loading") no longer blocks the
    /// preload or keeps the menu loading: at the soft deadline the list stops loading, keeps its
    /// rows and latches, and the next tick hands the flow to the preload.
    func testHungSourceListStopsAtTheDeadlineAndFreesThePreload() async {
        let recorder = Recorder()
        let gate = DeadlineGate()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder,
                                sourceListDeadline: { await gate.wait() })
        engine.transportBarSourcesShown()
        recorder.callbacks.last?(listState([directStream()], loading: true))
        engine.transportBarSourcesHidden()
        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [currentLoad], "the preload cleared a list mid-load")

        for _ in 0..<50 where !gate.waiting { await Task.yield() }
        XCTAssertTrue(gate.waiting, "the list load armed no deadline")
        gate.fire()
        for _ in 0..<50 where engine.sourcesLoading { await Task.yield() }
        XCTAssertFalse(engine.sourcesLoading, "the hung list still reads as loading")
        XCTAssertEqual(engine.sources.count, 1, "the deadline dropped the rows")

        engine.transportBarSourcesShown()
        XCTAssertEqual(recorder.calls, [currentLoad], "a raise after the deadline re-scraped")
        engine.onProgress(positionSec: 2347, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [currentLoad, nextLoad], "the preload stayed blocked")
    }

    /// The deadline of a load that already finished, or was replaced, changes nothing.
    func testSourceListDeadlineAfterTheListSettledIsANoOp() async {
        let recorder = Recorder()
        let gate = DeadlineGate()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, sourceListDeadline: { await gate.wait() })
        engine.transportBarSourcesShown()
        for _ in 0..<50 where !gate.waiting { await Task.yield() }
        recorder.callbacks.last?(nonEmptyState())    // settles empty: not latched
        gate.fire()
        for _ in 0..<20 { await Task.yield() }
        XCTAssertFalse(engine.sourcesLoading)
        XCTAssertTrue(engine.sources.isEmpty)
    }

    /// With preload on: the list loads at the first raise, the preload takes the flow from the
    /// idle list in the lead window (rows kept, its next-episode emissions never reach the list),
    /// and later raises neither re-scrape the current episode nor wipe and re-fire the preload.
    func testIdleListHandsTheFlowToThePreloadAndBarCyclesLeaveBothAlone() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder)

        engine.transportBarSourcesShown()
        let listCallback = recorder.callbacks.last
        listCallback?(listState([directStream()]))
        engine.transportBarSourcesHidden()

        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [currentLoad, nextLoad], "an idle list must not starve the preload")
        listCallback?(listState([]))                 // the preload's emission on the shared flow
        XCTAssertEqual(engine.sources.count, 1, "the preload's streams landed in the current list")

        for position in [2348.0, 2350, 2352] {
            engine.transportBarSourcesShown()
            engine.onProgress(positionSec: position, durationSec: Self.duration)
            engine.transportBarSourcesHidden()
            engine.onProgress(positionSec: position + 0.5, durationSec: Self.duration)
        }
        XCTAssertEqual(recorder.calls, [currentLoad, nextLoad], "a raise re-scraped or re-fired the preload")
        XCTAssertEqual(recorder.clears, 1, "a raise cleared the flow (and the preload's results)")
        XCTAssertEqual(engine.sources.count, 1)
        XCTAssertFalse(engine.sourcesBlockedBySearch)
    }

    /// A list still loading keeps the flow; the preload waits for it to settle, then fires.
    func testPreloadWaitsForALoadingListThenTakesTheFlow() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder)
        engine.transportBarSourcesShown()
        recorder.callbacks.last?(listState([directStream()], loading: true))
        engine.transportBarSourcesHidden()

        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [currentLoad], "the preload cleared a list mid-load")

        recorder.callbacks.last?(listState([directStream()]))
        engine.onProgress(positionSec: 2347, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [currentLoad, nextLoad])
        XCTAssertEqual(engine.sources.count, 1)
    }

    /// A completed preload survives the list: a first raise inside the lead window holds the list
    /// (busy line) instead of clearing the flow, on every raise, and the preload never re-fires.
    /// Once the up-next search used the preload and the card is cancelled, the held list loads
    /// while the bar is up.
    func testCompletedPreloadSurvivesTheTransportBarList() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder)

        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        XCTAssertEqual(recorder.calls, [nextLoad])

        for position in [2348.0, 2350] {
            engine.transportBarSourcesShown()
            XCTAssertTrue(engine.sourcesBlockedBySearch, "the held list shows the busy line")
            XCTAssertFalse(engine.sourcesBlockedByJump)
            XCTAssertFalse(engine.sourcesLoading)
            engine.transportBarSourcesHidden()
            engine.onProgress(positionSec: position, durationSec: Self.duration)
        }
        XCTAssertEqual(recorder.calls, [nextLoad], "the list load or a re-fire wiped the preload")
        XCTAssertEqual(recorder.clears, 0, "the preload's results were cleared")
        XCTAssertEqual(recorder.watches, 0)

        engine.transportBarSourcesShown()            // held again, bar up
        engine.onProgress(positionSec: 2380, durationSec: Self.duration)   // the up-next search starts
        XCTAssertEqual(recorder.searchBegan, 1)
        engine.cancel()                              // the card is dismissed: the preload is spent
        XCTAssertFalse(engine.sourcesBlockedBySearch)
        XCTAssertTrue(engine.sourcesLoading, "the held list did not load once the preload was gone")
        XCTAssertEqual(recorder.calls.last, currentLoad)
    }

    /// The installer (the native transport bar's tools) end to end: bar cycles reach the engine
    /// as one load, and the Sources menu keeps its rows across hides.
    func testNativeInstallerBarCyclesLoadTheSourcesMenuOnce() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(percent: 99, preload: true), recorder: recorder)
        let model = PlayerTopPanelModel(info: PlayerPanelInfo(header: NativeInfoHeader(context: makeContext())))
        let installer = NativeTransportMenusInstaller(
            playerVC: AVPlayerViewController(), engine: engine, model: model, speedModel: NativeSpeedModel(),
            canSwitchStreams: true, isSeries: true)
        XCTAssertEqual(installer.currentInputs().sources, .loading, "before the first raise")

        installer.transportBarShown()
        recorder.callbacks.last?(listState([directStream()]))
        for _ in 0..<4 {
            installer.transportBarHidden()
            installer.transportBarShown()
        }
        installer.transportBarHidden()
        XCTAssertEqual(recorder.calls, [currentLoad])
        guard case .rows(let rows) = installer.currentInputs().sources else {
            return XCTFail("the Sources menu lost its rows: \(installer.currentInputs().sources)")
        }
        XCTAssertEqual(rows.count, 1)

        engine.onProgress(positionSec: 2346, durationSec: Self.duration)
        installer.transportBarShown()
        XCTAssertEqual(recorder.calls, [currentLoad, nextLoad])
        if case .rows = installer.currentInputs().sources {} else {
            XCTFail("the preload blanked the Sources menu")
        }
    }

    // MARK: - BUG-229: a launch that carried no episode list

    /// Stands in for `Hooks.fetchEpisodes`: records each request and holds it until the test
    /// delivers (a delivery made before the request is handed over as soon as it arrives).
    private final class EpisodeFetchGate {
        var requests: [String] = []
        private var continuation: CheckedContinuation<[MetaVideo], Error>?
        private var pending: Result<[MetaVideo], Error>?

        func fetch(_ type: String, _ id: String) async throws -> [MetaVideo] {
            requests.append("\(type)/\(id)")
            if let pending {
                self.pending = nil
                return try pending.get()
            }
            return try await withCheckedThrowingContinuation { continuation = $0 }
        }

        func deliver(_ result: Result<[MetaVideo], Error>) {
            if let continuation {
                self.continuation = nil
                continuation.resume(with: result)
            } else {
                pending = result
            }
        }
    }

    private final class NetworkBox { var satisfied = true }

    /// An engine started through `prime()`'s episode half (`primeEpisodesForTesting`) for the
    /// context's own list, with the plain aired-order pick in place of the shuffle singleton
    /// (`resolvedLists` records the list each pick saw) and `gate` in place of the meta fetch.
    private func makePrimedEngine(episodes: [MetaVideo], recorder: Recorder, gate: EpisodeFetchGate,
                                  network: NetworkBox = NetworkBox(),
                                  resolvedLists: ((Int) -> Void)? = nil) -> NextEpisodeEngine {
        var hooks = NextEpisodeEngine.Hooks(loadStreams: { type, videoId, season, episode in
            recorder.calls.append(LoadCall(type: type, videoId: videoId, season: season?.value, episode: episode?.value))
        }, searchBegan: { recorder.searchBegan += 1 },
        networkSatisfied: { network.satisfied },
        clearStreams: { recorder.clears += 1 },
        watchStreams: { _ in nil })
        hooks.resolveNextEpisode = { context, list in
            resolvedLists?(list.count)
            return NextEpisodeEngine.resolveNextAiredEpisode(
                episodes: list, currentSeason: context.season, currentEpisode: context.episode)
        }
        hooks.fetchEpisodes = { type, id in try await gate.fetch(type, id) }
        let engine = NextEpisodeEngine(context: makeContext(episodes: episodes), onPlayNext: { _ in }, hooks: hooks)
        engine.configureForTesting(nextVideo: nil, trigger: trigger(percent: 99))
        engine.primeEpisodesForTesting()
        return engine
    }

    private var seasonOne: [MetaVideo] {
        [episode(season: 1, episode: 1), episode(season: 1, episode: 2), episode(season: 1, episode: 3)]
    }

    /// Control: a launch that carried the list arms the card at the threshold and fetches nothing.
    func testLaunchWithEpisodesArmsAtTheThresholdAndFetchesNothing() {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let engine = makePrimedEngine(episodes: seasonOne, recorder: recorder, gate: gate)
        XCTAssertNil(engine.lateEpisodesTaskForTesting)
        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1)
        XCTAssertTrue(gate.requests.isEmpty)
    }

    /// BUG-229 repro, now fixed: a play started before the stream picker's own episode fetch
    /// finished hands the player an EMPTY list. Before the fix `nextVideo` was resolved once at
    /// start and the card never armed. The engine now fetches the list itself, off the start path,
    /// and resolves the next episode when it lands; a threshold already passed arms on the next tick.
    func testEmptyLaunchListArmsOnceTheFetchedListLands() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        var resolved: [Int] = []
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate,
                                      resolvedLists: { resolved.append($0) })
        XCTAssertNotNil(engine.lateEpisodesTaskForTesting, "the fetch starts with the engine")
        XCTAssertTrue(engine.episodes.isEmpty)

        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 0, "no next episode until the list lands")

        let fetch1 = engine.lateEpisodesTaskForTesting
        gate.deliver(.success(seasonOne))
        await fetch1?.value
        XCTAssertEqual(gate.requests, ["series/tt1"])
        XCTAssertEqual(resolved, [3], "the pick (shuffle-aware live) runs once, over the fetched list, never over []")
        XCTAssertEqual(engine.nextVideoForTesting?.id, "tt1:1:2")
        XCTAssertEqual(engine.nextEpisodeTitle, NextEpisodeEngine.episodeTitle(episode(season: 1, episode: 2)))

        engine.onProgress(positionSec: 2377, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1, "the late list arms the card on the next tick")
        XCTAssertEqual(gate.requests.count, 1)
    }

    /// The player is dismissed (`stop()`) before the fetch returns: the list is dropped, the engine
    /// adopts nothing and never arms.
    func testDismissBeforeTheFetchLandsDropsTheList() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate)
        let task = engine.lateEpisodesTaskForTesting
        XCTAssertNotNil(task)

        engine.stop()
        XCTAssertNil(engine.lateEpisodesTaskForTesting)
        gate.deliver(.success(seasonOne))
        await task?.value

        XCTAssertTrue(engine.episodes.isEmpty, "a cancelled fetch is never adopted")
        XCTAssertNil(engine.nextVideoForTesting)
        engine.onProgress(positionSec: 2390, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 0)
    }

    /// The fetched list has no episode after the playing one (the last aired episode): the Episodes
    /// panel still gets the list, the card never arms.
    func testFetchedListWithNoNextEpisodeNeverArms() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate)
        let fetch2 = engine.lateEpisodesTaskForTesting
        gate.deliver(.success([episode(season: 1, episode: 1)]))
        await fetch2?.value

        XCTAssertEqual(engine.episodes.count, 1)
        XCTAssertNil(engine.nextVideoForTesting)
        for position in [2376.0, 2390, 2399] {
            engine.onProgress(positionSec: position, durationSec: Self.duration)
        }
        XCTAssertEqual(recorder.searchBegan, 0)
        XCTAssertEqual(engine.phase, .hidden)
    }

    /// The fetched list feeds the Episodes column (published, so both players redraw their Episodes
    /// entry) and the next episode's `PlaybackContext`, so that launch starts with a list.
    func testFetchedListFeedsTheEpisodesPanelAndTheNextContext() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate)
        XCTAssertTrue(PlayerEpisodesColumn.sortedEpisodes(engine).isEmpty)
        var changes = 0
        let watch = engine.objectWillChange.sink { changes += 1 }
        defer { watch.cancel() }

        let fetch3 = engine.lateEpisodesTaskForTesting
        gate.deliver(.success(Array(seasonOne.reversed())))
        await fetch3?.value

        XCTAssertGreaterThan(changes, 0, "the panel and the players' Episodes entry observe the engine")
        XCTAssertEqual(PlayerEpisodesColumn.sortedEpisodes(engine).map(\.id), ["tt1:1:1", "tt1:1:2", "tt1:1:3"])
        let next = engine.nextContextForTesting(stream: stream(url: "https://cdn.example.com/s1e2.mkv"),
                                                url: URL(string: "https://cdn.example.com/s1e2.mkv")!)
        XCTAssertEqual(next?.videoId, "tt1:1:2")
        XCTAssertEqual(next?.episodes.count, 3, "the next episode's context carries the fetched list")
    }

    /// Offline at start: no fetch (it could only fail). The first tick that sees the path back
    /// starts it, once.
    func testOfflineStartDefersTheFetchUntilThePathIsBack() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let network = NetworkBox()
        network.satisfied = false
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate, network: network)
        XCTAssertNil(engine.lateEpisodesTaskForTesting)

        engine.onProgress(positionSec: 100, durationSec: Self.duration)
        XCTAssertNil(engine.lateEpisodesTaskForTesting, "still offline: still waiting")

        network.satisfied = true
        engine.onProgress(positionSec: 101, durationSec: Self.duration)
        XCTAssertNotNil(engine.lateEpisodesTaskForTesting)
        engine.onProgress(positionSec: 102, durationSec: Self.duration)
        let fetch4 = engine.lateEpisodesTaskForTesting
        gate.deliver(.success(seasonOne))
        await fetch4?.value
        XCTAssertEqual(gate.requests, ["series/tt1"], "one fetch for the reconnect")

        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1)
    }

    /// A fetch that fails while online is not retried (no request per tick); one that fails while
    /// the path is down is retried once it is back.
    func testFailedFetchRetriesOnlyAfterAnOutage() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let network = NetworkBox()
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate, network: network)
        let fetch5 = engine.lateEpisodesTaskForTesting
        gate.deliver(.failure(URLError(.badServerResponse)))
        await fetch5?.value
        engine.onProgress(positionSec: 100, durationSec: Self.duration)
        engine.onProgress(positionSec: 101, durationSec: Self.duration)
        XCTAssertEqual(gate.requests.count, 1, "an online failure is final")

        let offline = makePrimedEngine(episodes: [], recorder: recorder, gate: gate, network: network)
        network.satisfied = false
        let fetch6 = offline.lateEpisodesTaskForTesting
        gate.deliver(.failure(URLError(.notConnectedToInternet)))
        await fetch6?.value
        XCTAssertEqual(gate.requests.count, 2)
        network.satisfied = true
        offline.onProgress(positionSec: 100, durationSec: Self.duration)
        let retry = offline.lateEpisodesTaskForTesting
        XCTAssertNotNil(retry, "a failure during an outage retries on the path's return")
        gate.deliver(.success([]))
        await retry?.value
        XCTAssertEqual(gate.requests.count, 3)
    }

    /// r1 P2: the live fetch swallows network errors and returns no meta, so a path lost mid-fetch
    /// comes back as an EMPTY success. Offline then, it is retried like a failure on the path's
    /// return; online, an empty list is final.
    func testEmptyFetchDuringAnOutageRetriesOnReconnect() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let network = NetworkBox()
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate, network: network)
        network.satisfied = false
        let fetch1 = engine.lateEpisodesTaskForTesting
        gate.deliver(.success([]))
        await fetch1?.value
        engine.onProgress(positionSec: 100, durationSec: Self.duration)
        XCTAssertNil(engine.lateEpisodesTaskForTesting, "still offline: waiting")

        network.satisfied = true
        engine.onProgress(positionSec: 101, durationSec: Self.duration)
        let retry = engine.lateEpisodesTaskForTesting
        XCTAssertNotNil(retry, "the reconnect tick refetches")
        gate.deliver(.success(seasonOne))
        await retry?.value
        XCTAssertEqual(gate.requests.count, 2)
        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1)

        let online = makePrimedEngine(episodes: [], recorder: recorder, gate: gate, network: network)
        let fetch2 = online.lateEpisodesTaskForTesting
        gate.deliver(.success([]))
        await fetch2?.value
        online.onProgress(positionSec: 100, durationSec: Self.duration)
        online.onProgress(positionSec: 101, durationSec: Self.duration)
        XCTAssertNil(online.lateEpisodesTaskForTesting)
        XCTAssertEqual(gate.requests.count, 3, "an empty list online is final")
    }

    /// r2 P3: a drop shorter than the fetch. A tick sees the path down mid-flight, the path is back
    /// before the (empty, timed-out) result lands: still an outage, so the next tick refetches once.
    func testOutageSeenMidFetchRetriesEvenWithThePathBackOnArrival() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let network = NetworkBox()
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate, network: network)
        let fetch1 = engine.lateEpisodesTaskForTesting
        XCTAssertNotNil(fetch1)
        network.satisfied = false
        engine.onProgress(positionSec: 100, durationSec: Self.duration)
        network.satisfied = true
        engine.onProgress(positionSec: 101, durationSec: Self.duration)
        XCTAssertNotNil(engine.lateEpisodesTaskForTesting, "still the first fetch")
        gate.deliver(.success([]))
        await fetch1?.value
        XCTAssertNil(engine.lateEpisodesTaskForTesting)

        engine.onProgress(positionSec: 102, durationSec: Self.duration)
        let retry = engine.lateEpisodesTaskForTesting
        XCTAssertNotNil(retry, "the outage seen mid-fetch makes the empty result retryable")
        gate.deliver(.success(seasonOne))
        await retry?.value
        engine.onProgress(positionSec: 103, durationSec: Self.duration)
        XCTAssertEqual(gate.requests.count, 2, "one refetch for the outage, no per-tick loop")
        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1)
    }

    /// r1 P3: a list that lands inside the end-of-file slack resolves no next episode there: no Up
    /// Next is offered over the end screen for a list this late. A tick back out of the slack (a
    /// Replay) resolves it, and the card arms at that playthrough's threshold.
    func testListLandingAtEndOfFileDefersTheNextEpisode() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate)
        engine.onProgress(positionSec: 2399, durationSec: Self.duration)
        let fetch1 = engine.lateEpisodesTaskForTesting
        gate.deliver(.success(seasonOne))
        await fetch1?.value

        XCTAssertEqual(engine.episodes.count, 3, "the Episodes panel still gets the list")
        XCTAssertNil(engine.nextVideoForTesting)
        engine.onProgress(positionSec: 2399.5, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 0, "no Up Next over the end screen for a list this late")
        XCTAssertEqual(engine.phase, .hidden)

        engine.onProgress(positionSec: 10, durationSec: Self.duration)
        XCTAssertEqual(engine.nextVideoForTesting?.id, "tt1:1:2", "a Replay resolves the deferred pick")
        XCTAssertEqual(recorder.searchBegan, 0)
        engine.onProgress(positionSec: 2376, durationSec: Self.duration)
        XCTAssertEqual(recorder.searchBegan, 1)
    }

    /// An episode jump made before the list lands keeps its episode: the late list never replaces it.
    func testJumpBeforeTheFetchLandsKeepsTheJumpedEpisode() async {
        let recorder = Recorder()
        let gate = EpisodeFetchGate()
        let engine = makePrimedEngine(episodes: [], recorder: recorder, gate: gate)
        engine.jumpForTesting(to: episode(season: 1, episode: 3))
        let fetch7 = engine.lateEpisodesTaskForTesting
        gate.deliver(.success(seasonOne))
        await fetch7?.value
        XCTAssertEqual(engine.episodes.count, 3)
        XCTAssertEqual(engine.nextVideoForTesting?.id, "tt1:1:3")
    }

    // MARK: - W3: next-episode source fallback (upstream ff7500fdd)

    /// Holds the engine for a resolve hook that acts on it mid-walk, and counts the resolves.
    private final class WalkProbe {
        weak var engine: NextEpisodeEngine?
        var resolved: [StreamItem] = []
        var phases: [NextEpisodeEngine.Phase] = []
        var sourceNames: [String?] = []
    }

    /// A debrid candidate (no URL: it resolves) with its own info hash and add-on name.
    private func walkCandidate(_ hash: String, addon: String = "Add-on") -> StreamItem {
        StreamItem(
            name: "1080p", title: nil, description: nil, url: nil, infoHash: hash, fileIdx: nil,
            externalUrl: nil, ytId: nil, sources: [], sourceName: nil, addonName: addon, addonId: "addon:\(addon)",
            addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false
        )
    }

    private func success(_ url: String = "https://x/n.mkv") -> DirectDebridPlayableResult {
        DirectDebridPlayableResult.Success(stream: stream(url: url))
    }

    private var notCached: DirectDebridPlayableResult { DirectDebridPlayableResult.NotCached.shared }

    /// The title the walk remembers failures under: the next episode's video id.
    private static let nextTitle = "tt1:1:2"

    func testFailedDebridResolveFallsBackToTheNextSource() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let second = walkCandidate("bbbb")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return probe.resolved.count == 1 ? self.notCached : self.success()
        })
        engine.playForTesting(first, nextCandidate: { _, _, _ in second })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.map(\.playbackStreamKey), [first.playbackStreamKey, second.playbackStreamKey])
        XCTAssertEqual(recorder.played.count, 1, "one hand-off, never two")
        XCTAssertEqual(recorder.played.first?.listedStream?.playbackStreamKey, second.playbackStreamKey,
                       "the failure memory keys on the source that played, as listed")
        XCTAssertEqual(recorder.played.first?.url.absoluteString, "https://x/n.mkv")
        XCTAssertEqual(engine.phase, .hidden)
        XCTAssertEqual(recorder.remembered, ["\(first.playbackStreamKey)@\(Self.nextTitle)"],
                       "Q6: the source that failed is remembered for the episode, like the first-play walk")
    }

    func testFallbackStopsAfterThreeFurtherSources() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        var offered = 0
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return self.notCached
        })
        engine.playForTesting(walkCandidate("first"), nextCandidate: { [self] _, _, _ in
            offered += 1
            return self.walkCandidate("fresh\(offered)")
        })
        await engine.resolveTaskForTesting?.value

        // W4: the live budget with settings not loaded (nil) is the shared default, Sources to Try 3.
        XCTAssertEqual(probe.resolved.count, 1 + Int(PlayerSourceFallback.shared.DEFAULT_FURTHER_SOURCES))
        XCTAssertEqual(probe.resolved.count, 4, "the first pick and three further sources")
        XCTAssertEqual(offered, 3, "the picker is not asked once the limit is reached")
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertEqual(recorder.remembered.count, 4)
    }

    func testAWalkWithNoCandidateEndsOnTheNoStreamCard() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return self.notCached
        })
        engine.playForTesting(walkCandidate("aaaa"), nextCandidate: { _, _, _ in nil })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 1)
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(engine.phase, .noStream)
        // The no-stream exit reopened selection: a later pick is taken (it starts the countdown).
        let retry = walkCandidate("cccc", addon: "Retry")
        engine.selectForTesting(retry)
        XCTAssertEqual(engine.sourceNameForTesting, "Retry", "a later press can still pick and play")
        engine.cancel()
    }

    func testRetryShowsTheSearchingCard() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let second = walkCandidate("bbbb", addon: "Second")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            if let engine = probe.engine {
                probe.phases.append(engine.phase)
                probe.sourceNames.append(engine.sourceNameForTesting)
            }
            return probe.resolved.count == 1 ? self.notCached : self.success()
        })
        probe.engine = engine
        engine.playForTesting(walkCandidate("aaaa", addon: "First"), nextCandidate: { _, _, _ in second })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.phases.count, 2)
        XCTAssertEqual(probe.phases.last, NextEpisodeEngine.Phase.searching, "\"Finding next episode…\" while the next source resolves")
        XCTAssertEqual(probe.sourceNames.last, "Second")
        XCTAssertEqual(recorder.played.count, 1)
        XCTAssertEqual(engine.phase, .hidden)
    }

    func testCancelDuringTheResolveEndsTheWalk() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            probe.engine?.cancel()
            return self.notCached
        })
        probe.engine = engine
        engine.forceSearchingForTesting()          // so `cancel()` is not a no-op
        engine.playForTesting(walkCandidate("aaaa"), nextCandidate: { [self] _, _, _ in self.walkCandidate("bbbb") })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 1, "no further source after a cancel")
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(engine.phase, .hidden)
        XCTAssertTrue(recorder.remembered.isEmpty, "a result that lands after the cancel is dropped whole")
    }

    func testAResultForAnotherEpisodeIsDropped() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            probe.engine?.configureForTesting(nextVideo: self.episode(season: 1, episode: 3), trigger: self.trigger())
            return self.success()
        })
        probe.engine = engine
        engine.playForTesting(walkCandidate("aaaa"), nextCandidate: { [self] _, _, _ in self.walkCandidate("bbbb") })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 1)
        XCTAssertTrue(recorder.played.isEmpty, "the episode it resolved for is no longer the next one")
    }

    func testAThrowCountsAsAFailure() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            if probe.resolved.count == 1 { throw NSError(domain: "NextEpisodeEngineTests", code: 1) }
            return self.success()
        })
        engine.playForTesting(walkCandidate("aaaa"), nextCandidate: { [self] _, _, _ in self.walkCandidate("bbbb") })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 2)
        XCTAssertEqual(recorder.played.count, 1)
    }

    func testAFailureWhileOfflineIsNotRemembered() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, network: { false },
                                resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return probe.resolved.count == 1 ? self.notCached : self.success()
        })
        engine.playForTesting(walkCandidate("aaaa"), nextCandidate: { [self] _, _, _ in self.walkCandidate("bbbb") })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(recorder.played.count, 1, "offline still walks on")
        XCTAssertTrue(recorder.remembered.isEmpty, "an offline failure is not the link's fault")
    }

    func testAMissingKeyMovesOnWithoutRememberingTheLink() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let second = walkCandidate("bbbb")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return probe.resolved.count == 1 ? DirectDebridPlayableResult.MissingApiKey.shared as DirectDebridPlayableResult : self.notCached
        })
        engine.playForTesting(first, nextCandidate: { [self] _, tried, _ in
            self.isTried(second, tried) ? nil : second
        })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 2)
        XCTAssertEqual(recorder.remembered, ["\(second.playbackStreamKey)@\(Self.nextTitle)"],
                       "only the not-cached link is remembered, as in the first-play walk")
        XCTAssertEqual(engine.phase, .noStream)
    }

    func testTheWalkHandsThePickerEveryTriedKey() async {
        let recorder = Recorder()
        let first = walkCandidate("aaaa")
        let second = walkCandidate("bbbb")
        var seen: [Set<String>] = []
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] _, _, _ in
            self.notCached
        })
        engine.playForTesting(first, nextCandidate: { _, tried, _ in
            seen.append(tried)
            return seen.count == 1 ? second : nil
        })
        await engine.resolveTaskForTesting?.value

        // Review r1: the keys are shared's and opaque; assert what they mean.
        XCTAssertEqual(seen.count, 2)
        XCTAssertTrue(isTried(first, seen[0]))
        XCTAssertFalse(isTried(second, seen[0]))
        XCTAssertTrue(isTried(first, seen[1]))
        XCTAssertTrue(isTried(second, seen[1]))
    }

    func testAFurtherSourceWithItsOwnLinkPlaysWithoutAResolve() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return self.notCached
        })
        let direct = stream(url: "https://cdn.example.com/s1e2.mkv")
        engine.playForTesting(walkCandidate("aaaa"), nextCandidate: { _, _, _ in direct })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 1)
        XCTAssertEqual(recorder.played.count, 1)
        XCTAssertEqual(recorder.played.first?.url.absoluteString, "https://cdn.example.com/s1e2.mkv")
    }

    func testTheViewersOwnSourcePickStopsTheWalk() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            // The viewer picks a direct source for the current episode while this resolves.
            _ = probe.engine?.playSource(self.stream(url: "https://cdn.example.com/s1e1-other.mkv"))
            return self.success()
        })
        probe.engine = engine
        engine.forceSearchingForTesting()
        engine.playForTesting(walkCandidate("aaaa"), nextCandidate: { [self] _, _, _ in self.walkCandidate("bbbb") })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 1)
        XCTAssertEqual(recorder.played.count, 1, "only the viewer's own pick is handed over")
        XCTAssertEqual(recorder.played.first?.videoId, "tt1:1:1", "the current episode, not the next")
        XCTAssertEqual(engine.phase, .hidden)
    }

    // MARK: - Stage review r5: the walk sees sources that arrive after the first pick

    private func streamsState(_ groups: [[StreamItem]], loading: Bool = false) -> StreamsUiState {
        let built = groups.enumerated().map { index, streams in
            AddonStreamGroup(addonName: "Addon \(index)", addonId: "addon\(index)", streams: streams,
                             isLoading: false, error: nil)
        }
        return StreamsUiState(
            requestToken: "t", groups: built, activeAddonIds: [], installedAddonIds: Set(built.map { $0.addonId }),
            selectedFilter: nil, isAnyLoading: loading, emptyStateReason: nil, autoPlayStream: nil,
            autoPlayCandidates: [], isDirectAutoPlayFlow: false, showDirectAutoPlayOverlay: false,
            overlayMessage: nil
        )
    }

    /// The live pick in first-stream order: the first source not tried yet, over every group.
    private func firstUntried(_ groups: [AddonStreamGroup], _ tried: Set<String>) -> StreamItem? {
        groups.flatMap { $0.streams }.first { !isTried($0, tried) }
    }

    /// Review r1: tried-ness is shared's (keys are opaque to Swift).
    private func isTried(_ stream: StreamItem, _ keys: Set<String>) -> Bool {
        PlayerSourceFallback.shared.isTried(stream: stream, triedKeys: keys)
    }

    /// A search that picked `first` early (its add-on answered first) while others still load.
    /// Returns the search's own watcher callback.
    private func pickEarly(_ engine: NextEpisodeEngine, _ recorder: Recorder,
                           _ first: StreamItem) -> (StreamsUiState) -> Void {
        engine.forceSearchingForTesting()
        let search = recorder.callbacks.last!
        search(streamsState([[first]], loading: true))
        engine.selectForTesting(first)
        return search
    }

    func testTheWalkPicksASourceThatArrivedAfterThePick() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let late = walkCandidate("bbbb", addon: "Late")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return probe.resolved.count == 1 ? self.notCached : self.success()
        })
        let search = pickEarly(engine, recorder, first)
        XCTAssertTrue(engine.pickWatchActiveForTesting, "a debrid pick keeps listening to its request")
        search(streamsState([[first], [late]]))          // the slow add-on answers during the countdown
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.map(\.playbackStreamKey), [first.playbackStreamKey, late.playbackStreamKey])
        XCTAssertEqual(recorder.played.count, 1)
        XCTAssertEqual(recorder.played.first?.listedStream?.playbackStreamKey, late.playbackStreamKey,
                       "the late source plays instead of the no-stream card")
        XCTAssertFalse(engine.pickWatchActiveForTesting, "the watch ends with the walk")
    }

    /// Stage B review finding 1 (replaces "a late emission for an older request is ignored", whose
    /// premise was that the source list takes the shared flow under a pick watch and makes the
    /// pick deaf). The list now waits for the pick watch, so the next episode's late answer is
    /// still heard and offered to the walk.
    func testTheSourceListNoLongerTakesTheFlowUnderAPickWatch() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let late = walkCandidate("bbbb", addon: "Late")
        var seenGroups: [[AddonStreamGroup]] = []
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return self.notCached
        })
        let search = pickEarly(engine, recorder, first)
        let clears = recorder.clears
        engine.loadSources()                               // held: the pick watch still listens
        XCTAssertEqual(recorder.clears, clears, "the shared flow is not cleared")
        let accepted = engine.searchEmissionsAccepted
        search(streamsState([[first], [late]]))
        XCTAssertEqual(engine.searchEmissionsAccepted, accepted + 1, "the pick's watcher still hears its request")
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in
            seenGroups.append(groups)
            return self.firstUntried(groups, tried)
        })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 2, "the late source is offered")
        XCTAssertEqual(seenGroups.first?.count, 2)
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(engine.phase, .noStream)
    }

    func testADirectPickKeepsNoWatch() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.forceSearchingForTesting()
        engine.selectForTesting(stream(url: "https://cdn.example.com/s1e2.mkv"))
        XCTAssertFalse(engine.pickWatchActiveForTesting, "a direct link never walks")
        engine.cancel()
    }

    /// Fires the pick's old watcher callback and checks it no longer reaches the engine.
    private func assertWatchEnded(_ engine: NextEpisodeEngine, _ search: (StreamsUiState) -> Void,
                                  _ message: String, line: UInt = #line) {
        XCTAssertFalse(engine.pickWatchActiveForTesting, message, line: line)
        let accepted = engine.searchEmissionsAccepted
        search(streamsState([[walkCandidate("late1")], [walkCandidate("late2")]]))
        XCTAssertEqual(engine.searchEmissionsAccepted, accepted, message, line: line)
    }

    func testThePickWatchEndsWhenTheWalkPlays() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] _, _, _ in
            self.success()
        })
        let first = walkCandidate("aaaa")
        let search = pickEarly(engine, recorder, first)
        engine.playForTesting(first, nextCandidate: { _, _, _ in nil })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(recorder.played.count, 1)
        assertWatchEnded(engine, search, "success")
    }

    func testThePickWatchEndsWhenTheWalkIsExhausted() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] _, _, _ in
            self.notCached
        })
        let first = walkCandidate("aaaa")
        let search = pickEarly(engine, recorder, first)
        engine.playForTesting(first, nextCandidate: { _, _, _ in nil })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(engine.phase, .noStream)
        assertWatchEnded(engine, search, "exhaustion")
    }

    func testThePickWatchEndsOnCancel() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        let search = pickEarly(engine, recorder, walkCandidate("aaaa"))
        engine.cancel()                                    // Menu / a seek back during the countdown
        assertWatchEnded(engine, search, "cancel")
    }

    func testThePickWatchEndsOnAnEpisodeJump() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        let search = pickEarly(engine, recorder, walkCandidate("aaaa"))
        engine.jumpForTesting(to: episode(season: 1, episode: 3))
        assertWatchEnded(engine, search, "episode jump")
    }

    func testThePickWatchEndsOnStop() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        let search = pickEarly(engine, recorder, walkCandidate("aaaa"))
        engine.stop()
        assertWatchEnded(engine, search, "stop")
    }

    func testThePickWatchEndsOnTheViewersOwnPick() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            _ = probe.engine?.playSource(self.stream(url: "https://cdn.example.com/s1e1-other.mkv"))
            return self.notCached
        })
        probe.engine = engine
        let first = walkCandidate("aaaa")
        let search = pickEarly(engine, recorder, first)
        engine.playForTesting(first, nextCandidate: { [self] _, _, _ in self.walkCandidate("bbbb") })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(probe.resolved.count, 1)
        assertWatchEnded(engine, search, "manual pick")
    }

    // MARK: - W4: the budget from Sources to Try, and the tried set handed to the player

    func testSourcesToTryOneAllowsOneFurtherSourceThenTheNoStreamCard() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        var offered = 0
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return self.notCached
        }, furtherSources: 1)
        engine.playForTesting(walkCandidate("first"), nextCandidate: { [self] _, _, _ in
            offered += 1
            return self.walkCandidate("fresh\(offered)")
        })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 2, "the first pick and one further source")
        XCTAssertEqual(offered, 1)
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(engine.phase, .noStream)
    }

    func testWithTheSwitchOffTheFirstResolveFailureEndsOnTheCard() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        var offered = 0
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return self.notCached
        }, furtherSources: 0)
        engine.playForTesting(walkCandidate("first"), nextCandidate: { [self] _, _, _ in
            offered += 1
            return self.walkCandidate("never")
        })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(probe.resolved.count, 1, "one attempt")
        XCTAssertEqual(offered, 0, "no fallback is even asked for")
        XCTAssertEqual(engine.phase, .noStream)
    }

    func testTheHandOffAfterAWalkCarriesWhatWasTried() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa"), second = walkCandidate("bbbb", addon: "Other")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return probe.resolved.count == 1 ? self.notCached : self.success()
        })
        engine.playForTesting(first, nextCandidate: { _, _, _ in second })
        await engine.resolveTaskForTesting?.value

        let handed = try? XCTUnwrap(recorder.played.first?.sourceFallback)
        XCTAssertEqual(handed?.attempts, 1, "one further source moved to")
        // The keys are shared's and opaque (a failed torrent also leaves a marker): assert meaning.
        XCTAssertEqual(handed?.contains(stream: first), true, "both sources, the one that plays included")
        XCTAssertEqual(handed?.contains(stream: second), true)
        XCTAssertEqual(recorder.played.first?.launchSource, .nextEpisode)
    }

    func testADirectPickCarriesItsOwnKeyAndNoAttempts() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        let direct = stream(url: "https://cdn.example.com/s1e2.mkv")
        engine.playForTesting(direct, nextCandidate: { _, _, _ in nil })

        let handed = try? XCTUnwrap(recorder.played.first?.sourceFallback)
        XCTAssertEqual(handed?.attempts, 0)
        XCTAssertEqual(handed?.keys.count, 1)
        XCTAssertEqual(handed?.contains(stream: direct), true)
    }

    func testTheViewersOwnSourcePickCarriesNoTriedSet() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        _ = engine.playSource(stream(url: "https://cdn.example.com/s1e1-other.mkv"))
        XCTAssertEqual(recorder.played.count, 1)
        XCTAssertEqual(recorder.played.first?.launchSource, .manual)
        XCTAssertNil(recorder.played.first?.sourceFallback, "a manual pick never falls back")
    }

    /// `autoPickScope` is the scope `select` uses (the former inline rules, case by case).
    func testAutoPickScopeMatchesTheUpNextSelectRules() {
        let ranking = StreamAutoPlayPlatform.shared.firstStreamRanking
        // MANUAL + Prefer Same Source (the tvOS default): first stream over every source, list order.
        let manualBinge = NextEpisodeEngine.autoPickScope(
            mode: .manual, source: .installedAddonsOnly, regex: "x", selectedAddons: ["A"], selectedPlugins: ["P"],
            nextEpisodeEnabled: false, nextEpisodeFallbackEnabled: false, preferBingeGroup: true,
            playingBingeGroup: "grp")
        XCTAssertEqual(manualBinge.mode, .firstStream)
        XCTAssertEqual(manualBinge.source, .allSources)
        XCTAssertEqual(manualBinge.regexPattern, "")
        XCTAssertEqual(manualBinge.selectedAddons, [])
        XCTAssertEqual(manualBinge.selectedPlugins, [])
        XCTAssertEqual(manualBinge.ranking, .listOrder)
        XCTAssertEqual(manualBinge.preferredBingeGroup, "grp")
        XCTAssertTrue(manualBinge.preferBingeGroupInSelection)
        XCTAssertTrue(manualBinge.bingeGroupOnly, "binge group only: next-episode toggle off, prefer on, a group")
        // The user's own Auto-Play Best Source: the user scope, ranked by quality.
        let firstStream = NextEpisodeEngine.autoPickScope(
            mode: .firstStream, source: .installedAddonsOnly, regex: "", selectedAddons: ["A"], selectedPlugins: [],
            nextEpisodeEnabled: true, nextEpisodeFallbackEnabled: true, preferBingeGroup: false,
            playingBingeGroup: "grp")
        XCTAssertEqual(firstStream.mode, .firstStream)
        XCTAssertEqual(firstStream.source, .installedAddonsOnly)
        XCTAssertEqual(firstStream.selectedAddons, ["A"])
        XCTAssertEqual(firstStream.ranking, ranking)
        XCTAssertNil(firstStream.preferredBingeGroup)
        XCTAssertFalse(firstStream.bingeGroupOnly)
        // Regex: the user's pattern, list order.
        let regex = NextEpisodeEngine.autoPickScope(
            mode: .regexMatch, source: .allSources, regex: "2160p", selectedAddons: [], selectedPlugins: [],
            nextEpisodeEnabled: false, nextEpisodeFallbackEnabled: true, preferBingeGroup: true,
            playingBingeGroup: nil)
        XCTAssertEqual(regex.mode, .regexMatch)
        XCTAssertEqual(regex.regexPattern, "2160p")
        XCTAssertEqual(regex.ranking, .listOrder)
        XCTAssertFalse(regex.bingeGroupOnly, "not MANUAL: no binge-group-only")
        XCTAssertNil(regex.preferredBingeGroup, "no playing group")
    }

    func testTheTestingContextCarriesAnEmptyTriedSet() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        let ctx = engine.nextContextForTesting(stream: stream(url: "https://cdn.example.com/s1e2.mkv"),
                                               url: URL(string: "https://cdn.example.com/s1e2.mkv")!)
        XCTAssertEqual(ctx?.sourceFallback, PlayerSourceFallbackTried.companion.None)
    }

    // MARK: - W4 review r1: the viewer's own choice is told before anything resolves

    /// A debrid (or YouTube) pick resolves asynchronously: the host hears of it at the pick, with
    /// nothing handed over yet, so its automatic walks are void before the old context is replaced.
    func testASourcePickTellsTheHostBeforeAnythingIsHandedOver() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        _ = engine.playSource(walkCandidate("cccc"))
        XCTAssertEqual(recorder.viewerChoices, 1)
        XCTAssertTrue(recorder.played.isEmpty, "the pick has not replaced the context yet")
        _ = engine.playSource(stream(url: "https://cdn.example.com/s1e1-other.mkv"))
        XCTAssertEqual(recorder.viewerChoices, 2)
        XCTAssertEqual(recorder.played.count, 1)
    }

    func testAnEpisodeJumpTellsTheHost() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.jumpForTesting(to: episode(season: 1, episode: 3))
        XCTAssertEqual(recorder.viewerChoices, 1)
    }

    func testAnAutomaticHandOffIsNotAViewerChoice() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.playForTesting(stream(url: "https://cdn.example.com/s1e2.mkv"), nextCandidate: { _, _, _ in nil })
        XCTAssertEqual(recorder.played.count, 1)
        XCTAssertEqual(recorder.viewerChoices, 0, "the host counts the hand-off itself (onPlayNext)")
    }

    // MARK: - Review r1 (finding 4): the same torrent from another add-on is another source

    /// The Up Next walk records shared's add-on-aware keys: after add-on X's copy fails, the shared
    /// exclusion over the walk's own tried set keeps Y's copy of the same torrent and file and drops
    /// X's other copy; nothing tried is offered again.
    func testTheUpNextWalkKeepsTheSameTorrentFromAnotherAddon() async {
        let hash = "89abcdef0123456789abcdef0123456789abcdef"
        func copy(_ name: String, addon: String, file: Int32) -> StreamItem {
            StreamItem(
                name: name, title: nil, description: nil, url: nil, infoHash: hash, fileIdx: KotlinInt(int: file),
                externalUrl: nil, ytId: nil, sources: [], sourceName: nil, addonName: addon, addonId: "addon:\(addon)",
                addonLogo: nil, streamType: nil,
                behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                                   filename: nil, proxyHeaders: nil, audioDelayMs: nil),
                clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false)
        }
        let x0 = copy("X0", addon: "X", file: 0), x1 = copy("X1", addon: "X", file: 1), y0 = copy("Y0", addon: "Y", file: 0)
        let recorder = Recorder()
        let probe = WalkProbe()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return probe.resolved.count == 1 ? self.notCached : self.success()
        })
        var offered: [[String]] = []
        engine.playForTesting(x0, nextCandidate: { failed, tried, _ in
            let open = [x0, x1, y0].filter {
                !PlayerSourceFallback.shared.isExcluded(stream: $0, triedKeys: tried, failedAddonId: failed.addonId,
                                                        failedInfoHash: failed.p2pInfoHash)
            }
            offered.append(open.map { $0.name ?? "" })
            return open.first
        })
        await engine.resolveTaskForTesting?.value

        XCTAssertEqual(offered, [["Y0"]], "Y's copy of the same file is open, X's other copy and X0 are not")
        XCTAssertEqual(probe.resolved.map { $0.name ?? "" }, ["X0", "Y0"])
        XCTAssertEqual(recorder.played.first?.listedStream?.name, "Y0")
        let handed = recorder.played.first?.sourceFallback
        XCTAssertEqual(handed?.contains(stream: x0), true)
        XCTAssertEqual(handed?.contains(stream: y0), true)
        XCTAssertEqual(handed?.contains(stream: x1), false)
    }

    // MARK: - Review r2: every viewer choice ends exactly once

    /// A Sources pick this device cannot play is abandoned at once, with its own id.
    func testASourcePickThatCannotPlayIsAbandoned() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        XCTAssertFalse(engine.playSource(walkCandidate("cccc")), "no debrid connection in the tests")
        XCTAssertEqual(recorder.choiceIds.count, 1)
        XCTAssertEqual(recorder.abandoned, recorder.choiceIds)
        XCTAssertTrue(recorder.played.isEmpty)
    }

    /// A pick that reaches the screen is never reported abandoned (nor by a later stop).
    func testAPickThatHandsOverIsNotAbandoned() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        XCTAssertTrue(engine.playSource(stream(url: "https://cdn.example.com/s1e1-other.mkv")))
        XCTAssertEqual(recorder.played.count, 1)
        engine.stop()
        XCTAssertTrue(recorder.abandoned.isEmpty)
    }

    /// A jump that is still searching when the player stops is abandoned with it.
    func testAJumpTheViewerLeavesIsAbandoned() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.jumpForTesting(to: episode(season: 1, episode: 3))
        XCTAssertEqual(recorder.choiceIds.count, 1)
        XCTAssertTrue(recorder.abandoned.isEmpty, "still on its way")
        engine.stop()
        XCTAssertEqual(recorder.abandoned, recorder.choiceIds)
        engine.stop()
        XCTAssertEqual(recorder.abandoned.count, 1, "exactly once")
    }

    /// A jump whose search ends with nothing is abandoned (the no-stream card).
    func testAJumpThatFindsNothingIsAbandoned() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] _, _, _ in
            self.notCached
        }, furtherSources: 0)
        engine.jumpForTesting(to: episode(season: 1, episode: 2))
        engine.playForTesting(walkCandidate("aaaa"), nextCandidate: { _, _, _ in nil })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertEqual(recorder.abandoned, recorder.choiceIds)
    }

    /// A newer choice supersedes an open one: only the newer one can end it.
    func testANewerChoiceSupersedesTheOpenOne() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.jumpForTesting(to: episode(season: 1, episode: 3))
        _ = engine.playSource(walkCandidate("cccc"))            // abandoned at once (cannot play)
        XCTAssertEqual(recorder.choiceIds.count, 2)
        XCTAssertEqual(recorder.abandoned, [recorder.choiceIds[1]])
        engine.stop()
        XCTAssertEqual(recorder.abandoned, [recorder.choiceIds[1]], "the superseded jump is not reported")
    }

    /// A seek back cancels Up Next, not a Sources pick that is still resolving.
    func testCancellingUpNextAbandonsOnlyAnUpNextChoice() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        engine.jumpForTesting(to: episode(season: 1, episode: 3))
        engine.cancel()
        XCTAssertEqual(recorder.abandoned, recorder.choiceIds)
    }

    // MARK: - Decision BC: the retry walk waits for an open search, up to its deadline

    /// A pick watched with its search still loading, and a deadline `deadline` seconds away.
    private func pickWhileLoading(_ engine: NextEpisodeEngine, _ recorder: Recorder, _ first: StreamItem,
                                  deadline: TimeInterval) -> (StreamsUiState) -> Void {
        engine.forceSearchingForTesting(deadlineIn: deadline)
        let search = recorder.callbacks.last!
        search(streamsState([[first]], loading: true))
        engine.selectForTesting(first)
        return search
    }

    private func waitFor(_ condition: () -> Bool) async {
        let deadline = Date().addingTimeInterval(3)
        while !condition(), Date() < deadline { try? await Task.sleep(nanoseconds: 10_000_000) }
    }

    /// Device row R25: the first candidate fails fast while an add-on is still answering; the walk
    /// waits, and the source that arrives inside the deadline is tried and plays.
    func testTheWalkWaitsForAnOpenSearchAndTriesALateSource() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let late = walkCandidate("bbbb", addon: "Late")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return probe.resolved.count == 1 ? self.notCached : self.success()
        }, waitPoll: 0.02)
        let search = pickWhileLoading(engine, recorder, first, deadline: 5)
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        await waitFor { probe.resolved.count == 1 }
        try? await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertTrue(recorder.played.isEmpty, "waiting, not ended")
        XCTAssertNotEqual(engine.phase, .noStream)
        search(streamsState([[first], [late]]))               // the slow add-on answers
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(probe.resolved.map(\.playbackStreamKey), [first.playbackStreamKey, late.playbackStreamKey])
        XCTAssertEqual(recorder.played.first?.listedStream?.playbackStreamKey, late.playbackStreamKey)
    }

    /// Nothing arrives: the walk ends on the no-stream card at the deadline, not before.
    func testAWaitWithNothingArrivingEndsAtTheDeadline() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] _, _, _ in
            self.notCached
        }, waitPoll: 0.02)
        let first = walkCandidate("aaaa")
        _ = pickWhileLoading(engine, recorder, first, deadline: 0.4)
        let started = Date()
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertGreaterThanOrEqual(Date().timeIntervalSince(started), 0.3, "it waited for the deadline")
        XCTAssertTrue(recorder.played.isEmpty)
    }

    /// The search had settled: no wait at all.
    func testASettledSearchEndsTheWalkWithoutWaiting() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] _, _, _ in
            self.notCached
        }, waitPoll: 0.02)
        let first = walkCandidate("aaaa")
        let search = pickWhileLoading(engine, recorder, first, deadline: 30)
        search(streamsState([[first]], loading: false))
        let started = Date()
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertLessThan(Date().timeIntervalSince(started), 1, "ended at once")
    }

    /// A viewer action (a source pick) during the wait ends it at once; the late source never plays.
    func testAViewerPickDuringTheWaitEndsIt() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let late = walkCandidate("bbbb", addon: "Late")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return probe.resolved.count == 1 ? self.notCached : self.success()
        }, waitPoll: 0.02)
        let search = pickWhileLoading(engine, recorder, first, deadline: 5)
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        await waitFor { probe.resolved.count == 1 }
        try? await Task.sleep(nanoseconds: 60_000_000)
        _ = engine.playSource(stream(url: "https://cdn.example.com/s1e1-other.mkv"))   // the viewer's own pick
        search(streamsState([[first], [late]]))
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(probe.resolved.count, 1, "the late source is never resolved")
        XCTAssertEqual(recorder.played.count, 1)
        XCTAssertEqual(recorder.played.first?.videoId, "tt1:1:1", "only the viewer's pick (the current episode)")
    }

    /// Sources to Try still caps the walk across the wait: with 1, the one further source is the
    /// late one, and its failure ends the walk with no second wait.
    func testSourcesToTryCapsTheWalkAcrossTheWait() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let late = walkCandidate("bbbb", addon: "Late")
        let later = walkCandidate("cccc", addon: "Later")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return self.notCached
        }, furtherSources: 1, waitPoll: 0.02)
        let search = pickWhileLoading(engine, recorder, first, deadline: 5)
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        await waitFor { probe.resolved.count == 1 }
        try? await Task.sleep(nanoseconds: 60_000_000)
        search(streamsState([[first], [late]], loading: true))
        await waitFor { probe.resolved.count == 2 }
        search(streamsState([[first], [late], [later]], loading: true))
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(probe.resolved.map(\.playbackStreamKey), [first.playbackStreamKey, late.playbackStreamKey])
        XCTAssertEqual(engine.phase, .noStream)
    }

    // MARK: - Stage B review finding 1: the Sources list waits while a pick watch listens

    private func loads(_ recorder: Recorder) -> Int { recorder.log.filter { $0 == "load:tt1:1:1" }.count }

    /// The column opens while the walk waits: its list is held (no clear of the shared flow), so
    /// the late answer still reaches the walk and plays; the hand-off clears the hold, no reload.
    func testTheSourcesPanelWaitsWhileThePickWatchIsActive() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let late = walkCandidate("bbbb", addon: "Late")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return probe.resolved.count == 1 ? self.notCached : self.success()
        }, waitPoll: 0.02)
        let search = pickWhileLoading(engine, recorder, first, deadline: 5)
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        await waitFor { probe.resolved.count == 1 }
        let clearsBefore = recorder.clears
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertEqual(recorder.clears, clearsBefore, "the shared flow is not cleared under the pick watch")
        XCTAssertEqual(loads(recorder), 0)
        search(streamsState([[first], [late]]))
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(recorder.played.first?.listedStream?.playbackStreamKey, late.playbackStreamKey)
        XCTAssertEqual(loads(recorder), 0, "the player is being replaced: no reload")
    }

    /// The walk ends on the card at the deadline with the column up: the held list loads then.
    func testTheSourcesPanelReloadsWhenThePickWatchEnds() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] _, _, _ in
            self.notCached
        }, waitPoll: 0.02)
        let first = walkCandidate("aaaa")
        _ = pickWhileLoading(engine, recorder, first, deadline: 0.3)
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertEqual(loads(recorder), 0, "held")
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertEqual(loads(recorder), 1, "the held list loads once the pick watch ended")
    }

    /// Menu on the card (cancel) during the hold: the list loads; it never stays busy.
    func testCancellingUpNextReleasesTheHeldList() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        _ = pickWhileLoading(engine, recorder, walkCandidate("aaaa"), deadline: 5)
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertEqual(loads(recorder), 0)
        engine.cancel()
        XCTAssertEqual(loads(recorder), 1)
    }

    /// The player's teardown during the hold: nothing loads (the column is gone), and the hold
    /// does not survive: the column opening again loads the list.
    func testTeardownReleasesTheHeldList() {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        _ = pickWhileLoading(engine, recorder, walkCandidate("aaaa"), deadline: 5)
        engine.sourceColumnAppeared()
        engine.loadSources()
        engine.stop()
        XCTAssertEqual(loads(recorder), 0, "no list for a player that is going away")
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertEqual(loads(recorder), 1, "not held any more")
    }

    /// The viewer's own pick while the walk resolves ends the pick watch and releases the list.
    func testAViewerPickReleasesTheHeldList() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            return self.notCached
        }, waitPoll: 0.02)
        _ = pickWhileLoading(engine, recorder, first, deadline: 5)
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        await waitFor { probe.resolved.count == 1 }
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertEqual(loads(recorder), 0)
        _ = engine.playSource(stream(url: "https://cdn.example.com/s1e1-other.mkv"))
        XCTAssertEqual(loads(recorder), 1)
        await engine.resolveTaskForTesting?.value
    }

    // MARK: - Stage B review finding 2: the wait never outlives the deadline

    /// The clock jumps past the deadline mid-wait (a late wake): the wait ends at once.
    func testAWaitThatWakesLateStopsAtTheDeadline() async {
        let recorder = Recorder()
        var offset: TimeInterval = 0
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] _, _, _ in
            self.notCached
        }, waitPoll: 0.05, clock: { ProcessInfo.processInfo.systemUptime + offset })
        let first = walkCandidate("aaaa")
        _ = pickWhileLoading(engine, recorder, first, deadline: 30)
        engine.playForTesting(first, nextCandidate: { [self] _, tried, groups in self.firstUntried(groups, tried) })
        try? await Task.sleep(nanoseconds: 150_000_000)
        XCTAssertNotEqual(engine.phase, .noStream, "waiting")
        let jumped = Date()
        offset = 60
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertLessThan(Date().timeIntervalSince(jumped), 1, "no nominal sleeps past the deadline")
    }

    // MARK: - Stage B review r6: every hold and resolve has a bound

    /// The countdown reaches "Still watching?" with the Sources column open: the pick watch ends
    /// there and the held list loads; the viewer's later Play Next still has the results.
    func testSourcesOpenedAtStillWatchingLoadOnceTheGateIsReached() async {
        let saved = NextEpisodeEngine.consecutiveAutoPlays
        NextEpisodeEngine.consecutiveAutoPlays = NextEpisodeEngine.stillWatchingThreshold - 1
        defer { NextEpisodeEngine.consecutiveAutoPlays = saved }
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        _ = pickWhileLoading(engine, recorder, walkCandidate("aaaa"), deadline: 60)
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertEqual(loads(recorder), 0, "held while the countdown runs")
        let until = Date().addingTimeInterval(7)               // the 3 s countdown, then the gate
        while engine.phase != .stillWatching, Date() < until { try? await Task.sleep(nanoseconds: 50_000_000) }
        await waitFor { self.loads(recorder) == 1 }
        XCTAssertEqual(engine.phase, .stillWatching)
        XCTAssertFalse(engine.pickWatchActiveForTesting, "the pick watch ends at the gate")
        XCTAssertEqual(loads(recorder), 1, "the held list loads at the gate, not when the viewer answers")
        engine.cancel()
    }

    /// The hold never outlives the search deadline, even while the pick watch is still active.
    func testTheListHoldEndsAtTheSearchDeadline() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        _ = pickWhileLoading(engine, recorder, walkCandidate("aaaa"), deadline: 0.3)
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertEqual(loads(recorder), 0)
        await waitFor { self.loads(recorder) == 1 }
        XCTAssertEqual(loads(recorder), 1, "released at the deadline")
        XCTAssertTrue(engine.pickWatchActiveForTesting, "the countdown is still running: the bound did it")
        engine.cancel()
    }

    /// Past the deadline a newly opened list does not wait at all.
    func testAListAskedForPastTheDeadlineLoadsAtOnce() async {
        let recorder = Recorder()
        let engine = makeEngine(trigger: trigger(), recorder: recorder)
        _ = pickWhileLoading(engine, recorder, walkCandidate("aaaa"), deadline: 0.05)
        try? await Task.sleep(nanoseconds: 100_000_000)
        engine.sourceColumnAppeared()
        engine.loadSources()
        XCTAssertEqual(loads(recorder), 1)
        engine.cancel()
    }

    /// The Up Next walk's resolve that never answers moves on at its deadline (not the link's
    /// fault: nothing remembered), as first play's does.
    func testAHangingNextEpisodeResolveMovesOnAtItsDeadline() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let first = walkCandidate("aaaa")
        let second = walkCandidate("bbbb", addon: "Other")
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            if probe.resolved.count == 1 {
                try? await Task.sleep(nanoseconds: 10_000_000_000)   // never in time
                return self.notCached
            }
            return self.success()
        }, resolveDeadline: 0.1)
        engine.playForTesting(first, nextCandidate: { _, _, _ in second })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(recorder.played.first?.listedStream?.playbackStreamKey, second.playbackStreamKey)
        XCTAssertTrue(recorder.remembered.isEmpty, "a timeout is not the link's fault")
    }

    func testAutoResolveDeadlineDropsALateAnswer() async throws {
        let late: Int? = try await AutoResolveDeadline.run(seconds: 0.05) {
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            return 1
        }
        XCTAssertNil(late)
        let fast: Int? = try await AutoResolveDeadline.run(seconds: 2) { 7 }
        XCTAssertEqual(fast, 7)
    }

    func testAutoResolveDeadlinePassesAThrowThrough() async {
        struct Boom: Error {}
        do {
            let _: Int? = try await AutoResolveDeadline.run(seconds: 2) { throw Boom() }
            XCTFail("the throw passes through")
        } catch {
            XCTAssertTrue(error is Boom)
        }
    }

    // MARK: - SourcesListHold (pure)

    func testSourcesListHoldReleasesAtTheDeadline() {
        var hold = SourcesListHold()
        XCTAssertTrue(hold.holds(pickWatchActive: true, now: 100, searchDeadline: 110))
        hold.begin(now: 100, searchDeadline: 110)
        XCTAssertEqual(hold.secondsUntilRelease(now: 104), 6)
        XCTAssertTrue(hold.holds(pickWatchActive: true, now: 109.9, searchDeadline: 110))
        XCTAssertFalse(hold.holds(pickWatchActive: true, now: 110, searchDeadline: 110))
    }

    func testSourcesListHoldReleasesAtTheBoundWithoutADeadline() {
        var hold = SourcesListHold()
        hold.begin(now: 100, searchDeadline: nil)
        XCTAssertEqual(hold.releaseAt, 100 + SourcesListHold.boundSeconds)
        XCTAssertFalse(hold.holds(pickWatchActive: true, now: 100 + SourcesListHold.boundSeconds, searchDeadline: nil))
    }

    func testSourcesListHoldNeverHoldsWithoutAPickWatchOrPastTheDeadline() {
        let hold = SourcesListHold()
        XCTAssertFalse(hold.holds(pickWatchActive: false, now: 100, searchDeadline: 200))
        XCTAssertFalse(hold.holds(pickWatchActive: true, now: 200, searchDeadline: 150), "the deadline already passed")
        var begun = SourcesListHold()
        begun.begin(now: 100, searchDeadline: 110)
        begun.begin(now: 105, searchDeadline: 500)
        XCTAssertEqual(begun.releaseAt, 110, "a second begin keeps the first bound")
        begun.end()
        XCTAssertFalse(begun.isHeld)
    }

    // MARK: - Stage B review r7 finding 1: a timed-out resolve is not a failed torrent

    private func torrentFile(_ name: String, file: Int32) -> StreamItem {
        StreamItem(
            name: name, title: nil, description: nil, url: nil, infoHash: "0123456789abcdef0123456789abcdef01234567",
            fileIdx: KotlinInt(int: file), externalUrl: nil, ytId: nil, sources: [], sourceName: nil,
            addonName: "X", addonId: "addon:x", addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false)
    }

    func testATimedOutResolveKeepsTheOtherFilesOfItsTorrent() async {
        let recorder = Recorder()
        let probe = WalkProbe()
        let x0 = torrentFile("x0", file: 0), x1 = torrentFile("x1", file: 1)
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] stream, _, _ in
            probe.resolved.append(stream)
            if probe.resolved.count == 1 {
                try? await Task.sleep(nanoseconds: 10_000_000_000)   // never in time
                return self.notCached
            }
            return self.success()
        }, resolveDeadline: 0.1)
        engine.playForTesting(x0, nextCandidate: { _, tried, _ in
            [x1].first { !PlayerSourceFallback.shared.isExcluded(stream: $0, triedKeys: tried, failedAddonId: nil, failedInfoHash: nil) }
        })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(recorder.played.first?.listedStream?.name, "x1", "the timed-out file's sibling is still tried")
    }

    /// The narrowing is deliberate: a failure that is not a time-out (here not cached) still rules
    /// the torrent's other files out for the walk.
    func testANonTimeoutResolveFailureStillRulesTheTorrentOut() async {
        let recorder = Recorder()
        let x0 = torrentFile("x0", file: 0), x1 = torrentFile("x1", file: 1)
        let engine = makeEngine(trigger: trigger(), recorder: recorder, resolveDebrid: { [self] _, _, _ in
            self.notCached
        })
        engine.playForTesting(x0, nextCandidate: { _, tried, _ in
            [x1].first { !PlayerSourceFallback.shared.isExcluded(stream: $0, triedKeys: tried, failedAddonId: nil, failedInfoHash: nil) }
        })
        await engine.resolveTaskForTesting?.value
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(engine.phase, .noStream)
    }
}
