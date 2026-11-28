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
    /// Review r4 #1 (held actions only, `checkHeldAction`): the list the action's rows were handed
    /// from no longer stands, and that list's request is not the tracker's current result (left,
    /// superseded, or already re-settled): the action is dropped and nothing else moves (the tracker
    /// is unchanged; its own request runs its own course). Review r5 #1: with why (a changed list,
    /// or a changed identity), so an identity change is never reported as a list change.
    case drop(StreamDropReason)
}

/// Review r5 #1: why the list an action holds no longer stands.
nonisolated enum StreamDropReason: Equatable {
    /// The add-on list changed (generation or revision), or the rows are not the request's own.
    case listChanged
    /// The identity changed: the screens are being replaced; nothing is reported.
    case identityChanged
    /// Review r6 #3: the request the rows came from ended failed (its list changed again after
    /// its one reload): the failure is reported, no fresh request starts. Only from `pickVerdict`
    /// (`finish(.failed)`, or an `ignore` of a request that already failed); `checkHeldAction`
    /// never gives it.
    case failed
}

/// Review r5 #1: the answer a walk's pick gets at its action point (`FirstPlayAutoPlayController
/// .Dependencies.pickStands`): the pick goes on, or it is dropped with the reason the walk's
/// give-up carries on (`GiveUpReason.listChanged` / `.identityChanged`).
nonisolated enum StreamPickVerdict: Equatable {
    case stands
    case dropped(StreamDropReason)
}

extension StreamActionDecision {
    /// Review r5 #1: the ONE mapping of an action-point decision to a walk pick's verdict, so a
    /// silent outcome is never flattened into a list change. `phaseAfter`: the tracker's phase once
    /// the decision was taken (an `.ignore` of a request that already ended silently is silent too).
    ///
    /// | decision                                   | verdict                    |
    /// | proceed                                    | stands                     |
    /// | finish(silent), drop(identityChanged)      | dropped(identityChanged)   |
    /// | ignore while finished(silent)              | dropped(identityChanged)   |
    /// | finish(failed), drop(failed)               | dropped(failed)            |
    /// | ignore while finished(failed)              | dropped(failed)            |
    /// | reload, finish(loaded), drop(listChanged), | dropped(listChanged)       |
    /// |   any other ignore                         |                            |
    /// Review r6 #3: a request that ended failed keeps its reason too (never a list change, which
    /// would open a fresh request with a fresh retry budget).
    nonisolated func pickVerdict(phaseAfter: StreamRequestPhase?) -> StreamPickVerdict {
        switch self {
        case .proceed:
            return .stands
        case .finish(.silent), .drop(.identityChanged):
            return .dropped(.identityChanged)
        case .ignore where phaseAfter == .finished(.silent):
            return .dropped(.identityChanged)
        case .finish(.failed), .drop(.failed):
            return .dropped(.failed)
        case .ignore where phaseAfter == .finished(.failed):
            return .dropped(.failed)
        case .ignore, .reload, .finish, .drop(.listChanged):
            return .dropped(.listChanged)
        }
    }
}

extension StreamPickVerdict {
    /// Review r6 #1: a walk's verdict as the decision a resolve ticket carries (`stands` →
    /// `proceed`, `dropped(reason)` → `drop(reason)`; `pickVerdict` maps it back unchanged).
    nonisolated var asActionDecision: StreamActionDecision {
        switch self {
        case .stands: return .proceed
        case let .dropped(reason): return .drop(reason)
        }
    }
}

// MARK: - The resolve ticket (scope identity W3a review r6 #1/#2/#6)

