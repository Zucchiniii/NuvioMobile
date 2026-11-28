import XCTest
@testable import NuvioTV

/// Scope identity W3a (spec 9.2.6, P21g): the pure request decision both Swift owners drive.
/// Exhaustive over phase × event, plus the paths of the spec's table end to end.
final class StreamRequestTrackerTests: XCTestCase {

    private typealias Tracker = StreamRequestTracker<Int>

    private static let allEvents: [StreamRequestEvent] = [
        .settle(.settled(generation: 7, revision: 3)), .settle(.identityChanged), .settle(.timedOut),
        .settle(.cancelled), .completed, .check(.ready), .check(.changed), .check(.identityChanged),
    ]

    /// A tracker whose current request is in `phase` (reached through real transitions).
    private func tracker(in phase: StreamRequestPhase, retried: Bool = false) -> (Tracker, UUID) {
        var t = Tracker()
        let id = t.begin(token: 1)
        if retried {
            _ = t.handle(.settle(.settled(generation: 1, revision: 0)), requestId: id)
            _ = t.handle(.completed, requestId: id)
            _ = t.handle(.check(.changed), requestId: id)
        }
        switch phase {
        case .settling: break
        case .loading:
            _ = t.handle(.settle(.settled(generation: 2, revision: 1)), requestId: id)
        case .checking:
            _ = t.handle(.settle(.settled(generation: 2, revision: 1)), requestId: id)
            _ = t.handle(.completed, requestId: id)
        case let .finished(outcome):
            switch outcome {
            case .loaded:
                _ = t.handle(.settle(.settled(generation: 2, revision: 1)), requestId: id)
                _ = t.handle(.completed, requestId: id)
                _ = t.handle(.check(.ready), requestId: id)
            case .silent: _ = t.handle(.settle(.identityChanged), requestId: id)
            case .failed: _ = t.handle(.settle(.timedOut), requestId: id)
            }
        }
        XCTAssertEqual(t.phase, phase)
        return (t, id)
    }

    /// Every (phase, event) pair, first try and after the retry: the action and the next phase.
    func testExhaustiveTransitionTable() {
        let phases: [StreamRequestPhase] = [.settling, .loading, .checking,
                                            .finished(.loaded), .finished(.silent), .finished(.failed)]
        for retried in [false, true] {
            for phase in phases {
                if retried, case .finished = phase { continue }
                for event in Self.allEvents {
                    var (t, id) = tracker(in: phase, retried: retried)
                    let action = t.handle(event, requestId: id)
                    let (expectedAction, expectedPhase) = expected(phase, event, retried: retried)
                    XCTAssertEqual(action, expectedAction, "\(phase) + \(event), retried=\(retried)")
                    XCTAssertEqual(t.phase, expectedPhase, "\(phase) + \(event), retried=\(retried)")
                }
            }
        }
    }

    private func expected(_ phase: StreamRequestPhase, _ event: StreamRequestEvent,
                          retried: Bool) -> (StreamRequestAction, StreamRequestPhase) {
        switch (phase, event) {
        case (.settling, .settle(.settled)): return (.load(retry: retried), .loading)
        case (.settling, .settle(.identityChanged)), (.settling, .settle(.cancelled)):
            return (.finish(.silent), .finished(.silent))
        case (.settling, .settle(.timedOut)): return (.finish(.failed), .finished(.failed))
        case (.loading, .completed):
            // The tracker() fixture settles at (2, 1).
            return (.check(generation: 2, revision: 1), .checking)
        case (.checking, .check(.ready)): return (.finish(.loaded), .finished(.loaded))
        case (.checking, .check(.identityChanged)): return (.finish(.silent), .finished(.silent))
        case (.checking, .check(.changed)):
            return retried ? (.finish(.failed), .finished(.failed)) : (.awaitSettle, .settling)
        default: return (.ignore, phase)
        }
    }

