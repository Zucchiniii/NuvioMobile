import XCTest
@testable import NuvioTV

/// Scope identity W3a, focused check 2: the three pure decisions behind its findings
/// (`Screens/StreamRequestCheck.swift`): the external hand-off slot (finding 3), how a dropped
/// in-player choice ends (finding 1), and how the Up Next episode picker opens (finding 2).
final class StreamActionFollowUpTests: XCTestCase {

    // MARK: - Finding 3: a refused hand-off makes no ticket

    /// A free slot makes the ticket exactly once and is then in flight.
    func testAFreeSlotMakesTheTicketOnce() {
        var slot = ExternalHandOffSlot()
        var made = 0
        let ticket = slot.claim { () -> Int in made += 1; return 7 }
        XCTAssertEqual(ticket, 7)
        XCTAssertEqual(made, 1)
        XCTAssertTrue(slot.inFlight)
    }

    /// A slot in flight refuses, and never asks for the ticket. Break: make the ticket before the
    /// in-flight guard in `claim` → made == 1.
    func testASlotInFlightRefusesWithoutMakingATicket() {
        var slot = ExternalHandOffSlot()
        _ = slot.claim { 1 }
        var made = 0
        let refused = slot.claim { () -> Int in made += 1; return 2 }
        XCTAssertNil(refused)
        XCTAssertEqual(made, 0, "a refused press made a ticket")
        XCTAssertTrue(slot.inFlight)
        slot.release()
        XCTAssertFalse(slot.inFlight)
        XCTAssertEqual(slot.claim { 3 }, 3, "released: the next hand-off claims it")
    }

    /// The bug the slot closes, against the real ticket: the first hand-off's ticket is still
    /// accepted after a second press the slot refused (the owner's generation did not move).
    /// Break: as above → the first ticket is `.gone` and neither press opens a player.
    func testTheHandOffUnderwaySurvivesARefusedPress() {
        var slot = ExternalHandOffSlot()
        var ownerGeneration = 0
        func makeTicket() -> StreamResolveTicket<Int> {
            ownerGeneration += 1
            return StreamResolveTicket(check: .none, generation: ownerGeneration)
        }
        let first = slot.claim(makeTicket)
        XCTAssertNotNil(first)
        XCTAssertNil(slot.claim(makeTicket), "the second press is refused")
        let acceptance = first?.acceptance(ownerGeneration: ownerGeneration) { _ in .proceed }
        XCTAssertEqual(acceptance, .accept)
    }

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
