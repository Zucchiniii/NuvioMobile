import XCTest
import SharedCore
@testable import NuvioTV

/// Scope identity W3a (spec 9.2.6 "Request-scoped check (Swift)", P21g invariant; 9.2.10 rows
/// "Swift request check" and "Completion reason and revision"; 9.2.11): the stream picker's
/// request record. Every path is terminal (loads, finishes silently, or `StreamFetchFailed`),
/// decided only from owner state at the request's own generation and revision, only while it is
/// the current request, and never a false "No addons installed.".
@MainActor
final class StreamsViewModelRequestTests: XCTestCase {

    private static let token = "series::tt1:1:2::1::2::true"
    private static let noAddons = "No addons installed."
    private static let fetchFailed = "Stream lookup failed."

    private var owner: AddonRequestTestOwner!
    /// Every load the view model issued: true = the repository's `reload`.
    private var loads: [Bool] = []

    override func setUp() async throws {
        owner = AddonRequestTestOwner()
        loads = []
    }

    private func makeViewModel() -> StreamsViewModel {
        let vm = StreamsViewModel(type: "series", videoId: "tt1:1:2", season: 1, episode: 2)
        vm.listOpensWith = { .fullList }
        vm.autoPlayCachedOnly = { false }
        vm.requestSeams = owner.seams
        vm.loadSeams = StreamsViewModel.StreamLoadSeams(
            load: { reload, _, _, _, _, _, _ in self.loads.append(reload) },
            currentState: { nil },
            requestToken: { _, _, _, _, _ in Self.token }
        )
        return vm
    }

