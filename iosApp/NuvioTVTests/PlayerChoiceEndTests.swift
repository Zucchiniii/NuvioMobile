import XCTest
@testable import NuvioTV
import SharedCore

/// Scope identity W3a, focused check 2, finding 1: `PlayerChoiceLedger.choiceEnded`. A choice
/// abandoned by its own failure hands back what it held (as `choiceAbandoned`); a choice withdrawn
/// by an identity change ends pending the same way but replays nothing.
@MainActor
final class PlayerChoiceEndTests: XCTestCase {

    private func failure() -> PlaybackFailure {
        PlaybackFailure(reason: "mpv: loading failed", positionSec: 0, secondsPlayed: 0,
                        startedPlaying: false, kind: .http)
    }

    private func context(_ name: String) -> PlaybackContext {
        var ctx = PlaybackContext(
            url: URL(string: "https://cdn.example.com/\(name).mkv")!, title: name, contentType: "series",
            parentMetaId: "tt1", videoId: "tt1:1:2", season: 1, episode: 2, poster: nil, background: nil,
            providerName: nil, providerAddonId: nil, streamTitle: nil, streamSubtitle: nil, externalSubtitles: [])
        ctx.launchSource = .nextEpisode
        return ctx
    }

    /// A ledger with a held failure of `playing` for the pending choice `pick`
    /// (`deferred`: the failure's link rejection waits for a refresh).
    private func heldFailure(deferred: Bool = false) -> (PlayerChoiceLedger, PlaybackContext, UUID) {
        var ledger = PlayerChoiceLedger()
        let playing = context("playing")
        let pick = UUID()
        ledger.choiceBegan(pick)
        XCTAssertEqual(ledger.failureArrived(context: playing, failure: failure(), rejectionDeferred: deferred), .hold)
        return (ledger, playing, pick)
    }

    /// Abandoned: the held failure comes back to be routed (today's behaviour, kept).
    func testAnAbandonedChoiceReplaysTheHeldFailure() {
        let (held, playing, pick) = heldFailure()
        var ledger = held
        let replay = ledger.choiceEnded(pick, .abandoned)
        XCTAssertEqual(replay?.contextId, playing.id)
        XCTAssertEqual(replay?.failure, failure())
        XCTAssertFalse(ledger.choicePending)
    }

    /// Withdrawn: pending ends, nothing is replayed (no alert, no episode walk), and the failure is
    /// no longer held. Break: map `.withdrawn` to `choiceAbandoned` → the failure comes back.
    func testAWithdrawnChoiceReplaysNothing() {
        let (held, playing, pick) = heldFailure()
        var ledger = held
        XCTAssertNil(ledger.choiceEnded(pick, .withdrawn), "a withdrawn choice replayed its held failure")
        XCTAssertFalse(ledger.choicePending)
        XCTAssertFalse(ledger.failureHeld)
        XCTAssertEqual(ledger.openFailure?.contextId, playing.id, "still open: its close applies a deferral")
        XCTAssertNil(ledger.choiceAbandoned(pick), "the choice ended once")
    }

    /// Withdrawn with a held start-up limit: the limit is void (nothing comes back).
    func testAWithdrawnChoiceVoidsAHeldStartupLimit() {
        var ledger = PlayerChoiceLedger()
        let slow = context("slow")
        let pick = UUID()
        ledger.choiceBegan(pick)
        XCTAssertEqual(ledger.startupLimitReached(contextId: slow.id), .hold)
        XCTAssertNil(ledger.choiceEnded(pick, .withdrawn))
        XCTAssertNil(ledger.heldStartupLimit)
    }

    /// A deferred link rejection is still handed back when the withdrawn choice's context leaves
    /// the screen (the identity change closes the player).
    func testAWithdrawnChoiceKeepsADeferredRejectionForTheClose() {
        let (held, playing, pick) = heldFailure(deferred: true)
        var ledger = held
        XCTAssertNil(ledger.choiceEnded(pick, .withdrawn))
        XCTAssertEqual(ledger.contextPresented(nil)?.contextId, playing.id)
    }

    /// Either end is a no-op for a choice that is not the pending one (superseded or done).
    func testAnEndOfAnotherChoiceChangesNothing() {
        for end in [ViewerChoiceEnd.abandoned, .withdrawn] {
            let (held, _, pick) = heldFailure()
            var ledger = held
            XCTAssertNil(ledger.choiceEnded(UUID(), end), "\(end)")
            XCTAssertTrue(ledger.choicePending, "\(end)")
            XCTAssertTrue(ledger.failureHeld, "\(end)")
            XCTAssertNotNil(ledger.choiceEnded(pick, .abandoned), "\(end): the pending one still ends")
        }
    }
}
