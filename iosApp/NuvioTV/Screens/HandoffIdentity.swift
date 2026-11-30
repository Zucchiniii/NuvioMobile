import Foundation
import SharedCore
import UIKit

/*
 * Scope identity W5 (docs/batch-scope-identity-spec.md, section 11.3): one `Start`-kind identity
 * check at the effect of every covered hand-off (a player cover requested by the stream picker or
 * the Cloud Library, the external player's prepare and its launch after the 100 ms wait).
 *
 * What it gives (I-1, I-3): the effect runs only in the same main-thread turn as a `Start` check
 * that admitted its token, so no covered hand-off is admitted once a transition has published
 * `Draining` or `Closed`. It does not order the effect before that publication (W5-R2), before a
 * remote list publication (W5-R1), or before SwiftUI's presentation (W5-R9). Nothing awaitable runs
 * between a check and its effect.
 *
 * The decisions are pure (`HandoffTokenRule`, `HandoffIdentityRule`); `HandoffGate` is the one
 * consumer of SharedCore's `IdentityGate.check`; `PickerHandoff` holds the picker's hand-off
 * actions (the test-stream press, the engine retry, `openPlayer`) so tests drive the real ones.
 * Refusals are silent: a log line, never a message.
 */

/// SharedCore's `Verdict`, as a Swift value (tests build it directly).
nonisolated enum GateVerdict: Equatable, CaseIterable {
    case commit, staleEpoch, accountChanged, barrierInProgress, writesClosed, impossible

    static func map(_ verdict: Verdict) -> GateVerdict {
        if verdict is VerdictCommit { return .commit }
        guard let reject = verdict as? VerdictReject else { return .impossible }
        switch reject.reason {
        case .staleepoch: return .staleEpoch
        case .accountchanged: return .accountChanged
        case .barrierinprogress: return .barrierInProgress
        case .writesclosed: return .writesClosed
        default: return .impossible
        }
    }
}

/// Where the stream of a hand-off came from (an input of the token rule).
nonisolated enum HandoffProvenance: Equatable {
    /// A listed stream with its list's stamp: the stamp's token (nil if it was minted outside Open).
    case stamped(IdentityToken?)
    /// A listed stream without a stamp, pressed and handed off in one turn: the press-time token.
    case pressFallback(IdentityToken?)
    /// No list behind it (the test stream and its retry, a Cloud file): the press-time token.
    case unlisted(IdentityToken?)
}

/// The one token-selection rule (pure).
nonisolated enum HandoffTokenRule {
    /// listed with a stamp → `.stamped(stamp.token)`; listed without one → `.pressFallback(pressToken)`;
    /// not listed → `.unlisted(pressToken)`.
    static func provenance(listed: Bool, stamp: StreamRequestStamp<IdentityToken?>?,
                           pressToken: IdentityToken?) -> HandoffProvenance {
        guard listed else { return .unlisted(pressToken) }
        if let stamp { return .stamped(stamp.token) }
        return .pressFallback(pressToken)
    }

    /// The token the gate is asked about (nil → refused without asking) and whether the list is also
    /// validated (wave 3a's ticket; informational). Unlisted is exempt from list validation only.
    static func choose(_ provenance: HandoffProvenance) -> (token: IdentityToken?, validatesList: Bool) {
        switch provenance {
        case let .stamped(token): return (token, true)
        case let .pressFallback(token): return (token, false)
        case let .unlisted(token): return (token, false)
        }
    }
}

extension HandoffTokenRule {
    /// The three fields of a playback context.
    @MainActor static func provenance(of ctx: PlaybackContext) -> HandoffProvenance {
        provenance(listed: ctx.listedStream != nil, stamp: ctx.requestStamp, pressToken: ctx.pressToken)
    }
}

/// The three kinds of covered effect.
nonisolated enum HandoffPoint: String, CaseIterable {
    case builtInOpen, externalPrepare, externalLaunch
}

