import XCTest
import SharedCore
@testable import NuvioTV

/// Scope identity W3a review r4 #1 (spec 9.2.6, P21g): the stream picker's Up Next episode walk as
/// a checked request of its own (`EpisodeFallbackRequest`), and its action point over every pick of
/// the walk seeded from it.
@MainActor
final class EpisodeFallbackRequestTests: XCTestCase {

    private var owner: AddonRequestTestOwner!
    private var loads = 0

    override func setUp() async throws {
        owner = AddonRequestTestOwner()
        loads = 0
    }

    private func stream(_ name: String) -> StreamItem {
        StreamItem(
            name: name, title: nil, description: nil, url: "https://cdn.example.com/\(name).mkv",
            infoHash: nil, fileIdx: nil, externalUrl: nil, ytId: nil, sources: [], sourceName: nil,
            addonName: "addon:e", addonId: "addon:e", addonLogo: nil, streamType: nil,
            behaviorHints: StreamBehaviorHints(bingeGroup: nil, notWebReady: false, videoHash: nil, videoSize: nil,
                                               filename: nil, proxyHeaders: nil, audioDelayMs: nil),
            clientResolve: nil, debridCacheStatus: nil, externalSubtitles: [], badges: [], debridResolved: false)
    }

    /// Runs the request; `between` runs after each load (the owner moving between the settle and
    /// the completion check), with the load count.
    private func run(_ request: EpisodeFallbackRequest, settles: [AddonSettleResult?] = [nil, nil],
                     between: @escaping (Int) -> Void = { _ in }) async -> EpisodeFallbackRequest.Outcome {
        let task = Task { @MainActor in
            await request.run {
                self.loads += 1
                between(self.loads)
                return [self.stream("E\(self.loads)")]
            }
        }
        for result in settles {
            await drainMainActor()
            if let result { owner.resolve(result) } else { owner.settle() }
        }
        return await task.value
    }

    func testSettledAndUnchangedLoadsOnce() async {
        let request = EpisodeFallbackRequest(seams: owner.seams)
        let outcome = await run(request, settles: [nil])
        guard case let .loaded(streams, stamp) = outcome else { return XCTFail("\(outcome)") }
        XCTAssertEqual(streams.compactMap(\.name), ["E1"])
        XCTAssertEqual(stamp?.generation, 1)
        XCTAssertEqual(loads, 1)
        XCTAssertEqual(owner.checks.count, 1, "the completion check")
        XCTAssertEqual(owner.settleTokens.count, 1)
    }

    /// The list changed between the settle and the load's end: one reload, whose result stands.
    /// Break: skip the completion check (`.load` straight to loaded) → E1 from the old list.
    func testAChangeReloadsOnce() async {
        let request = EpisodeFallbackRequest(seams: owner.seams)
        let outcome = await run(request, settles: [.settled(generation: 1, revision: 0), .settled(generation: 2, revision: 0)]) { count in
            if count == 1 { self.owner.generation = 2 }
        }
        guard case let .loaded(streams, stamp) = outcome else { return XCTFail("\(outcome)") }
        XCTAssertEqual(streams.compactMap(\.name), ["E2"])
        XCTAssertEqual(stamp?.generation, 2)
        XCTAssertEqual(loads, 2)
        XCTAssertTrue(owner.settleTokens.allSatisfy { AddonRequestTestOwner.same($0, owner.settleTokens[0]) },
                      "the token captured at the start, the retry included")
    }

    func testASecondChangeFails() async {
        let request = EpisodeFallbackRequest(seams: owner.seams)
        let outcome = await run(request, settles: [.settled(generation: 1, revision: 0), .settled(generation: 1, revision: 1)]) { _ in
            self.owner.revision += 1
        }
        XCTAssertEqual(outcome, .failed)
        XCTAssertEqual(loads, 2)
    }

    func testIdentityChangedIsSilentAndTimedOutFails() async {
        var request = EpisodeFallbackRequest(seams: owner.seams)
        let silent = await run(request, settles: [nil]) { _ in
            self.owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        }
        XCTAssertEqual(silent, .silent)
        owner = AddonRequestTestOwner()
        loads = 0
        request = EpisodeFallbackRequest(seams: owner.seams)
        let timedOut = await run(request, settles: [.timedOut])
        XCTAssertEqual(timedOut, .failed)
        XCTAssertEqual(loads, 0, "nothing loads before the list settles")
    }

    /// The walk's picks after the candidates landed: they stand while the list stands; the sharing
    /// setting changing between the walk's seed and a failover drops the pick.
    func testPicksStandOnlyWhileTheListStands() async {
        let request = EpisodeFallbackRequest(seams: owner.seams)
        _ = await run(request, settles: [nil])
        XCTAssertEqual(request.pickStands("pick"), .stands)
        owner.generation = 2
        XCTAssertEqual(request.pickStands("pick"), .dropped(.listChanged))
        XCTAssertEqual(request.pickStands("pick"), .dropped(.listChanged), "and stays dropped")
    }

