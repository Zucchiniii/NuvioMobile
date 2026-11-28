import XCTest
@testable import NuvioTV

/// Scope identity W3a, focused check 2: two of the pure decisions behind its findings
/// (`Screens/StreamRequestCheck.swift`): how a dropped in-player choice ends (finding 1) and how
/// the Up Next episode picker opens (finding 2). The pick in flight (findings 3/3b) is
/// `PickFlightTests`.
final class StreamActionFollowUpTests: XCTestCase {

    // MARK: - Finding 1: how a dropped choice ends

    private static let decisions: [StreamActionDecision] = [
        .proceed, .ignore, .reload, .finish(.loaded), .finish(.silent), .finish(.failed),
        .drop(.listChanged), .drop(.identityChanged), .drop(.failed),
    ]
    private static let phases: [StreamRequestPhase?] = [
        nil, .settling, .loading, .checking, .finished(.loaded), .finished(.silent), .finished(.failed),
    ]

    /// Every decision × every phase after it: withdrawn exactly for an identity change (the
    /// decision says so, or an ignore of a request that already ended silent); abandoned otherwise.
    func testChoiceEndIsExhaustive() {
        for decision in Self.decisions {
            for phase in Self.phases {
                let expected: ViewerChoiceEnd
                switch decision {
                case .finish(.silent), .drop(.identityChanged):
                    expected = .withdrawn
                case .ignore where phase == .finished(.silent):
                    expected = .withdrawn
                default:
                    expected = .abandoned
                }
                XCTAssertEqual(decision.choiceEnd(phaseAfter: phase), expected, "\(decision) / \(String(describing: phase))")
            }
        }
    }

    // MARK: - Finding 2: how the episode picker opens

    /// Every cause × launch × auto-play setting. Break: drop `cause == .lookupFailed` from
    /// `forceManual` → an automatic walk with a fresh budget after a failed lookup.
    func testEpisodePickerOpeningIsExhaustive() {
        for cause in [EpisodePickerCause.sourceFailed, .lookupFailed] {
            for manual in [false, true] {
                for autoPlay in [false, true] {
                    let opening = EpisodePickerOpening.decide(cause: cause, launchedManually: manual, autoPlayOn: autoPlay)
                    let forceManual = cause == .lookupFailed || manual || !autoPlay
                    XCTAssertEqual(opening, EpisodePickerOpening(forceManual: forceManual, notice: cause),
                                   "\(cause) manual=\(manual) autoPlay=\(autoPlay)")
                }
            }
        }
    }

    /// The lookup failure is reported as one, not as the fixed "source failed" line. Break: map
    /// both causes to the source-failed text → the two are equal.
    func testTheLookupFailureHasItsOwnNotice() {
        XCTAssertEqual(EpisodePickerCause.lookupFailed.noticeText, String(localized: "Stream lookup failed."))
        XCTAssertEqual(EpisodePickerCause.sourceFailed.noticeText,
                       String(localized: "The next episode\u{2019}s source failed. Choose one below."))
        XCTAssertNotEqual(EpisodePickerCause.lookupFailed.noticeText, EpisodePickerCause.sourceFailed.noticeText)
    }
}
