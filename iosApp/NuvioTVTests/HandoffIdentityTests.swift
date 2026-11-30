import XCTest
import SharedCore
@testable import NuvioTV

/// Scope identity W5 (spec 11.4): the token rule, exhaustively over its inputs.
final class HandoffTokenRuleTests: XCTestCase {
    private let t = HandoffFixtures.token(epoch: 3)
    private let p = HandoffFixtures.token(epoch: 4)

    private enum StampInput: CaseIterable { case absent, nilToken, token }

    /// The oracle, written as the spec's sentence: listed with a stamp → its token; listed without
    /// one → the press token as a fallback; not listed → the press token, unlisted.
    private func expected(listed: Bool, stamp: StampInput, press: IdentityToken?) -> HandoffProvenance {
        if !listed { return .unlisted(press) }
        switch stamp {
        case .absent: return .pressFallback(press)
        case .nilToken: return .stamped(nil)
        case .token: return .stamped(t)
        }
    }

    func testProvenanceIsExhaustive() {
        var cases = 0
        for listed in [false, true] {
            for stampInput in StampInput.allCases {
                for press in [nil, p] as [IdentityToken?] {
                    let stamp: StreamRequestStamp<IdentityToken?>? = switch stampInput {
                    case .absent: nil
                    case .nilToken: HandoffFixtures.stamp(nil)
                    case .token: HandoffFixtures.stamp(t)
                    }
                    XCTAssertEqual(HandoffTokenRule.provenance(listed: listed, stamp: stamp, pressToken: press),
                                   expected(listed: listed, stamp: stampInput, press: press),
                                   "listed=\(listed) stamp=\(stampInput) press=\(press != nil)")
                    cases += 1
                }
            }
        }
        XCTAssertEqual(cases, 12)
    }

    func testChooseIsExhaustive() {
        var cases = 0
        for token in [nil, t] as [IdentityToken?] {
            let stamped = HandoffTokenRule.choose(.stamped(token))
            XCTAssertTrue(HandoffFixtures.same(stamped.token, token)); XCTAssertTrue(stamped.validatesList)
            let fallback = HandoffTokenRule.choose(.pressFallback(token))
            XCTAssertTrue(HandoffFixtures.same(fallback.token, token)); XCTAssertFalse(fallback.validatesList)
            let unlisted = HandoffTokenRule.choose(.unlisted(token))
            XCTAssertTrue(HandoffFixtures.same(unlisted.token, token)); XCTAssertFalse(unlisted.validatesList)
            cases += 3
        }
        XCTAssertEqual(cases, 6)
    }

    /// Unlisted is exempt from list validation only: its press token is still the one the gate is asked about.
    @MainActor
    func testUnlistedIsCheckedForIdentity() {
        let fake = FakeHandoffGate(openToken: t)
        XCTAssertEqual(fake.gate().decide(.builtInOpen, .unlisted(t), site: "s"), .proceed)
        XCTAssertEqual(fake.asked.count, 1)
        fake.move(to: .writesClosed)
        XCTAssertEqual(fake.gate().decide(.builtInOpen, .unlisted(t), site: "s"), .refuse(cancelPreparedSession: false))
        XCTAssertEqual(fake.asked.count, 2)
    }

    func testAStampWinsOverAPressToken() {
        XCTAssertEqual(HandoffTokenRule.provenance(listed: true, stamp: HandoffFixtures.stamp(t), pressToken: p), .stamped(t))
        XCTAssertEqual(HandoffTokenRule.provenance(listed: true, stamp: HandoffFixtures.stamp(nil), pressToken: p), .stamped(nil))
    }

