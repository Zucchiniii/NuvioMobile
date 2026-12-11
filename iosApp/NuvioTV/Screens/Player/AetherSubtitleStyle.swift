import CoreGraphics
import CoreText
import SharedCore
import SwiftUI

/// The text style `AetherSubtitleOverlay` draws: the Apple TV's own subtitle style (Settings ›
/// Accessibility › Subtitles & Captioning › Style, read by `SystemCaptionStyle`), the style the Apple TV
/// player follows. Font, size, text colour and opacity, line background, window and edge all come from
/// there; only the vertical position stays the app's (the shared `SubtitleStyleState.bottomOffset`). Pure,
/// so it unit-tests without a player (`AetherSubtitleStyleTests`).
///
/// Mapping, for a drawing area `height` points tall (the full player view, 1080 on Apple TV) showing a
/// picture `pictureHeight` points tall:
/// - font: 5 % of the picture height times the style's text size (the WebVTT base size, the one AVKit
///   and Safari draw captions at), so 54 pt for a full-height 1080 picture at 100 %;
/// - edge: uniform draws an outline ring 5 % of the font size wide (at least 1 pt); raised, depressed and
///   drop shadow draw one black shadow, close to how Safari renders the same settings;
/// - background: a box behind each line of text; window: a rounded box behind the whole cue, each only
///   when its alpha is not 0;
/// - bitmap cues (PGS, DVB, DVD): scaled from their authored size by the same text size, and on a picture
///   shorter than the canvas by the picture's share of it, so they come out as big as text
///   (`AetherSubtitleLayout.bitmapScale`);
/// - bottom offset: the Android overlay rule (`PlayerEngine.android` `applySubtitleStyle`): a base
///   padding of 8 % × 2/3 of the height plus `bottomOffset / 1000` clamped to 0…0.2, the sum clamped to
///   0…0.4, and never less than the safe-area bottom inset.
nonisolated struct AetherSubtitleStyle: Equatable, Sendable {
    /// What the overlay needs: the system style plus the app's bottom offset.
    struct Input: Equatable, Sendable {
        var system: SystemCaptionStyle
        var bottomOffset: Int

        static let `default` = Input(system: .default, bottomOffset: 20)
    }

    /// One text shadow, in points.
    struct Shadow: Equatable, Sendable {
        var x: CGFloat
        var y: CGFloat
        var radius: CGFloat
    }

    /// The WebVTT base font size: 5 % of the picture height.
    static let baseFontFraction: Double = 0.05
    /// The uniform edge's width per point of font size.
    static let outlineFraction: Double = 0.05
    /// ExoPlayer's `SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION` (0.08) × 2/3, as the Android overlay.
    static let baseBottomPaddingFraction: Double = 0.08 * 2.0 / 3.0
    static let maxOffsetFraction: Double = 0.2
    static let maxBottomPaddingFraction: Double = 0.4

    /// Text colour; its alpha is the text opacity, applied once to the text and its edge together.
    var textARGB: Int64
    var backgroundARGB: Int64
    var windowARGB: Int64
    var windowCornerRadius: CGFloat
    var face: SystemCaptionStyle.Face
    var fontPoints: CGFloat
    /// The uniform edge's width; 0 for every other edge style.
    var outlinePoints: CGFloat
    /// Raised, depressed or drop shadow; nil otherwise.
    var shadow: Shadow?
    /// From the bottom of the drawing area to the bottom of the lowest text cue.
    var bottomPadding: CGFloat
    /// The system text size, 1 = 100 %; bitmap cues scale with it (`AetherSubtitleLayout.bitmapRects`).
    var textSize: CGFloat

    var showsBackground: Bool { Self.alpha(backgroundARGB) != 0 }
    var showsWindow: Bool { Self.alpha(windowARGB) != 0 }

    static func input(from s: SubtitleStyleState, system: SystemCaptionStyle) -> Input {
        Input(system: system, bottomOffset: Int(s.bottomOffset))
    }

    /// `pictureHeight`: the displayed video's height, clamped to `height` (a picture cropped by Fill or
    /// Zoom counts as the screen); nil or not positive = `height`.
    static func resolve(_ i: Input, height: CGFloat, pictureHeight: CGFloat? = nil,
                        safeAreaBottom: CGFloat = 0) -> AetherSubtitleStyle {
        let h = max(0, Double(height))
        let picture = pictureHeight.map { min(h, Double($0)) }.flatMap { $0 > 0 && $0.isFinite ? $0 : nil } ?? h
        let font = fontPoints(relativeSize: i.system.relativeSize, pictureHeight: picture)
        return AetherSubtitleStyle(
            textARGB: i.system.textARGB,
            backgroundARGB: i.system.backgroundARGB,
            windowARGB: i.system.windowARGB,
            windowCornerRadius: CGFloat(min(i.system.windowCornerRadius, font / 2)),
            face: i.system.face,
            fontPoints: CGFloat(font),
            outlinePoints: CGFloat(outlinePoints(edge: i.system.edge, fontPoints: font)),
            shadow: edgeShadow(edge: i.system.edge, fontPoints: font),
            bottomPadding: max(max(0, safeAreaBottom), CGFloat(bottomPaddingFraction(bottomOffset: i.bottomOffset) * h)),
            textSize: CGFloat(SystemCaptionStyle.relativeSize(i.system.relativeSize))
        )
    }

    /// Font size in points: 5 % of the picture height times the text size.
    static func fontPoints(relativeSize: Double, pictureHeight: Double) -> Double {
        baseFontFraction * max(0, pictureHeight) * SystemCaptionStyle.relativeSize(relativeSize)
    }

    /// The outline ring's width: 5 % of the font size, at least 1 pt, for the uniform edge only.
    static func outlinePoints(edge: SystemCaptionStyle.Edge, fontPoints: Double) -> Double {
        edge == .uniform ? max(1, fontPoints * outlineFraction) : 0
    }

    /// The black shadow of the raised (up and left), depressed (down and right) and drop shadow (down)
    /// edges, in points for a font `fontPoints` tall.
    static func edgeShadow(edge: SystemCaptionStyle.Edge, fontPoints f: Double) -> Shadow? {
        let offset = CGFloat(f * 0.06), blur = CGFloat(f * 0.06)
        switch edge {
        case .raised: return Shadow(x: -offset, y: -offset, radius: blur)
        case .depressed: return Shadow(x: offset, y: offset, radius: blur)
        case .dropShadow: return Shadow(x: 0, y: CGFloat(f * 0.08), radius: blur)
        case .none, .uniform: return nil
        }
    }

    /// The Android overlay's bottom padding fraction for a `bottomOffset` (0…200 on the phone).
    static func bottomPaddingFraction(bottomOffset: Int) -> Double {
        let offset = min(maxOffsetFraction, max(0, Double(bottomOffset) / 1000))
        return min(maxBottomPaddingFraction, max(0, baseBottomPaddingFraction + offset))
    }

    /// The offsets at which the outline copies of a glyph run are drawn: a ring at `width` points, dense
    /// enough that neighbouring copies sit at most about 1.5 pt apart (8 to 24 copies). Empty at width 0.
    static func outlineOffsets(width: CGFloat) -> [CGSize] {
        guard width > 0, width.isFinite else { return [] }
        let count = min(24, max(8, Int((2 * Double.pi * Double(width) / 1.5).rounded(.up))))
        return (0..<count).map { k in
            let angle = 2 * Double.pi * Double(k) / Double(count)
            return CGSize(width: Double(width) * cos(angle), height: Double(width) * sin(angle))
        }
    }

    /// The nearest SwiftUI weight to a CoreText weight (−1…1; regular 0, medium 0.23, bold 0.4).
    static func fontWeight(_ w: Double) -> Font.Weight {
        let table: [(Double, Font.Weight)] = [
            (-0.8, .ultraLight), (-0.6, .thin), (-0.4, .light), (0, .regular), (0.23, .medium),
            (0.3, .semibold), (0.4, .bold), (0.56, .heavy), (0.62, .black),
        ]
        return table.min { abs($0.0 - w) < abs($1.0 - w) }?.1 ?? .regular
    }

    static func alpha(_ argb: Int64) -> Int64 { (argb >> 24) & 0xFF }

    /// A SwiftUI colour from a `SubtitleColor` ARGB long, in sRGB.
    static func color(_ argb: Int64) -> Color {
        let c = NativeSubtitleStyle.argbComponents(argb)
        return Color(.sRGB, red: c[1], green: c[2], blue: c[3], opacity: c[0])
    }

    /// The text colour at full opacity; `textOpacity` is applied once to the text and its edge together,
    /// so the outline copies under a see-through fill do not show through it.
    var opaqueTextColor: Color { Self.color(textARGB | 0xFF00_0000) }
    var textOpacity: Double { Double(Self.alpha(textARGB)) / 255 }
    var backgroundColor: Color { Self.color(backgroundARGB) }
    var windowColor: Color { Self.color(windowARGB) }

    /// The font at `fontPoints`, fixed size (no Dynamic Type).
    var font: Font {
        switch face {
        case .system(let weight):
            return .system(size: fontPoints, weight: Self.fontWeight(weight))
        case .named(let name):
            return Font(CTFontCreateWithName(name as CFString, fontPoints, nil))
        }
    }
}

