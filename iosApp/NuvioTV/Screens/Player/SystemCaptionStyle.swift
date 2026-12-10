import CoreGraphics
import CoreText
import Foundation
import MediaAccessibility

/// The Apple TV's own subtitle style: Settings › Accessibility › Subtitles & Captioning › Style, the style
/// the Apple TV player draws with. `read()` takes it from MediaAccessibility; everything else is pure, so it
/// unit-tests without a device (`SystemCaptionStyleTests`).
///
/// Every value is used as set, whatever its `MACaptionAppearanceBehavior`. "Use content if available" only
/// lets a subtitle file's own styling win, and the Aether overlay draws plain text (inline tags stripped,
/// styled ASS routed to mpv), so there is never content styling to prefer.
nonisolated struct SystemCaptionStyle: Equatable, Sendable {
    /// `MACaptionAppearanceTextEdgeStyle`.
    enum Edge: Equatable, Sendable {
        case none, raised, depressed, uniform, dropShadow
    }

    /// The typeface the style asks for.
    enum Face: Equatable, Sendable {
        /// The system font (San Francisco) at a CoreText weight (`kCTFontWeightTrait`, the same scale as
        /// `UIFont.Weight.rawValue`; medium = 0.23). System font names start with a dot and cannot be
        /// created by name.
        case system(weight: Double)
        /// Any other font, by PostScript name (Courier, Times, Helvetica Mono, Copperplate …).
        case named(String)
    }

    /// Text colour with the text opacity in the alpha byte (0xAARRGGBB, as `SubtitleColor`).
    var textARGB: Int64
    /// The box behind each line of text ("Background"); alpha 0 draws none.
    var backgroundARGB: Int64
    /// The box behind the whole subtitle ("Window"); alpha 0 draws none.
    var windowARGB: Int64
    /// The window's corner radius in points.
    var windowCornerRadius: Double
    /// Text size, 1 = standard (5 % of the picture height, see `AetherSubtitleStyle.fontPoints`).
    var relativeSize: Double
    var edge: Edge
    var face: Face

    /// CoreText's medium weight (`kCTFontWeightMedium`, `UIFont.Weight.medium`).
    static let mediumWeight = 0.23

    /// Apple's default style (what MediaAccessibility returns before the user picks one): white SF Medium
    /// on a half-transparent black rounded window, no line background, no edge. Used before a read and
    /// in tests.
    static let `default` = SystemCaptionStyle(
        textARGB: 0xFFFF_FFFF, backgroundARGB: 0, windowARGB: 0x8000_0000, windowCornerRadius: 8,
        relativeSize: 1, edge: .none, face: .system(weight: mediumWeight))

    // MARK: Pure mapping

    /// 0…1 components to an ARGB long; non-finite values count as 0, the rest are clamped to 0…1.
    static func argb(alpha: Double, red: Double, green: Double, blue: Double) -> Int64 {
        func byte(_ v: Double) -> Int64 { Int64((min(1, max(0, v.isFinite ? v : 0)) * 255).rounded()) }
        return byte(alpha) << 24 | byte(red) << 16 | byte(green) << 8 | byte(blue)
    }

    /// `[r, g, b, a]` sRGB components and the style's separate opacity (MediaAccessibility keeps them
    /// apart) to one ARGB long: alpha = colour alpha × opacity. Fewer than three components (a grey) use
    /// the first for all three channels.
    static func argb(components c: [Double], opacity: Double) -> Int64 {
        guard let first = c.first else { return argb(alpha: 0, red: 0, green: 0, blue: 0) }
        let (r, g, b): (Double, Double, Double) = c.count >= 3 ? (c[0], c[1], c[2]) : (first, first, first)
        let colourAlpha = c.count == 2 ? c[1] : (c.count >= 4 ? c[3] : 1)
        let o = opacity.isFinite ? min(1, max(0, opacity)) : 1
        return argb(alpha: colourAlpha * o, red: r, green: g, blue: b)
    }

    /// `MACaptionAppearanceTextEdgeStyle` raw values: 0 undefined, 1 none, 2 raised, 3 depressed,
    /// 4 uniform, 5 drop shadow. Undefined and unknown values draw no edge.
    static func edge(rawValue: Int) -> Edge {
        switch rawValue {
        case 2: return .raised
        case 3: return .depressed
        case 4: return .uniform
        case 5: return .dropShadow
        default: return .none
        }
    }

    /// The relative character size, 0 or invalid = 1 (MediaAccessibility returns 0 when unset), clamped
    /// to 0.25…4.
    static func relativeSize(_ raw: Double) -> Double {
        guard raw.isFinite, raw > 0 else { return 1 }
        return min(4, max(0.25, raw))
    }

    /// The window's corner radius, never negative or non-finite.
    static func cornerRadius(_ raw: Double) -> Double {
        raw.isFinite ? max(0, raw) : 0
    }

    /// A PostScript name starting with a dot is the system font; anything else is used by name.
    static func face(postScriptName: String, weight: Double) -> Face {
        if postScriptName.isEmpty || postScriptName.hasPrefix(".") {
            return .system(weight: weight.isFinite ? min(1, max(-1, weight)) : mediumWeight)
        }
        return .named(postScriptName)
    }

    // MARK: Reading

    /// The style set on this Apple TV now (MediaAccessibility's user domain).
    static func read() -> SystemCaptionStyle {
        let domain = MACaptionAppearanceDomain.user
        let fg = MACaptionAppearanceCopyForegroundColor(domain, nil).takeRetainedValue()
        let bg = MACaptionAppearanceCopyBackgroundColor(domain, nil).takeRetainedValue()
        let window = MACaptionAppearanceCopyWindowColor(domain, nil).takeRetainedValue()
        let font = MACaptionAppearanceCopyFontDescriptorForStyle(domain, nil, .default).takeRetainedValue()
        return SystemCaptionStyle(
            textARGB: argb(components: srgbComponents(fg),
                           opacity: Double(MACaptionAppearanceGetForegroundOpacity(domain, nil))),
            backgroundARGB: argb(components: srgbComponents(bg),
                                 opacity: Double(MACaptionAppearanceGetBackgroundOpacity(domain, nil))),
            windowARGB: argb(components: srgbComponents(window),
                             opacity: Double(MACaptionAppearanceGetWindowOpacity(domain, nil))),
            windowCornerRadius: cornerRadius(Double(MACaptionAppearanceGetWindowRoundedCornerRadius(domain, nil))),
            relativeSize: relativeSize(Double(MACaptionAppearanceGetRelativeCharacterSize(domain, nil))),
            edge: edge(rawValue: MACaptionAppearanceGetTextEdgeStyle(domain, nil).rawValue),
            face: face(of: font))
    }

    /// Posted (on the local centre, which `NotificationCenter.default` is) whenever the user changes any
    /// caption setting.
    static let changedNotification = Notification.Name(kMACaptionAppearanceSettingsChangedNotification as String)

    private static func srgbComponents(_ color: CGColor) -> [Double] {
        let srgb = CGColorSpace(name: CGColorSpace.sRGB).flatMap {
            color.converted(to: $0, intent: .defaultIntent, options: nil)
        } ?? color
        return (srgb.components ?? []).map(Double.init)
    }

    private static func face(of descriptor: CTFontDescriptor) -> Face {
        let font = CTFontCreateWithFontDescriptor(descriptor, 0, nil)
        let name = CTFontCopyPostScriptName(font) as String
        let traits = CTFontCopyTraits(font) as NSDictionary
        let weight = (traits[kCTFontWeightTrait as String] as? NSNumber)?.doubleValue ?? mediumWeight
        return face(postScriptName: name, weight: weight)
    }
}