    /// End to end with the seeded walk, wired as the picker wires it: the sharing setting changes
    /// while the episode's source plays; the next failure picks nothing from the old list and the
    /// walk ends `.listChanged` (the picker then opens the episode's own picker). Break: drop the
    /// action point in `FirstPlayAutoPlayController.tryNext` → E-B plays.
    func testEpisodeWalkFailoverAfterASharingChangePlaysNothing() async {
        let request = EpisodeFallbackRequest(seams: owner.seams)
        let outcome = await run(request, settles: [nil])
        guard case let .loaded(_, stamp) = outcome else { return XCTFail("\(outcome)") }
        final class Events { var all: [FirstPlayAutoPlayController.Event] = [] }
        let recorded = Events()
        var deps = FirstPlayAutoPlayController.Dependencies(
            expectedToken: { "" }, consumeAutoPlay: {}, cachedOnly: { false },
            isCachedDebridLink: { _ in false }, rejected: { _ in [] }, reject: { _, _ in }, invalidate: { _ in },
            directURL: { stream in let url: String? = stream.url; return url.flatMap(URL.init(string:)) },
            canResolve: { _ in false }, resolve: { _ in .failed(reason: "none", rejectsLink: false) })
        deps.pickStands = { _, what in request.pickStands(what) }
        let walk = FirstPlayAutoPlayController(titleKey: "tt1:1:2", dependencies: deps)
        let sink = walk.events.sink { recorded.all.append($0) }
        let playing = stream("E-A")
        walk.seed(candidates: [playing, stream("E-B")], alreadyTried: PlayerSourceFallbackTried.companion.None,
                  playing: playing, stamp: stamp)
        XCTAssertEqual(walk.walkStamp, stamp)
        owner.generation = 2
        XCTAssertTrue(walk.failover(afterFailureOf: playing.playbackStreamKey, addonId: nil))
        XCTAssertEqual(recorded.all.count, 1)
        if case .play? = recorded.all.first { XCTFail("a source from the old list played") }
        if case let .gaveUp(reason, duringFailover)? = recorded.all.first {
            XCTAssertEqual(reason, .listChanged)
            XCTAssertTrue(duringFailover)
        }
        sink.cancel()
    }

    /// Review r5 #1: the episode walk, wired as the picker wires it: the identity changes after the
    /// candidates loaded, while the episode's source plays; the next failure picks nothing and the
    /// walk gives up `.identityChanged`, which the picker carries out silently (the failed player
    /// stays; no episode picker, nothing reported). Break: `pickStands` flattens the silent outcome
    /// to `.listChanged` → the picker would close the failure and open the episode's picker.
    func testEpisodeWalkFailoverAfterAnIdentityChangeIsSilent() async {
        let request = EpisodeFallbackRequest(seams: owner.seams)
        let outcome = await run(request, settles: [nil])
        guard case let .loaded(_, stamp) = outcome else { return XCTFail("\(outcome)") }
        final class Events { var all: [FirstPlayAutoPlayController.Event] = [] }
        let recorded = Events()
        var deps = FirstPlayAutoPlayController.Dependencies(
            expectedToken: { "" }, consumeAutoPlay: {}, cachedOnly: { false },
            isCachedDebridLink: { _ in false }, rejected: { _ in [] }, reject: { _, _ in }, invalidate: { _ in },
            directURL: { stream in let url: String? = stream.url; return url.flatMap(URL.init(string:)) },
            canResolve: { _ in false }, resolve: { _ in .failed(reason: "none", rejectsLink: false) })
        deps.pickStands = { _, what in request.pickStands(what) }
        let walk = FirstPlayAutoPlayController(titleKey: "tt1:1:2", dependencies: deps)
        let sink = walk.events.sink { recorded.all.append($0) }
        let playing = stream("E-A")
        walk.seed(candidates: [playing, stream("E-B")], alreadyTried: PlayerSourceFallbackTried.companion.None,
                  playing: playing, stamp: stamp)
        owner.currentToken = AddonRequestTestOwner.token(epoch: 2)
        XCTAssertTrue(walk.failover(afterFailureOf: playing.playbackStreamKey, addonId: nil))
        XCTAssertEqual(recorded.all.count, 1)
        if case .play? = recorded.all.first { XCTFail("a source from the old list played") }
        guard case let .gaveUp(reason, duringFailover)? = recorded.all.first else { return XCTFail("no give-up") }
        XCTAssertEqual(reason, .identityChanged)
        XCTAssertTrue(duringFailover)
        XCTAssertTrue(FirstPlayAutoPlayController.Policy.givingUpIsSilent(reason), "no episode picker opens")
        XCTAssertEqual(request.pickStands("pick"), .dropped(.identityChanged), "and stays silent")
        XCTAssertEqual(loads, 1, "no second search")
        sink.cancel()
    }

    /// A run whose load suspends until the test releases it (one gate per load).
    private final class Gates {
        var waiting: [CheckedContinuation<Void, Never>] = []
        func release() { if !waiting.isEmpty { waiting.removeFirst().resume() } }
    }

