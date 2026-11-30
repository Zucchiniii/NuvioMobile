import XCTest
import SharedCore
@testable import NuvioTV

/// Scope identity W5 code review r1 #1: when the external player's intent cannot be built, the
/// built-in fallback (`PickerHandoff.openExternalFallback`, what the picker's fallback branch calls)
/// shows its "playing in NuvioTV" toast and resets the Still Watching run only if the open is
/// admitted. `StreamPickerHandoffShapeTests` holds the view's fallback branch to that call.
@MainActor
final class ExternalFallbackHandoffTests: XCTestCase {
    private let t = HandoffFixtures.token(epoch: 5)

    private var assigned: [PlaybackContext] = []
    private var refused: [PlaybackContext] = []
    private var toasts: [String] = []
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
            after: { _, _ in XCTFail("the fallback schedules nothing") },
            assign: { self.assigned.append($0) },
            refused: { self.refused.append($0) })
    }

    /// Both fallback branches: the auto start's (`.autoPlay`) and the manual pick's.
    private func contexts(stampToken: IdentityToken?) -> [PlaybackContext] {
        var auto = HandoffFixtures.listedContext(stamp: HandoffFixtures.stamp(stampToken))
        auto.launchSource = .autoPlay
        let manual = HandoffFixtures.listedContext(stamp: HandoffFixtures.stamp(stampToken))
        return [auto, manual]
    }

    func testAnAdmittedFallbackAnnouncesAndResetsOnce() {
        for ctx in contexts(stampToken: t) {
            assigned = []; toasts = []
            NextEpisodeEngine.consecutiveAutoPlays = 2
            let fake = FakeHandoffGate(openToken: t)
            XCTAssertTrue(handoff(fake.gate()).openExternalFallback(ctx, announce: { self.toasts.append($0) }))
            XCTAssertEqual(assigned.count, 1, "exactly one player")
            XCTAssertEqual(toasts, [PickerHandoff.externalFallbackMessage])
            XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 0)
        }
    }

    func testARefusedFallbackNeitherAnnouncesNorResets() {
        for ctx in contexts(stampToken: t) {
            let fake = FakeHandoffGate(openToken: t)
            fake.move(to: .barrierInProgress) // the gate moved after the prepare check
            XCTAssertFalse(handoff(fake.gate()).openExternalFallback(ctx, announce: { self.toasts.append($0) }))
        }
        XCTAssertTrue(assigned.isEmpty)
        XCTAssertTrue(toasts.isEmpty, "no \"playing in NuvioTV\" toast on a refusal")
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2, "the Still Watching run is untouched")
        XCTAssertEqual(refused.count, 2, "the refusal cleanup ran for both branches")
    }

    func testTheRejectKnobRefusesTheFallbackSilently() {
        let fake = FakeHandoffGate(openToken: t)
        XCTAssertFalse(handoff(fake.gate(rejectPoint: .builtInOpen))
            .openExternalFallback(contexts(stampToken: t)[1], announce: { self.toasts.append($0) }))
        XCTAssertTrue(toasts.isEmpty)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2)
    }

    func testAStaleListStampIsRefusedSilently() {
        let fake = FakeHandoffGate(openToken: t)
        let stale = HandoffFixtures.token(epoch: 4)
        XCTAssertFalse(handoff(fake.gate()).openExternalFallback(contexts(stampToken: stale)[0],
                                                                 announce: { self.toasts.append($0) }))
        XCTAssertTrue(toasts.isEmpty)
        XCTAssertEqual(NextEpisodeEngine.consecutiveAutoPlays, 2)
    }
}
