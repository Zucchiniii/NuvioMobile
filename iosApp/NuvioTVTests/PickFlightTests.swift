import XCTest
@testable import NuvioTV

/// Scope identity W3a, focused check 2, findings 3 and 3b: `PickFlight`, the stream picker's one
/// owner of the pick in flight. The decision table exhaustively (state × event); every sequence of
/// presses and completions up to six events against the invariant (with the real
/// `StreamResolveTicket` acceptance for the generation check); and Codex's two sequences by name.
final class PickFlightTests: XCTestCase {

    // MARK: - The decision table

    private enum State: CaseIterable { case idle, resolving, handingOff }

    private enum Event: CaseIterable {
        case startPlayNow, startResolve, startHandOff
        case finishOwn, finishStale, continueOwn, continueStale, supersedeAll
    }

    /// A flight in `state`, reached through real calls; its owner's id (nil when idle).
    private func flight(_ state: State) -> (PickFlight, PickFlight.ID?) {
        var f = PickFlight()
        let id: PickFlight.ID?
        switch state {
        case .idle: id = nil
        case .resolving: id = f.start(.resolve(spinnerKey: "a")) { () }?.id
        case .handingOff: id = f.start(.handOff(spinnerKey: "a")) { () }?.id
        }
        return (f, id)
    }

    /// Every (state, event): the return, whether a ticket was made, and the owner after. Breaks:
    /// admit `.resolve` while resolving (base refused it) → (resolving, startResolve) fails; make
    /// the ticket before the admission check in `start` → every refused row reports a ticket;
    /// drop the `owns` check in `finish` → (resolving/handingOff, finishStale) clears the owner.
    func testDecisionTableIsExhaustive() {
        for state in State.allCases {
            for event in Event.allCases {
                let (initial, ownId) = flight(state)
                var f = initial
                let before = f.owner
                var tickets = 0
                let label = "\(state) + \(event)"
                switch event {
                case .startPlayNow, .startResolve, .startHandOff:
                    let press: PickFlight.Press = event == .startPlayNow ? .playNow
                        : event == .startResolve ? .resolve(spinnerKey: "b") : .handOff(spinnerKey: "b")
                    let admitted: Bool
                    switch (state, event) {
                    case (.idle, _), (_, .startPlayNow), (.resolving, .startHandOff): admitted = true
                    default: admitted = false
                    }
                    XCTAssertEqual(f.admits(press), admitted, label)
                    let started = f.start(press) { () -> Int in tickets += 1; return 0 }
                    XCTAssertEqual(started != nil, admitted, label)
                    XCTAssertEqual(tickets, admitted ? 1 : 0, "\(label): a ticket iff started")
                    if !admitted {
                        XCTAssertEqual(f.owner, before, "\(label): a refused press changed the flight")
                    } else if event == .startPlayNow {
                        XCTAssertNil(f.owner, label)
                    } else {
                        XCTAssertEqual(f.owner?.id, started?.id, label)
                        let phase: PickFlight.Phase = event == .startResolve ? .resolving : .handingOff
                        XCTAssertEqual(f.owner?.phase, phase, label)
                        XCTAssertEqual(f.spinnerKey, "b", label)
                        XCTAssertNotEqual(started?.id, ownId, "\(label): a fresh id")
                    }
                case .finishOwn:
                    XCTAssertEqual(f.finish(ownId ?? 999), state != .idle, label)
                    XCTAssertNil(f.owner, label)
                case .finishStale:
                    XCTAssertFalse(f.finish(999), label)
                    XCTAssertEqual(f.owner, before, "\(label): a stale finish changed the flight")
                case .continueOwn:
                    XCTAssertEqual(f.continueAsHandOff(ownId ?? 999, spinnerKey: "c"), state == .resolving, label)
                    if state == .resolving {
                        XCTAssertEqual(f.owner, PickFlight.Owner(id: ownId!, phase: .handingOff, spinnerKey: "c"), label)
                    } else {
                        XCTAssertEqual(f.owner, before, label)
                    }
                case .continueStale:
                    XCTAssertFalse(f.continueAsHandOff(999, spinnerKey: "c"), label)
                    XCTAssertEqual(f.owner, before, label)
                case .supersedeAll:
                    f.supersedeAll()
                    XCTAssertNil(f.owner, label)
                    XCTAssertNil(f.spinnerKey, label)
                }
            }
        }
    }

    // MARK: - Every sequence against the invariant

    /// The picker's press paths (`StreamPickerView`): a direct row in the built-in player, a
    /// debrid / YouTube row in the built-in player or an external one, a direct row in an
    /// external player (the first-play auto hand-off takes the same route).
    private enum Kind: CaseIterable { case internalDirect, internalResolve, externalResolve, externalDirect }

