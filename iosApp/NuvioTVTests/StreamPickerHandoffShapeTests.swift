import XCTest

/// Scope identity W5 code review r1 #2: the picker's hand-off wiring, read from the view's source.
/// The behaviour of what the buttons call is driven end to end in `TestStreamRetryWiringTests`
/// (press, failure, alert retry, delayed reopen with the gate closed in between) and
/// `ExternalFallbackHandoffTests`; this test holds `StreamPickerView` to calling exactly those seams,
/// so a button that assigns the player itself, or reopens without the gate, fails here.
final class StreamPickerHandoffShapeTests: XCTestCase {
    private func code() throws -> String {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("NuvioTV/Screens/StreamPickerView.swift")
        let text = try String(contentsOf: url, encoding: .utf8)
        return text.components(separatedBy: "\n").map(Self.droppingComment).joined(separator: "\n")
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

    /// (i) Every non-nil assignment to the picker's player state (`selected`) is one of the three
    /// known ones: the hand-off's `assign` (behind `openPlayer`'s check), Up Next's in-player
    /// hand-off (decision CF (b), not routed) and the cover binding's setter (SwiftUI writes nil).
    func testThePlayerStateIsAssignedOnlyBehindTheCheck() throws {
        let code = try code()
        let regex = try NSRegularExpression(pattern: #"(?<![\w.])selected\s*=(?!=)\s*+(?!nil\b)"#)
        let allowed = ["assign: { ctx in selected = ctx },", "selected = next", "selected = newValue"]
        var found: [String] = []
        for line in code.components(separatedBy: "\n") {
            let range = NSRange(line.startIndex..., in: line)
            guard regex.firstMatch(in: line, range: range) != nil else { continue }
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            if trimmed.hasPrefix("if let selected") || trimmed.hasPrefix("let selected") { continue }
            found.append(trimmed)
        }
        XCTAssertEqual(found.sorted(), allowed.sorted(),
                       "a new non-nil `selected =` bypasses openPlayer's identity check")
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

    /// (ii) The failure alert's engine-retry button's whole action is `handoff.pressEngineRetry(…)`.
    func testTheAlertRetryButtonOnlyPresses() throws {
        let code = try code()
        let body = try actionBody(code, buttonAnchor: "Button(engine == .mpv ?")
        assertOnlyCalls("handoff.pressEngineRetry", body: body, "the alert's engine-retry button")
        XCTAssertFalse(body.contains("selected"), "the retry button never touches the player state")
        XCTAssertFalse(body.contains("asyncAfter"), "the delay is PickerHandoff's")
    }

    /// Review r1 #1: the fallback branch opens through `openExternalFallback` (whose admission shows
    /// the toast and resets the Still Watching run) and announces nothing itself.
    func testTheExternalFallbackAnnouncesOnlyThroughTheSeam() throws {
        let code = try code()
        let start = try XCTUnwrap(code.range(of: "if fallbackToInternal, let url = URL(string: urlString) {"))
        let brace = try XCTUnwrap(code[start.lowerBound...].firstIndex(of: "{"))
        let branch = try XCTUnwrap(Self.balanced(code, from: brace, open: "{", close: "}"))
        XCTAssertEqual(branch.components(separatedBy: "handoff.openExternalFallback(").count - 1, 2,
                       "both fallback branches (auto and manual) open through the seam")
        XCTAssertFalse(branch.contains("consecutiveAutoPlays"), "the reset is the admission's")
        XCTAssertFalse(branch.contains("showToast(String"), "the toast is the admission's")
        XCTAssertFalse(branch.contains("openPlayer("), "no unannounced second route")
        XCTAssertFalse(code.contains("playing in NuvioTV."), "the fallback toast is shown only by the seam")
    }

    /// The external launch goes through `ExternalLaunch` (its own tests drive `run`); the view never
    /// opens a URL itself.
    func testTheExternalLaunchGoesThroughItsCheck() throws {
        let code = try code()
        XCTAssertFalse(code.contains("UIApplication.shared.open"))
        XCTAssertEqual(code.components(separatedBy: "ExternalLaunch.runLive(").count - 1, 1)
    }
}