/// What a pick carries across every asynchronous step between it and a player (a debrid or
/// YouTube resolve, the subtitle wait before an external hand-off, the alert's delayed "Try Next
/// Source" and engine retry): the request it was checked against, and its owner's generation when
/// it was made. The owner bumps its generation when it leaves (the picker's `stop()`, the walk's
/// cancel) or when another pick or playback supersedes this one. Its result is accepted through
/// the owner's ONE acceptance function, which asks `acceptance` (pure) and carries out its answer.
nonisolated struct StreamResolveTicket<Token> {
    enum Check {
        /// Rechecked against the list the picked row came from (`checkHeldAction`). nil: the pick
        /// holds no list (its request had no result to act on): the result is dropped, never
        /// checked against whatever request is current by then.
        case held(StreamRequestStamp<Token>?)
        /// Rechecked by the owner's own action point (a walk's `pickStands`, which holds its stamp).
        case owner
        /// Nothing to recheck: no row of a request (the DEBUG test stream), or an owner without the
        /// W3a seams (tests of other features).
        case none
    }

    let check: Check
    let generation: Int

    /// The one decision about a resolved result (pure; `recheck` is called at most once, only
    /// when the owner still has this pick and the ticket has a list to recheck).
    ///
    /// | owner generation | owner here | check        | recheck answers | acceptance      |
    /// | ≠ ticket's       | -          | -            | not called      | gone            |
    /// | = ticket's       | no         | -            | not called      | left            |
    /// | = ticket's       | yes        | none         | not called      | accept          |
    /// | = ticket's       | yes        | held(nil)    | not called      | dropped(drop(listChanged)) |
    /// | = ticket's       | yes        | held(s)/owner| proceed         | accept          |
    /// | = ticket's       | yes        | held(s)/owner| any other d     | dropped(d)      |
    func acceptance(ownerGeneration: Int, ownerHere: Bool = true,
                    recheck: (StreamRequestStamp<Token>?) -> StreamActionDecision) -> StreamResolveAcceptance {
        guard generation == ownerGeneration else { return .gone }
        guard ownerHere else { return .left }
        let decision: StreamActionDecision
        switch check {
        case .none:
            return .accept
        case .held(nil):
            return .dropped(.drop(.listChanged))
        case let .held(stamp?):
            decision = recheck(stamp)
        case .owner:
            decision = recheck(nil)
        }
        return decision == .proceed ? .accept : .dropped(decision)
    }
}

/// What the owner does with a resolved result (`StreamResolveTicket.acceptance`).
nonisolated enum StreamResolveAcceptance: Equatable {
    /// The pick still stands: hand the result to the player.
    case accept
    /// The owner left, or another pick or playback superseded this one: drop it silently, before
    /// any message or reload (whoever moved the generation already cleaned up).
    case gone
    /// The owner is still current but moved on from this pick (another episode, the screen gone):
    /// drop it silently and clear the in-flight state the pick put up.
    case left
    /// The held request no longer stands: carry out this decision (reload, finish, drop), clear the
    /// in-flight state, play nothing.
    case dropped(StreamActionDecision)
}

