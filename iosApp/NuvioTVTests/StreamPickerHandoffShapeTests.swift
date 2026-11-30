import XCTest

/// Scope identity W5 code review r1 #2: the picker's hand-off wiring, read from the view's source.
/// The behaviour of what the buttons call is driven end to end in `TestStreamRetryWiringTests`
/// (press, failure, alert retry, delayed reopen with the gate closed in between) and
/// `ExternalFallbackHandoffTests`; this test holds `StreamPickerView` to calling exactly those seams,
/// so a button that assigns the player itself, or reopens without the gate, fails here.
final class StreamPickerHandoffShapeTests: XCTestCase {
    private static var appDir: URL {
        URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("NuvioTV")
    }

    /// A file's code with its `//` comments dropped (default: the picker).
    private func code(_ path: String = "Screens/StreamPickerView.swift") throws -> String {
        let text = try String(contentsOf: Self.appDir.appendingPathComponent(path), encoding: .utf8)
        return text.components(separatedBy: "\n").map(Self.droppingComment).joined(separator: "\n")
    }

    /// The body of the first `{ … }` block at or after `anchor`.
    private func block(_ code: String, after anchor: String) throws -> Range<String.Index> {
        let start = try XCTUnwrap(code.range(of: anchor), "\(anchor) not found")
        // From the anchor's last character (an anchor may end on the block's own `{`).
        let brace = try XCTUnwrap(code[code.index(before: start.upperBound)...].firstIndex(of: "{"))
        let body = try XCTUnwrap(Self.balanced(code, from: brace, open: "{", close: "}"))
        let bodyStart = code.index(after: brace)
        return bodyStart..<code.index(bodyStart, offsetBy: body.count)
    }

    private func matches(_ pattern: String, in code: String) throws -> [Range<String.Index>] {
        let regex = try NSRegularExpression(pattern: pattern)
        return regex.matches(in: code, range: NSRange(code.startIndex..., in: code))
            .compactMap { Range($0.range, in: code) }
    }

    /// The line without its `//` comment (a `//` inside a string literal stays).
    private static func droppingComment(_ line: String) -> String {
        var inString = false
        var escaped = false
        var previous: Character?
        var index = line.startIndex
        while index < line.endIndex {
            let c = line[index]
            if inString {
                if escaped { escaped = false } else if c == "\\" { escaped = true } else if c == "\"" { inString = false }
            } else if c == "\"" {
                inString = true
            } else if c == "/", previous == "/" {
                return String(line[..<line.index(before: index)])
            }
            previous = inString ? nil : c
            index = line.index(after: index)
        }
        return line
    }

    /// The text between the `open` bracket at `start` and its match (string literals skipped).
    private static func balanced(_ s: String, from start: String.Index, open: Character, close: Character) -> String? {
        precondition(s[start] == open)
        var depth = 0
        var inString = false
        var escaped = false
        var index = start
        while index < s.endIndex {
            let c = s[index]
            if inString {
                if escaped { escaped = false } else if c == "\\" { escaped = true } else if c == "\"" { inString = false }
            } else if c == "\"" {
                inString = true
            } else if c == open {
                depth += 1
            } else if c == close {
                depth -= 1
                if depth == 0 { return String(s[s.index(after: start)..<index]) }
            }
            index = s.index(after: index)
        }
        return nil
    }

    /// Asserts `body` is one call to `method` and nothing else (its arguments may hold closures).
    private func assertOnlyCalls(_ method: String, body: String, _ what: String,
                                 file: StaticString = #filePath, line: UInt = #line) {
        let trimmed = body.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix(method + "(") else {
            return XCTFail("\(what) must call only \(method)(…); it starts with: \(trimmed.prefix(80))", file: file, line: line)
        }
        let paren = trimmed.index(trimmed.startIndex, offsetBy: method.count)
        guard let args = Self.balanced(trimmed, from: paren, open: "(", close: ")") else {
            return XCTFail("\(what): unbalanced call", file: file, line: line)
        }
        let call = method + "(" + args + ")"
        XCTAssertEqual(trimmed, call, "\(what) must do nothing but call \(method)(…)", file: file, line: line)
    }

