import XCTest
import SharedCore
@testable import NuvioTV

/// Scope identity W3a (spec 9.2.6 "Request-scoped check (Swift)", P21g invariant; 9.2.10 and
/// 9.2.11): Up Next's request records (the search, the in-player source list, the FEAT-49
/// preload). Every path is terminal: as today, its existing abandonment with no card
/// (identity changed), or the existing "nothing found"; only while it is the current request.
@MainActor
final class NextEpisodeAutoPlayRequestTests: XCTestCase {

    private final class Recorder {
        var loads: [String] = []
        var clears = 0
        var callbacks: [(StreamsUiState) -> Void] = []
        var played: [PlaybackContext] = []
        var choices: [UUID] = []
        var abandoned: [UUID] = []
        /// Focused check 2, finding 1: how each reported choice ended, in order.
        var ends: [ViewerChoiceEnd] = []
        /// The source list's deadline, released by the test.
        var deadlines: [CheckedContinuation<Void, Never>] = []
    }

    private var owner: AddonRequestTestOwner!
    private var recorder: Recorder!

    override func setUp() async throws {
        owner = AddonRequestTestOwner()
        recorder = Recorder()
    }

    private func makeEngine(controlledDeadline: Bool = false, resolvesThroughDebrid: Bool = false,
                            resolveDebrid: (@MainActor (StreamItem, KotlinInt?, KotlinInt?) async throws -> DirectDebridPlayableResult)? = nil)
        -> NextEpisodeEngine {
        let recorder = recorder!
        var hooks = NextEpisodeEngine.Hooks(loadStreams: { _, videoId, _, _ in recorder.loads.append(videoId) },
                                            networkSatisfied: { true },
                                            clearStreams: { recorder.clears += 1 },
                                            watchStreams: { callback in recorder.callbacks.append(callback); return nil })
        hooks.addonRequest = owner.seams
        if let resolveDebrid { hooks.resolveDebrid = resolveDebrid }
        if resolvesThroughDebrid { hooks.resolvesThroughDebrid = { _ in true } }
        hooks.rememberFailedLink = { _, _, _, _ in }
        hooks.furtherSources = { _ in 3 }
        hooks.prefetchSubtitles = { _, _ in }
        if controlledDeadline {
            hooks.sourceListDeadline = { await withCheckedContinuation { recorder.deadlines.append($0) } }
        }
        let engine = NextEpisodeEngine(context: NextEpisodeRequestFixtures.context(),
                                       onPlayNext: { recorder.played.append($0) }, hooks: hooks,
                                       onViewerChoice: { recorder.choices.append($0) },
                                       onViewerChoiceAbandoned: { id, end in recorder.abandoned.append(id); recorder.ends.append(end) })
        engine.configureForTesting(nextVideo: NextEpisodeRequestFixtures.episode(1, 2),
                                   trigger: NextEpisodeRequestFixtures.trigger)
        if let settings = PlayerSettingsRepository.shared.uiState.value_ as? PlayerSettingsUiState {
            engine.configureSettingsForTesting(settings)
        }
        return engine
    }

    override func tearDown() async throws {
        recorder.deadlines.forEach { $0.resume() }
        recorder.deadlines = []
    }

    private func state(loading: Bool = false, reason: StreamsEmptyStateReason? = nil) -> StreamsUiState {
        StreamsUiState(
            requestToken: "t", groups: [], activeAddonIds: [], installedAddonIds: [], selectedFilter: nil,
            isAnyLoading: loading, emptyStateReason: reason, autoPlayStream: nil, autoPlayCandidates: [],
            isDirectAutoPlayFlow: false, showDirectAutoPlayOverlay: false, overlayMessage: nil)
    }

    private var noAddons: StreamsUiState { state(reason: .noaddonsinstalled) }

    private func settleSearch(_ engine: NextEpisodeEngine, _ result: AddonSettleResult? = nil) async {
        let task = engine.searchRequestTaskForTesting
        if let result { owner.resolve(result) } else { owner.settle() }
        await task?.value
    }

