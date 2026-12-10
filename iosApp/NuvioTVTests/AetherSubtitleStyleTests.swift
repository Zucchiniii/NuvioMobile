import CoreGraphics
import XCTest
import SharedCore
@testable import NuvioTV

/// Aether (Phase 1), plan section 5: the Apple TV's subtitle style mapped onto the overlay's text style
/// (`AetherSubtitleStyle`) and the overlay geometry (`AetherSubtitleLayout`).
final class AetherSubtitleStyleTests: XCTestCase {

    private func input(_ system: SystemCaptionStyle = .default, bottomOffset: Int = 20) -> AetherSubtitleStyle.Input {
        .init(system: system, bottomOffset: bottomOffset)
    }

    private func system(text: Int64 = 0xFFFF_FFFF, bg: Int64 = 0, window: Int64 = 0x8000_0000, radius: Double = 8,
                        size: Double = 1, edge: SystemCaptionStyle.Edge = .none,
                        face: SystemCaptionStyle.Face = .system(weight: 0.23)) -> SystemCaptionStyle {
        SystemCaptionStyle(textARGB: text, backgroundARGB: bg, windowARGB: window, windowCornerRadius: radius,
                           relativeSize: size, edge: edge, face: face)
    }

    // MARK: Mapping

    func testInputTakesTheSystemLookAndOnlyTheAppBottomOffset() {
        let s = SubtitleStyleState(textColor: 0xFFFF_FF00, backgroundColor: 0x8000_0000, outlineColor: 0xFF11_2233,
                                   outlineEnabled: false, outlineWidth: 4, bold: true, fontSizeSp: 30,
                                   bottomOffset: 120, stripSdh: false, useForcedSubtitles: false,
                                   showOnlyPreferredLanguages: false)
        let look = system(text: 0xFF00_FFFF, size: 0.75, edge: .dropShadow)
        let i = AetherSubtitleStyle.input(from: s, system: look)
        XCTAssertEqual(i.system, look, "colour, size, bold and outline of the app settings are not used")
        XCTAssertEqual(i.bottomOffset, 120)
        XCTAssertEqual(AetherSubtitleStyle.input(from: SubtitleStyleState.companion.DEFAULT, system: .default), .default)
    }

    func testDefaultsAt1080() {
        let s = AetherSubtitleStyle.resolve(.default, height: 1080)
        XCTAssertEqual(s.fontPoints, 54, accuracy: 0.001, "5 % of a full-height 1080 picture at 100 %")
        XCTAssertEqual(s.outlinePoints, 0, "Apple's default style has no edge")
        XCTAssertNil(s.shadow)
        XCTAssertEqual(s.bottomPadding, (0.08 * 2 / 3 + 0.02) * 1080, accuracy: 0.001)
        XCTAssertEqual(s.textARGB, 0xFFFF_FFFF)
        XCTAssertFalse(s.showsBackground)
        XCTAssertTrue(s.showsWindow, "the half-transparent window")
        XCTAssertEqual(s.windowCornerRadius, 8, accuracy: 0.001)
        XCTAssertEqual(s.face, .system(weight: 0.23))
    }

    func testSizeFollowsTheTextSizeAndThePictureHeight() {
        XCTAssertEqual(AetherSubtitleStyle.resolve(input(system(size: 1.5)), height: 1080).fontPoints, 81, accuracy: 0.001)
        XCTAssertEqual(AetherSubtitleStyle.resolve(input(system(size: 0.5)), height: 1080).fontPoints, 27, accuracy: 0.001)
        XCTAssertEqual(AetherSubtitleStyle.resolve(.default, height: 1080, pictureHeight: 800).fontPoints, 40,
                       accuracy: 0.001, "a 2.39:1 picture letterboxed to 800 pt")
        XCTAssertEqual(AetherSubtitleStyle.resolve(.default, height: 1080, pictureHeight: 1400).fontPoints, 54,
                       accuracy: 0.001, "a cropped (Fill) picture counts as the screen")
        XCTAssertEqual(AetherSubtitleStyle.resolve(.default, height: 1080, pictureHeight: 0).fontPoints, 54,
                       accuracy: 0.001, "no picture yet = the screen")
        XCTAssertEqual(AetherSubtitleStyle.resolve(.default, height: 2160).fontPoints, 108, accuracy: 0.001)
        XCTAssertEqual(AetherSubtitleStyle.fontPoints(relativeSize: 0, pictureHeight: 1080), 54, accuracy: 0.001,
                       "an unset size is 100 %")
        XCTAssertEqual(AetherSubtitleStyle.fontPoints(relativeSize: 10, pictureHeight: 1080), 216, accuracy: 0.001,
                       "clamped to 400 %")
    }