    /// The action closure of the first `Button` whose text at or after `anchor` opens it.
    private func actionBody(_ code: String, buttonAnchor: String, labelAnchor: String? = nil) throws -> String {
        let anchorRange: Range<String.Index>
        if let labelAnchor {
            // `Button { … } label: { Label("…") }`: the last `Button {` before the label.
            let label = try XCTUnwrap(code.range(of: labelAnchor), "label \(labelAnchor) not found")
            anchorRange = try XCTUnwrap(code.range(of: buttonAnchor, options: .backwards,
                                                   range: code.startIndex..<label.lowerBound))
        } else {
            anchorRange = try XCTUnwrap(code.range(of: buttonAnchor), "\(buttonAnchor) not found")
        }
        let brace = try XCTUnwrap(code[anchorRange.lowerBound...].firstIndex(of: "{"))
        return try XCTUnwrap(Self.balanced(code, from: brace, open: "{", close: "}"))
    }

    /// (i) Every non-nil assignment to the picker's player state (`selected`, with or without
    /// `self.`) lies in one of three places, by location: the hand-off builder's `assign` (behind
    /// `openPlayer`'s check; exactly one there), Up Next's in-player hand-off (decision CF (b), not
    /// routed) and the cover binding's setter (SwiftUI writes nil).
    func testThePlayerStateIsAssignedOnlyBehindTheCheck() throws {
        let code = try code()
        let hits = try matches(#"(?<![\w.$])(?<!let )(?<!var )(?:self\s*\.\s*)?selected\s*=(?!=)\s*+(?!nil\b)"#, in: code)
        let builder = try block(code, after: "private var handoff: PickerHandoff")
        let upNext = try block(code, after: "onPlayNext: {")
        let cover = try block(code, after: "private var playerCoverBinding: Binding<PlaybackContext?>")
        let allowed = [builder, upNext, cover]
        for hit in hits where !allowed.contains(where: { $0.contains(hit.lowerBound) }) {
            let line = code[code.lineRange(for: hit)].trimmingCharacters(in: .whitespacesAndNewlines)
            XCTFail("a non-nil player assignment outside openPlayer's admitted path: \(line)")
        }
        XCTAssertEqual(hits.filter { builder.contains($0.lowerBound) }.count, 1, "the builder assigns once")
        XCTAssertFalse(code.contains("handoff.assign"), "the view never assigns through the seam's `assign` itself")
        XCTAssertFalse(code.contains("EngineRetry.schedule"), "the retry is scheduled only by PickerHandoff")
        XCTAssertFalse(code.contains(".present("), "built-in opens go through PickerHandoff.open")
    }

    /// (ii) The "Play test stream" button's whole action is `handoff.pressTestStream(…)`.
    func testTheTestStreamButtonOnlyPresses() throws {
        let code = try code()
        let body = try actionBody(code, buttonAnchor: "Button {", labelAnchor: "Label(\"Play test stream")
        assertOnlyCalls("handoff.pressTestStream", body: body, "the test-stream button")
    }

    /// (ii) The failure alert's engine-retry button's whole action is `handoff.pressEngineRetry(retry, …)`
    /// with the alert's own ticket (review r2 #2: a ticket is made only from the failed context).
    func testTheAlertRetryButtonOnlyPresses() throws {
        let code = try code()
        XCTAssertTrue(code.contains("if let retry = alert.retry {"))
        let body = try actionBody(code, buttonAnchor: "Button(retry.engine == .mpv ?")
        assertOnlyCalls("handoff.pressEngineRetry", body: body, "the alert's engine-retry button")
        let trimmed = body.trimmingCharacters(in: .whitespacesAndNewlines)
        XCTAssertTrue(trimmed.dropFirst("handoff.pressEngineRetry(".count)
                        .trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("retry,"),
                      "the alert's ticket is handed back as it is")
        XCTAssertFalse(body.contains("selected"), "the retry button never touches the player state")
        XCTAssertFalse(body.contains("asyncAfter"), "the delay is PickerHandoff's")
    }

    /// Review r2 #1, the rule at `HandOffEffects`: the Still Watching reset and the fallback toast
    /// happen only in `HandedOff.apply`, which only the admitted built-in open and the admitted
    /// external launch call. The picker never touches either.
    func testHandOffEffectsLiveOnlyInTheTwoAdmittedEffects() throws {
        let view = try code()
        XCTAssertFalse(view.contains("consecutiveAutoPlays"), "the picker never counts a playback itself")
        XCTAssertFalse(view.contains("playing in NuvioTV"), "the picker never shows the fallback toast itself")
        XCTAssertFalse(view.contains("HandedOff."), "the picker never applies hand-off effects itself")

        let seam = try code("Screens/HandoffIdentity.swift")
        let apply = try block(seam, after: "fileprivate static func apply(")
        let resets = try matches(#"consecutiveAutoPlays\s*="#, in: seam)
        XCTAssertEqual(resets.count, 1)
        XCTAssertTrue(resets.allSatisfy { apply.contains($0.lowerBound) }, "the one reset is in HandedOff.apply")
        let toast = try block(seam, after: "static var externalFallbackMessage: String")
        let literals = try matches("playing in NuvioTV", in: seam)
        XCTAssertEqual(literals.count, 1)
        XCTAssertTrue(literals.allSatisfy { toast.contains($0.lowerBound) })
        XCTAssertFalse(seam[apply].contains("HandedOff.apply("))
        let calls = try matches(#"HandedOff\.apply\("#, in: seam)
        // The anchor ends past the `= {}` default, so the block is the body.
        let open = try block(seam, after: "onAdmit: () -> Void = {}) -> Bool")
        let run = try block(seam, after: "static func run(url: URL, provenance: HandoffProvenance")
        XCTAssertEqual(calls.count, 2, "exactly two admitted effects apply hand-off effects")
        XCTAssertEqual(calls.filter { open.contains($0.lowerBound) }.count, 1, "the built-in open's admission")
        XCTAssertEqual(calls.filter { run.contains($0.lowerBound) }.count, 1, "the external launch's admission")
        let runBody = String(seam[run])
        let proceedAt = try XCTUnwrap(runBody.range(of: "case .proceed:"))
        let refuseAt = try XCTUnwrap(runBody.range(of: "case let .refuse"))
        let applyAt = try XCTUnwrap(runBody.range(of: "HandedOff.apply("))
        XCTAssertTrue(proceedAt.upperBound <= applyAt.lowerBound && applyAt.upperBound <= refuseAt.lowerBound,
                      "the launch applies its effects only once admitted")

        // Every other app file keeps away from the toast (the player's own resets are input, not hand-offs).
        let files = FileManager.default.enumerator(at: Self.appDir, includingPropertiesForKeys: nil)?
            .compactMap { $0 as? URL }.filter { $0.pathExtension == "swift" } ?? []
        for file in files where file.lastPathComponent != "HandoffIdentity.swift" {
            let text = try String(contentsOf: file, encoding: .utf8)
            XCTAssertFalse(text.contains("playing in NuvioTV"), "\(file.lastPathComponent) shows the fallback toast")
            XCTAssertFalse(text.contains("HandedOff.apply"), "\(file.lastPathComponent) applies hand-off effects")
        }
    }

    /// Review r1 #1: the fallback branch opens through `openExternalFallback` and announces nothing itself.
    func testTheExternalFallbackAnnouncesOnlyThroughTheSeam() throws {
        let code = try code()
        let branch = String(code[try block(code, after: "if fallbackToInternal, let url = URL(string: urlString) {")])
        XCTAssertEqual(branch.components(separatedBy: "handoff.openExternalFallback(").count - 1, 2,
                       "both fallback branches (auto and manual) open through the seam")
        XCTAssertFalse(branch.contains("showToast("), "the toast is the admission's")
        XCTAssertFalse(branch.contains("openPlayer("), "no unannounced second route")
    }

    /// The external launch goes through `ExternalLaunch` (its own tests drive `run`); the view never
    /// opens a URL itself, and its prepare check is the seam's.
    func testTheExternalLaunchGoesThroughItsCheck() throws {
        let code = try code()
        XCTAssertFalse(code.contains("UIApplication.shared.open"))
        XCTAssertEqual(code.components(separatedBy: "ExternalLaunch.runLive(").count - 1, 1)
        XCTAssertTrue(code.contains("handoff.prepareExternal("))
        XCTAssertFalse(code.contains(".externalPrepare"))
    }

    /// W5 review r3 #1: `routeFailure` makes each alert in one seam call from the failed context it
    /// was given (`ctx`, never rebuilt), and the alert reaches the pending slot unchanged.
    func testTheFailureAlertIsMadeFromTheFailedContext() throws {
        let code = try code()
        XCTAssertTrue(code.contains("private func routeFailure(_ failure: PlaybackFailure, context ctx: PlaybackContext) {"))
        let route = String(code[try block(code, after: "private func routeFailure(_ failure: PlaybackFailure, context ctx: PlaybackContext) {")])
        XCTAssertEqual(try matches(#"\b(let|var)\s+ctx\b|(?<![\w.])ctx\s*=(?!=)"#, in: route).count, 0, "ctx is never rebound")
        let calls = try matches(#"PickerFailureAlert\.(returnFailure|manual)\("#, in: route)
        XCTAssertEqual(calls.count, 2, "one call per alert kind")
        for call in calls {
            let paren = route.index(before: call.upperBound)
            let args = try XCTUnwrap(Self.balanced(route, from: paren, open: "(", close: ")"))
            XCTAssertTrue(args.hasPrefix("of: ctx,"), "the alert is made from the failed context itself: \(args.prefix(60))")
        }
        XCTAssertTrue(route.contains("pendingManualFailureAlert = alert\n"), "the return alert is queued unchanged")
        XCTAssertTrue(route.contains("pendingManualFailureAlert = PickerFailureAlert.manual(of: ctx,"),
                      "the manual alert is queued unchanged")
        let routeRange = try block(code, after: "private func routeFailure(_ failure: PlaybackFailure, context ctx: PlaybackContext) {")
        for hit in try matches(#"PickerFailureAlert\.|EngineRetryTicket\."#, in: code) where !routeRange.contains(hit.lowerBound) {
            XCTFail("an alert or a retry ticket made outside routeFailure")
        }
        for hit in try matches(#"pendingManualFailureAlert\s*=(?!=)\s*+(?!nil\b)"#, in: code) where !routeRange.contains(hit.lowerBound) {
            XCTFail("an alert queued outside routeFailure: \(code[code.lineRange(for: hit)])")
        }
    }

    /// W5 review r3 #2: the live gate is SharedCore's own check, unwrapped, through `covering` (the
    /// constructor the tests share), and no app code builds a gate any other way.
    func testTheLiveGateIsTheSharedConstructorOverTheRealCheck() throws {
        let seam = try code("Screens/HandoffIdentity.swift")
        let live = String(seam[try block(seam, after: "static var live: HandoffGate {")])
        XCTAssertEqual(live.trimmingCharacters(in: .whitespacesAndNewlines),
                       "covering(IdentityGate.shared.check(token:kind:site:), rejectPoint: debugRejectPoint)")
        let covering = try block(seam, after: "static func covering(")
        let built = try matches(#"HandoffGate\(check:"#, in: seam)
        XCTAssertEqual(built.count, 1)
        XCTAssertTrue(built.allSatisfy { covering.contains($0.lowerBound) }, "a gate is built only by covering")
        XCTAssertTrue(seam[covering].contains("identityCheck(token, liveCheckKind, site)"))
        XCTAssertEqual(try matches(#"IdentityGate\.shared\.check"#, in: seam).count, 1)
        let files = FileManager.default.enumerator(at: Self.appDir, includingPropertiesForKeys: nil)?
            .compactMap { $0 as? URL }.filter { $0.pathExtension == "swift" && $0.lastPathComponent != "HandoffIdentity.swift" } ?? []
        for file in files {
            let text = try String(contentsOf: file, encoding: .utf8)
            XCTAssertFalse(text.contains("HandoffGate("), "\(file.lastPathComponent) builds its own hand-off gate")
        }
    }
}
