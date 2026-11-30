import XCTest
import SharedCore
@testable import NuvioTV

/// Scope identity W5 code review r1 #1, r2 #1: a playback is handed off only by the admitted
/// built-in open or the admitted external launch, and only those apply the Still Watching reset and
/// the "playing in NuvioTV" toast (`HandOffEffects`). These drive the external route as the picker
/// does: the prepare check, then either the launch at the end of its wait or, when the intent could
/// not be built, the built-in fallback. `StreamPickerHandoffShapeTests` holds the code to the rule.
@MainActor
final class ExternalFallbackHandoffTests: XCTestCase {
    private let t = HandoffFixtures.token(epoch: 5)

    private var assigned: [PlaybackContext] = []
    private var refused: [PlaybackContext] = []
    private var toasts: [String] = []
    private var opened: [URL] = []
    private var savedCount = 0

    override func setUp() async throws {
        savedCount = NextEpisodeEngine.consecutiveAutoPlays
        NextEpisodeEngine.consecutiveAutoPlays = 2
    }

    override func tearDown() async throws {
        NextEpisodeEngine.consecutiveAutoPlays = savedCount
    }

    private func handoff(_ gate: HandoffGate) -> PickerHandoff {
        PickerHandoff(
            gate: gate,
            currentToken: { self.t },
            after: { _, _ in XCTFail("the external route schedules nothing") },
            assign: { self.assigned.append($0) },
            refused: { self.refused.append($0) },
            announce: { self.toasts.append($0) })
    }

    /// Both fallback branches: the auto start's (`.autoPlay`) and the manual pick's.
    private func contexts(stampToken: IdentityToken?) -> [PlaybackContext] {
        var auto = HandoffFixtures.listedContext(stamp: HandoffFixtures.stamp(stampToken))
        auto.launchSource = .autoPlay
        let manual = HandoffFixtures.listedContext(stamp: HandoffFixtures.stamp(stampToken))
        return [auto, manual]
    }

    private func provenance(_ token: IdentityToken?) -> HandoffProvenance {
        HandoffTokenRule.provenance(listed: true, stamp: HandoffFixtures.stamp(token), pressToken: nil)
    }

    private func launch(_ fake: FakeHandoffGate, effects: HandOffEffects, moveDuringWait: GateVerdict? = nil) async {
        await ExternalLaunch.run(
            url: URL(string: "infuse://x")!, provenance: provenance(t), sessionId: nil, gate: fake.gate(),
            effects: effects,
            sleep: { if let moveDuringWait { fake.move(to: moveDuringWait) } },
            open: { url, done in self.opened.append(url); done(true) },
            cancelLaunch: { _ in })
    }

    // MARK: - Prepare, then the built-in fallback (the intent could not be built)

    /// The review's sequence: prepare admitted → intent construction fails → fallback refused.
    func testAdmittedPrepareThenRefusedFallbackChangesNothing() {
        for ctx in contexts(stampToken: t) {
            let fake = FakeHandoffGate(openToken: t)
            let handoff = handoff(fake.gate())
            XCTAssertTrue(handoff.prepareExternal(provenance(t)), "the prepare is admitted")
            XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2, "a prepare hands nothing off")
            fake.move(to: .barrierInProgress) // the gate moved before the fallback's own check
            XCTAssertFalse(handoff.openExternalFallback(ctx))
        }
        XCTAssertTrue(assigned.isEmpty)
        XCTAssertTrue(toasts.isEmpty, "no \"playing in NuvioTV\" toast on a refusal")
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2, "the Still Watching run is untouched")
        XCTAssertEqual(refused.count, 2, "the refusal cleanup ran for both branches")
    }

    func testAdmittedPrepareThenAdmittedFallbackAnnouncesAndResetsOnce() {
        for ctx in contexts(stampToken: t) {
            assigned = []; toasts = []
            NextEpisodeEngine.consecutiveAutoPlays = 2
            let handoff = handoff(FakeHandoffGate(openToken: t).gate())
            XCTAssertTrue(handoff.prepareExternal(provenance(t)))
            XCTAssertTrue(handoff.openExternalFallback(ctx))
            XCTAssertEqual(assigned.count, 1, "exactly one player")
            XCTAssertEqual(toasts, [HandedOff.externalFallbackMessage], "one toast")
            XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 0)
        }
    }

    func testTheRejectKnobRefusesTheFallbackSilently() {
        let fake = FakeHandoffGate(openToken: t)
        XCTAssertFalse(handoff(fake.gate(rejectPoint: .builtInOpen)).openExternalFallback(contexts(stampToken: t)[1]))
        XCTAssertTrue(toasts.isEmpty)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2)
    }

    func testAStaleListStampIsRefusedSilently() {
        let fake = FakeHandoffGate(openToken: t)
        let stale = HandoffFixtures.token(epoch: 4)
        XCTAssertFalse(handoff(fake.gate()).openExternalFallback(contexts(stampToken: stale)[0]))
        XCTAssertTrue(toasts.isEmpty)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2)
    }

    // MARK: - Prepare, then the launch at the end of the wait

    func testAdmittedPrepareThenRefusedLaunchChangesNothing() async {
        let fake = FakeHandoffGate(openToken: t)
        XCTAssertTrue(handoff(fake.gate()).prepareExternal(provenance(t)))
        await launch(fake, effects: .resetsStillWatching, moveDuringWait: .writesClosed)
        XCTAssertTrue(opened.isEmpty)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2, "a refused launch hands nothing off")
        XCTAssertTrue(toasts.isEmpty)
    }

    func testAnAdmittedAutoLaunchResetsOnce() async {
        let fake = FakeHandoffGate(openToken: t)
        XCTAssertTrue(handoff(fake.gate()).prepareExternal(provenance(t)))
        await launch(fake, effects: .resetsStillWatching)
        XCTAssertEqual(opened.count, 1)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 0)
    }

    func testAnAdmittedManualLaunchLeavesTheRunAlone() async {
        let fake = FakeHandoffGate(openToken: t)
        await launch(fake, effects: [])
        XCTAssertEqual(opened.count, 1)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2)
    }

    // MARK: - The built-in opens

    func testAnAdmittedDirectPickResetsAndARefusedOneDoesNot() {
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake.gate())
        fake.move(to: .writesClosed)
        XCTAssertFalse(handoff.pressDirect(HandoffFixtures.listedContext(stamp: HandoffFixtures.stamp(t))))
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2)
        let open = FakeHandoffGate(openToken: t)
        XCTAssertTrue(self.handoff(open.gate()).pressDirect(HandoffFixtures.listedContext(stamp: HandoffFixtures.stamp(t))))
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 0)
        XCTAssertTrue(toasts.isEmpty, "only the fallback announces")
    }

    func testTheTestStreamCountsNothing() {
        let handoff = handoff(FakeHandoffGate(openToken: t).gate())
        handoff.pressTestStream(HandoffFixtures.testStreamContext())
        XCTAssertEqual(assigned.count, 1)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2)
    }
}