    @MainActor
    func testProvenanceOfAContextReadsItsThreeFields() {
        var test = HandoffFixtures.testStreamContext()
        XCTAssertEqual(HandoffTokenRule.provenance(of: test), .unlisted(nil))
        test.pressToken = p
        XCTAssertEqual(HandoffTokenRule.provenance(of: test), .unlisted(p))
        var row = HandoffFixtures.listedContext(stamp: nil)
        row.pressToken = p
        XCTAssertEqual(HandoffTokenRule.provenance(of: row), .pressFallback(p))
        row.requestStamp = HandoffFixtures.stamp(t)
        XCTAssertEqual(HandoffTokenRule.provenance(of: row), .stamped(t))
    }
}

/// Scope identity W5 (spec 11.3): the decision table, exhaustively.
final class HandoffIdentityRuleTests: XCTestCase {
    private let t = HandoffFixtures.token(epoch: 3)

    /// The spec's table, row by row.
    private func expected(token: Bool, verdict: GateVerdict?, point: HandoffPoint, prepared: Bool) -> HandoffOutcome {
        if token, verdict == .commit { return .proceed }
        if point == .externalLaunch, prepared { return .refuse(cancelPreparedSession: true) }
        return .refuse(cancelPreparedSession: false)
    }

    func testDecisionTableIsExhaustive() {
        var cases = 0
        for token in [nil, t] as [IdentityToken?] {
            for verdict in [nil] + GateVerdict.allCases.map(Optional.some) {
                for point in HandoffPoint.allCases {
                    for prepared in [false, true] {
                        XCTAssertEqual(
                            HandoffIdentityRule.decide(point: point, token: token, verdict: verdict, sessionPrepared: prepared),
                            expected(token: token != nil, verdict: verdict, point: point, prepared: prepared),
                            "token=\(token != nil) verdict=\(String(describing: verdict)) point=\(point) prepared=\(prepared)")
                        cases += 1
                    }
                }
            }
        }
        XCTAssertEqual(cases, 84)
    }

    func testOnlyCommitProceeds() {
        for verdict in GateVerdict.allCases where verdict != .commit {
            XCTAssertNotEqual(HandoffIdentityRule.decide(point: .builtInOpen, token: t, verdict: verdict, sessionPrepared: false), .proceed)
        }
        XCTAssertEqual(HandoffIdentityRule.decide(point: .builtInOpen, token: t, verdict: .commit, sessionPrepared: false), .proceed)
    }

    @MainActor
    func testANilTokenNeverAsksTheGate() {
        let fake = FakeHandoffGate(openToken: t)
        for point in HandoffPoint.allCases {
            for provenance in [HandoffProvenance.stamped(nil), .pressFallback(nil), .unlisted(nil)] {
                XCTAssertNotEqual(fake.gate().decide(point, provenance, site: "s"), .proceed)
            }
        }
        XCTAssertTrue(fake.asked.isEmpty)
    }

    func testARefusedLaunchCancelsOnlyAPreparedSession() {
        XCTAssertEqual(HandoffIdentityRule.decide(point: .externalLaunch, token: t, verdict: .writesClosed, sessionPrepared: true),
                       .refuse(cancelPreparedSession: true))
        XCTAssertEqual(HandoffIdentityRule.decide(point: .externalLaunch, token: t, verdict: .writesClosed, sessionPrepared: false),
                       .refuse(cancelPreparedSession: false))
        XCTAssertEqual(HandoffIdentityRule.decide(point: .externalPrepare, token: t, verdict: .writesClosed, sessionPrepared: true),
                       .refuse(cancelPreparedSession: false))
        XCTAssertEqual(HandoffIdentityRule.decide(point: .externalLaunch, token: t, verdict: .commit, sessionPrepared: true), .proceed)
    }

    /// SharedCore's verdicts map one to one.
    func testVerdictMapping() {
        XCTAssertEqual(GateVerdict.map(VerdictCommit.shared), .commit)
        XCTAssertEqual(GateVerdict.map(VerdictReject(reason: .staleepoch)), .staleEpoch)
        XCTAssertEqual(GateVerdict.map(VerdictReject(reason: .accountchanged)), .accountChanged)
        XCTAssertEqual(GateVerdict.map(VerdictReject(reason: .barrierinprogress)), .barrierInProgress)
        XCTAssertEqual(GateVerdict.map(VerdictReject(reason: .writesclosed)), .writesClosed)
        XCTAssertEqual(GateVerdict.map(VerdictReject(reason: .impossible)), .impossible)
    }
}

