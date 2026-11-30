import XCTest
import SharedCore
@testable import NuvioTV

/// Scope identity W5 (spec 11.4; design r2 P2-9, r3 finding 4; code review r1 #2, r2 #2): a press's
/// token travels end to end through the real press (`PickerHandoff.pressTestStream` /
/// `pressDirect`, the buttons' whole actions), the real failure-to-alert step (`EngineRetryTicket`,
/// the only way `routeFailure` and anything else can make the alert's retry) and the real alert
/// button (`PickerHandoff.pressEngineRetry`, its whole action, which takes only that ticket), to the
/// gate. Only the seams are fakes. `StreamPickerHandoffShapeTests` holds the view's buttons to those calls.
@MainActor
final class TestStreamRetryWiringTests: XCTestCase {
    private let t = HandoffFixtures.token(epoch: 3)

    private var assigned: [PlaybackContext] = []
    private var refused: [PlaybackContext] = []
    private var scheduled: [(delay: TimeInterval, fire: @MainActor () -> Void)] = []
    private var currentToken: IdentityToken?
    /// What the alert button's hooks did, in order.
    private var events: [String] = []
    private var kept: [PlaybackContext] = []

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

    /// Press the test-stream button, then fail the presented context into the manual alert, by the
    /// one call `routeFailure` makes (`PickerFailureAlert.manual`), and take the alert's ticket.
    private func pressAndFail(_ handoff: PickerHandoff) -> EngineRetryTicket? {
        handoff.pressTestStream(HandoffFixtures.testStreamContext())
        XCTAssertEqual(assigned.count, 1, "the press opens the player")
        guard let pressed = assigned.first,
              let ticket = PickerFailureAlert.manual(of: pressed, failure: failure, next: nil).retry else {
            XCTFail("no retry"); return nil
        }
        XCTAssertEqual(ticket.engine, .mpv)
        assertSameOrigin(ticket.context, pressed)
        assigned = []
        return ticket
    }

    /// The retry is the failed context itself on the other engine: the same press token and the same
    /// list stamp (review r3 #1).
    private func assertSameOrigin(_ retry: PlaybackContext, _ failed: PlaybackContext,
                                  file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertTrue(HandoffFixtures.same(retry.pressToken, failed.pressToken), "press token", file: file, line: line)
        XCTAssertEqual(retry.requestStamp?.requestId, failed.requestStamp?.requestId, "list stamp", file: file, line: line)
        XCTAssertEqual(retry.requestStamp == nil, failed.requestStamp == nil, file: file, line: line)
        XCTAssertEqual(retry.streamKey, failed.streamKey, file: file, line: line)
        XCTAssertEqual(retry.url, failed.url, file: file, line: line)
        XCTAssertEqual(retry.listedStream == nil, failed.listedStream == nil, file: file, line: line)
    }

    /// The alert button, as the view wires it.
    private func pressAlertRetry(_ handoff: PickerHandoff, _ ticket: EngineRetryTicket,
                                 listAccepts: @escaping @MainActor () -> Bool = { true }) {
        handoff.pressEngineRetry(
            ticket,
            dismissAlert: { self.events.append("dismiss") },
            takeListTicket: { _ in self.events.append("ticket"); return listAccepts },
            viewerActed: { self.events.append("acted:\($0)") },
            onAdmit: { self.events.append("admit"); self.kept.append($0) })
    }

    func testThePressCarriesItsTokenThroughTheEngineRetry() throws {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        let ticket = try XCTUnwrap(pressAndFail(handoff))
        pressAlertRetry(handoff, ticket)
        XCTAssertTrue(assigned.isEmpty, "nothing before the delay")
        scheduled.first?.fire()
        XCTAssertEqual(assigned.count, 1, "exactly one player")
        XCTAssertTrue(HandoffFixtures.same(assigned.first?.pressToken, t), "the retry carries the press token")
        XCTAssertEqual(assigned.first?.forcedEngine, .mpv)
        XCTAssertEqual(assigned.first?.resumeAtSec, 42)
        XCTAssertEqual(events, ["dismiss", "ticket", "acted:engine retry", "admit"])
        XCTAssertEqual(kept.count, 1)
        XCTAssertEqual(fake.asked.count, 2, "the press and the retry each asked the gate")
        XCTAssertTrue(fake.asked.allSatisfy { $0.token.isEqual(self.t) })
    }

