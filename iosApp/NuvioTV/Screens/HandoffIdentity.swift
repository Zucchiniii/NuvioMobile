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

    static var live: HandoffGate {
        HandoffGate(
            check: { token, site in GateVerdict.map(IdentityGate.shared.check(token: token, kind: liveCheckKind, site: site)) },
            rejectPoint: debugRejectPoint
        )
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

/// The failure alert's engine retry: its delay and its fire.
@MainActor
enum EngineRetry {
    /// Lets the alert finish dismissing before the player cover presents.
    static let delay: TimeInterval = 0.35

    static func schedule(_ retry: PlaybackContext,
                         after: (TimeInterval, @escaping @MainActor () -> Void) -> Void,
                         ticketAccepts: @escaping @MainActor () -> Bool,
                         open: @escaping @MainActor (PlaybackContext) -> Bool) {
        after(delay) {
            guard ticketAccepts() else { return }
            _ = open(retry)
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

    nonisolated static func liveAfter(_ delay: TimeInterval, _ fire: @escaping @MainActor () -> Void) {
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) { MainActor.assumeIsolated { fire() } }
    }

    /// The single built-in open: a `Start` check, then `onAdmit` and the assignment in this turn.
    @discardableResult
    func open(_ ctx: PlaybackContext, site: String, onAdmit: () -> Void = {}) -> Bool {
        if gate.present(ctx, site: site, onAdmit: onAdmit, assign: assign) { return true }
        refused(ctx)
        return false
    }

    /// The "Play test stream" button: the context carries the press-time token.
    func pressTestStream(_ base: PlaybackContext) {
        open(TestStreamPress.context(base: base, currentToken: currentToken), site: "test stream")
    }

    /// A listed direct pick, pressed and handed off in this turn: a context without a stamp carries
    /// the press-time token (`pressFallback`); a stamped one is checked on its stamp.
    @discardableResult
    func pressDirect(_ base: PlaybackContext, onAdmit: () -> Void = {}) -> Bool {
        var ctx = base
        if ctx.requestStamp == nil { ctx.pressToken = currentToken() }
        return open(ctx, site: "direct pick", onAdmit: onAdmit)
    }

    /// The failure alert's "Try with mpv" / "Try Native Player": after the delay, the ticket, then
    /// the gate on the retry's own provenance (a test-stream retry keeps its press token).
    func scheduleEngineRetry(_ retry: PlaybackContext, ticketAccepts: @escaping @MainActor () -> Bool,
                             onAdmit: @escaping @MainActor () -> Void) {
        EngineRetry.schedule(retry, after: after, ticketAccepts: ticketAccepts,
                             open: { self.open($0, site: "engine retry", onAdmit: onAdmit) })
    }

    /// The engine-retry alert button's whole action (W5 review r1 #2): the alert goes, the list
    /// ticket is taken at the press, the viewer's action is recorded, then the delayed, gated retry.
    /// `onAdmit` runs only if the retry is admitted.
    func pressEngineRetry(_ retry: PlaybackContext,
                          dismissAlert: () -> Void,
                          takeTicket: () -> @MainActor () -> Bool,
                          viewerActed: (String) -> Void,
                          onAdmit: @escaping @MainActor () -> Void) {
        dismissAlert()
        let ticketAccepts = takeTicket()
        viewerActed("engine retry")
        scheduleEngineRetry(retry, ticketAccepts: ticketAccepts, onAdmit: onAdmit)
    }

    /// The external player's intent could not be built: the same source plays in NuvioTV. The toast
    /// and the Still Watching reset are effects of the admission (W5 review r1 #1), so a refused
    /// fallback leaves neither behind.
    @discardableResult
    func openExternalFallback(_ ctx: PlaybackContext, announce: (String) -> Void) -> Bool {
        open(ctx, site: "external fallback") {
            announce(Self.externalFallbackMessage)
            NextEpisodeEngine.consecutiveAutoPlays = 0
        }
    }

    static var externalFallbackMessage: String {
        String(localized: "Couldn\u{2019}t open the external player \u{2014} playing in NuvioTV.")
    }
}

/// The external player's launch after the picker closed: a second `Start` check at the end of the
/// wait, immediately before `open`. A refusal opens nothing and cancels only the session this launch
/// prepared (`cancelLaunch(sessionId:)` drops it only if it is still that one).
@MainActor
enum ExternalLaunch {
    static let waitMs = 100

    static func run(url: URL, provenance: HandoffProvenance, sessionId: String?, gate: HandoffGate,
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
        case let .refuse(cancelPreparedSession):
            if cancelPreparedSession, let sessionId { cancelLaunch(sessionId) }
        }
    }

    /// The live seams: a 100 ms sleep, `UIApplication.shared.open`, `ExternalPlaybackReturn.cancelLaunch`.
    static func runLive(url: URL, provenance: HandoffProvenance, sessionId: String?) async {
        await run(url: url, provenance: provenance, sessionId: sessionId, gate: .live,
                  sleep: { try? await Task.sleep(for: .milliseconds(waitMs)) },
                  open: { url, done in UIApplication.shared.open(url, options: [:]) { opened in done(opened) } },
                  cancelLaunch: { ExternalPlaybackReturn.shared.cancelLaunch(sessionId: $0) })
    }
}
