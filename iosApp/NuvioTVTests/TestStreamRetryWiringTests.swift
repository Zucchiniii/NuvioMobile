import XCTest
import SharedCore
@testable import NuvioTV

/// Scope identity W5 (spec 11.4; design r2 P2-9, r3 finding 4; code review r1 #2): the test stream's
/// press token travels through the real press (`PickerHandoff.pressTestStream`, the button's whole
/// action), the real failure copy (`PlaybackFailoverPolicy.engineRetry` / `.returnAlert`, what
/// `routeFailure` builds the alert from) and the real alert button (`PickerHandoff.pressEngineRetry`,
/// its whole action), to the gate. Only the seams are fakes. `StreamPickerHandoffShapeTests` holds
/// the view's two buttons to those two calls.
@MainActor
final class TestStreamRetryWiringTests: XCTestCase {
    private let t = HandoffFixtures.token(epoch: 3)

    private var assigned: [PlaybackContext] = []
    private var refused: [PlaybackContext] = []
    private var scheduled: [(delay: TimeInterval, fire: @MainActor () -> Void)] = []
    private var currentToken: IdentityToken?
    /// What the alert button's hooks did, in order.
    private var events: [String] = []

    private func handoff(_ fake: FakeHandoffGate) -> PickerHandoff {
        PickerHandoff(
            gate: fake.gate(),
            currentToken: { self.currentToken },
            after: { delay, fire in self.scheduled.append((delay, fire)) },
            assign: { self.assigned.append($0) },
            refused: { self.refused.append($0) })
    }

    private var failure: PlaybackFailure {
        var f = PlaybackFailure(reason: "decode", positionSec: 42, secondsPlayed: 40, startedPlaying: true)
        f.engine = .native
        f.otherEngineEligible = true
        return f
    }

    /// Press the button, then fail the presented context the way `routeFailure` does.
    private func pressAndFail(_ handoff: PickerHandoff) -> PlaybackContext {
        handoff.pressTestStream(HandoffFixtures.testStreamContext())
        XCTAssertEqual(assigned.count, 1, "the press opens the player")
        guard let pressed = assigned.first,
              let (retry, engine) = PlaybackFailoverPolicy.engineRetry(for: pressed, failure: failure) else {
            XCTFail("no retry"); return HandoffFixtures.testStreamContext()
        }
        XCTAssertEqual(engine, .mpv)
        assigned = []
        return retry
    }

    /// The alert button, as the view wires it: dismiss, take the ticket, record the action, then the
    /// delayed retry; `kept` counts the admitted retry's `onAdmit`.
    private func pressAlertRetry(_ handoff: PickerHandoff, _ retry: PlaybackContext,
                                 ticketAccepts: @escaping @MainActor () -> Bool = { true },
                                 kept: @escaping @MainActor () -> Void = {}) {
        handoff.pressEngineRetry(
            retry,
            dismissAlert: { self.events.append("dismiss") },
            takeTicket: { self.events.append("ticket"); return ticketAccepts },
            viewerActed: { self.events.append("acted:\($0)") },
            onAdmit: { self.events.append("admit"); kept() })
    }

    func testThePressCarriesItsTokenThroughTheEngineRetry() {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        let retry = pressAndFail(handoff)
        var admitted = 0
        pressAlertRetry(handoff, retry, kept: { admitted += 1 })
        XCTAssertTrue(assigned.isEmpty, "nothing before the delay")
        scheduled.first?.fire()
        XCTAssertEqual(assigned.count, 1)
        XCTAssertTrue(HandoffFixtures.same(assigned.first?.pressToken, t), "the retry carries the press token")
        XCTAssertEqual(assigned.first?.forcedEngine, .mpv)
        XCTAssertEqual(admitted, 1)
        XCTAssertEqual(events, ["dismiss", "ticket", "acted:engine retry", "admit"])
        XCTAssertEqual(fake.asked.count, 2, "the press and the retry each asked the gate")
        XCTAssertTrue(fake.asked.allSatisfy { $0.token.isEqual(self.t) })
    }

    func testTheRetryWaits0_35Seconds() {
        currentToken = t
        let handoff = handoff(FakeHandoffGate(openToken: t))
        pressAlertRetry(handoff, pressAndFail(handoff))
        XCTAssertEqual(scheduled.map(\.delay), [0.35])
    }

    func testARetryFiringAfterTheGateClosedIsRefused() {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        let retry = pressAndFail(handoff)
        var admitted = 0
        pressAlertRetry(handoff, retry, kept: { admitted += 1 })
        fake.move(to: .writesClosed) // a window closed the gate during the 0.35 s
        scheduled.first?.fire()
        XCTAssertTrue(assigned.isEmpty)
        XCTAssertEqual(admitted, 0, "a refused retry keeps nothing")
        XCTAssertEqual(events, ["dismiss", "ticket", "acted:engine retry"], "no onAdmit on a refusal")
        XCTAssertEqual(refused.count, 1)
    }

    func testAReturnAlertRetryCarriesTheToken() {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        handoff.pressTestStream(HandoffFixtures.testStreamContext())
        guard let pressed = assigned.first else { return XCTFail("not opened") }
        var returnFailure = failure
        returnFailure.returnRecovery = .position(30)
        guard let plan = PlaybackFailoverPolicy.returnAlert(for: pressed, failure: returnFailure, pickerVideoId: "tt1") else {
            return XCTFail("no plan")
        }
        assigned = []
        pressAlertRetry(handoff, plan.retry)
        scheduled.first?.fire()
        XCTAssertEqual(assigned.count, 1)
        XCTAssertTrue(HandoffFixtures.same(assigned.first?.pressToken, t))
    }

    func testAPressWhileTheGateIsHeldIsRefused() {
        currentToken = nil // the gate is not Open at the press
        let fake = FakeHandoffGate(openToken: t)
        handoff(fake).pressTestStream(HandoffFixtures.testStreamContext())
        XCTAssertTrue(assigned.isEmpty)
        XCTAssertTrue(fake.asked.isEmpty, "a nil token is refused without asking")
        XCTAssertEqual(refused.count, 1)
    }

    func testARefusedTicketNeverAsksTheGate() {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        let retry = pressAndFail(handoff)
        let askedBefore = fake.asked.count
        pressAlertRetry(handoff, retry, ticketAccepts: { false })
        scheduled.first?.fire()
        XCTAssertTrue(assigned.isEmpty)
        XCTAssertEqual(fake.asked.count, askedBefore)
    }

    /// The direct pick's fallback: an unstamped row carries its press token; a stamped one does not need it.
    func testAnUnstampedDirectPickUsesItsPressToken() {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        XCTAssertTrue(handoff.pressDirect(HandoffFixtures.listedContext(stamp: nil)))
        XCTAssertTrue(HandoffFixtures.same(assigned.first?.pressToken, t))
        assigned = []
        XCTAssertTrue(handoff.pressDirect(HandoffFixtures.listedContext(stamp: HandoffFixtures.stamp(t))))
        XCTAssertNil(assigned.first?.pressToken)
        currentToken = nil
        XCTAssertFalse(handoff.pressDirect(HandoffFixtures.listedContext(stamp: nil)))
    }
}
