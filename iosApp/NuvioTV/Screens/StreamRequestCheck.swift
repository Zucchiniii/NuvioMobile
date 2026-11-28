import Foundation
import SharedCore

/*
 * Scope identity W3a (docs/batch-scope-identity-spec.md 9.2.6, "Request-scoped check (Swift)";
 * P21g, invariant). One stream request of a Swift owner (the stream picker's `StreamsViewModel`,
 * Up Next's `NextEpisodeEngine`) waits for the add-on list to settle under the identity token it
 * captured when it started, loads, and at its completion point asks the owner whether the list it
 * read is still the one at its own generation and content revision. Every path is terminal.
 *
 * The decision is this pure type (state + event → action); the owners only perform the actions.
 * Every event carries the request id it belongs to: an event for a request that is no longer the
 * current one (left, superseded, cancelled) is `.ignore`d here, in one place, so no callback of a
 * left or superseded request can report anything.
 */

/// The Kotlin `AddonSettle` result as a plain Swift value (tests need no SharedCore singletons).
/// `cancelled`: the wait itself was cancelled (the request was left or superseded).
nonisolated enum AddonSettleResult: Equatable {
    case settled(generation: Int64, revision: Int64)
    case identityChanged
    case timedOut
    case cancelled
}

/// The Kotlin `SettledCheck` as a plain Swift value. Three reasons, routed explicitly (never a Boolean).
nonisolated enum AddonSettledCheckResult: Equatable {
    case ready
    case changed
    case identityChanged
}

/// A request's terminal outcome.
nonisolated enum StreamRequestOutcome: Equatable {
    /// The result stands (as today).
    case loaded
    /// The identity changed: finish without reporting anything (picker: loading cleared, silent;
    /// autoplay: its existing abandonment, no card).
    case silent
    /// The settle wait timed out, or the list changed again after the one reload: the existing
    /// failure copy (picker `StreamFetchFailed`; autoplay "nothing found"). Never "no add-ons".
    case failed
}

nonisolated enum StreamRequestPhase: Equatable {
    /// Waiting for the add-on list to settle (the first time, or before the one reload).
    case settling
    /// Loaded at `(generation, revision)`; waiting for the completion point.
    case loading
    /// The completion check is out (synchronous in the owners; kept as a phase for the type).
    case checking
    case finished(StreamRequestOutcome)
}

nonisolated enum StreamRequestEvent: Equatable {
    case settle(AddonSettleResult)
    /// The request reached its completion point (picker: the first emission with nothing loading
    /// for this request's token; autoplay: its source list settling or its deadline).
    case completed
    case check(AddonSettledCheckResult)
}

nonisolated enum StreamRequestAction: Equatable {
    /// Not the current request, or nothing to do in this phase: report nothing.
    case ignore
    /// Await `awaitAddonsSettled` with the request's token.
    case awaitSettle
    /// Issue the load; `retry` is the one reload after a `Changed`.
    case load(retry: Bool)
    /// Ask `checkAddonsSettled(token, generation, revision)`.
    case check(generation: Int64, revision: Int64)
    case finish(StreamRequestOutcome)
}

/// The per-request record: the id made when it started, the token captured then, the settled
/// generation and revision, and whether the one reload has been used.
nonisolated struct StreamRequestRecord<Token> {
    let requestId: UUID
    let token: Token
    var generation: Int64?
    var revision: Int64?
    var retried = false
    var phase: StreamRequestPhase = .settling
}

/// The current request of one owner and the transition function.
nonisolated struct StreamRequestTracker<Token> {
    private(set) var current: StreamRequestRecord<Token>?

    var currentId: UUID? { current?.requestId }
    var phase: StreamRequestPhase? { current?.phase }

    /// A new request supersedes any current one. The first action is always `.awaitSettle`.
    mutating func begin(token: Token, id: UUID = UUID()) -> UUID {
        current = StreamRequestRecord(requestId: id, token: token)
        return id
    }

    /// The request was left (screen gone, search torn down): every later event for it is ignored.
    mutating func cancel() { current = nil }

    func isCurrent(_ id: UUID) -> Bool { current?.requestId == id }

    /// A load that an earlier request's reads will serve (autoplay's search replaying the FEAT-49
    /// preload of the same episode, a deduplicated request) is checked against the generation and
    /// revision of THOSE reads. Only while loading, only for the current request.
    mutating func rebase(generation: Int64, revision: Int64, requestId: UUID) {
        guard var record = current, record.requestId == requestId, record.phase == .loading else { return }
        record.generation = generation
        record.revision = revision
        current = record
    }

    func token(of id: UUID) -> Token? {
        guard let current, current.requestId == id else { return nil }
        return current.token
    }

    /// The one transition function. An event for any request but the current one is ignored.
    mutating func handle(_ event: StreamRequestEvent, requestId: UUID) -> StreamRequestAction {
        guard var record = current, record.requestId == requestId else { return .ignore }
        let action: StreamRequestAction
        switch (record.phase, event) {
        case let (.settling, .settle(.settled(generation, revision))):
            record.generation = generation
            record.revision = revision
            record.phase = .loading
            action = .load(retry: record.retried)
        case (.settling, .settle(.identityChanged)), (.settling, .settle(.cancelled)):
            record.phase = .finished(.silent)
            action = .finish(.silent)
        case (.settling, .settle(.timedOut)):
            record.phase = .finished(.failed)
            action = .finish(.failed)
        case (.loading, .completed):
            guard let generation = record.generation, let revision = record.revision else { return .ignore }
            record.phase = .checking
            action = .check(generation: generation, revision: revision)
        case (.checking, .check(.ready)):
            record.phase = .finished(.loaded)
            action = .finish(.loaded)
        case (.checking, .check(.identityChanged)):
            record.phase = .finished(.silent)
            action = .finish(.silent)
        case (.checking, .check(.changed)):
            if record.retried {
                record.phase = .finished(.failed)
                action = .finish(.failed)
            } else {
                record.retried = true
                record.generation = nil
                record.revision = nil
                record.phase = .settling
                action = .awaitSettle
            }
        default:
            return .ignore
        }
        current = record
        return action
    }
}