/// Scope identity W5 (spec 11.4): the one consumer of the check.
@MainActor
final class HandoffGateTests: XCTestCase {
    private let t = HandoffFixtures.token(epoch: 3)

    func testAsksWithKindStartOnce() {
        let fake = FakeHandoffGate(openToken: t)
        XCTAssertEqual(fake.gate().decide(.externalPrepare, .stamped(t), site: "prep"), .proceed)
        XCTAssertEqual(fake.asked.count, 1)
        XCTAssertEqual(fake.asked.first?.site, "prep")
        XCTAssertTrue(fake.asked.first?.token.isEqual(t) == true)
        XCTAssertEqual(fake.askedKinds, [.start])
    }

    /// W5 review r3 #2: the built-in open, the external prepare and the external launch each ask
    /// through `HandoffGate.covering` (the constructor `live` uses) with the `Start` kind. The Cloud
    /// completion's kind is checked in `CloudPlayHandoffTests`.
    func testEveryCoveredPickerSiteAsksWithStart() async {
        let fake = FakeHandoffGate(openToken: t)
        let handoff = PickerHandoff(gate: fake.gate(), currentToken: { self.t }, after: { _, _ in },
                                    assign: { _ in }, refused: { _ in })
        XCTAssertTrue(handoff.open(HandoffFixtures.listedContext(stamp: HandoffFixtures.stamp(t)), site: "open"))
        XCTAssertTrue(handoff.prepareExternal(.stamped(t)))
        await ExternalLaunch.run(url: URL(string: "infuse://x")!, provenance: .stamped(t), sessionId: nil,
                                 gate: fake.gate(), sleep: {}, open: { _, done in done(true) }, cancelLaunch: { _ in })
        XCTAssertEqual(fake.asked.map(\.site), ["open", "external hand-off", "external launch"])
        XCTAssertEqual(fake.askedKinds, [.start, .start, .start])
    }

    /// W5 review r3 #2 (gap G2): against SharedCore's own decision in the `Draining` phase, a gate
    /// built by `covering` refuses a covered hand-off; the same check asked as `Publish` would commit.
    func testACoveredHandOffIsRefusedWhileDraining() {
        let scope = IdentityScope(account: AccountKeyNone.shared, slot: 1)
        let draining = IdentityPhaseDraining(from: IdentityEpoch(value: 3))
        let decide: (IdentityToken?, CommitKind, String) -> any Verdict = { token, kind, _ in
            guard let token else { return VerdictReject(reason: .staleepoch) }
            return CommitDecision.shared.decide(token: token, phase: draining, currentScope: scope,
                                         currentEpoch: IdentityEpoch(value: 3), currentAuthSerial: 0, kind: kind)
        }
        let gate = HandoffGate.covering(decide, rejectPoint: nil)
        for point in HandoffPoint.allCases {
            XCTAssertNotEqual(gate.decide(point, .stamped(t), site: "s"), .proceed, "\(point) while draining")
        }
        XCTAssertEqual(GateVerdict.map(decide(t, .publish, "s")), .commit, "a Publish check would have admitted it")
    }

    func testANilTokenIsRefusedWithoutAsking() {
        let fake = FakeHandoffGate(openToken: t)
        XCTAssertEqual(fake.gate().decide(.builtInOpen, .pressFallback(nil), site: "s"), .refuse(cancelPreparedSession: false))
        XCTAssertTrue(fake.asked.isEmpty)
    }

