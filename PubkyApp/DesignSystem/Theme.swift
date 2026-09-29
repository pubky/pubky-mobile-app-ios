import SwiftUI

// Color tokens from the Pubky SHADCN Figma library (`base/*` variables) live in `Assets.xcassets`
// as named color sets (`BaseBackground`, `BaseBrand`, …). Xcode generates `Color.baseBackground`,
// `Color.baseBrand`, etc. from them, so the value stays editable and round-trips by name. The app is
// dark-only, like the web app. Image assets are likewise `Image(.pubkyLogo)`, `.iconLogIn`, `.swirl`.
// `base/destructive` is the web's `--destructive` (`oklch(0.628 0.258 29.234)`, outside sRGB) as its nearest
// in-gamut colour, #FB2C36: the over-limit counter and inline errors.

/// Inter Tight, the design system's `font/font-sans`. Bundled as the four static OFL weights the
/// designs use (iOS does not expose a variable font's named instances by name). Every style is
/// relative to a Dynamic Type text style so it scales with the user's setting.
enum PubkyFont {
    enum Family {
        static let light = "InterTight-Light"
        static let regular = "InterTight-Regular"
        static let medium = "InterTight-Medium"
        static let bold = "InterTight-Bold"
    }

    /// `text-7xl/bold`: hero title.
    static let title = Font.custom(Family.bold, size: 72, relativeTo: .largeTitle)
    /// `text-3xl/bold`: H2.
    static let heading = Font.custom(Family.bold, size: 30, relativeTo: .title)
    /// `text-xl/light`: H5 lead text.
    static let lead = Font.custom(Family.light, size: 20, relativeTo: .title3)
    /// `text-base/regular`: body.
    static let body = Font.custom(Family.regular, size: 16, relativeTo: .body)
    /// `text-sm/bold`: button labels.
    static let buttonLabel = Font.custom(Family.bold, size: 14, relativeTo: .subheadline)
    /// `text-sm/medium`: muted helper text.
    static let caption = Font.custom(Family.medium, size: 14, relativeTo: .footnote)
    /// `text-xs/medium` uppercase tracking 1.2: section labels.
    static let label = Font.custom(Family.medium, size: 12, relativeTo: .caption)
}

/// Spacing scale (`spacing/N` = N * 4pt).
enum Spacing {
    static let s1: CGFloat = 4
    static let s2: CGFloat = 8
    static let s3: CGFloat = 12
    static let s4: CGFloat = 16
    static let s5: CGFloat = 20
    static let s6: CGFloat = 24
    static let s8: CGFloat = 32
    static let s24: CGFloat = 96
}
