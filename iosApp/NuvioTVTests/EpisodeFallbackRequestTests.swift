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
        XCTAssertTrue(request.pickStands("pick"))
        owner.generation = 2
        XCTAssertFalse(request.pickStands("pick"))
        XCTAssertFalse(request.pickStands("pick"), "and stays dropped")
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
}