nonisolated enum HandoffOutcome: Equatable {
    case proceed
    case refuse(cancelPreparedSession: Bool)
}

/// The hand-off decision (pure). Only an asked `commit` proceeds; a refused launch cancels the
/// session it prepared.
nonisolated enum HandoffIdentityRule {
    static func decide(point: HandoffPoint, token: IdentityToken?, verdict: GateVerdict?,
                       sessionPrepared: Bool) -> HandoffOutcome {
        if token != nil, verdict == .commit { return .proceed }
        return .refuse(cancelPreparedSession: point == .externalLaunch && sessionPrepared)
    }
}

/// The one consumer of the identity check for hand-offs. `check` is asked at most once per
/// decision and only for a non-nil token.
@MainActor
struct HandoffGate {
    /// Live: `IdentityGate.check(token:kind: .start, site:)` (one short commit section on main).
    var check: (IdentityToken, String) -> GateVerdict
    /// DEBUG `-debug.handoffIdentityReject <point>`: the check at that point answers
    /// `barrierInProgress` (the UI leg and the box row's wiring check).
    var rejectPoint: HandoffPoint? = nil

    /// Decision H, rule R7: a hand-off is new work, so it is checked as `Start` (refused while `Draining`).
    nonisolated static var liveCheckKind: CommitKind { .start }

    /// The one constructor of a covered gate (W5 review r3 #2): `identityCheck` is always asked with
    /// `liveCheckKind`. Production passes SharedCore's own `IdentityGate.check` unwrapped; tests pass a
    /// recorder or a controlled phase, so the kind they see is the kind the app asks with.
    static func covering(_ identityCheck: @escaping (IdentityToken?, CommitKind, String) -> any Verdict,
                         rejectPoint: HandoffPoint?) -> HandoffGate {
        HandoffGate(check: { token, site in GateVerdict.map(identityCheck(token, liveCheckKind, site)) },
                    rejectPoint: rejectPoint)
    }

    static var live: HandoffGate {
        covering(IdentityGate.shared.check(token:kind:site:), rejectPoint: debugRejectPoint)
    }

    nonisolated static var debugRejectPoint: HandoffPoint? {
        #if DEBUG
        UserDefaults.standard.string(forKey: "debug.handoffIdentityReject").flatMap(HandoffPoint.init(rawValue:))
        #else
        nil
        #endif
    }

    func decide(_ point: HandoffPoint, _ provenance: HandoffProvenance, sessionPrepared: Bool = false,
                site: String) -> HandoffOutcome {
        let token = HandoffTokenRule.choose(provenance).token
        var verdict: GateVerdict?
        if let token {
            verdict = rejectPoint == point ? .barrierInProgress : check(token, site)
        }
        let outcome = HandoffIdentityRule.decide(point: point, token: token, verdict: verdict,
                                                 sessionPrepared: sessionPrepared)
        if outcome != .proceed {
            print("[Handoff] refused \(point.rawValue) \(site) \(verdict.map { "\($0)" } ?? "no-token")")
        }
        return outcome
    }

    /// `.builtInOpen` for `ctx`: on proceed, `onAdmit` then `assign`, in this turn. Returns whether it ran.
    @discardableResult
    func present(_ ctx: PlaybackContext, site: String, onAdmit: () -> Void = {},
                 assign: (PlaybackContext) -> Void) -> Bool {
        guard decide(.builtInOpen, HandoffTokenRule.provenance(of: ctx), site: site) == .proceed else { return false }
        onAdmit()
        assign(ctx)
        return true
    }
}

/// The test-stream press: the base context with the press-time token.
@MainActor
enum TestStreamPress {
    static func context(base: PlaybackContext, currentToken: () -> IdentityToken?) -> PlaybackContext {
        var ctx = base
        ctx.pressToken = currentToken()
        return ctx
    }
}