/// Focused check 2, findings 3 and 3b: the stream picker's ONE owner of "which pick is in flight"
/// (it replaces the row spinner key and the external hand-off slot, two pieces of view state that
/// each press path checked only one of, and that completions cleared without owning). A press asks
/// it, before any ticket is made, whether it is refused (no ticket, no generation move, nothing
/// cleared) or started (its ticket made, with an owner id). Every completion names its id and can
/// change only its own state: a superseded pick's completion changes nothing visible. The spinner
/// the picker shows is `spinnerKey`, so it always belongs to the pick in flight.
///
/// Press rules (unchanged from before the type, now in one place):
///
/// | in flight      | playNow (direct, built-in) | resolve (debrid, YouTube) | handOff (direct, external) |
/// | nothing        | started                    | started: resolving        | started: handing off       |
/// | resolving      | started, supersedes it     | refused                   | started, supersedes it     |
/// | handing off    | started, supersedes it     | refused                   | refused                    |
///
/// A playNow press plays at once, so nothing stays in flight after it. Invariant (tested over
/// every press and completion sequence): with no identity or list change and the picker up, a
/// started press ends in exactly one of its own player or hand-off opening, its own failure
/// message, or being superseded by a LATER started press; a refused press moves no generation.
nonisolated struct PickFlight {
    typealias ID = Int

    enum Phase: Equatable {
        /// A debrid or YouTube resolve is out.
        case resolving
        /// An external hand-off waits for the add-on subtitles or the runtime.
        case handingOff
    }

    struct Owner: Equatable {
        let id: ID
        let phase: Phase
        /// The row whose spinner shows.
        let spinnerKey: String
    }

    enum Press: Equatable {
        case playNow
        case resolve(spinnerKey: String)
        case handOff(spinnerKey: String)
    }

    struct Started<Ticket> {
        let id: ID
        let ticket: Ticket
    }

    private(set) var owner: Owner?
    private var lastId: ID = 0

    /// The row spinner: the pick in flight's row, nil when nothing is in flight.
    var spinnerKey: String? { owner?.spinnerKey }

    /// The press table (pure).
    static func admits(_ press: Press, over owner: Owner?) -> Bool {
        guard let phase = owner?.phase else { return true }
        switch press {
        case .playNow: return true
        case .resolve: return false
        case .handOff: return phase == .resolving
        }
    }

    func admits(_ press: Press) -> Bool { Self.admits(press, over: owner) }

    /// The press: refused (nil; `makeTicket` is never called) or started (the owner is replaced,
    /// superseding whatever was in flight, and the ticket is made once).
    mutating func start<Ticket>(_ press: Press, makeTicket: () -> Ticket) -> Started<Ticket>? {
        guard admits(press) else { return nil }
        lastId += 1
        switch press {
        case .playNow: owner = nil
        case let .resolve(key): owner = Owner(id: lastId, phase: .resolving, spinnerKey: key)
        case let .handOff(key): owner = Owner(id: lastId, phase: .handingOff, spinnerKey: key)
        }
        return Started(id: lastId, ticket: makeTicket())
    }

    /// A built-in playback starts at once (a direct row, the engine retry): it supersedes the pick
    /// in flight.
    mutating func playNow() { _ = start(.playNow) { () } }

    func owns(_ id: ID) -> Bool { owner?.id == id }

    /// Pick `id`'s resolve landed and goes on to an external hand-off under the same id (and the
    /// ticket made at its press). False when it is no longer the pick in flight (nothing changes).
    mutating func continueAsHandOff(_ id: ID, spinnerKey: String) -> Bool {
        guard let current = owner, current.id == id, current.phase == .resolving else { return false }
        owner = Owner(id: id, phase: .handingOff, spinnerKey: spinnerKey)
        return true
    }

    /// Pick `id` is done (it landed, failed, opened, was dropped). True when it was the pick in
    /// flight; a superseded pick's finish changes nothing and returns false.
    @discardableResult
    mutating func finish(_ id: ID) -> Bool {
        guard owns(id) else { return false }
        owner = nil
        return true
    }

    /// A playback started, or the picker left: every pick in flight is superseded.
    mutating func supersedeAll() { owner = nil }
}

/// Focused check 2, finding 1: how an in-player choice that will not reach the screen ends.
nonisolated enum ViewerChoiceEnd: Equatable {
    /// The choice failed (resolve failed, nothing found, cancelled, the list changed): the failure
    /// it held for the source on screen is routed from scratch by the normal rules.
    case abandoned
    /// The identity changed under it: pending ends and nothing is replayed (no alert, no episode
    /// walk under the new identity; the screens are being replaced).
    case withdrawn
}

/// The player's report that choice `id` ended without reaching the screen.
typealias ViewerChoiceEndHandler = (UUID, ViewerChoiceEnd) -> Void

extension StreamActionDecision {
    /// Focused check 2, finding 1: how a viewer choice ends when its resolved result was dropped
    /// with this decision (`phaseAfter` as in `pickVerdict`): withdrawn exactly when the verdict is
    /// an identity change, abandoned otherwise.
    ///
    /// | decision                                               | end        |
    /// | finish(silent), drop(identityChanged)                  | withdrawn  |
    /// | ignore while finished(silent)                          | withdrawn  |
    /// | proceed, reload, finish(loaded), finish(failed),       | abandoned  |
    /// |   drop(listChanged), drop(failed), any other ignore    |            |
    nonisolated func choiceEnd(phaseAfter: StreamRequestPhase?) -> ViewerChoiceEnd {
        pickVerdict(phaseAfter: phaseAfter) == .dropped(.identityChanged) ? .withdrawn : .abandoned
    }
}

/// Focused check 2, finding 2: why the Up Next episode's own picker opens over a failed source.
nonisolated enum EpisodePickerCause: Equatable {
    /// The playing source failed and the walk had nothing more to try (or a list change ended it:
    /// the picker loads a fresh, checked list).
    case sourceFailed
    /// The walk's own candidate request ended failed (its settle timed out, or the list changed
    /// again after its one reload): the lookup failure is what the picker reports.
    case lookupFailed
}