    /// No event of any request but the current one does anything, in any phase.
    func testEveryEventOfAnotherRequestIsIgnored() {
        let phases: [StreamRequestPhase] = [.settling, .loading, .checking, .finished(.loaded)]
        for phase in phases {
            for event in Self.allEvents {
                var (t, _) = tracker(in: phase)
                XCTAssertEqual(t.handle(event, requestId: UUID()), .ignore, "\(phase) + \(event)")
                XCTAssertEqual(t.phase, phase)
            }
        }
    }

    func testSupersededAndCancelledRequestsReportNothing() {
        var t = Tracker()
        let first = t.begin(token: 1)
        let second = t.begin(token: 2)
        for event in Self.allEvents { XCTAssertEqual(t.handle(event, requestId: first), .ignore) }
        XCTAssertEqual(t.token(of: second), 2)
        XCTAssertNil(t.token(of: first))
        t.cancel()
        for event in Self.allEvents { XCTAssertEqual(t.handle(event, requestId: second), .ignore) }
        XCTAssertNil(t.current)
    }

    /// One reload in total: the second Changed fails; the re-settle's values are the ones checked.
    func testOneReloadThenFailure() {
        var t = Tracker()
        let id = t.begin(token: 5)
        XCTAssertEqual(t.handle(.settle(.settled(generation: 1, revision: 0)), requestId: id), .load(retry: false))
        XCTAssertEqual(t.handle(.completed, requestId: id), .check(generation: 1, revision: 0))
        XCTAssertEqual(t.handle(.check(.changed), requestId: id), .awaitSettle)
        XCTAssertEqual(t.current?.retried, true)
        XCTAssertNil(t.current?.generation, "the stale generation is dropped before the re-settle")
        XCTAssertEqual(t.handle(.completed, requestId: id), .ignore, "no completion while re-settling")
        XCTAssertEqual(t.handle(.settle(.settled(generation: 2, revision: 4)), requestId: id), .load(retry: true))
        XCTAssertEqual(t.handle(.completed, requestId: id), .check(generation: 2, revision: 4))
        XCTAssertEqual(t.handle(.check(.changed), requestId: id), .finish(.failed))
        XCTAssertEqual(t.token(of: id), 5, "the token is the one captured at the start, retry included")
    }

    func testIdentityChangedAfterTheRetryIsSilentNotAFailure() {
        var t = Tracker()
        let id = t.begin(token: 1)
        _ = t.handle(.settle(.settled(generation: 1, revision: 0)), requestId: id)
        _ = t.handle(.completed, requestId: id)
        _ = t.handle(.check(.changed), requestId: id)
        _ = t.handle(.settle(.settled(generation: 2, revision: 0)), requestId: id)
        _ = t.handle(.completed, requestId: id)
        XCTAssertEqual(t.handle(.check(.identityChanged), requestId: id), .finish(.silent))
    }

    func testTimedOutAtTheReSettleFails() {
        var t = Tracker()
        let id = t.begin(token: 1)
        _ = t.handle(.settle(.settled(generation: 1, revision: 0)), requestId: id)
        _ = t.handle(.completed, requestId: id)
        _ = t.handle(.check(.changed), requestId: id)
        XCTAssertEqual(t.handle(.settle(.timedOut), requestId: id), .finish(.failed))
    }

    func testRebaseOnlyWhileLoadingAndOnlyForTheCurrentRequest() {
        var t = Tracker()
        let id = t.begin(token: 1)
        t.rebase(generation: 9, revision: 9, requestId: id)
        XCTAssertNil(t.current?.generation, "settling: no rebase")
        _ = t.handle(.settle(.settled(generation: 2, revision: 1)), requestId: id)
        t.rebase(generation: 1, revision: 0, requestId: UUID())
        XCTAssertEqual(t.current?.generation, 2, "another request: no rebase")
        t.rebase(generation: 1, revision: 0, requestId: id)
        XCTAssertEqual(t.handle(.completed, requestId: id), .check(generation: 1, revision: 0))
    }
}
