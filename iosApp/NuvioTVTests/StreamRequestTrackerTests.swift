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

    // MARK: - Review r3 #3/#4: the action point

    /// Every phase (and no request) × rows own or not × every check result, first try and after the
    /// retry: the decision, whether the check was asked (and with what), and the next phase.
    func testActionPointExhaustive() {
        let phases: [StreamRequestPhase?] = [nil, .settling, .loading, .checking,
                                             .finished(.loaded), .finished(.silent), .finished(.failed)]
        let results: [AddonSettledCheckResult] = [.ready, .changed, .identityChanged]
        for retried in [false, true] {
            for phase in phases {
                if retried, phase == nil { continue }
                if retried, case .finished(.silent)? = phase { continue }
                if retried, case .finished(.failed)? = phase { continue }
                for own in [false, true] {
                    for result in results {
                        var t: Tracker
                        if let phase { t = tracker(in: phase, retried: retried).0 } else { t = Tracker() }
                        var asked: [(Int, Int64, Int64)] = []
                        let decision = t.checkAction(rowsAreOwn: own) { token, generation, revision in
                            asked.append((token, generation, revision))
                            return result
                        }
                        let label = "\(String(describing: phase)) own=\(own) \(result) retried=\(retried)"
                        let checked: Bool
                        switch phase {
                        case nil, .settling?, .checking?, .finished(.silent)?, .finished(.failed)?: checked = false
                        case .loading?: checked = own
                        case .finished(.loaded)?: checked = true
                        }
                        XCTAssertEqual(asked.count, checked ? 1 : 0, label)
                        if checked {
                            // The tracker() fixture settles at (2, 1) with token 1.
                            XCTAssertEqual(asked.first?.0, 1, label)
                            XCTAssertEqual(asked.first?.1, 2, label)
                            XCTAssertEqual(asked.first?.2, 1, label)
                        }
                        let expected: StreamActionDecision
                        let nextPhase: StreamRequestPhase?
                        if phase == nil {
                            (expected, nextPhase) = (.proceed, nil)
                        } else if !checked {
                            (expected, nextPhase) = (.ignore, phase)
                        } else {
                            switch result {
                            case .ready: (expected, nextPhase) = (.proceed, phase)
                            case .identityChanged: (expected, nextPhase) = (.finish(.silent), .finished(.silent))
                            case .changed:
                                (expected, nextPhase) = retried ? (.finish(.failed), .finished(.failed)) : (.reload, .settling)
                            }
                        }
                        XCTAssertEqual(decision, expected, label)
                        XCTAssertEqual(t.phase, nextPhase, label)
                        if decision == .reload {
                            XCTAssertEqual(t.current?.retried, true, label)
                            XCTAssertNil(t.current?.generation, "\(label): the stale generation is dropped")
                        }
                    }
                }
            }
        }
    }

    /// The action point's reload is the request's one reload: the re-settle loads with `retry`, and
    /// a later Changed (at the completion or at another action) fails; the token never changes.
    func testActionPointReloadIsTheOneReload() {
        var t = Tracker()
        let id = t.begin(token: 4)
        _ = t.handle(.settle(.settled(generation: 1, revision: 0)), requestId: id)
        XCTAssertEqual(t.checkAction(rowsAreOwn: true) { _, _, _ in .ready }, .proceed)
        XCTAssertEqual(t.phase, .loading, "an action is never the completion point")
        XCTAssertEqual(t.checkAction(rowsAreOwn: true) { _, _, _ in .changed }, .reload)
        XCTAssertEqual(t.handle(.completed, requestId: id), .ignore, "no completion while re-settling")
        XCTAssertEqual(t.handle(.settle(.settled(generation: 2, revision: 0)), requestId: id), .load(retry: true))
        XCTAssertEqual(t.handle(.completed, requestId: id), .check(generation: 2, revision: 0))
        XCTAssertEqual(t.handle(.check(.ready), requestId: id), .finish(.loaded))
        XCTAssertEqual(t.checkAction(rowsAreOwn: false) { token, g, _ in XCTAssertEqual(token, 4); XCTAssertEqual(g, 2); return .changed },
                       .finish(.failed), "a loaded result is checked whatever produced the rows")
    }

    // MARK: - Review r4 #1: held actions

    /// The stamp exists exactly while the request has rows to act on, and names them.
    func testStampOnlyWhileTheRequestHasAResult() {
        let phases: [StreamRequestPhase] = [.settling, .loading, .checking,
                                            .finished(.loaded), .finished(.silent), .finished(.failed)]
        for phase in phases {
            let (t, id) = tracker(in: phase)
            switch phase {
            case .loading, .finished(.loaded):
                XCTAssertEqual(t.stamp?.requestId, id, "\(phase)")
                XCTAssertEqual(t.stamp?.token, 1, "\(phase)")
                XCTAssertEqual(t.stamp?.generation, 2, "\(phase)")
                XCTAssertEqual(t.stamp?.revision, 1, "\(phase)")
            default:
                XCTAssertNil(t.stamp, "\(phase)")
            }
        }
        XCTAssertNil(Tracker().stamp)
    }

    /// Every tracker state a held stamp can meet (its own request in every phase, first try and
    /// after the retry; its request re-settled and reloaded at other values; another request; no
    /// request) × every check result: the decision, what the check was asked with, the next phase.
    /// Break: drop the direct check in `checkHeldAction` (proceed when the stamp is not the current
    /// result) → a held pick of a list that changed after its request was left proceeds.
    func testHeldActionExhaustive() {
        enum Where: CustomStringConvertible {
            case own(StreamRequestPhase, retried: Bool)
            case reloadedSince
            case anotherRequest
            case noRequest
            var description: String {
                switch self {
                case let .own(phase, retried): return "own \(phase) retried=\(retried)"
                case .reloadedSince: return "reloaded since"
                case .anotherRequest: return "another request"
                case .noRequest: return "no request"
                }
            }
        }
        var places: [Where] = [.reloadedSince, .anotherRequest, .noRequest]
        for phase in [StreamRequestPhase.settling, .loading, .checking, .finished(.loaded),
                      .finished(.silent), .finished(.failed)] {
            places.append(.own(phase, retried: false))
            if phase == .loading || phase == .finished(.loaded) { places.append(.own(phase, retried: true)) }
        }
        let held = StreamRequestStamp(requestId: UUID(), token: 1, generation: 2, revision: 1)
        for place in places {
            for result in [AddonSettledCheckResult.ready, .changed, .identityChanged] {
                var t = Tracker()
                var stamp = held
                var matchesCurrent = false
                switch place {
                case let .own(phase, retried):
                    let (fixture, id) = tracker(in: phase, retried: retried)
                    t = fixture
                    // The stamp the rows were handed under: the request's own (2, 1) read.
                    stamp = StreamRequestStamp(requestId: id, token: 1, generation: 2, revision: 1)
                    matchesCurrent = phase == .loading || phase == .finished(.loaded)
                case .reloadedSince:
                    let id = t.begin(token: 1)
                    stamp = StreamRequestStamp(requestId: id, token: 1, generation: 2, revision: 1)
                    _ = t.handle(.settle(.settled(generation: 3, revision: 0)), requestId: id)
                case .anotherRequest:
                    let id = t.begin(token: 1)
                    _ = t.handle(.settle(.settled(generation: 2, revision: 1)), requestId: id)
                case .noRequest:
                    break
                }
                let before = t.phase
                var asked: [(Int, Int64, Int64)] = []
                let decision = t.checkHeldAction(stamp) { token, g, r in asked.append((token, g, r)); return result }
                let label = "\(place) \(result)"
                XCTAssertEqual(asked.count, 1, "\(label): asked exactly once")
                XCTAssertEqual(asked.first?.1, 2, label)
                XCTAssertEqual(asked.first?.2, 1, label)
                let retried: Bool = { if case let .own(_, r) = place { return r }; return false }()
                let expected: StreamActionDecision
                let nextPhase: StreamRequestPhase?
                if matchesCurrent {
                    switch result {
                    case .ready: (expected, nextPhase) = (.proceed, before)
                    case .identityChanged: (expected, nextPhase) = (.finish(.silent), .finished(.silent))
                    case .changed:
                        (expected, nextPhase) = retried ? (.finish(.failed), .finished(.failed)) : (.reload, .settling)
                    }
                } else {
                    (expected, nextPhase) = (result == .ready ? .proceed
                                             : .drop(result == .changed ? .listChanged : .identityChanged), before)
                }
                XCTAssertEqual(decision, expected, label)
                XCTAssertEqual(t.phase, nextPhase, "\(label): the tracker moves only for its own current result")
            }
        }
    }

    /// Review r5 #1: the one mapping of an action-point decision to a walk pick's verdict, every
    /// decision and phase. An identity change (`finish(.silent)`, `drop(.identityChanged)`, an
    /// ignore of a request that already ended silently) is never reported as a list change.
    /// Break: map `finish(.silent)` / `drop(.identityChanged)` to `.listChanged` → this fails.
    func testPickVerdictKeepsTheIdentityReason() {
        let phases: [StreamRequestPhase?] = [nil, .settling, .loading, .checking, .finished(.loaded),
                                             .finished(.silent), .finished(.failed)]
        let decisions: [StreamActionDecision] = [.proceed, .ignore, .reload, .finish(.silent), .finish(.failed),
                                                 .finish(.loaded), .drop(.listChanged), .drop(.identityChanged),
                                                 .drop(.failed)]
        for phase in phases {
            for decision in decisions {
                let expected: StreamPickVerdict
                switch decision {
                case .proceed: expected = .stands
                case .finish(.silent), .drop(.identityChanged): expected = .dropped(.identityChanged)
                case .ignore where phase == .finished(.silent): expected = .dropped(.identityChanged)
                // Review r6 #3: a request that ended failed keeps that reason.
                case .finish(.failed), .drop(.failed): expected = .dropped(.failed)
                case .ignore where phase == .finished(.failed): expected = .dropped(.failed)
                default: expected = .dropped(.listChanged)
                }
                XCTAssertEqual(decision.pickVerdict(phaseAfter: phase), expected, "\(decision) \(String(describing: phase))")
            }
        }
    }

    // MARK: - Review r6 #1/#2/#6: the resolve ticket

    /// Every input of `StreamResolveTicket.acceptance`: the owner's generation (the ticket's, or
    /// moved: left or superseded) × the owner here or moved on × the ticket's check (none, a held
    /// nil, a held stamp, the owner's own) × every recheck answer: the acceptance, and whether the
    /// recheck ran and with which stamp. Breaks: drop the generation check → a left picker's result
    /// plays; recheck a held nil against the current request → a pick holding no list plays.
    func testResolveAcceptanceExhaustive() {
        typealias Ticket = StreamResolveTicket<Int>
        let held = StreamRequestStamp(requestId: UUID(), token: 1, generation: 2, revision: 1)
        let checks: [(String, Ticket.Check)] = [("none", .none), ("held nil", .held(nil)), ("held", .held(held)),
                                                ("owner", .owner)]
        let answers: [StreamActionDecision] = [.proceed, .ignore, .reload, .finish(.silent), .finish(.failed),
                                               .drop(.listChanged), .drop(.identityChanged), .drop(.failed)]
        for sameGeneration in [true, false] {
            for here in [true, false] {
                for (name, check) in checks {
                    for answer in answers {
                        let ticket = Ticket(check: check, generation: 4)
                        var asked: [StreamRequestStamp<Int>?] = []
                        let acceptance = ticket.acceptance(ownerGeneration: sameGeneration ? 4 : 5, ownerHere: here) {
                            asked.append($0)
                            return answer
                        }
                        let label = "same=\(sameGeneration) here=\(here) \(name) \(answer)"
                        let expected: StreamResolveAcceptance
                        var rechecks = false
                        if !sameGeneration {
                            expected = .gone
                        } else if !here {
                            expected = .left
                        } else {
                            switch check {
                            case .none: expected = .accept
                            case .held(nil): expected = .dropped(.drop(.listChanged))
                            case .held, .owner:
                                rechecks = true
                                expected = answer == .proceed ? .accept : .dropped(answer)
                            }
                        }
                        XCTAssertEqual(acceptance, expected, label)
                        XCTAssertEqual(asked.count, rechecks ? 1 : 0, "\(label): rechecked at most once, only when it may act")
                        if rechecks, case .held = check { XCTAssertEqual(asked.first ?? nil, held, label) }
                        if rechecks, case .owner = check { XCTAssertNil(asked.first ?? nil, label) }
                    }
                }
            }
        }
    }

    /// The tracker's acceptance carries out the held check on its own current result: a change
    /// runs the request's one reload (settling), an identity change its silent end; a stamp of a
    /// request that is no longer current is checked against its own list and moves nothing.
    /// Break: accept on the generation alone (no recheck) → the changed list's result is accepted.
    func testTrackerAcceptanceRechecksTheHeldList() {
        let (fixture, id) = tracker(in: .finished(.loaded))
        let stamp = StreamRequestStamp(requestId: id, token: 1, generation: 2, revision: 1)
        let ticket = StreamResolveTicket<Int>(check: .held(stamp), generation: 1)
        var t = fixture
        XCTAssertEqual(t.acceptResolved(ticket, ownerGeneration: 1) { _, _, _ in .ready }, .accept)
        XCTAssertEqual(t.phase, .finished(.loaded))
        XCTAssertEqual(t.acceptResolved(ticket, ownerGeneration: 1) { _, _, _ in .changed }, .dropped(.reload))
        XCTAssertEqual(t.phase, .settling, "the request runs its one reload")
        t = fixture
        XCTAssertEqual(t.acceptResolved(ticket, ownerGeneration: 1) { _, _, _ in .identityChanged },
                       .dropped(.finish(.silent)))
        XCTAssertEqual(t.phase, .finished(.silent))
        t = Tracker()
        _ = t.begin(token: 1)
        XCTAssertEqual(t.acceptResolved(ticket, ownerGeneration: 1) { _, _, _ in .changed }, .dropped(.drop(.listChanged)))
        XCTAssertEqual(t.phase, .settling, "another request is untouched")
        XCTAssertEqual(t.acceptResolved(ticket, ownerGeneration: 2) { _, _, _ in
            XCTFail("a gone ticket is never rechecked"); return .ready }, .gone)
    }
}