/// Where the overlay draws, in the overlay's own coordinates. Pure geometry, unit-tested with the style.
nonisolated enum AetherSubtitleLayout {
    /// The rect the picture occupies in a `container` for the picture shape `presentationSize`
    /// (`AetherDiagnostics.presentationSize`, already pixel-aspect corrected) under the Aspect mode:
    /// fit letterboxes, fill crops (the rect overflows the container), zoom sits halfway between (mpv's
    /// `panscan` 0.5), stretch fills the container. An unknown or degenerate shape is the container.
    static func videoRect(container: CGRect, presentationSize: CGSize?, mode: PlayerAspectMode) -> CGRect {
        guard let p = presentationSize, p.width > 0, p.height > 0, p.width.isFinite, p.height.isFinite,
              container.width > 0, container.height > 0 else { return container }
        let fit = min(container.width / p.width, container.height / p.height)
        let fill = max(container.width / p.width, container.height / p.height)
        let scale: CGFloat
        switch mode {
        case .stretch: return container
        case .fit: scale = fit
        case .fill: scale = fill
        case .zoom: scale = fit + (fill - fit) * 0.5
        }
        let w = p.width * scale, h = p.height * scale
        return CGRect(x: container.midX - w / 2, y: container.midY - h / 2, width: w, height: h)
    }

    /// The on-screen rect of a bitmap cue at its authored size. The cue's `normalizedRect` is [0, 1]
    /// against `canvasSize`, the PGS/DVB composition canvas, mapped onto `canvasRect`. When the picture
    /// overflows the container (fill, zoom), the cue is shifted back inside `container` if it fits, never
    /// scaled. The overlay draws `bitmapRects`, which also applies the text size.
    static func bitmapRect(normalizedRect n: CGRect, canvasSize: CGSize, videoRect v: CGRect,
                           container: CGRect) -> CGRect {
        keepInside(authoredRect(normalizedRect: n, canvasSize: canvasSize, videoRect: v), container: container)
    }

    /// The on-screen rects of the bitmap cues on screen together, each scaled from its authored size by
    /// `bitmapScale`. Cues in the lower half of the picture shrink or grow towards the bottom of the
    /// lowest of them and cues in the upper half towards the top of the highest, each half about its own
    /// horizontal centre, so a subtitle stays on the line the disc put it on and its lines keep their
    /// spacing. A half stops growing where it would no longer fit the container. Each rect is then kept
    /// inside the container as `bitmapRect` does.
    static func bitmapRects(_ cues: [(normalizedRect: CGRect, canvasSize: CGSize)], textSize: CGFloat,
                            videoRect v: CGRect, container: CGRect) -> [CGRect] {
        let authored = cues.map { authoredRect(normalizedRect: $0.normalizedRect, canvasSize: $0.canvasSize, videoRect: v) }
        let scales = cues.map { bitmapScale(textSize: textSize, canvasSize: $0.canvasSize, videoRect: v, container: container) }
        var rects = authored
        let lower = authored.indices.filter { authored[$0].midY >= v.midY }
        let upper = authored.indices.filter { authored[$0].midY < v.midY }
        for (group, towardsBottom) in [(lower, true), (upper, false)] where !group.isEmpty {
            let bounds = group.dropFirst().reduce(authored[group[0]]) { $0.union(authored[$1]) }
            let fits = min(bounds.width > 0 ? container.width / bounds.width : 1,
                           bounds.height > 0 ? container.height / bounds.height : 1)
            let anchor = CGPoint(x: bounds.midX, y: towardsBottom ? bounds.maxY : bounds.minY)
            for i in group {
                let k = scales[i] > 1 ? max(1, min(scales[i], fits)) : scales[i]
                let r = authored[i]
                rects[i] = CGRect(x: anchor.x + (r.minX - anchor.x) * k, y: anchor.y + (r.minY - anchor.y) * k,
                                  width: r.width * k, height: r.height * k)
            }
        }
        return rects.map { keepInside($0, container: container) }
    }

    /// How much a bitmap cue is scaled from its authored size so it is as big as the same line of text:
    /// the text size times the picture's share of the canvas height. A disc authors its subtitles on a
    /// full 16:9 canvas whatever the film's shape, while a text cue is 5 % of the picture, so on a 2.39:1
    /// film letterboxed to 800 of 1080 lines a PGS line is drawn at 800/1080 of its authored size, the
    /// size its text would have. A picture cropped by Fill or Zoom counts as the container; a canvas no
    /// taller than the picture keeps its size. `textSize` 0 or invalid = 1.
    static func bitmapScale(textSize: CGFloat, canvasSize: CGSize, videoRect v: CGRect, container: CGRect) -> CGFloat {
        let canvas = canvasRect(canvasSize: canvasSize, videoRect: v)
        let picture = min(v.height, container.height)
        let share = canvas.height > 0 && picture > 0 && picture.isFinite ? min(1, picture / canvas.height) : 1
        let size = textSize.isFinite && textSize > 0 ? textSize : 1
        return size * share
    }

    /// The composition canvas on screen: `canvasSize` mapped width-aligned and centre-anchored onto
    /// `videoRect` (W2-A hand-over); a zero or degenerate canvas means canvas == video.
    static func canvasRect(canvasSize: CGSize, videoRect v: CGRect) -> CGRect {
        guard canvasSize.width > 0, canvasSize.height > 0, canvasSize.width.isFinite, canvasSize.height.isFinite
        else { return v }
        let h = canvasSize.height * v.width / canvasSize.width
        return CGRect(x: v.minX, y: v.midY - h / 2, width: v.width, height: h)
    }

    private static func authoredRect(normalizedRect n: CGRect, canvasSize: CGSize, videoRect v: CGRect) -> CGRect {
        let canvas = canvasRect(canvasSize: canvasSize, videoRect: v)
        return CGRect(x: canvas.minX + n.minX * canvas.width,
                      y: canvas.minY + n.minY * canvas.height,
                      width: n.width * canvas.width,
                      height: n.height * canvas.height)
    }

    private static func keepInside(_ rect: CGRect, container: CGRect) -> CGRect {
        var r = rect
        if r.width <= container.width {
            if r.minX < container.minX { r.origin.x = container.minX }
            if r.maxX > container.maxX { r.origin.x = container.maxX - r.width }
        }
        if r.height <= container.height {
            if r.minY < container.minY { r.origin.y = container.minY }
            if r.maxY > container.maxY { r.origin.y = container.maxY - r.height }
        }
        return r
    }
}