/// Focused check 2, finding 2: the ONE decision of how the episode picker opens (`FailoverTarget`).
///
/// | cause         | launched manually | first-play auto-play on | forceManual | notice        |
/// | lookupFailed  | -                 | -                       | true        | lookupFailed  |
/// | sourceFailed  | yes               | -                       | true        | sourceFailed  |
/// | sourceFailed  | no                | no                      | true        | sourceFailed  |
/// | sourceFailed  | no                | yes                     | false       | sourceFailed  |
/// (The picker shows the notice only when it opens on the list: `forceManual`.)
nonisolated struct EpisodePickerOpening: Equatable {
    let forceManual: Bool
    let notice: EpisodePickerCause

    static func decide(cause: EpisodePickerCause, launchedManually: Bool, autoPlayOn: Bool) -> EpisodePickerOpening {
        EpisodePickerOpening(forceManual: cause == .lookupFailed || launchedManually || !autoPlayOn,
                             notice: cause)
    }
}

extension EpisodePickerCause {
    /// The picker's notice (both strings already in the catalog).
    nonisolated var noticeText: String {
        switch self {
        case .sourceFailed: String(localized: "The next episode\u{2019}s source failed. Choose one below.")
        case .lookupFailed: String(localized: "Stream lookup failed.")
        }
    }
}

extension StreamRequestTracker {
    /// Review r6 #1: a resolve ticket's acceptance against this tracker: `held` rechecks with
    /// `checkHeldAction(stamp)`, `owner` with the current rows' own check (`checkAction`).
    mutating func acceptResolved(_ ticket: StreamResolveTicket<Token>, ownerGeneration: Int, ownerHere: Bool = true,
                                 check: (Token, Int64, Int64) -> AddonSettledCheckResult) -> StreamResolveAcceptance {
        var tracker = self
        let acceptance = ticket.acceptance(ownerGeneration: ownerGeneration, ownerHere: ownerHere) { stamp in
            if let stamp { return tracker.checkHeldAction(stamp, check: check) }
            return tracker.checkAction(rowsAreOwn: true, check: check)
        }
        self = tracker
        return acceptance
    }
}

/// Review r4 #1: what an action holds when it acts LATER on rows it was handed earlier: a walk's
/// next pick (the first-play failover, the episode walk), "Try Next Source" on the list kept at the
/// press, an engine retry of the source that failed. The request those rows came from, the token it
/// captured, and the generation and revision its reads saw (`StreamRequestTracker.stamp`).
nonisolated struct StreamRequestStamp<Token> {
    let requestId: UUID
    let token: Token
    let generation: Int64
    let revision: Int64
}

extension StreamRequestStamp: Equatable where Token: Equatable {}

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

    /// The stamp of the current request's result: its id, token, generation and revision while it
    /// has rows to act on (loading, or finished with a loaded result); nil otherwise.
    var stamp: StreamRequestStamp<Token>? {
        guard let record = current, let generation = record.generation, let revision = record.revision else { return nil }
        switch record.phase {
        case .loading, .finished(.loaded):
            return StreamRequestStamp(requestId: record.requestId, token: record.token,
                                      generation: generation, revision: revision)
        case .settling, .checking, .finished(.silent), .finished(.failed):
            return nil
        }
    }

    /// Review r4 #1: the action point of a HELD action (pure; `check` as in `checkAction`, called
    /// exactly once). Rows held under `stamp` were the request's own when they were handed over.
    ///
    /// | the tracker now                                  | check asked with | result           | decision       | next phase         |
    /// | stamp's request, same generation and revision,   | the record's     | as `checkAction(rowsAreOwn: true)`                 |
    /// |   loading or finished(loaded)                    |   (= the stamp)  |                                                    |
    /// | anything else: no request (left), another        | the stamp's      | ready            | proceed        | unchanged          |
    /// |   request, the stamp's request re-settled or     |   token, gen,    | changed          | drop(list)     | unchanged          |
    /// |   reloaded since, finished silent or failed      |   revision       | identityChanged  | drop(identity) | unchanged          |
    mutating func checkHeldAction(_ stamp: StreamRequestStamp<Token>,
                                  check: (Token, Int64, Int64) -> AddonSettledCheckResult) -> StreamActionDecision {
        if let now = self.stamp, now.requestId == stamp.requestId,
           now.generation == stamp.generation, now.revision == stamp.revision {
            return checkAction(rowsAreOwn: true, check: check)
        }
        switch check(stamp.token, stamp.generation, stamp.revision) {
        case .ready: return .proceed
        case .changed: return .drop(.listChanged)
        case .identityChanged: return .drop(.identityChanged)
        }
    }
}