    /// The live check asks with `Start`: SharedCore's own decision refuses `Draining` for `Start`
    /// and admits it for `Publish` (wave 3a's recheck kind). Read through `CommitDecision`.
    func testDrainingRefusesWhatPublishWouldAdmit() {
        let scope = IdentityScope(account: AccountKeyNone.shared, slot: 1)
        let draining = IdentityPhaseDraining(from: IdentityEpoch(value: 3))
        func decide(_ kind: CommitKind) -> GateVerdict {
            GateVerdict.map(CommitDecision.shared.decide(token: t, phase: draining, currentScope: scope,
                                                         currentEpoch: IdentityEpoch(value: 3), currentAuthSerial: 0, kind: kind))
        }
        XCTAssertEqual(decide(.publish), .commit)
        XCTAssertEqual(decide(.start), .barrierInProgress)
        XCTAssertEqual(HandoffGate.liveCheckKind, .start)
    }

    func testDebugRejectKnobRefusesOnlyItsPoint() {
        let fake = FakeHandoffGate(openToken: t)
        let gate = fake.gate(rejectPoint: .builtInOpen)
        XCTAssertEqual(gate.decide(.builtInOpen, .stamped(t), site: "s"), .refuse(cancelPreparedSession: false))
        XCTAssertEqual(gate.decide(.externalPrepare, .stamped(t), site: "s"), .proceed)
        XCTAssertEqual(gate.decide(.externalLaunch, .stamped(t), sessionPrepared: true, site: "s"), .proceed)
    }

    func testPresentRunsOnAdmitThenAssignOnlyOnProceed() {
        let fake = FakeHandoffGate(openToken: t)
        var log: [String] = []
        let ctx = HandoffFixtures.listedContext(stamp: HandoffFixtures.stamp(t))
        XCTAssertTrue(fake.gate().present(ctx, site: "s", onAdmit: { log.append("admit") }, assign: { _ in log.append("assign") }))
        XCTAssertEqual(log, ["admit", "assign"])
        log = []
        fake.move(to: .barrierInProgress)
        XCTAssertFalse(fake.gate().present(ctx, site: "s", onAdmit: { log.append("admit") }, assign: { _ in log.append("assign") }))
        XCTAssertEqual(log, [])
    }
}

/// Scope identity W5 (spec 11.4, G1): the launch after the 100 ms wait.
@MainActor
final class ExternalLaunchTests: XCTestCase {
    private let t = HandoffFixtures.token(epoch: 3)
    private let url = URL(string: "infuse://x-callback-url/play?url=x")!
    private var log: [String] = []

    private func run(_ fake: FakeHandoffGate, sessionId: String?, moveDuringWait: GateVerdict? = nil, opens: Bool = true) async {
        await ExternalLaunch.run(
            url: url, provenance: .stamped(t), sessionId: sessionId, gate: fake.gate(),
            sleep: {
                self.log.append("sleep")
                if let moveDuringWait { fake.move(to: moveDuringWait) }
            },
            open: { _, done in self.log.append("open"); done(opens) },
            cancelLaunch: { self.log.append("cancel \($0)") })
    }

    func testCommitAfterTheWaitOpens() async {
        let fake = FakeHandoffGate(openToken: t)
        await run(fake, sessionId: "s1")
        XCTAssertEqual(log, ["sleep", "open"])
        XCTAssertEqual(fake.asked.count, 1, "the check runs after the wait")
    }

    func testRefusalAfterTheWaitNeitherOpensNorKeepsTheSession() async {
        let fake = FakeHandoffGate(openToken: t)
        await run(fake, sessionId: "s1", moveDuringWait: .writesClosed)
        XCTAssertEqual(log, ["sleep", "cancel s1"])
    }

    func testRefusalWithoutASessionCancelsNothing() async {
        let fake = FakeHandoffGate(openToken: t)
        await run(fake, sessionId: nil, moveDuringWait: .barrierInProgress)
        XCTAssertEqual(log, ["sleep"])
    }

    func testAnOpenFailureStillCancelsItsSession() async {
        let fake = FakeHandoffGate(openToken: t)
        await run(fake, sessionId: "s1", opens: false)
        XCTAssertEqual(log, ["sleep", "open", "cancel s1"])
    }
}