    private func settleList(_ engine: NextEpisodeEngine, _ result: AddonSettleResult? = nil) async {
        let task = engine.sourceListRequestTaskForTesting
        if let result { owner.resolve(result) } else { owner.settle() }
        await task?.value
    }

    /// The latest watcher's callback (the search's or the list's).
    private func emit(_ state: StreamsUiState) { recorder.callbacks.last?(state) }

    private func jump(_ engine: NextEpisodeEngine, episode: Int32 = 2) {
        engine.jumpForTesting(to: NextEpisodeRequestFixtures.episode(1, episode))
    }

    // MARK: - 9.2.11: the requestId check on every terminal callback

    /// The search: a left (Menu / cancel) or superseded (a second jump) search's settle results
    /// (settled, timed out, identity changed), its completion and its deadline report nothing; the
    /// source list: a left list's settle and deadline report nothing. Break: skip the `requestId`
    /// check in `StreamRequestTracker.handle` → the superseded search's late "timed out" ends the
    /// new one on the "no stream" card.
    func testEveryTerminalChecksRequestId() async {
        // (1) Search left while settling, for each settle result.
        for late in [AddonSettleResult.timedOut, .identityChanged, .settled(generation: 1, revision: 0)] {
            owner = AddonRequestTestOwner()
            recorder = Recorder()
            let engine = makeEngine()
            jump(engine)
            XCTAssertEqual(engine.phase, .searching)
            let task = engine.searchRequestTaskForTesting
            await drainMainActor()
            engine.cancel()
            owner.resolve(late)
            await task?.value
            XCTAssertEqual(engine.phase, .hidden, "\(late): a left search showed a card")
            XCTAssertEqual(recorder.loads, [], "\(late): a left search loaded")
            XCTAssertEqual(recorder.abandoned.count, 1, "\(late): abandoned once, by the cancel itself")
            engine.stop()
        }

        // (2) Search superseded while settling (a second jump): the first one's result is dropped.
        owner = AddonRequestTestOwner()
        recorder = Recorder()
        var engine = makeEngine()
        jump(engine, episode: 2)
        let first = engine.searchRequestTaskForTesting
        await drainMainActor()
        jump(engine, episode: 3)
        owner.resolve(.timedOut)
        await first?.value
        XCTAssertEqual(engine.phase, .searching, "the superseded search ended the new one")
        await settleSearch(engine)
        XCTAssertEqual(recorder.loads, ["tt1:1:3"])
        engine.stop()

        // (3) Search left after loading: its late completion (an emission, the hard deadline's
        // "no stream") reports nothing.
        owner = AddonRequestTestOwner()
        recorder = Recorder()
        engine = makeEngine()
        jump(engine)
        await settleSearch(engine)
        let staleCallback = recorder.callbacks.last
        engine.cancel()
        staleCallback?(noAddons)
        XCTAssertEqual(owner.checks.count, 0, "a left search's completion was checked")
        XCTAssertEqual(engine.phase, .hidden)
        engine.stop()

        // (4) Source list left while settling and while loading (its deadline).
        owner = AddonRequestTestOwner()
        recorder = Recorder()
        engine = makeEngine(controlledDeadline: true)
        engine.loadSources()
        var listTask = engine.sourceListRequestTaskForTesting
        await drainMainActor()
        engine.stop()
        owner.resolve(.timedOut)
        await listTask?.value
        XCTAssertTrue(engine.sourcesLoading, "a left list reported \"nothing found\"")
        XCTAssertEqual(recorder.loads, [])

        owner = AddonRequestTestOwner()
        recorder = Recorder()
        engine = makeEngine(controlledDeadline: true)
        engine.loadSources()
        listTask = engine.sourceListRequestTaskForTesting
        owner.settle()
        await listTask?.value
        XCTAssertEqual(recorder.loads, ["tt1:1:1"])
        await drainMainActor()
        engine.stop()
        recorder.deadlines.forEach { $0.resume() }   // the left list's deadline passes
        recorder.deadlines = []
        await drainMainActor()
        XCTAssertEqual(owner.checks.count, 0, "a left list's deadline was checked")
    }