/// The rule (W5 review r2 #1): a playback is "handed off" in exactly two places, the admitted
/// built-in open (`PickerHandoff.open`, inside its admission) and the admitted external launch
/// (`ExternalLaunch.run`, once its check passed and the open was issued). Every effect that announces
/// or counts a playback is one of these flags and runs only from `HandedOff.apply`, which only those
/// two call; no call site resets the Still Watching run or shows the fallback toast itself. A prepare,
/// a refusal or a check that never ran applies nothing.
nonisolated struct HandOffEffects: OptionSet, Sendable {
    let rawValue: Int
    /// The viewer started this playback (or chose a source for it): the Still Watching run restarts.
    static let resetsStillWatching = HandOffEffects(rawValue: 1 << 0)
    /// The external player could not be opened, so this plays in NuvioTV: the toast says so.
    static let announcesFallback = HandOffEffects(rawValue: 1 << 1)
}

@MainActor
enum HandedOff {
    /// The fallback toast's copy.
    static var externalFallbackMessage: String {
        String(localized: "Couldn\u{2019}t open the external player \u{2014} playing in NuvioTV.")
    }

    /// The effects of one admitted hand-off. Called only from the two admitted effects above.
    fileprivate static func apply(_ effects: HandOffEffects, announce: (String) -> Void) {
        if effects.contains(.resetsStillWatching) { NextEpisodeEngine.consecutiveAutoPlays = 0 }
        if effects.contains(.announcesFallback) { announce(externalFallbackMessage) }
    }
}

/// The failure alert's "Try with mpv" / "Try Native Player" (W5 review r2 #2). Made only here, from
/// the failed context (no public initializer), so a retry is always that context, its list stamp and
/// press token included, on the other engine. The alert holds it; the button hands it back whole.
@MainActor
struct EngineRetryTicket {
    let context: PlaybackContext
    let engine: PlaybackEngine

    fileprivate init(context: PlaybackContext, engine: PlaybackEngine) {
        self.context = context
        self.engine = engine
    }

    /// A return failure (spec-mpv-return §3.7): the retry on mpv at the held start, and whether the
    /// alert also offers "Try Next Source". nil when the failure is not a return failure.
    fileprivate static func forReturnFailure(of failed: PlaybackContext, failure: PlaybackFailure,
                                 pickerVideoId: String) -> (ticket: EngineRetryTicket, offersNextSource: Bool)? {
        guard let plan = PlaybackFailoverPolicy.returnAlert(for: failed, failure: failure, pickerVideoId: pickerVideoId) else {
            return nil
        }
        return (EngineRetryTicket(context: plan.retry, engine: .mpv), plan.offersNextSource)
    }

    /// The manual alert's other-engine retry; nil when the other engine cannot take the stream.
    fileprivate static func forManualAlert(of failed: PlaybackContext, failure: PlaybackFailure) -> EngineRetryTicket? {
        guard let (retry, engine) = PlaybackFailoverPolicy.engineRetry(for: failed, failure: failure) else { return nil }
        return EngineRetryTicket(context: retry, engine: engine)
    }
}

/// The picker's "Couldn't play this source" alert (W5 review r3 #1). Made only by its two factories,
/// each from the ONE failed context `routeFailure` was given: the retry ticket is made from it inside,
/// so the view has no second place to choose a context.
@MainActor
struct PickerFailureAlert: Identifiable {
    typealias NextSource = (stream: StreamItem, stamp: StreamRequestStamp<IdentityToken?>?)

    let id = UUID()
    let reason: String
    /// "Try Next Source": the stream, and the list it is held from (nil: the live list).
    let next: NextSource?
    /// `PlaybackContext.attempt` for the next try.
    let attempt: Int
    /// The same stream on the other engine ("Try with mpv" / "Try Native Player"); nil when the
    /// other engine cannot take it.
    let retry: EngineRetryTicket?

    private init(failed: PlaybackContext, failure: PlaybackFailure, next: NextSource?, retry: EngineRetryTicket?) {
        reason = failure.reason
        self.next = next
        attempt = failed.attempt + 1
        self.retry = retry
    }