/// Review r4 #1: the stream picker's Up Next episode walk (`StreamPickerView.startEpisodeFallback`)
/// as a checked request of its own (spec 9.2.6, P21g): its candidate load waits for the add-on list
/// to settle under the token captured when the fallback starts, loads, and at its completion point
/// (the load returning: its own deadline bounds it) asks the owner whether the list is still the one
/// it settled at; the first change reloads once, a second one fails, an identity change is silent.
/// Every pick the walk later makes from the candidates goes through `pickStands` (the action point).
@MainActor
final class EpisodeFallbackRequest {
    enum Outcome: Equatable {
        /// The candidates stand; `stamp` is the list they came from.
        case loaded([StreamItem], stamp: StreamRequestStamp<IdentityToken?>?)
        /// The identity changed (or the request was cancelled): report nothing.
        case silent
        /// The settle timed out, or the list changed again after the one reload: no candidates.
        case failed
    }

    private(set) var tracker = StreamRequestTracker<IdentityToken?>()
    private let seams: AddonRequestSeams

    init(seams: AddonRequestSeams = .live) {
        self.seams = seams
    }

    /// Runs the request to its terminal outcome. `load` is called once, and once more for the one
    /// reload; it returns what the episode's search holds (its own deadline bounds it).
    /// Review r5 #2: a cancelled run (its walk ended or was superseded: `EpisodeFallbackSlot`)
    /// stops at the next step, silently: never a load, a check or the retry's settle after it.
    func run(_ load: @MainActor () async -> [StreamItem]) async -> Outcome {
        let id = tracker.begin(token: seams.currentToken())
        var streams: [StreamItem] = []
        var action = StreamRequestAction.awaitSettle
        while true {
            if Task.isCancelled {
                autoPlayLog("[AutoPlay] episode walk: candidate request cancelled — stopped, nothing more loads")
                return .silent
            }
            switch action {
            case .awaitSettle:
                let result = await seams.awaitSettle(tracker.token(of: id) ?? nil)
                action = tracker.handle(.settle(Task.isCancelled ? .cancelled : result), requestId: id)
            case .load:
                streams = await load()
                action = tracker.handle(.completed, requestId: id)
            case let .check(generation, revision):
                let token = tracker.token(of: id) ?? nil
                action = tracker.handle(.check(seams.check(token, generation, revision)), requestId: id)
            case .finish(.loaded):
                return .loaded(streams, stamp: tracker.stamp)
            case .finish(.failed):
                return .failed
            case .finish(.silent), .ignore:
                return .silent
            }
        }
    }

    /// The walk's ONE action point: a pick from the loaded candidates acts only while their list
    /// stands (`checkAction`; a loaded result is the request's own). Any other decision drops the
    /// pick, with its reason (review r5 #1): a list change ends the walk and the episode's own
    /// picker loads a fresh list; an identity change ends it silently (the failed player stays).
    func pickStands(_ what: String) -> StreamPickVerdict {
        let check = seams.check
        let decision = tracker.checkAction(rowsAreOwn: true) { check($0, $1, $2) }
        let verdict = decision.pickVerdict(phaseAfter: tracker.phase)
        if verdict != .stands {
            autoPlayLog("[AutoPlay] episode walk \(what) dropped: the add-on list it came from no longer stands (\(decision) → \(verdict))")
        }
        return verdict
    }
}

/// Review r5 #2: the one in-flight candidate request of the picker's episode walk. Starting one
/// cancels the one before it (a superseding walk); `cancel()` ends it with its walk (the player
/// closed, another episode plays, the viewer acted, the slow source started). A cancelled request
/// stops at its next step (`EpisodeFallbackRequest.run`), so a departed walk never starts a search.
@MainActor
final class EpisodeFallbackSlot {
    private var task: Task<Void, Never>?
    private var taskId: UUID?

    var isRunning: Bool { task != nil }

    /// Starts `work` as the slot's request, cancelling the earlier one first.
    @discardableResult
    func start(_ work: @escaping @MainActor () async -> Void) -> Task<Void, Never> {
        task?.cancel()
        let id = UUID()
        taskId = id
        let started = Task { @MainActor [weak self] in
            await work()
            guard let self, self.taskId == id else { return }
            self.task = nil
            self.taskId = nil
        }
        task = started
        return started
    }

    func cancel() {
        task?.cancel()
        task = nil
        taskId = nil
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