    // MARK: - 9.2.10 "Swift request check"

    /// IdentityChanged (at settle, or from the check): the existing abandonment, no card.
    /// Break (completion reason): return a Boolean (IdentityChanged read as Changed) → the stale
    /// token reloads instead of abandoning.
    func testIdentityChangedAbandonsWithoutACard() async {
        var engine = makeEngine()
        jump(engine)
        await settleSearch(engine, .identityChanged)
        XCTAssertEqual(engine.phase, .hidden, "no card")
        XCTAssertEqual(recorder.abandoned, recorder.choices, "the jump is reported abandoned")
        XCTAssertEqual(recorder.ends, [.withdrawn], "focused check 2 #1: withdrawn, nothing replayed")
        XCTAssertEqual(recorder.loads, [])
        XCTAssertTrue(recorder.played.isEmpty)
        engine.stop()

        owner = AddonRequestTestOwner()
        recorder = Recorder()
        engine = makeEngine()
        jump(engine)
        await settleSearch(engine)
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        emit(noAddons)
        XCTAssertEqual(engine.phase, .hidden, "no \"no stream\" card for a stale token")
        XCTAssertEqual(recorder.abandoned, recorder.choices)
        XCTAssertEqual(recorder.loads, ["tt1:1:2"], "no reload for a stale token")
        XCTAssertEqual(owner.pendingSettles, 0)
        engine.stop()
    }

    /// TimedOut at settle: the existing "nothing found" (the no-stream card; Up Next not armed).
    /// Break: route TimedOut to the silent finish → no "nothing found".
    func testTimedOutIsNothingFound() async {
        let engine = makeEngine()
        jump(engine)
        await settleSearch(engine, .timedOut)
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertEqual(recorder.loads, [])
        XCTAssertTrue(recorder.played.isEmpty)
        engine.stop()
    }

    /// Changed twice: one reload (a fresh read: the flow is cleared first), then "nothing found".
    /// Break: ignore `retried` → a second reload, the card stays on "Finding source…".
    func testChangedTwiceIsNothingFound() async {
        let engine = makeEngine()
        jump(engine)
        await settleSearch(engine)
        owner.generation = 2
        let clearsBefore = recorder.clears
        emit(noAddons)
        XCTAssertEqual(engine.phase, .searching, "the first Changed keeps searching")
        await settleSearch(engine)
        XCTAssertEqual(recorder.loads, ["tt1:1:2", "tt1:1:2"])
        XCTAssertEqual(recorder.clears, clearsBefore + 1, "the reload reads afresh")
        owner.generation = 3
        emit(noAddons)
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertEqual(recorder.loads.count, 2, "one reload in total")
        engine.stop()
    }

    /// A drift between settle and the reads: one reload, then the result at the request's own
    /// generation stands (here a genuinely empty list: the no-stream card, never earlier).
    func testDriftReloadsOnceThenTheResultStands() async {
        let engine = makeEngine()
        jump(engine)
        await settleSearch(engine)
        owner.generation = 2
        emit(noAddons)
        XCTAssertEqual(engine.phase, .searching)
        await settleSearch(engine)
        emit(state(loading: true))
        emit(noAddons)
        XCTAssertEqual(engine.phase, .noStream)
        XCTAssertEqual(owner.checks.map(\.generation), [1, 2])
        engine.stop()
    }