    /// A return failure (spec-mpv-return §3.7): "Try with mpv" at the held start; `next` is asked only
    /// when the alert offers "Try Next Source". nil when the failure is not a return failure.
    static func returnFailure(of failed: PlaybackContext, failure: PlaybackFailure, pickerVideoId: String,
                              next: () -> NextSource?) -> PickerFailureAlert? {
        guard let plan = EngineRetryTicket.forReturnFailure(of: failed, failure: failure, pickerVideoId: pickerVideoId) else {
            return nil
        }
        return PickerFailureAlert(failed: failed, failure: failure,
                                  next: plan.offersNextSource ? next() : nil, retry: plan.ticket)
    }

    /// The manual alert: the other-engine retry when the other engine can take the stream.
    static func manual(of failed: PlaybackContext, failure: PlaybackFailure, next: NextSource?) -> PickerFailureAlert {
        PickerFailureAlert(failed: failed, failure: failure, next: next,
                           retry: EngineRetryTicket.forManualAlert(of: failed, failure: failure))
    }
}

/// The failure alert's engine retry: its delay and its fire.
@MainActor
enum EngineRetry {
    /// Lets the alert finish dismissing before the player cover presents.
    static let delay: TimeInterval = 0.35

    static func schedule(_ retry: EngineRetryTicket,
                         after: (TimeInterval, @escaping @MainActor () -> Void) -> Void,
                         ticketAccepts: @escaping @MainActor () -> Bool,
                         open: @escaping @MainActor (PlaybackContext) -> Bool) {
        after(delay) {
            guard ticketAccepts() else { return }
            _ = open(retry.context)
        }
    }
}

/// The stream picker's hand-off actions, built once per body from the view's state. The view's
/// test-stream button and engine-retry button call only `pressTestStream` and `pressEngineRetry`,
/// and every built-in presentation request goes through `open` (the picker's `openPlayer`);
/// `StreamPickerHandoffShapeTests` holds the view to that.
@MainActor
struct PickerHandoff {
    var gate: HandoffGate
    var currentToken: () -> IdentityToken?
    var after: (TimeInterval, @escaping @MainActor () -> Void) -> Void
    /// Live: `selected = ctx`.
    var assign: (PlaybackContext) -> Void
    /// Live: the refusal cleanup (an auto pick's held cover is lifted).
    var refused: (PlaybackContext) -> Void
    /// Live: the picker's toast (`HandOffEffects.announcesFallback`).
    var announce: (String) -> Void = { _ in }