    private func gatedRun(_ request: EpisodeFallbackRequest, gates: Gates,
                          into outcome: @escaping (EpisodeFallbackRequest.Outcome) -> Void) -> @MainActor () async -> Void {
        { @MainActor in
            let result = await request.run {
                self.loads += 1
                let name = "E\(self.loads)"
                await withCheckedContinuation { gates.waiting.append($0) }
                return [self.stream(name)]
            }
            outcome(result)
        }
    }

    /// Review r5 #2: the player closes (the walk ends: the slot is cancelled) while the first load
    /// is in flight, and the add-on list changes before the load returns: the departed request
    /// stops: no second settle wait, no second search, nothing reported. Breaks: the slot does not
    /// cancel (`cancel()` only forgets the task) → it re-settles and searches again; `run` does
    /// not check cancellation → it re-settles.
    func testAnEndedWalkStartsNoSecondSearch() async {
        let slot = EpisodeFallbackSlot()
        let request = EpisodeFallbackRequest(seams: owner.seams)
        let gates = Gates()
        var landed: EpisodeFallbackRequest.Outcome?
        let task = slot.start(gatedRun(request, gates: gates) { landed = $0 })
        await drainMainActor()
        owner.settle()
        await drainMainActor()
        XCTAssertEqual(loads, 1, "the first load is in flight")
        slot.cancel()                                     // the player closed
        owner.generation = 2                              // the list changed under the load
        owner.resolve(.settled(generation: 2, revision: 0)) // a retry's settle would land at once
        gates.release()
        await drainMainActor(20)
        gates.release()                                   // (a second load, if one started)
        await drainMainActor(20)
        if landed != nil { await task.value }
        XCTAssertEqual(landed, .silent)
        XCTAssertEqual(loads, 1, "no second search")
        XCTAssertEqual(owner.settleTokens.count, 1, "no second settle wait")
        XCTAssertFalse(slot.isRunning)
    }

    /// Review r5 #2: a superseding walk (another failure's load) cancels the first: the first stops
    /// after its in-flight load though its list changed; the second runs to its own result. Break:
    /// `start` does not cancel the earlier task → the first re-settles and searches again.
    func testASupersedingWalkCancelsTheFirst() async {
        let slot = EpisodeFallbackSlot()
        let first = EpisodeFallbackRequest(seams: owner.seams)
        let second = EpisodeFallbackRequest(seams: owner.seams)
        let gates = Gates()
        var firstOutcome: EpisodeFallbackRequest.Outcome?
        var secondOutcome: EpisodeFallbackRequest.Outcome?
        let firstTask = slot.start(gatedRun(first, gates: gates) { firstOutcome = $0 })
        await drainMainActor()
        owner.settle()
        await drainMainActor()
        XCTAssertEqual(loads, 1)
        owner.generation = 2                              // the list changed under the first load
        let secondTask = slot.start(gatedRun(second, gates: gates) { secondOutcome = $0 })
        gates.release()                                   // the first's load returns
        await drainMainActor(20)
        if firstOutcome != nil { await firstTask.value }
        XCTAssertEqual(firstOutcome, .silent)
        XCTAssertEqual(loads, 1, "the first never searched again")
        await drainMainActor()
        owner.settle()                                    // the second's own settle (generation 2)
        await drainMainActor()
        XCTAssertEqual(loads, 2, "the second's load")
        gates.release()
        await drainMainActor(20)
        if secondOutcome != nil { await secondTask.value }
        guard case let .loaded(streams, stamp)? = secondOutcome else { return XCTFail("\(String(describing: secondOutcome))") }
        XCTAssertEqual(streams.compactMap(\.name), ["E2"])
        XCTAssertEqual(stamp?.generation, 2)
        XCTAssertEqual(owner.settleTokens.count, 2, "one settle wait each")
    }

    /// Review r6 #3: the list changed during the candidate load (its one reload used), then again
    /// before a later pick: the pick's verdict says the request FAILED (never a list change, which
    /// would open a fresh request with a fresh retry budget), and keeps saying so. Break: map
    /// `finish(.failed)` to `.listChanged` in `pickVerdict` → `.dropped(.listChanged)`.
    func testASecondChangeAtALaterPickIsTheRequestsFailure() async {
        let request = EpisodeFallbackRequest(seams: owner.seams)
        let outcome = await run(request, settles: [.settled(generation: 1, revision: 0), .settled(generation: 2, revision: 0)]) { count in
            if count == 1 { self.owner.generation = 2 }
        }
        guard case .loaded = outcome else { return XCTFail("\(outcome)") }
        XCTAssertEqual(request.pickStands("pick"), .stands)
        owner.generation = 3
        XCTAssertEqual(request.pickStands("pick"), .dropped(.failed))
        XCTAssertEqual(request.pickStands("pick"), .dropped(.failed), "and stays the failure")
        XCTAssertEqual(loads, 2, "no further load")
        XCTAssertEqual(FirstPlayAutoPlayController.Policy.giveUpReason(for: .failed), .listFailed)
    }
}