    /// The FEAT-49 preload's read is what a later search for the same episode replays (the
    /// repository's request-key dedupe): the search is checked at the PRELOAD's generation and
    /// revision, so a preload that read the list before a change is reloaded once, afresh.
    func testSearchReplayingAPreloadIsCheckedAtThePreloadsRead() async {
        let engine = makeEngine()
        engine.preloadForTesting()
        let preload = engine.preloadRequestTaskForTesting
        owner.settle()                                     // the preload reads at (1, 0)
        await preload?.value
        XCTAssertEqual(recorder.loads, ["tt1:1:2"])
        owner.generation = 2                               // the list changed since
        engine.onProgress(positionSec: 2399, durationSec: 2400)   // the threshold: the search
        XCTAssertEqual(engine.phase, .searching)
        await settleSearch(engine)                         // settles at (2, 0)
        XCTAssertEqual(recorder.loads.count, 2)
        emit(noAddons)                                     // the replayed preload result
        XCTAssertEqual(owner.checks.map(\.generation), [1], "checked at the preload's read")
        XCTAssertEqual(engine.phase, .searching, "the stale replay never shows \"no stream\"")
        await settleSearch(engine)
        XCTAssertEqual(recorder.loads.count, 3)
        engine.stop()
    }

    /// The in-player source list: a `Changed` at its completion (its deadline here) is one reload;
    /// identity changed ends it silently; timed out is "No alternate sources found yet.".
    func testSourceListOutcomes() async {
        // Changed → one reload, then the result stands.
        var engine = makeEngine(controlledDeadline: true)
        engine.loadSources()
        await settleList(engine)
        owner.generation = 2
        emit(state(loading: true))
        emit(noAddons)                                     // settled: the completion point
        XCTAssertTrue(engine.sourcesLoading, "a Changed keeps the list loading")
        await settleList(engine)
        XCTAssertEqual(recorder.loads, ["tt1:1:1", "tt1:1:1"])
        emit(state(loading: true))
        emit(noAddons)
        XCTAssertFalse(engine.sourcesLoading)
        XCTAssertEqual(owner.checks.map(\.generation), [1, 2])
        engine.stop()

        // TimedOut → "nothing found" (empty, not loading).
        owner = AddonRequestTestOwner()
        recorder = Recorder()
        engine = makeEngine(controlledDeadline: true)
        engine.loadSources()
        await settleList(engine, .timedOut)
        XCTAssertFalse(engine.sourcesLoading)
        XCTAssertTrue(engine.sources.isEmpty)
        XCTAssertEqual(recorder.loads, [])
        engine.stop()

        // IdentityChanged → ends silently.
        owner = AddonRequestTestOwner()
        recorder = Recorder()
        engine = makeEngine(controlledDeadline: true)
        engine.loadSources()
        await settleList(engine, .identityChanged)
        XCTAssertFalse(engine.sourcesLoading)
        XCTAssertEqual(recorder.loads, [])
        engine.stop()
    }

    // MARK: - Review r3 #3/#4: the action point (playSource, the auto-advance)

    private func row(_ name: String) -> StreamItem {
        StreamItem(
            name: name, title: nil, description: "\(name).release", url: "https://cdn.example.com/\(name).mkv",
            infoHash: nil, fileIdx: nil, externalUrl: nil, ytId: nil, sources: [], sourceName: nil,
            addonName: "Add-on", addonId: "addon:x", addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false)
    }

    private func rows(_ names: [String], loading: Bool) -> StreamsUiState {
        StreamsUiState(
            requestToken: "t",
            groups: [AddonStreamGroup(addonName: "Add-on", addonId: "addon:x", streams: names.map(row),
                                      isLoading: loading, error: nil)],
            activeAddonIds: [], installedAddonIds: [], selectedFilter: nil, isAnyLoading: loading,
            emptyStateReason: nil, autoPlayStream: nil, autoPlayCandidates: [], isDirectAutoPlayFlow: false,
            showDirectAutoPlayOverlay: false, overlayMessage: nil)
    }

    /// The in-player source list publishes the rows of add-ons that answered while others still
    /// load. Settled at (1, 0), loading [A].
    private func loadingSourceList() async -> NextEpisodeEngine {
        let engine = makeEngine(controlledDeadline: true)
        engine.loadSources()
        await settleList(engine)
        emit(rows(["A"], loading: true))
        XCTAssertEqual(engine.sources.compactMap { $0.name }, ["A"])
        XCTAssertTrue(engine.sourcesLoading)
        return engine
    }