    private let hints = StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                            filename: nil, proxyHeaders: nil, audioDelayMs: nil)

    private func stream(_ name: String) -> StreamItem {
        StreamItem(
            name: name, title: nil, description: "\(name).release", url: "https://cdn.example.com/\(name).mkv",
            infoHash: nil, fileIdx: nil, externalUrl: nil, ytId: nil, sources: [], sourceName: nil,
            addonName: "Add-on", addonId: "addon:a", addonLogo: nil, streamType: nil, behaviorHints: hints,
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false
        )
    }

    private func state(token: String? = StreamsViewModelRequestTests.token, streams: [String] = [],
                       loading: Bool = false, reason: StreamsEmptyStateReason? = nil,
                       auto: String? = nil, candidates: [String]? = nil) -> StreamsUiState {
        let groups = streams.isEmpty ? [] : [AddonStreamGroup(addonName: "Add-on", addonId: "addon:a",
                                                               streams: streams.map(stream), isLoading: loading,
                                                               error: nil)]
        return StreamsUiState(
            requestToken: token, groups: groups, activeAddonIds: [], installedAddonIds: [],
            selectedFilter: nil, isAnyLoading: loading, emptyStateReason: reason,
            autoPlayStream: auto.map(stream),
            autoPlayCandidates: (candidates ?? auto.map { [$0] } ?? []).map(stream),
            isDirectAutoPlayFlow: auto != nil, showDirectAutoPlayOverlay: false, overlayMessage: nil)
    }

    private var noAddonsState: StreamsUiState { state(reason: .noaddonsinstalled) }

    /// Resolves the current request's settle wait and waits for the view model to handle it.
    private func settle(_ vm: StreamsViewModel, _ result: AddonSettleResult? = nil) async {
        let task = vm.requestTaskForTesting
        if let result { owner.resolve(result) } else { owner.settle() }
        await task?.value
    }

    private func assertNeverNoAddons(_ vm: StreamsViewModel, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertNotEqual(vm.emptyReason, Self.noAddons, "a false \"no add-ons\"", file: file, line: line)
    }

    private func streamNames(_ vm: StreamsViewModel) -> [String] {
        vm.groups.flatMap(\.streams).compactMap { $0.name }
    }

    // MARK: - 9.2.11: the requestId check on every terminal callback

    /// Every callback that can end a request (settle: settled, timed out, identity changed,
    /// cancelled; the completion emission; the check) does nothing once the request was left or
    /// superseded. Break: skip the `requestId` check in `StreamRequestTracker.handle` → the
    /// superseded request's late settle ends the new one (the screen shows the old outcome).
    func testEveryTerminalChecksRequestId() async {
        // (1) Superseded while settling, for each settle result.
        for late in [AddonSettleResult.timedOut, .identityChanged, .settled(generation: 1, revision: 0), .cancelled] {
            owner = AddonRequestTestOwner()
            loads = []
            let vm = makeViewModel()
            vm.beginRequestForTesting()
            let first = vm.requestTaskForTesting
            await drainMainActor()
            vm.reload()                                   // the refresh chip: a new request
            owner.resolve(late)                           // the first request's wait ends late
            await first?.value
            XCTAssertTrue(vm.isLoading, "\(late): the new request is still settling")
            XCTAssertNil(vm.emptyReason, "\(late): the superseded request reported something")
            XCTAssertEqual(loads, [], "\(late): the superseded request loaded")
            await settle(vm)
            XCTAssertEqual(loads, [true], "\(late): only the new request loads (as a reload)")
            vm.receive(state(streams: ["A"]))
            XCTAssertEqual(owner.checks.count, 1)
            XCTAssertEqual(streamNames(vm), ["A"])
        }

        // (2) Left while settling: the late result reports nothing.
        owner = AddonRequestTestOwner()
        loads = []
        var vm = makeViewModel()
        vm.beginRequestForTesting()
        var task = vm.requestTaskForTesting
        await drainMainActor()
        vm.endRequestForTesting()
        owner.resolve(.timedOut)
        await task?.value
        XCTAssertNil(vm.emptyReason, "a left screen shows StreamFetchFailed")
        XCTAssertEqual(loads, [])
        XCTAssertEqual(owner.checks.count, 0)

        // (3) Superseded while loading: the old request's completion emission is not this one's.
        owner = AddonRequestTestOwner()
        loads = []
        vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        XCTAssertEqual(loads, [false])
        vm.reload()
        vm.receive(noAddonsState)                         // the first request's completion
        XCTAssertEqual(owner.checks.count, 0, "a superseded request's completion was checked")
        assertNeverNoAddons(vm)
        XCTAssertTrue(vm.isLoading)

        // (4) Superseded while re-settling after a Changed: its re-settle reports nothing.
        owner = AddonRequestTestOwner()
        loads = []
        vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        owner.generation = 2
        vm.receive(noAddonsState)                         // Changed → re-settle
        task = vm.requestTaskForTesting
        await drainMainActor()
        vm.reload()
        owner.resolve(.timedOut)                          // the first request's re-settle
        await task?.value
        XCTAssertNil(vm.emptyReason)
        XCTAssertEqual(loads, [false])
        await settle(vm)
        XCTAssertEqual(loads, [false, true])
    }

    // MARK: - 9.2.11: reset and re-settle across both stream reads

    /// A reset between the stamp read and the target read: the load read a list that is gone
    /// (here the target read saw none), the check is Changed, the picker keeps loading, re-settles
    /// and reloads exactly once; the reload's result stands. Break: never retry on Changed (treat it
    /// as the failure at once) → no reload, StreamFetchFailed.
    func testResetBetweenReadsReloadsOnce() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)                                  // (1, 0)
        XCTAssertEqual(loads, [false])
        owner.generation = 2                              // reset + re-bootstrap between the reads
        vm.receive(noAddonsState)                         // the target read found nothing
        XCTAssertEqual(owner.checks.map(\.generation), [1])
        XCTAssertTrue(vm.isLoading, "a pending check keeps the loading state")
        assertNeverNoAddons(vm)
        await settle(vm)                                  // (2, 0)
        XCTAssertEqual(loads, [false, true], "exactly one reload")
        vm.receive(state(streams: ["A", "B"], loading: true))
        vm.receive(state(streams: ["A", "B"]))
        XCTAssertEqual(owner.checks.map(\.generation), [1, 2])
        XCTAssertEqual(streamNames(vm), ["A", "B"])
        XCTAssertFalse(vm.isLoading)
        XCTAssertNil(vm.emptyReason)
    }

    // MARK: - 9.2.10 "Swift request check"

    /// IdentityChanged at settle, and from the check: loading cleared, nothing reported.
    /// Break (completion reason): return a Boolean (IdentityChanged read as Changed) → the stale
    /// token reloads instead of finishing.
    func testIdentityChangedFinishesSilently() async {
        var vm = makeViewModel()
        vm.beginRequestForTesting()
        XCTAssertTrue(vm.isLoading)
        await settle(vm, .identityChanged)
        XCTAssertFalse(vm.isLoading)
        XCTAssertNil(vm.emptyReason)
        XCTAssertEqual(loads, [])

        owner = AddonRequestTestOwner()
        loads = []
        vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)   // a profile switch began
        vm.receive(noAddonsState)
        XCTAssertFalse(vm.isLoading)
        XCTAssertNil(vm.emptyReason, "identity changed: silent")
        XCTAssertEqual(vm.groups, [])
        XCTAssertEqual(loads, [false], "no reload for a stale token")
        XCTAssertEqual(owner.pendingSettles, 0)
    }

    /// TimedOut at settle: the existing retryable `StreamFetchFailed`, never `NoAddonsInstalled`
    /// (even with a "no add-ons" emission on the flow). Break: route TimedOut to the silent finish →
    /// no failure copy.
    func testTimedOutIsStreamFetchFailed() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        vm.receive(noAddonsState)                         // whatever the flow says meanwhile
        assertNeverNoAddons(vm)
        await settle(vm, .timedOut)
        XCTAssertEqual(vm.emptyReason, Self.fetchFailed)
        XCTAssertFalse(vm.isLoading)
        XCTAssertEqual(loads, [])
        // The refresh chip retries with a fresh request.
        vm.reload()
        XCTAssertTrue(vm.isLoading)
        XCTAssertNil(vm.emptyReason)
        await settle(vm)
        XCTAssertEqual(loads, [true])
    }

    /// Changed twice: one reload, then `StreamFetchFailed`. Break: ignore `retried` → a second reload.
    func testChangedTwiceIsStreamFetchFailed() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        owner.generation = 2
        vm.receive(noAddonsState)
        await settle(vm)
        owner.generation = 3
        vm.receive(noAddonsState)
        XCTAssertEqual(vm.emptyReason, Self.fetchFailed)
        XCTAssertFalse(vm.isLoading)
        XCTAssertEqual(loads, [false, true], "one reload in total")
        XCTAssertEqual(owner.pendingSettles, 0)
    }

    /// Overlapping requests: Up Next's FEAT-49 preload read the list before it was ready; the
    /// picker's own request read it ready. The picker's check is about owner state at ITS
    /// generation, so its result stands, with no reload; another request's emission (here a
    /// "no add-ons" state under another token) is never this request's completion. Break
    /// (attribute by a shared emission): drop the token match in `StreamsViewModel.isCompletion` →
    /// the picker completes on the other request's emission and shows its "no add-ons".
    func testOverlappingPickerAndPreloadThePickersResultStands() async {
        // The preload settles at (1, 0) and loads; the owner then moves to (2, 0).
        var engineLoads = 0
        var hooks = NextEpisodeEngine.Hooks(loadStreams: { _, _, _, _ in engineLoads += 1 },
                                            clearStreams: {}, watchStreams: { _ in nil })
        hooks.addonRequest = owner.seams
        hooks.prefetchSubtitles = { _, _ in }
        let engine = NextEpisodeEngine(context: NextEpisodeRequestFixtures.context(), onPlayNext: { _ in },
                                       hooks: hooks)
        engine.configureForTesting(nextVideo: NextEpisodeRequestFixtures.episode(1, 2),
                                   trigger: NextEpisodeRequestFixtures.trigger)
        engine.preloadForTesting()
        let preload = engine.preloadRequestTaskForTesting
        owner.settle()
        await preload?.value
        XCTAssertEqual(engineLoads, 1)
        owner.generation = 2

        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)                                  // (2, 0)
        vm.receive(state(token: "series::tt1:1:2::1::2::false", reason: .noaddonsinstalled))
        XCTAssertEqual(owner.checks.count, 0, "another request's emission was taken as this one's")
        assertNeverNoAddons(vm)
        XCTAssertTrue(vm.isLoading)
        vm.receive(state(streams: ["A"]))
        XCTAssertEqual(owner.checks.map(\.generation), [2])
        XCTAssertEqual(streamNames(vm), ["A"])
        XCTAssertEqual(loads, [false], "the picker never reloads for the preload's read")
        engine.stop()
    }

    /// A superseded request (the refresh chip pressed while the first was loading) reports nothing:
    /// its completion and its settle results are dropped; only the new request's outcome shows.
    func testSupersededRequestReportsNothing() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        vm.receive(state(streams: ["A"], loading: true))
        vm.reload()
        let second = vm.requestTaskForTesting
        vm.receive(state(streams: ["A"]))                 // the first request finishing
        XCTAssertEqual(owner.checks.count, 0)
        owner.resolve(.timedOut)
        await second?.value
        XCTAssertEqual(vm.emptyReason, Self.fetchFailed, "the new request's own outcome")
        XCTAssertEqual(loads, [false])
    }

    /// A drift between settle and each of the two reads (the stamp read, the target read) is one
    /// reload: a result read at a moved generation never stands, whatever it looks like.
    func testDriftBetweenSettleAndEachReadReloadsOnce() async {
        for targetRead in [false, true] {
            owner = AddonRequestTestOwner()
            loads = []
            let vm = makeViewModel()
            vm.beginRequestForTesting()
            await settle(vm)
            owner.generation = 2
            // The stamp read drifted: the result looks fine but came from the old list. The target
            // read drifted: it found nothing.
            vm.receive(targetRead ? noAddonsState : state(streams: ["Old"]))
            XCTAssertTrue(vm.isLoading, "targetRead=\(targetRead)")
            assertNeverNoAddons(vm)
            await settle(vm)
            vm.receive(state(streams: ["New"]))
            XCTAssertEqual(loads, [false, true], "targetRead=\(targetRead)")
            XCTAssertEqual(streamNames(vm), ["New"], "targetRead=\(targetRead)")
        }
    }

    // MARK: - 9.2.10 "Completion reason and revision"

    /// The token goes stale at the completion check (silent, not a reload), and again after the
    /// retry (silent). Break: return a Boolean → the stale token reloads instead of finishing.
    func testStaleTokenAtTheCheckIsSilentBeforeAndAfterTheRetry() async {
        // At the first check.
        var vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        vm.receive(state(streams: ["A"]))
        XCTAssertNil(vm.emptyReason)
        XCTAssertFalse(vm.isLoading)
        XCTAssertEqual(vm.groups, [])
        XCTAssertEqual(loads, [false])

        // After the retry.
        owner = AddonRequestTestOwner()
        loads = []
        vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        owner.generation = 2
        vm.receive(noAddonsState)
        await settle(vm)
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        vm.receive(state(streams: ["A"]))
        XCTAssertNil(vm.emptyReason, "silent after the retry, not StreamFetchFailed")
        XCTAssertFalse(vm.isLoading)
        XCTAssertEqual(loads, [false, true])
        XCTAssertEqual(owner.pendingSettles, 0)
        // The settle and the check always carry the token captured when the request started.
        XCTAssertTrue(owner.checks.allSatisfy { AddonRequestTestOwner.same($0.token, AddonRequestTestOwner.token(epoch: 1)) })
        XCTAssertTrue(owner.settleTokens.allSatisfy { AddonRequestTestOwner.same($0, AddonRequestTestOwner.token(epoch: 1)) })
    }

    /// An edit between the stamp read and the target read, and one after the target read before
    /// completion: the revision moved, `Changed` → one reload; a second edit → `StreamFetchFailed`.
    /// Break: check the generation only (in the owner double: `compareRevision = false`) → the
    /// edited-list result stands.
    func testEditBetweenAndAfterTheReadsReloadsOnceThenFails() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)                                  // (1, 0)
        owner.revision = 1                                // an edit between the two reads
        vm.receive(state(streams: ["Edited"]))
        XCTAssertTrue(vm.isLoading, "the edited-list result does not stand")
        XCTAssertEqual(vm.groups.flatMap(\.streams).count, 1, "rows kept on screen while it reloads")
        await settle(vm)                                  // (1, 1)
        XCTAssertEqual(loads, [false, true])
        owner.revision = 2                                // an edit after the target read
        vm.receive(state(streams: ["Edited again"]))
        XCTAssertEqual(vm.emptyReason, Self.fetchFailed)
        XCTAssertEqual(loads, [false, true])
    }

    /// While a check is pending (the first settle, the re-settle) the picker shows its loading
    /// state instead of a "no add-ons" emission for this request; its terminal outcome replaces it.
    func testPendingCheckShowsLoadingNotNoAddons() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        XCTAssertTrue(vm.isLoading)
        vm.receive(noAddonsState)
        XCTAssertTrue(vm.isLoading)
        assertNeverNoAddons(vm)
        await settle(vm)
        owner.generation = 2
        vm.receive(noAddonsState)
        XCTAssertTrue(vm.isLoading)
        assertNeverNoAddons(vm)
        await settle(vm)
        // A genuinely empty list at the request's own generation: "no add-ons" is the truth now.
        vm.receive(noAddonsState)
        XCTAssertEqual(vm.emptyReason, Self.noAddons)
        XCTAssertFalse(vm.isLoading)
    }

    // MARK: - Review r1 #3 / r3: every press goes through the action point

    private func firstKey(_ vm: StreamsViewModel) -> String? { vm.groups.first?.rowKeys.first }

    /// A press during the re-settle after a Changed check: the rejected rows stay on screen (with the
    /// loading state) but a press does nothing; the reload's own rows act, each press checked. Break:
    /// drop the action point in `selectableStream(forRowKey:)` → the rejected row is returned (played).
    func testSelectionDuringReSettleDoesNothing() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        owner.generation = 2
        vm.receive(state(streams: ["A"]))                 // completion → Changed → re-settle
        XCTAssertEqual(streamNames(vm), ["A"], "the rejected rows stay visible")
        XCTAssertTrue(vm.isLoading)
        let rejected = try? XCTUnwrap(firstKey(vm))
        XCTAssertNil(vm.selectableStream(forRowKey: rejected ?? ""), "a press on a rejected row does nothing")
        await settle(vm)                                  // (2, 0): the one reload is issued
        XCTAssertNil(vm.selectableStream(forRowKey: rejected ?? ""), "still the rejected emission")
        XCTAssertEqual(owner.checks.count, 1, "a press on rows that are not its own asks nothing")
        vm.receive(state(streams: ["B"], loading: true))  // the reload's own first emission
        XCTAssertEqual(vm.selectableStream(forRowKey: firstKey(vm) ?? "")?.name, "B", "its own rows act while loading")
        XCTAssertEqual(owner.checks.count, 2, "the press was checked")
        vm.receive(state(streams: ["B"]))
        XCTAssertEqual(owner.checks.count, 3)
        XCTAssertEqual(vm.selectableStream(forRowKey: firstKey(vm) ?? "")?.name, "B")
        XCTAssertEqual(owner.checks.count, 4, "a press on a checked result is checked again")
    }

    /// A new request (the refresh chip) inherits the previous result's rows: a press on them does
    /// nothing while it settles and until its own load's first emission.
    func testRetainedRowsDuringANewRequestDoNothing() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        vm.receive(state(streams: ["A"]))
        let key = firstKey(vm) ?? ""
        XCTAssertEqual(vm.selectableStream(forRowKey: key)?.name, "A", "a checked result acts")
        vm.reload()
        XCTAssertEqual(streamNames(vm), ["A"], "retained while the new request settles")
        XCTAssertNil(vm.selectableStream(forRowKey: key))
        await settle(vm)
        XCTAssertNil(vm.selectableStream(forRowKey: key), "loading, but not yet its own emission")
        vm.receive(state(streams: ["A"], loading: true))
        XCTAssertEqual(vm.selectableStream(forRowKey: firstKey(vm) ?? "")?.name, "A")
    }

    /// The normal case: the request's own rows act while add-ons still answer (one check per press,
    /// nothing else moves: still loading, no reload).
    func testOwnRowsActWhileLoading() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        vm.receive(state(streams: ["A"], loading: true))
        XCTAssertEqual(vm.selectableStream(forRowKey: firstKey(vm) ?? "")?.name, "A")
        XCTAssertEqual(owner.checks.count, 1)
        XCTAssertTrue(vm.isLoading)
        XCTAssertEqual(loads, [false])
        XCTAssertTrue(vm.streamActionStands("Try Next Source"), "the picker's other consumers ask the same point")
    }

    // MARK: - Review r3 #3/#4: a change under a press or an auto-play candidate

    /// A sharing change mid-load (the owner's generation moves while add-ons still answer): the press
    /// does nothing, the request runs its one reload (loading state, rows kept, a new settle wait),
    /// and the reload's own rows act. Break: drop the action point in `selectableStream(forRowKey:)`
    /// → the old list's row is returned (played).
    func testPressAfterASharingChangeMidLoadReloads() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        vm.receive(state(streams: ["A"], loading: true))
        owner.generation = 2                              // the effective slot moved
        XCTAssertNil(vm.selectableStream(forRowKey: firstKey(vm) ?? ""), "the press is dropped")
        XCTAssertTrue(vm.isLoading, "the picker shows its loading state")
        XCTAssertEqual(streamNames(vm), ["A"], "the rows stay on screen")
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 1, "re-settling for the one reload")
        assertNeverNoAddons(vm)
        await settle(vm)
        XCTAssertEqual(loads, [false, true])
        vm.receive(state(streams: ["B"], loading: true))
        XCTAssertEqual(vm.selectableStream(forRowKey: firstKey(vm) ?? "")?.name, "B")
    }

    /// An identity change mid-load: the press does nothing and the request ends silently (loading
    /// cleared, nothing shown, no reload). Break: as above → the row is returned (played).
    func testPressAfterAnIdentityChangeMidLoadIsSilent() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        vm.receive(state(streams: ["A"], loading: true))
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        XCTAssertNil(vm.selectableStream(forRowKey: firstKey(vm) ?? ""))
        XCTAssertFalse(vm.isLoading)
        XCTAssertEqual(vm.groups, [])
        XCTAssertNil(vm.emptyReason)
        XCTAssertEqual(loads, [false])
        XCTAssertEqual(owner.pendingSettles, 0)
    }

    /// An auto-play candidate the repository selects while slower add-ons still load, after a sharing
    /// change: it never reaches the first-play controller; the request reloads once and the reload's
    /// own candidate is handed over. Break: skip the action point in `republish()` → the old list's
    /// candidate is in `autoPlayFeed`.
    func testAutoPlayCandidateAfterASharingChangeMidLoadReloads() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        owner.generation = 2
        vm.receive(state(streams: ["A", "B"], loading: true, auto: "A"))
        XCTAssertNil(vm.autoPlayFeed.autoPlayStream, "the candidate was handed to the controller")
        XCTAssertTrue(vm.autoPlayFeed.autoPlayCandidates.isEmpty)
        XCTAssertTrue(vm.isLoading)
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 1)
        await settle(vm)
        XCTAssertEqual(loads, [false, true])
        vm.receive(state(streams: ["B"], loading: true, auto: "B"))
        XCTAssertEqual(vm.autoPlayFeed.autoPlayStream?.name, "B", "the reload's own candidate is handed over")
    }

    /// An auto-play candidate after an identity change: never handed over; the request ends silently.
    /// Break: as above → the candidate is in `autoPlayFeed`.
    func testAutoPlayCandidateAfterAnIdentityChangeIsSilent() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        vm.receive(state(streams: ["A"], loading: true, auto: "A"))
        XCTAssertNil(vm.autoPlayFeed.autoPlayStream)
        XCTAssertFalse(vm.isLoading)
        XCTAssertEqual(vm.groups, [])
        XCTAssertEqual(loads, [false])
    }

    /// Inherited candidates: an emission still loading that carries a candidate, seen while the
    /// request settles (an earlier request's, or the rejected one's), is never handed over, and the
    /// state reads as loading so the controller waits. Break: as above → handed over.
    func testInheritedAutoPlayCandidateIsSuppressedWhileSettling() async {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        vm.receive(state(streams: ["A"], loading: true, auto: "A"))
        XCTAssertNil(vm.autoPlayFeed.autoPlayStream)
        XCTAssertTrue(vm.autoPlayFeed.isAnyLoading)
        XCTAssertEqual(owner.checks.count, 0, "nothing to check while settling")
        await settle(vm)
        vm.receive(state(streams: ["A"], loading: true, auto: "A"))
        XCTAssertEqual(vm.autoPlayFeed.autoPlayStream?.name, "A", "its own candidate, checked, is handed over")
        XCTAssertEqual(owner.checks.count, 1)
    }

    // MARK: - Review r4 #1: held actions (the first-play walk, Try Next Source, an engine retry)

    /// A request that handed a candidate over (settled at (1, 0), its own rows, the candidate
    /// admitted): the feed carries the stamp the walk checks every later pick against.
    private func handedOver() async -> (StreamsViewModel, StreamRequestStamp<IdentityToken?>) {
        let vm = makeViewModel()
        vm.beginRequestForTesting()
        await settle(vm)
        vm.receive(state(streams: ["A", "B"], auto: "A", candidates: ["A", "B"]))
        XCTAssertEqual(vm.autoPlayFeed.autoPlayStream?.name, "A")
        XCTAssertNotNil(vm.autoPlayFeed.requestStamp, "the feed carries the list the candidate came from")
        let stamp = vm.autoPlayFeed.requestStamp
            ?? StreamRequestStamp(requestId: UUID(), token: nil, generation: -1, revision: -1)
        XCTAssertEqual(stamp.generation, 1)
        XCTAssertEqual(stamp.revision, 0)
        return (vm, stamp)
    }

    /// The sharing setting changes between the first pick and a failover, with the picker's
    /// request still the one the candidates came from: the failover pick is dropped and the request
    /// runs its one reload (loading, a new settle wait). Break: drop the action point in the walk
    /// (`FirstPlayAutoPlayController.tryNext`) → `testFailoverAfterASharingChangePlaysNothing` plays.
    func testHeldPickAfterASharingChangeReloadsTheRequest() async {
        let (vm, stamp) = await handedOver()
        XCTAssertTrue(vm.heldActionStands(stamp, "failover pick"), "unchanged: the pick stands")
        owner.generation = 2
        XCTAssertFalse(vm.heldActionStands(stamp, "failover pick"))
        XCTAssertTrue(vm.isLoading, "the list reloads behind the player")
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 1)
        await settle(vm)
        XCTAssertEqual(loads, [false, true], "the request's one reload")
    }

    /// The picker left (the player's cover took it off screen, `stop()`): a held pick is checked
    /// against its own list directly; it stands while that list stands, and is dropped (nothing
    /// else moves: no reload, no settle wait) once it changed. Break: drop the direct check in
    /// `checkHeldAction` → the pick after the change proceeds.
    func testHeldPickAfterThePickerLeftIsCheckedAgainstItsOwnList() async {
        let (vm, stamp) = await handedOver()
        vm.endRequestForTesting()
        XCTAssertTrue(vm.heldActionStands(stamp, "failover pick"))
        owner.generation = 2
        XCTAssertFalse(vm.heldActionStands(stamp, "failover pick"))
        owner.generation = 1
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        XCTAssertFalse(vm.heldActionStands(stamp, "failover pick"), "the identity changed")
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 0)
        XCTAssertEqual(loads, [false])
    }

    /// A newer request (a stale-link reload) does not make the held list wrong by itself: an
    /// unchanged list stands; a changed one is dropped without touching the new request.
    func testHeldPickAcrossANewerRequest() async {
        let (vm, stamp) = await handedOver()
        vm.beginRequestForTesting(reload: true)
        await drainMainActor()
        XCTAssertTrue(vm.heldActionStands(stamp, "failover pick"))
        owner.revision = 1
        XCTAssertFalse(vm.heldActionStands(stamp, "failover pick"))
        XCTAssertEqual(vm.request.phase, .settling, "the new request is untouched")
        XCTAssertEqual(owner.pendingSettles, 1, "only the new request's own settle wait")
    }

    /// End to end with the real walk: the candidate is handed over and plays; the sharing setting
    /// changes while it plays; the player fails: nothing from the old list plays, the walk ends
    /// `.listChanged` during the failover (the picker shows the list, no toast), and the list
    /// reloads. Break: drop the action point in `tryNext` → B plays.
    func testFailoverAfterASharingChangePlaysNothing() async {
        let (vm, _) = await handedOver()
        final class Events { var all: [FirstPlayAutoPlayController.Event] = [] }
        let recorded = Events()
        var deps = FirstPlayAutoPlayController.Dependencies(
            expectedToken: { Self.token }, consumeAutoPlay: {}, cachedOnly: { false },
            isCachedDebridLink: { _ in false }, rejected: { _ in [] }, reject: { _, _ in }, invalidate: { _ in },
            directURL: { stream in let url: String? = stream.url; return url.flatMap(URL.init(string:)) },
            canResolve: { _ in false }, resolve: { _ in .failed(reason: "none", rejectsLink: false) })
        deps.pickStands = { [weak vm] stamp, what in
            guard let vm else { return .dropped(.listChanged) }
            return vm.heldPickVerdict(stamp, what)
        }
        let walk = FirstPlayAutoPlayController(titleKey: "tt1:1:2", dependencies: deps)
        let sink = walk.events.sink { recorded.all.append($0) }
        walk.arm()
        walk.ingest(vm.autoPlayFeed)
        guard case let .play(first, _, _, _, _)? = recorded.all.first else { return XCTFail("nothing played") }
        XCTAssertEqual(first.stream.name, "A")
        owner.generation = 2                               // the sharing setting changed mid-playback
        XCTAssertTrue(walk.failover(afterFailureOf: first.streamKey, addonId: nil))
        XCTAssertEqual(recorded.all.count, 2)
        if case .play? = recorded.all.last { XCTFail("a source from the old list played") }
        if case let .gaveUp(reason, duringFailover)? = recorded.all.last {
            XCTAssertEqual(reason, .listChanged)
            XCTAssertTrue(duringFailover)
        }
        XCTAssertTrue(vm.isLoading, "the list reloads")
        sink.cancel()
    }

    /// Review r5 #1: the same walk, but the identity changes while the handed-over source plays
    /// (after the candidates loaded, before the failover pick): nothing plays, the walk's give-up
    /// says `.identityChanged`, which the picker carries out silently (the failed player stays; no
    /// list, no toast), and the request ends silently: no reload, no "Stream lookup failed.".
    /// Break: flatten the silent outcome (`pickVerdict` maps `finish(.silent)` to `.listChanged`)
    /// → the give-up says `.listChanged` and the picker would close to the list.
    func testFailoverAfterAnIdentityChangeIsSilent() async {
        let (vm, _) = await handedOver()
        final class Events { var all: [FirstPlayAutoPlayController.Event] = [] }
        let recorded = Events()
        var deps = FirstPlayAutoPlayController.Dependencies(
            expectedToken: { Self.token }, consumeAutoPlay: {}, cachedOnly: { false },
            isCachedDebridLink: { _ in false }, rejected: { _ in [] }, reject: { _, _ in }, invalidate: { _ in },
            directURL: { stream in let url: String? = stream.url; return url.flatMap(URL.init(string:)) },
            canResolve: { _ in false }, resolve: { _ in .failed(reason: "none", rejectsLink: false) })
        deps.pickStands = { [weak vm] stamp, what in
            guard let vm else { return .dropped(.listChanged) }
            return vm.heldPickVerdict(stamp, what)
        }
        let walk = FirstPlayAutoPlayController(titleKey: "tt1:1:2", dependencies: deps)
        let sink = walk.events.sink { recorded.all.append($0) }
        walk.arm()
        walk.ingest(vm.autoPlayFeed)
        guard case let .play(first, _, _, _, _)? = recorded.all.first else { return XCTFail("nothing played") }
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)   // the profile switched mid-playback
        XCTAssertTrue(walk.failover(afterFailureOf: first.streamKey, addonId: nil))
        XCTAssertEqual(recorded.all.count, 2)
        if case .play? = recorded.all.last { XCTFail("a source from the old list played") }
        guard case let .gaveUp(reason, duringFailover)? = recorded.all.last else { return XCTFail("no give-up") }
        XCTAssertEqual(reason, .identityChanged)
        XCTAssertTrue(duringFailover)
        XCTAssertTrue(FirstPlayAutoPlayController.Policy.givingUpIsSilent(reason), "nothing opens")
        XCTAssertFalse(FirstPlayAutoPlayController.Policy.givingUpShowsToast(reason, duringFailover: true,
                                                                             listHasRows: true), "nothing is reported")
        XCTAssertEqual(vm.request.phase, .finished(.silent))
        XCTAssertNotEqual(vm.emptyReason, Self.fetchFailed)
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 0, "no reload")
        XCTAssertEqual(loads, [false])
        sink.cancel()
    }

    /// A deduplicated request publishes nothing new: the value the load left is judged at once.
    func testDeduplicatedLoadIsJudgedFromTheCurrentValue() async {
        let vm = makeViewModel()
        let current = state(streams: ["A"])
        vm.loadSeams.currentState = { current }
        vm.beginRequestForTesting()
        await settle(vm)
        XCTAssertEqual(owner.checks.count, 1)
        XCTAssertEqual(streamNames(vm), ["A"])
    }

    // MARK: - Review r6 #1/#2/#5/#6: resolve tickets and the request's terminal outcome

    /// A manual pick's debrid resolve is out when the picker leaves (`stop()`): its result is gone:
    /// nothing plays, nothing is checked or reloaded (no "refreshing" for a departed screen).
    /// Break: drop the generation bump in `endRequest` → the result is accepted (its list stands).
    func testAResolveThatLandsAfterThePickerLeftIsGone() async {
        let (vm, stamp) = await handedOver()
        let ticket = vm.resolveTicket(.held(stamp))
        let checks = owner.checks.count
        vm.endRequestForTesting()
        XCTAssertFalse(vm.acceptResolved(ticket, onScreen: true, "debrid resolve"))
        XCTAssertEqual(owner.checks.count, checks, "a gone result is never checked")
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 0, "no reload")
        XCTAssertEqual(loads, [false])
    }

    /// The list changes while the resolve is out: the result is dropped and the request runs its
    /// one reload (loading, a new settle wait). Break: accept on the generation alone (no recheck
    /// in `StreamResolveTicket.acceptance`) → the old list's link plays.
    func testAResolveThatLandsAfterASharingChangeReloads() async {
        let (vm, stamp) = await handedOver()
        let ticket = vm.resolveTicket(.held(stamp))
        XCTAssertTrue(vm.acceptResolved(ticket, onScreen: true, "debrid resolve"), "unchanged: it plays")
        owner.generation = 2
        XCTAssertFalse(vm.acceptResolved(ticket, onScreen: true, "debrid resolve"))
        XCTAssertTrue(vm.isLoading, "the list reloads")
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 1)
        await settle(vm)
        XCTAssertEqual(loads, [false, true], "the request's one reload")
    }

    /// The identity changes while the resolve is out: dropped, the request ends silently (no
    /// reload, no failure copy). Break: as above → it plays.
    func testAResolveThatLandsAfterAnIdentityChangeIsSilent() async {
        let (vm, stamp) = await handedOver()
        let ticket = vm.resolveTicket(.held(stamp))
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        XCTAssertFalse(vm.acceptResolved(ticket, onScreen: true, "debrid resolve"))
        XCTAssertEqual(vm.request.phase, .finished(.silent))
        XCTAssertNotEqual(vm.emptyReason, Self.fetchFailed)
        await drainMainActor()
        XCTAssertEqual(owner.pendingSettles, 0)
    }

    /// A newer pick (or a playback start) supersedes a chain in flight; an off-screen picker plays
    /// nothing; a pick that holds no list (nil stamp) is dropped without any check; the test stream
    /// (no row) needs none. Break: recheck a held nil against the current request → it plays.
    func testSupersededOffScreenAndListlessPicksAreDropped() async {
        let (vm, stamp) = await handedOver()
        let first = vm.resolveTicket(.held(stamp))
        let second = vm.resolveTicket(.held(stamp))
        XCTAssertFalse(vm.acceptResolved(first, onScreen: true, "older pick"), "superseded")
        XCTAssertTrue(vm.acceptResolved(second, onScreen: true, "newer pick"))
        XCTAssertFalse(vm.acceptResolved(second, onScreen: false, "off screen"))
        let playing = vm.resolveTicket(.held(stamp))
        vm.supersedeResolves()
        XCTAssertFalse(vm.acceptResolved(playing, onScreen: true, "after a playback start"))
        let checks = owner.checks.count
        XCTAssertFalse(vm.acceptResolved(vm.resolveTicket(.held(nil)), onScreen: true, "Try Next Source"))
        XCTAssertEqual(owner.checks.count, checks, "a pick holding no list is never checked against the current one")
        owner.generation = 2
        XCTAssertTrue(vm.acceptResolved(vm.resolveTicket(.none), onScreen: true, "test stream"))
        XCTAssertEqual(vm.request.phase, .finished(.loaded), "nothing moved")
    }

    /// Review r6 #2: the stamp the failure alert snapshots with a live-list stream is the SHOWN
    /// rows' own: none while the request settles over older rows or loads behind another request's
    /// emission; the request's own once its rows show. Break: `shownRowsStamp` = `requestStamp` →
    /// rows inherited while loading get the new request's stamp.
    func testTheShownRowsStampIsOnlyTheRowsOwn() async {
        let vm = makeViewModel()
        vm.receive(state(token: "other", streams: ["Old"]))   // rows a previous request left
        vm.beginRequestForTesting()
        XCTAssertNil(vm.shownRowsStamp, "settling over older rows")
        await settle(vm)
        XCTAssertEqual(vm.request.phase, .loading)
        XCTAssertNil(vm.shownRowsStamp, "loading, the rows are not this request's yet")
        vm.receive(state(streams: ["A"], loading: true))
        XCTAssertEqual(vm.shownRowsStamp?.requestId, vm.request.currentId, "its own rows")
        vm.receive(state(streams: ["A"]))
        XCTAssertEqual(vm.request.phase, .finished(.loaded))
        XCTAssertEqual(vm.shownRowsStamp, vm.requestStamp)
    }

    /// Review r6 #5: with first-play armed, the settle times out before any load gave the shown
    /// state a token: the feed carries the request's failure and the controller ends its search
    /// at once (`.listFailed`); an identity change at the settle ends it silently. Break: never
    /// set `requestEnded` in `apply` → the controller keeps searching (the cover stays up).
    func testATerminalOutcomeBeforeAnyLoadEndsTheArmedSearch() async {
        for (result, reason) in [(AddonSettleResult.timedOut, FirstPlayAutoPlayController.GiveUpReason.listFailed),
                                 (.identityChanged, .identityChanged)] {
            owner = AddonRequestTestOwner()
            let vm = makeViewModel()
            final class Events { var all: [FirstPlayAutoPlayController.Event] = [] }
            let recorded = Events()
            let deps = FirstPlayAutoPlayController.Dependencies(
                expectedToken: { Self.token }, consumeAutoPlay: {}, cachedOnly: { false },
                isCachedDebridLink: { _ in false }, rejected: { _ in [] }, reject: { _, _ in }, invalidate: { _ in },
                directURL: { _ in nil }, canResolve: { _ in false },
                resolve: { _ in .failed(reason: "none", rejectsLink: false) })
            let walk = FirstPlayAutoPlayController(titleKey: "tt1:1:2", dependencies: deps)
            let sink = walk.events.sink { recorded.all.append($0) }
            walk.arm()
            vm.beginRequestForTesting(forceManual: false)
            await settle(vm, result)
            XCTAssertNil(vm.autoPlayFeed.requestToken, "no load gave the state a token")
            walk.ingest(vm.autoPlayFeed)
            XCTAssertEqual(walk.phase, .exhausted, "\(result)")
            guard case let .gaveUp(got, duringFailover)? = recorded.all.last else { return XCTFail("\(result): no give-up") }
            XCTAssertEqual(got, reason, "\(result)")
            XCTAssertFalse(duringFailover)
            sink.cancel()
        }
    }
}