    func testEdgeStyles() {
        let uniform = AetherSubtitleStyle.resolve(input(system(edge: .uniform)), height: 1080)
        XCTAssertEqual(uniform.outlinePoints, 2.7, accuracy: 0.001, "5 % of 54 pt")
        XCTAssertNil(uniform.shadow)
        XCTAssertEqual(AetherSubtitleStyle.outlinePoints(edge: .uniform, fontPoints: 10), 1, accuracy: 0.001,
                       "at least 1 pt")
        XCTAssertEqual(AetherSubtitleStyle.outlinePoints(edge: .dropShadow, fontPoints: 54), 0)
        XCTAssertEqual(AetherSubtitleStyle.edgeShadow(edge: .raised, fontPoints: 50),
                       .init(x: -3, y: -3, radius: 3), "up and left")
        XCTAssertEqual(AetherSubtitleStyle.edgeShadow(edge: .depressed, fontPoints: 50),
                       .init(x: 3, y: 3, radius: 3), "down and right")
        XCTAssertEqual(AetherSubtitleStyle.edgeShadow(edge: .dropShadow, fontPoints: 50),
                       .init(x: 0, y: 4, radius: 3), "straight down")
        XCTAssertNil(AetherSubtitleStyle.edgeShadow(edge: .none, fontPoints: 50))
        XCTAssertNil(AetherSubtitleStyle.edgeShadow(edge: .uniform, fontPoints: 50))
        XCTAssertEqual(AetherSubtitleStyle.resolve(input(system(edge: .none)), height: 1080).outlinePoints, 0)
    }

    func testOutlineOffsetsRingAtTheWidth() {
        XCTAssertTrue(AetherSubtitleStyle.outlineOffsets(width: 0).isEmpty)
        XCTAssertTrue(AetherSubtitleStyle.outlineOffsets(width: .nan).isEmpty)
        let thin = AetherSubtitleStyle.outlineOffsets(width: 1)
        XCTAssertEqual(thin.count, 8, "at least eight copies")
        let wide = AetherSubtitleStyle.outlineOffsets(width: 20)
        XCTAssertEqual(wide.count, 24, "at most twenty-four")
        for o in AetherSubtitleStyle.outlineOffsets(width: 4.5) {
            XCTAssertEqual(hypot(o.width, o.height), 4.5, accuracy: 0.0001)
        }
    }

    func testBottomOffsetFollowsTheAndroidOverlayRuleAndTheSafeArea() {
        let base = 0.08 * 2.0 / 3.0
        XCTAssertEqual(AetherSubtitleStyle.bottomPaddingFraction(bottomOffset: 0), base, accuracy: 1e-9)
        XCTAssertEqual(AetherSubtitleStyle.bottomPaddingFraction(bottomOffset: 100), base + 0.1, accuracy: 1e-9)
        XCTAssertEqual(AetherSubtitleStyle.bottomPaddingFraction(bottomOffset: 500), base + 0.2, accuracy: 1e-9,
                       "offset clamped to 0.2")
        XCTAssertEqual(AetherSubtitleStyle.bottomPaddingFraction(bottomOffset: -50), base, accuracy: 1e-9)
        let s = AetherSubtitleStyle.resolve(input(bottomOffset: 0), height: 1080, safeAreaBottom: 90)
        XCTAssertEqual(s.bottomPadding, 90, "never inside the safe area")
        let raised = AetherSubtitleStyle.resolve(input(bottomOffset: 200), height: 1080, safeAreaBottom: 60)
        XCTAssertEqual(raised.bottomPadding, (base + 0.2) * 1080, accuracy: 0.001)
        let letterboxed = AetherSubtitleStyle.resolve(input(bottomOffset: 200), height: 1080, pictureHeight: 800)
        XCTAssertEqual(letterboxed.bottomPadding, (base + 0.2) * 1080, accuracy: 0.001,
                       "the position follows the screen, not the picture")
    }

    func testBackgroundWindowAndColours() {
        XCTAssertTrue(AetherSubtitleStyle.resolve(input(system(bg: 0x8000_0000)), height: 1080).showsBackground)
        XCTAssertFalse(AetherSubtitleStyle.resolve(input(system(bg: 0x00FF_FFFF)), height: 1080).showsBackground,
                       "alpha 0 is no box whatever the colour")
        XCTAssertFalse(AetherSubtitleStyle.resolve(input(system(window: 0x0000_0000)), height: 1080).showsWindow)
        XCTAssertEqual(AetherSubtitleStyle.resolve(input(system(radius: 100)), height: 1080).windowCornerRadius, 27,
                       accuracy: 0.001, "never rounder than half the font size")
        let faded = AetherSubtitleStyle.resolve(input(system(text: 0x80FF_FF00)), height: 1080)
        XCTAssertEqual(faded.textOpacity, 128.0 / 255, accuracy: 0.0001, "text opacity applied once to text and edge")
        XCTAssertEqual(AetherSubtitleStyle.alpha(0x80FF_FFFF), 0x80)
        XCTAssertEqual(AetherSubtitleStyle.resolve(input(system(face: .named("Courier"))), height: 1080).face,
                       .named("Courier"))
    }