// MARK: - The action point (scope identity W3a review r3 #3/#4)

/// What one action on a stream row may do at the moment it happens. Every consumer of a stream
/// row of a request goes through it: a row press, the best-pick card, the alternative pills, the
/// long-press player choices and "Try Next Source" in the picker; an auto-play candidate handed to
/// the first-play controller; a pick from Up Next's in-player source list (`playSource`); Up Next's
/// auto-advance to the next episode. The action is never a completion point: on `.proceed` the
/// request stays where it is.
nonisolated enum StreamActionDecision: Equatable {
    /// The request's list still stands (or there is no request to check): act.
    case proceed
    /// The rows are not the current request's own (the request settles or re-settles, its check is
    /// out, it ended without a result, or what is shown came from another request): do nothing.
    case ignore
    /// The list changed under the request: the action is dropped and the request runs its one
    /// reload (the tracker is back in `.settling`; the owner awaits the settle again).
    case reload
    /// The identity changed (`.silent`), or the list changed again after the one reload (`.failed`):
    /// the action is dropped and the request ends with that outcome (the tracker is finished).
    case finish(StreamRequestOutcome)
}

extension StreamRequestTracker {
    /// The one action-point check (pure; `check` is the owner's synchronous
    /// `checkAddonsSettled(token, generation, revision)` seam, called at most once and only when
    /// the request has a result to check). `rowsAreOwn`: what the action acts on came from this
    /// request's own load (only consulted while loading; a finished, checked result is its own).
    ///
    /// | phase              | rows own | check            | decision           | next phase         |
    /// | (no request)       | -        | not called       | proceed            | -                  |
    /// | settling, checking | -        | not called       | ignore             | unchanged          |
    /// | finished(silent),  | -        | not called       | ignore             | unchanged          |
    /// |   finished(failed) |          |                  |                    |                    |
    /// | loading            | no       | not called       | ignore             | unchanged          |
    /// | loading,           | yes / -  | ready            | proceed            | unchanged          |
    /// |   finished(loaded) |          | identityChanged  | finish(silent)     | finished(silent)   |
    /// |                    |          | changed, first   | reload             | settling (retried) |
    /// |                    |          | changed, retried | finish(failed)     | finished(failed)   |
    mutating func checkAction(rowsAreOwn: Bool,
                              check: (Token, Int64, Int64) -> AddonSettledCheckResult) -> StreamActionDecision {
        guard var record = current else { return .proceed }
        switch record.phase {
        case .settling, .checking, .finished(.silent), .finished(.failed):
            return .ignore
        case .loading:
            guard rowsAreOwn else { return .ignore }
        case .finished(.loaded):
            break
        }
        guard let generation = record.generation, let revision = record.revision else { return .ignore }
        let decision: StreamActionDecision
        switch check(record.token, generation, revision) {
        case .ready:
            return .proceed
        case .identityChanged:
            record.phase = .finished(.silent)
            decision = .finish(.silent)
        case .changed:
            if record.retried {
                record.phase = .finished(.failed)
                decision = .finish(.failed)
            } else {
                record.retried = true
                record.generation = nil
                record.revision = nil
                record.phase = .settling
                decision = .reload
            }
        }
        current = record
        return decision
    }
}

/// The owners' outside dependencies for the request check. `.live` is SharedCore's
/// `IdentityGate.currentToken()` and `IdentitySettle`; tests replace every closure.
struct AddonRequestSeams {
    var currentToken: () -> IdentityToken?
    var awaitSettle: @MainActor (IdentityToken?) async -> AddonSettleResult
    var check: @MainActor (IdentityToken?, Int64, Int64) -> AddonSettledCheckResult

    /// The settle wait's bound (spec 9.2.6: 8 s; Swift passes it, the Kotlin default is not exported).
    nonisolated static let settleTimeoutMs: Int64 = 8_000

    nonisolated static var live: AddonRequestSeams {
        AddonRequestSeams(
            currentToken: { IdentityGate.shared.currentToken() },
            awaitSettle: { token in
                do {
                    let result = try await IdentitySettle.shared.awaitAddonsSettled(
                        token: token, timeoutMs: AddonRequestSeams.settleTimeoutMs)
                    return AddonRequestSeams.map(result)
                } catch {
                    // Only a CancellationException crosses the plain suspend export. A wait that was
                    // not cancelled by us is a failure, never "no add-ons".
                    return Task.isCancelled ? .cancelled : .timedOut
                }
            },
            check: { token, generation, revision in
                AddonRequestSeams.map(IdentitySettle.shared.checkAddonsSettled(
                    token: token, generation: generation, revision: revision))
            }
        )
    }

    nonisolated static func map(_ result: AddonSettle?) -> AddonSettleResult {
        switch result {
        case let settled as AddonSettleSettled:
            return .settled(generation: settled.generation, revision: settled.revision)
        case is AddonSettleIdentityChanged:
            return .identityChanged
        default:
            return .timedOut
        }
    }

    nonisolated static func map(_ check: SettledCheck) -> AddonSettledCheckResult {
        switch check {
        case .ready: return .ready
        case .identitychanged: return .identityChanged
        default: return .changed
        }
    }
}