    /// The normal case: a pick from the partial rows plays (one check, nothing else moves).
    func testSourcePickFromPartialRowsPlays() async {
        let engine = await loadingSourceList()
        XCTAssertTrue(engine.playSource(engine.sources[0]))
        XCTAssertEqual(recorder.played.count, 1)
        XCTAssertEqual(owner.checks.count, 1)
        engine.stop()
    }

    /// A sharing change while the list still loads: the pick is dropped (false: the panel stays),
    /// no viewer choice is reported, the list runs its one reload (empty and loading again).
    /// Break: drop the action point in `playSource` → the old list's row plays.
    func testSourcePickAfterASharingChangeMidLoadReloads() async {
        let engine = await loadingSourceList()
        owner.generation = 2
        XCTAssertFalse(engine.playSource(engine.sources[0]))
        XCTAssertTrue(recorder.played.isEmpty, "the old list's row played")
        XCTAssertTrue(recorder.choices.isEmpty, "a dropped pick is no viewer choice")
        XCTAssertTrue(engine.sources.isEmpty)
        XCTAssertTrue(engine.sourcesLoading)
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 1)
        await settleList(engine)
        XCTAssertEqual(recorder.loads, ["tt1:1:1", "tt1:1:1"], "one reload")
        emit(rows(["B"], loading: true))
        XCTAssertTrue(engine.playSource(engine.sources[0]))
        XCTAssertEqual(recorder.played.count, 1)
        engine.stop()
    }

    /// An identity change while the list loads: the pick is dropped and the list ends silently.
    /// Break: as above → the row plays.
    func testSourcePickAfterAnIdentityChangeIsSilent() async {
        let engine = await loadingSourceList()
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        XCTAssertFalse(engine.playSource(engine.sources[0]))
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertTrue(engine.sources.isEmpty)
        XCTAssertFalse(engine.sourcesLoading)
        XCTAssertEqual(owner.pendingSettles, 0)
        XCTAssertEqual(recorder.loads, ["tt1:1:1"])
        engine.stop()
    }

    /// The search picked a source and counts down (search started at the threshold, so no jump).
    private func countingDown(resolveDebrid: (@MainActor (StreamItem, KotlinInt?, KotlinInt?) async throws -> DirectDebridPlayableResult)? = nil)
        async -> NextEpisodeEngine {
        NextEpisodeEngine.consecutiveAutoPlays = 0
        let engine = makeEngine(resolveDebrid: resolveDebrid)
        engine.onProgress(positionSec: 2399, durationSec: 2400)
        XCTAssertEqual(engine.phase, .searching)
        await settleSearch(engine)
        engine.selectForTesting(row("A"))                  // the search's pick (its completion point)
        await drainMainActor()
        XCTAssertEqual(engine.phase, .counting(3))
        XCTAssertEqual(owner.checks.count, 1, "the completion check")
        return engine
    }

    /// Up Next's auto-advance after a sharing change during the countdown: Play Next does not play
    /// the old list's pick; the search reloads once ("Finding source…"), and its new pick plays at
    /// once (the viewer asked). Break: drop the action point in `play(stream:next:)` → it plays.
    func testAutoAdvanceAfterASharingChangeReloadsTheSearch() async {
        let engine = await countingDown()
        owner.generation = 2
        XCTAssertTrue(engine.playNow())
        XCTAssertTrue(recorder.played.isEmpty, "the old list's pick played")
        XCTAssertEqual(engine.phase, .searching, "back to Finding source…")
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 1)
        await settleSearch(engine)
        XCTAssertEqual(recorder.loads, ["tt1:1:2", "tt1:1:2"], "one reload")
        engine.selectForTesting(row("B"))
        await drainMainActor()
        XCTAssertEqual(recorder.played.count, 1, "the reload's pick plays at once")
        engine.stop()
    }

    // MARK: - Review r4 #2: a change found on a completed source list

    /// A completed list (settled at (1, 0), [A], nothing loading): a press after a sharing change.
    private func completedSourceListPressedAfterAChange() async -> NextEpisodeEngine {
        let engine = makeEngine(controlledDeadline: true)
        engine.loadSources()
        await settleList(engine)
        emit(rows(["A"], loading: false))                  // the completion point: the list stands
        XCTAssertFalse(engine.sourcesLoading)
        owner.generation = 2
        XCTAssertFalse(engine.playSource(engine.sources[0]))
        return engine
    }

    /// The retry reads as loading at once (the panel's loading line, never "no alternate sources"),
    /// and the reload's deadline can finish it. Break: drop `sourcesLoading = true` in
    /// `beginSourceListRetry` → not loading, and the deadline cannot end it.
    func testAChangeAfterTheListCompletedRetriesAsLoading() async {
        let engine = await completedSourceListPressedAfterAChange()
        XCTAssertTrue(engine.sources.isEmpty)
        XCTAssertTrue(engine.sourcesLoading, "the retry reads as loading")
        await drainMainActor()
        await settleList(engine)
        XCTAssertEqual(recorder.loads, ["tt1:1:1", "tt1:1:1"], "the one reload")
        emit(rows(["B"], loading: true))
        XCTAssertTrue(engine.sourcesLoading)
        recorder.deadlines.last?.resume()                  // the reload's deadline passes
        recorder.deadlines.removeLast()
        await drainMainActor()
        XCTAssertFalse(engine.sourcesLoading, "the deadline ends the retry")
        XCTAssertEqual(engine.sources.compactMap { $0.name }, ["B"])
        engine.stop()
    }

    /// A progress tick inside the preload window while the retry waits for its settle: the preload
    /// does not take the flow (the list is loading), so the retry is not cancelled. Break: as above
    /// → the preload starts (a second settle wait) and releases the list, whose retry never loads.
    func testAPreloadTickDoesNotCancelTheRetry() async {
        let engine = await completedSourceListPressedAfterAChange()
        engine.onProgress(positionSec: 2350, durationSec: 2400)   // the 30 s preload lead, before the threshold
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 1, "only the retry waits; no preload started")
        await settleList(engine)
        XCTAssertEqual(recorder.loads, ["tt1:1:1", "tt1:1:1"], "the retry loads")
        engine.stop()
    }

    /// The retry's result is empty: loading ends with no rows and the list is not latched, so the
    /// next bar raise tries again. Break: as above → the retry never read as loading.
    func testAnEmptyRetryResultEndsAndIsNotLatched() async {
        let engine = await completedSourceListPressedAfterAChange()
        XCTAssertTrue(engine.sourcesLoading)
        await drainMainActor()
        await settleList(engine)
        emit(state(loading: true))
        emit(state())                                      // the reload answered with nothing
        XCTAssertFalse(engine.sourcesLoading)
        XCTAssertTrue(engine.sources.isEmpty)
        engine.transportBarSourcesShown()
        XCTAssertTrue(engine.sourcesLoading, "an empty list is not latched: the next raise loads it")
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 1, "a fresh request for the list")
        engine.stop()
    }

    // MARK: - Review r4 #3: a dropped advance is not an unattended play

    /// One episode already auto-played; the add-on list changes during the next countdown: the
    /// dropped advance does not count, so the retry's countdown plays (no early "Still Watching")
    /// and only that play counts. Break: increment before the action point → the retry shows
    /// "Still Watching".
    func testAChangedListRetryAfterOneAutoPlayIsNotCountedTwice() async throws {
        let engine = await countingDown()
        NextEpisodeEngine.consecutiveAutoPlays = 1         // one real auto-play before this one
        owner.generation = 2
        try await Task.sleep(nanoseconds: 3_400_000_000)   // the countdown runs out untouched
        XCTAssertTrue(recorder.played.isEmpty, "the old list's pick played")
        XCTAssertEqual(engine.phase, .searching)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 1, "the dropped advance is not counted")
        await settleSearch(engine)
        engine.selectForTesting(row("B"))
        try await Task.sleep(nanoseconds: 3_400_000_000)
        XCTAssertNotEqual(engine.phase, .stillWatching)
        XCTAssertEqual(recorder.played.count, 1, "the retry's pick plays after its countdown")
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2)
        NextEpisodeEngine.consecutiveAutoPlays = 0
        engine.stop()
    }

    /// The same after an identity change: its existing abandonment, no card, nothing plays.
    /// Break: as above → it plays.
    func testAutoAdvanceAfterAnIdentityChangeIsSilent() async {
        let engine = await countingDown()
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        XCTAssertTrue(engine.playNow())
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(engine.phase, .hidden)
        XCTAssertEqual(recorder.abandoned, recorder.choices, "the Play Next choice is reported abandoned")
        XCTAssertEqual(recorder.ends, [.withdrawn], "focused check 2 #1: withdrawn, nothing replayed")
        XCTAssertEqual(owner.pendingSettles, 0)
        engine.stop()
    }

    // MARK: - Review r6 #1/#4: the auto-advance's resolve

    /// A debrid source (no link of its own: it resolves).
    private func debridRow(_ hash: String) -> StreamItem {
        StreamItem(
            name: hash, title: nil, description: nil, url: nil, infoHash: hash, fileIdx: nil,
            externalUrl: nil, ytId: nil, sources: [], sourceName: nil, addonName: "Add-on", addonId: "addon:x",
            addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false)
    }

    /// The advance passed its action point; the sharing setting changes while its source resolves:
    /// the resolved link never plays and the search runs its one reload ("Finding source…").
    /// Break: drop `acceptResolved` in the walk (hand off on the generation check alone) → it plays.
    func testAResolvedAdvanceAfterASharingChangeReloadsTheSearch() async {
        let engine = await countingDown(resolveDebrid: { [self] _, _, _ in
            self.owner.generation = 2                       // the list changes while it resolves
            return DirectDebridPlayableResult.Success(stream: self.row("R"))
        })
        engine.playForTesting(debridRow("aaaa"), nextCandidate: { _, _, _ in nil })
        await engine.resolveTaskForTesting?.value
        XCTAssertTrue(recorder.played.isEmpty, "the old list's resolved link played")
        XCTAssertEqual(engine.phase, .searching, "back to Finding source…")
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 1, "the search's one reload")
        engine.stop()
    }

    /// The same with an identity change: nothing plays, the search ends silently (no card, no
    /// reload). Break: as above → it plays.
    func testAResolvedAdvanceAfterAnIdentityChangeIsSilent() async {
        let engine = await countingDown(resolveDebrid: { [self] _, _, _ in
            self.owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
            return DirectDebridPlayableResult.Success(stream: self.row("R"))
        })
        engine.playForTesting(debridRow("aaaa"), nextCandidate: { _, _, _ in nil })
        await engine.resolveTaskForTesting?.value
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(engine.phase, .hidden)
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 0)
        engine.stop()
    }

    /// Review r6 #4: an unattended advance whose first source fails to resolve while the list
    /// changes: the further source's check drops the walk and the search reloads; the episode never
    /// played, so the run of unattended plays does not count it. Break: increment
    /// `consecutiveAutoPlays` before the walk (at the first check) → 1.
    func testAnUnattendedAdvanceDroppedBeforeItHandsOffIsNotCounted() async {
        let engine = await countingDown(resolveDebrid: { [self] _, _, _ in
            self.owner.generation = 2
            return DirectDebridPlayableResult.NotCached.shared
        })
        engine.playForTesting(debridRow("aaaa"), unattended: true, nextCandidate: { [self] _, _, _ in self.debridRow("bbbb") })
        await engine.resolveTaskForTesting?.value
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 0, "an advance that never handed off is not counted")
        XCTAssertEqual(engine.phase, .searching)
        engine.stop()
    }

    /// The normal case: an unattended advance that resolves hands off and counts once.
    func testAnUnattendedAdvanceCountsWhenItHandsOff() async {
        let engine = await countingDown(resolveDebrid: { [self] _, _, _ in
            DirectDebridPlayableResult.Success(stream: self.row("R"))
        })
        engine.playForTesting(debridRow("aaaa"), unattended: true, nextCandidate: { _, _, _ in nil })
        await engine.resolveTaskForTesting?.value
        XCTAssertEqual(recorder.played.count, 1)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 1)
        NextEpisodeEngine.consecutiveAutoPlays = 0
        engine.stop()
    }

    // MARK: - Focused check 2, finding 1: how a dropped source switch ends the viewer's choice

    /// The in-player source list loading [A] at (1, 0), on an engine whose debrid resolves are the
    /// test's (`resolve`).
    private func sourceListWithDebrid(_ resolve: @escaping @MainActor (StreamItem, KotlinInt?, KotlinInt?) async throws -> DirectDebridPlayableResult)
        async -> NextEpisodeEngine {
        let engine = makeEngine(controlledDeadline: true, resolvesThroughDebrid: true, resolveDebrid: resolve)
        engine.loadSources()
        await settleList(engine)
        emit(rows(["A"], loading: true))
        XCTAssertTrue(engine.sourcesLoading)
        return engine
    }

    /// A Sources pick resolves while the identity changes: nothing plays, and the choice ends
    /// WITHDRAWN (the host replays nothing it held for it: no alert, no episode walk under the new
    /// identity). Break: report `.abandoned` from the source switch's dropped branch (as before
    /// the fix) → ends == [.abandoned].
    func testASourceSwitchDroppedByAnIdentityChangeIsWithdrawn() async {
        let engine = await sourceListWithDebrid { [self] _, _, _ in
            self.owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
            return DirectDebridPlayableResult.Success(stream: self.row("R"))
        }
        XCTAssertTrue(engine.playSource(debridRow("aaaa")))
        XCTAssertEqual(recorder.choices.count, 1)
        await engine.sourceSwitchDebridTaskForTesting?.value
        XCTAssertTrue(recorder.played.isEmpty, "the resolved link played under the new identity")
        XCTAssertEqual(recorder.abandoned, recorder.choices, "the choice still ends (the host's pending clears)")
        XCTAssertEqual(recorder.ends, [.withdrawn])
        engine.stop()
    }

    /// The same with a list change: today's abandonment stands (the held failure is routed again).
    /// Break: report `.withdrawn` for every drop → ends == [.withdrawn].
    func testASourceSwitchDroppedByAListChangeIsAbandoned() async {
        let engine = await sourceListWithDebrid { [self] _, _, _ in
            self.owner.generation = 2
            return DirectDebridPlayableResult.Success(stream: self.row("R"))
        }
        XCTAssertTrue(engine.playSource(debridRow("aaaa")))
        await engine.sourceSwitchDebridTaskForTesting?.value
        XCTAssertTrue(recorder.played.isEmpty)
        XCTAssertEqual(recorder.abandoned, recorder.choices)
        XCTAssertEqual(recorder.ends, [.abandoned])
        engine.stop()
    }

    /// The normal case: the switch resolves and plays; the choice is never reported ended.
    func testASourceSwitchThatStandsPlays() async {
        let engine = await sourceListWithDebrid { [self] _, _, _ in
            DirectDebridPlayableResult.Success(stream: self.row("R"))
        }
        XCTAssertTrue(engine.playSource(debridRow("aaaa")))
        await engine.sourceSwitchDebridTaskForTesting?.value
        XCTAssertEqual(recorder.played.count, 1)
        XCTAssertTrue(recorder.abandoned.isEmpty)
        engine.stop()
    }
}