    func testFontWeightIsTheNearestSwiftUIWeight() {
        XCTAssertEqual(AetherSubtitleStyle.fontWeight(0.23), .medium)
        XCTAssertEqual(AetherSubtitleStyle.fontWeight(0), .regular)
        XCTAssertEqual(AetherSubtitleStyle.fontWeight(0.4), .bold)
        XCTAssertEqual(AetherSubtitleStyle.fontWeight(0.1), .regular)
        XCTAssertEqual(AetherSubtitleStyle.fontWeight(0.37), .bold, "0.37 is nearer bold (0.4) than semibold (0.3)")
        XCTAssertEqual(AetherSubtitleStyle.fontWeight(-1), .ultraLight)
        XCTAssertEqual(AetherSubtitleStyle.fontWeight(1), .black)
    }

    func testCueRowsAreItsLines() {
        XCTAssertEqual(AetherSubtitleLine.rows("One\nTwo"), ["One", "Two"], "each row gets its own line background")
        XCTAssertEqual(AetherSubtitleLine.rows("Single"), ["Single"])
        XCTAssertEqual(AetherSubtitleLine.rows("A\n\nB"), ["A", "B"])
    }

    // MARK: Geometry

    private let screen = CGRect(x: 0, y: 0, width: 1920, height: 1080)

    func testVideoRectPerAspectMode() {
        let scope = CGSize(width: 1920, height: 800)
        let fit = AetherSubtitleLayout.videoRect(container: screen, presentationSize: scope, mode: .fit)
        XCTAssertEqual(fit, CGRect(x: 0, y: 140, width: 1920, height: 800))
        let fill = AetherSubtitleLayout.videoRect(container: screen, presentationSize: scope, mode: .fill)
        XCTAssertEqual(fill.height, 1080, accuracy: 0.001)
        XCTAssertEqual(fill.width, 2592, accuracy: 0.001)
        XCTAssertEqual(fill.midX, 960, accuracy: 0.001)
        let zoom = AetherSubtitleLayout.videoRect(container: screen, presentationSize: scope, mode: .zoom)
        XCTAssertEqual(zoom.height, 940, accuracy: 0.001, "halfway between 800 and 1080")
        XCTAssertEqual(AetherSubtitleLayout.videoRect(container: screen, presentationSize: scope, mode: .stretch), screen)
        XCTAssertEqual(AetherSubtitleLayout.videoRect(container: screen, presentationSize: nil, mode: .fit), screen)
        XCTAssertEqual(AetherSubtitleLayout.videoRect(container: screen, presentationSize: .zero, mode: .fill), screen)
        let fourByThree = AetherSubtitleLayout.videoRect(container: screen, presentationSize: CGSize(width: 4, height: 3),
                                                         mode: .fit)
        XCTAssertEqual(fourByThree, CGRect(x: 240, y: 0, width: 1440, height: 1080), "pillarboxed")
    }

    func testBitmapRectIsWidthAlignedAndCentredOnTheVideo() {
        let video = CGRect(x: 0, y: 140, width: 1920, height: 800)
        // A 1920x1080 PGS canvas on a 1920x800 picture: the canvas overhangs it by 140 each side.
        let n = CGRect(x: 0.25, y: 0.9, width: 0.5, height: 0.05)
        let r = AetherSubtitleLayout.bitmapRect(normalizedRect: n, canvasSize: CGSize(width: 1920, height: 1080),
                                                videoRect: video, container: screen)
        XCTAssertEqual(r.minX, 480, accuracy: 0.001)
        XCTAssertEqual(r.width, 960, accuracy: 0.001)
        XCTAssertEqual(r.minY, 0 + 0.9 * 1080, accuracy: 0.001, "canvas top = 540 - 540")
        XCTAssertEqual(r.height, 54, accuracy: 0.001)
        // Unknown canvas: canvas == video.
        let u = AetherSubtitleLayout.bitmapRect(normalizedRect: n, canvasSize: .zero, videoRect: video, container: screen)
        XCTAssertEqual(u, CGRect(x: 480, y: 140 + 720, width: 960, height: 40))
        // Half-width canvas (720 wide) scales by the video width.
        let small = AetherSubtitleLayout.bitmapRect(normalizedRect: CGRect(x: 0, y: 0, width: 1, height: 1),
                                                    canvasSize: CGSize(width: 960, height: 400),
                                                    videoRect: video, container: screen)
        XCTAssertEqual(small, video)
    }

    func testBitmapRectStaysOnScreenWhenThePictureOverflows() {
        let fill = CGRect(x: -336, y: 0, width: 2592, height: 1080)
        let r = AetherSubtitleLayout.bitmapRect(normalizedRect: CGRect(x: 0.0, y: 0.9, width: 0.3, height: 0.05),
                                                canvasSize: .zero, videoRect: fill, container: screen)
        XCTAssertEqual(r.minX, 0, accuracy: 0.001, "shifted back inside the screen")
        XCTAssertEqual(r.width, 0.3 * 2592, accuracy: 0.001, "never scaled")
        let below = AetherSubtitleLayout.bitmapRect(normalizedRect: CGRect(x: 0.4, y: 0.98, width: 0.2, height: 0.1),
                                                    canvasSize: .zero, videoRect: fill, container: screen)
        XCTAssertEqual(below.maxY, 1080, accuracy: 0.001)
    }
}