    func testTheRetryWaits0_35Seconds() throws {
        currentToken = t
        let handoff = handoff(FakeHandoffGate(openToken: t))
        pressAlertRetry(handoff, try XCTUnwrap(pressAndFail(handoff)))
        XCTAssertEqual(scheduled.map(\.delay), [0.35])
    }

    func testARetryFiringAfterTheGateClosedIsRefused() throws {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        pressAlertRetry(handoff, try XCTUnwrap(pressAndFail(handoff)))
        fake.move(to: .writesClosed) // a window closed the gate during the 0.35 s
        scheduled.first?.fire()
        XCTAssertTrue(assigned.isEmpty)
        XCTAssertTrue(kept.isEmpty, "a refused retry keeps nothing")
        XCTAssertEqual(events, ["dismiss", "ticket", "acted:engine retry"], "no onAdmit on a refusal")
        XCTAssertEqual(refused.count, 1)
    }

    func testAReturnAlertRetryCarriesTheToken() throws {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        handoff.pressTestStream(HandoffFixtures.testStreamContext())
        let pressed = try XCTUnwrap(assigned.first)
        var returnFailure = failure
        returnFailure.returnRecovery = .position(30)
        let alert = try XCTUnwrap(PickerFailureAlert.returnFailure(of: pressed, failure: returnFailure,
                                                                   pickerVideoId: "tt1", next: { nil }))
        let ticket = try XCTUnwrap(alert.retry)
        XCTAssertEqual(ticket.engine, .mpv)
        assertSameOrigin(ticket.context, pressed)
        XCTAssertEqual(alert.attempt, pressed.attempt + 1)
        assigned = []
        pressAlertRetry(handoff, ticket)
        scheduled.first?.fire()
        XCTAssertEqual(assigned.count, 1)
        XCTAssertTrue(HandoffFixtures.same(assigned.first?.pressToken, t))
    }

    /// A listed row's engine retry goes through the same ticket and keeps its list stamp: the reopen
    /// is checked on that stamp, the list ticket is taken from it, and a moved gate refuses it.
    func testAListedRetryKeepsItsStamp() throws {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        let stamp = HandoffFixtures.stamp(t)
        XCTAssertTrue(handoff.pressDirect(HandoffFixtures.listedContext(stamp: stamp)))
        let pressed = try XCTUnwrap(assigned.first)
        let ticket = try XCTUnwrap(PickerFailureAlert.manual(of: pressed, failure: failure, next: nil).retry)
        assertSameOrigin(ticket.context, pressed)
        XCTAssertEqual(ticket.context.requestStamp?.requestId, stamp.requestId)
        assigned = []
        var listTicketFrom: PlaybackContext?
        handoff.pressEngineRetry(ticket, dismissAlert: {}, takeListTicket: { ctx in listTicketFrom = ctx; return { true } },
                                 viewerActed: { _ in }, onAdmit: { _ in })
        XCTAssertEqual(listTicketFrom?.requestStamp?.requestId, stamp.requestId, "the list ticket is the row's list")
        scheduled.first?.fire()
        XCTAssertEqual(assigned.first?.requestStamp?.requestId, stamp.requestId)
        XCTAssertNil(assigned.first?.pressToken, "a stamped row is checked on its stamp")

        assigned = []; scheduled = []
        handoff.pressEngineRetry(ticket, dismissAlert: {}, takeListTicket: { _ in { true } },
                                 viewerActed: { _ in }, onAdmit: { _ in })
        fake.move(to: .barrierInProgress)
        scheduled.first?.fire()
        XCTAssertTrue(assigned.isEmpty)
    }

    func testAPressWhileTheGateIsHeldIsRefused() {
        currentToken = nil // the gate is not Open at the press
        let fake = FakeHandoffGate(openToken: t)
        handoff(fake).pressTestStream(HandoffFixtures.testStreamContext())
        XCTAssertTrue(assigned.isEmpty)
        XCTAssertTrue(fake.asked.isEmpty, "a nil token is refused without asking")
        XCTAssertEqual(refused.count, 1)
    }

    func testARefusedListTicketNeverAsksTheGate() throws {
        currentToken = t
        let fake = FakeHandoffGate(openToken: t)
        let handoff = handoff(fake)
        let ticket = try XCTUnwrap(pressAndFail(handoff))
        let askedBefore = fake.asked.count
        pressAlertRetry(handoff, ticket, listAccepts: { false })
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