    nonisolated static func liveAfter(_ delay: TimeInterval, _ fire: @escaping @MainActor () -> Void) {
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) { MainActor.assumeIsolated { fire() } }
    }

    /// The single built-in open: a `Start` check, then (admitted) the hand-off's `effects`, `onAdmit`
    /// and the assignment in this turn; refused, none of them. One of the two places the rule at
    /// `HandOffEffects` allows.
    @discardableResult
    func open(_ ctx: PlaybackContext, site: String, effects: HandOffEffects = [], onAdmit: () -> Void = {}) -> Bool {
        let admitted = gate.present(ctx, site: site, onAdmit: {
            HandedOff.apply(effects, announce: announce)
            onAdmit()
        }, assign: assign)
        if admitted { return true }
        refused(ctx)
        return false
    }

    /// The "Play test stream" button: the context carries the press-time token.
    func pressTestStream(_ base: PlaybackContext) {
        open(TestStreamPress.context(base: base, currentToken: currentToken), site: "test stream")
    }

    /// A listed direct pick, pressed and handed off in this turn: a context without a stamp carries
    /// the press-time token (`pressFallback`); a stamped one is checked on its stamp. A manual pick
    /// restarts the Still Watching run.
    @discardableResult
    func pressDirect(_ base: PlaybackContext, onAdmit: () -> Void = {}) -> Bool {
        var ctx = base
        if ctx.requestStamp == nil { ctx.pressToken = currentToken() }
        return open(ctx, site: "direct pick", effects: .resetsStillWatching, onAdmit: onAdmit)
    }

    /// The engine-retry alert button's whole action (W5 review r1 #2, r2 #2): the alert goes, the
    /// list ticket is taken at the press, the viewer's action is recorded, then after the delay the
    /// list ticket and the gate on the retry's own provenance (its list stamp, or the test stream's
    /// press token). `onAdmit` gets the retried context and runs only if the retry is admitted.
    func pressEngineRetry(_ retry: EngineRetryTicket,
                          dismissAlert: () -> Void,
                          takeListTicket: (PlaybackContext) -> @MainActor () -> Bool,
                          viewerActed: (String) -> Void,
                          onAdmit: @escaping @MainActor (PlaybackContext) -> Void) {
        dismissAlert()
        let listAccepts = takeListTicket(retry.context)
        viewerActed("engine retry")
        EngineRetry.schedule(retry, after: after, ticketAccepts: listAccepts,
                             open: { ctx in self.open(ctx, site: "engine retry", onAdmit: { onAdmit(ctx) }) })
    }

    /// The external hand-off's prepare check (spec 11.3). It hands nothing off, so it applies no
    /// effect: the launch (`ExternalLaunch`) or the built-in fallback does, once admitted.
    func prepareExternal(_ provenance: HandoffProvenance) -> Bool {
        gate.decide(.externalPrepare, provenance, site: "external hand-off") == .proceed
    }

    /// The external player's intent could not be built: the same source plays in NuvioTV, with the
    /// toast and the Still Watching reset as effects of its admission (a refusal leaves neither).
    @discardableResult
    func openExternalFallback(_ ctx: PlaybackContext) -> Bool {
        open(ctx, site: "external fallback", effects: [.resetsStillWatching, .announcesFallback])
    }
}

/// The external player's launch after the picker closed: a second `Start` check at the end of the
/// wait, immediately before `open`. A refusal opens nothing and cancels only the session this launch
/// prepared (`cancelLaunch(sessionId:)` drops it only if it is still that one). The second of the two
/// places the rule at `HandOffEffects` allows: `effects` apply once the open is issued.
@MainActor
enum ExternalLaunch {
    static let waitMs = 100

    static func run(url: URL, provenance: HandoffProvenance, sessionId: String?, gate: HandoffGate,
                    effects: HandOffEffects = [],
                    sleep: () async -> Void,
                    open: (URL, @escaping @MainActor (Bool) -> Void) -> Void,
                    cancelLaunch: @escaping @MainActor (String) -> Void) async {
        await sleep()
        switch gate.decide(.externalLaunch, provenance, sessionPrepared: sessionId != nil, site: "external launch") {
        case .proceed:
            open(url) { opened in
                // Upstream 99ced26a: a launch that carried a return callback but never opened drops
                // its pending session.
                if !opened, let sessionId {
                    print("[StreamPicker] external player did not open; dropping its return session")
                    cancelLaunch(sessionId)
                }
            }
            // The picker is gone by now: there is nothing to announce on.
            HandedOff.apply(effects, announce: { _ in })
        case let .refuse(cancelPreparedSession):
            if cancelPreparedSession, let sessionId { cancelLaunch(sessionId) }
        }
    }

    /// The live seams: a 100 ms sleep, `UIApplication.shared.open`, `ExternalPlaybackReturn.cancelLaunch`.
    static func runLive(url: URL, provenance: HandoffProvenance, sessionId: String?, effects: HandOffEffects) async {
        await run(url: url, provenance: provenance, sessionId: sessionId, gate: .live, effects: effects,
                  sleep: { try? await Task.sleep(for: .milliseconds(waitMs)) },
                  open: { url, done in UIApplication.shared.open(url, options: [:]) { opened in done(opened) } },
                  cancelLaunch: { ExternalPlaybackReturn.shared.cancelLaunch(sessionId: $0) })
    }
}