    private enum Step: Equatable {
        /// A resolve out; `external`: an accepted result goes on as a hand-off.
        case resolve(external: Bool)
        /// An external hand-off waiting for subtitles or the runtime.
        case handOffWait
    }

    private enum Outcome: Equatable { case opened, failed, dropped }

    private enum Input {
        case press(Kind)
        /// The oldest (or newest) asynchronous step out completes; `ok`: a resolve found a link.
        case complete(oldest: Bool, ok: Bool)
    }

    private static let alphabet: [Input] = Kind.allCases.map { Input.press($0) } + [
        Input.complete(oldest: true, ok: true), Input.complete(oldest: true, ok: false),
        Input.complete(oldest: false, ok: true),
    ]

    /// The picker's routing as `StreamPickerView` does it, over `PickFlight` and the real ticket.
    /// No identity or list change (every recheck proceeds) and the picker stays up until something
    /// opens (an open covers or closes it: the view supersedes every pick and moves the generation).
    private struct Sim {
        struct Op {
            let press: Int
            let id: PickFlight.ID
            let ticket: StreamResolveTicket<Int>
            let step: Step
        }

        var flight = PickFlight()
        var generation = 0
        var covered = false
        var kinds: [Kind] = []
        var refused: Set<Int> = []
        var outcomes: [Int: Outcome] = [:]
        var pending: [Op] = []
        var violations: [String] = []

        private mutating func start(_ press: PickFlight.Press) -> PickFlight.Started<StreamResolveTicket<Int>>? {
            var generation = self.generation
            let started = flight.start(press) { () -> StreamResolveTicket<Int> in
                generation += 1
                return StreamResolveTicket(check: .none, generation: generation)
            }
            self.generation = generation
            return started
        }

        private mutating func end(_ press: Int, _ outcome: Outcome) {
            if let earlier = outcomes[press] { violations.append("press \(press) ended twice (\(earlier), \(outcome))") }
            outcomes[press] = outcome
            if outcome == .opened {
                covered = true
                // The player presents (or the hand-off closes the picker): every pick is superseded.
                flight.supersedeAll()
                generation += 1
            }
        }

        private func accepts(_ ticket: StreamResolveTicket<Int>) -> Bool {
            ticket.acceptance(ownerGeneration: generation) { _ in .proceed } == .accept
        }

        /// False when the input cannot happen (a press once something opened).
        mutating func apply(_ input: Input) -> Bool {
            switch input {
            case let .press(kind):
                guard !covered else { return false }
                let index = kinds.count
                kinds.append(kind)
                let before = generation
                let key = "row\(index)"
                switch kind {
                case .internalDirect:
                    flight.playNow()
                    end(index, .opened)
                case .internalResolve, .externalResolve:
                    if let pick = start(.resolve(spinnerKey: key)) {
                        pending.append(Op(press: index, id: pick.id, ticket: pick.ticket,
                                          step: .resolve(external: kind == .externalResolve)))
                    } else {
                        refused.insert(index)
                    }
                case .externalDirect:
                    if let pick = start(.handOff(spinnerKey: key)) {
                        pending.append(Op(press: index, id: pick.id, ticket: pick.ticket, step: .handOffWait))
                    } else {
                        refused.insert(index)
                    }
                }
                if refused.contains(index), generation != before {
                    violations.append("refused press \(index) moved the generation")
                }
            case let .complete(oldest, ok):
                guard !pending.isEmpty else { return true }
                let op = oldest ? pending.removeFirst() : pending.removeLast()
                switch op.step {
                case .resolve(external: false):
                    // `internalPlay`: the pick finishes first; a superseded one changes nothing.
                    guard flight.finish(op.id) else { end(op.press, .dropped); return true }
                    guard !covered, accepts(op.ticket) else { end(op.press, .dropped); return true }
                    end(op.press, ok ? .opened : .failed)
                case .resolve(external: true):
                    // `externalPlay`: only the pick in flight goes on (as the hand-off).
                    guard flight.owns(op.id) else { end(op.press, .dropped); return true }
                    guard !covered, accepts(op.ticket) else {
                        flight.finish(op.id)
                        end(op.press, .dropped)
                        return true
                    }
                    guard ok else {
                        flight.finish(op.id)
                        end(op.press, .failed)
                        return true
                    }
                    _ = flight.continueAsHandOff(op.id, spinnerKey: "row\(op.press)")
                    pending.append(Op(press: op.press, id: op.id, ticket: op.ticket, step: .handOffWait))
                case .handOffWait:
                    guard flight.finish(op.id), !covered, accepts(op.ticket) else {
                        end(op.press, .dropped)
                        return true
                    }
                    end(op.press, .opened)
                }
            }
            return true
        }

        /// Every step still out completes (oldest first, each resolve finding a link).
        mutating func drain() {
            while !pending.isEmpty { _ = apply(.complete(oldest: true, ok: true)) }
        }

        /// The invariant, once everything has completed.
        func check() -> [String] {
            var found = violations
            let started = (0..<kinds.count).filter { !refused.contains($0) }
            for press in 0..<kinds.count {
                if refused.contains(press) {
                    if outcomes[press] != nil { found.append("refused press \(press) has an outcome") }
                    continue
                }
                guard let outcome = outcomes[press] else { found.append("press \(press) never ended"); continue }
                if outcome == .dropped, !started.contains(where: { $0 > press }) {
                    found.append("press \(press) dropped with no later started press")
                }
            }
            if outcomes.values.filter({ $0 == .opened }).count > 1 { found.append("two opened") }
            if let latest = started.last, let outcome = outcomes[latest], outcome == .dropped {
                found.append("the latest started press \(latest) was dropped")
            }
            return found
        }
    }

    private func explore(_ sim: Sim, depth: Int, path: [Input], count: inout Int, failures: inout [String]) {
        var drained = sim
        drained.drain()
        count += 1
        let problems = drained.check()
        if !problems.isEmpty, failures.count < 5 {
            failures.append("\(path): \(problems)")
        }
        guard depth < 6 else { return }
        for input in Self.alphabet {
            var next = sim
            guard next.apply(input) else { continue }
            explore(next, depth: depth + 1, path: path + [input], count: &count, failures: &failures)
        }
    }

    /// Every sequence of up to six presses and completions (7 inputs: the four press kinds; the
    /// oldest step completing with a link or failing; the newest completing): 41,805 reachable
    /// sequences (of the 137,257 strings, those that press after an open cannot happen). Each is
    /// drained and must
    /// hold: a started press ends exactly once (opened, its own failure, or dropped only when a
    /// LATER started press exists); a refused press moves no generation and has no outcome; at most
    /// one opens; the latest started press is never dropped. Breaks: drop the `owns` check in
    /// `PickFlight.finish` (a superseded pick's completion clears the pick in flight) → e.g. three
    /// built-in resolves, a direct external press, the oldest lands, an external resolve: the
    /// latest started press is dropped; make the ticket before the admission check in `start` →
    /// "refused press moved the generation".
    func testEverySequenceUpToSixHoldsTheInvariant() {
        var count = 0
        var failures: [String] = []
        explore(Sim(), depth: 0, path: [], count: &count, failures: &failures)
        XCTAssertEqual(failures, [], "invariant broken")
        XCTAssertEqual(count, 41_805, "sequences covered")
    }

    // MARK: - Codex's sequences by name

    /// Focused check 3, finding 1: debrid pick A resolves (built-in or external); direct
    /// external pick B waits for subtitles; A lands late (superseded); debrid pick C; C would
    /// land; B's wait ends. B opens; A's completion leaves B's spinner; C is refused and moves
    /// nothing. Break: make `owns` always true → A's late completion clears B, C starts, B is
    /// dropped (outcomes[1] == .dropped, refused == []).
    func testALateResolveCannotCancelTheHandOffUnderway() {
        for a in [Kind.internalResolve, .externalResolve] {
            var sim = Sim()
            _ = sim.apply(.press(a))                          // A
            _ = sim.apply(.press(.externalDirect))            // B supersedes A
            _ = sim.apply(.complete(oldest: true, ok: true))  // A lands: superseded, changes nothing
            XCTAssertEqual(sim.flight.spinnerKey, "row1", "\(a): B's spinner stays")
            let generation = sim.generation
            _ = sim.apply(.press(.externalResolve))           // C: a hand-off is waiting → refused
            XCTAssertEqual(sim.refused, [2], "\(a)")
            XCTAssertEqual(sim.generation, generation, "\(a): the refused press moved the generation")
            _ = sim.apply(.complete(oldest: false, ok: true)) // (nothing of C's is out)
            _ = sim.apply(.complete(oldest: true, ok: true))  // B's wait ends
            XCTAssertEqual(sim.outcomes[1], .opened, "\(a)")
            XCTAssertEqual(sim.outcomes[0], .dropped, "\(a)")
            XCTAssertEqual(sim.check(), [], "\(a)")
        }
    }

    /// Focused check 2, finding 3: a second direct external press during the first one's wait is
    /// refused without a ticket, and the first opens. Break: make the ticket before the admission
    /// check in `start` → the first hand-off is dropped.
    func testASecondHandOffIsRefusedAndTheFirstOpens() {
        var sim = Sim()
        _ = sim.apply(.press(.externalDirect))
        _ = sim.apply(.press(.externalDirect))
        XCTAssertEqual(sim.refused, [1])
        _ = sim.apply(.complete(oldest: true, ok: true))
        XCTAssertEqual(sim.outcomes[0], .opened)
        XCTAssertEqual(sim.check(), [])
    }
}
