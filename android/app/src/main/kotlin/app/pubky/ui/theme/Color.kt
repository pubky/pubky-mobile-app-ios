package app.pubky.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color

/**
 * The `base/…` colour variables of the Pubky SHADCN Figma library, with the values of the iPhone app's colour sets
 * (`PubkyApp/Resources/Assets.xcassets/Base*.colorset`, sRGB). Only the ones the Android app draws with, directly or
 * through [PubkyColorScheme], are here; a token arrives with the first screen that needs it.
 *
 * The app is dark only, like the iPhone app; the web app's light and system appearances are parity row Q4.
 */
object PubkyColors {
    /** `base/background`: every screen and the window behind them. */
    val Background = Color(0xFF05050A)

    /** `base/foreground`: text and icons on the background. */
    val Foreground = Color(0xFFFFFFFF)

    /** `base/muted-foreground`: secondary text, unselected bottom bar items. */
    val MutedForeground = Color(0xFF89898F)

    /** `base/brand`: the Action button's fill. */
    val Brand = Color(0xFFC8FF00)

    /** `base/primary-foreground`: text on the brand fill. */
    val PrimaryForeground = Color(0xFF1D1D20)

    /** `base/secondary`: the Secondary button's fill and the selected bottom bar item's indicator. */
    val Secondary = Color(0xFF303034)

    /** `base/secondary-foreground`: text on the secondary fill. */
    val SecondaryForeground = Color(0xFFD4D4DB)

    /** `base/border`: the Outline button's stroke and Material's outlines. */
    val Border = Color(0xFF303034)

    /** `base/input`: the line around a field. */
    val Input = Color(0xFF525252)

    /** `base/card`: raised surfaces (Material's surface containers: menus, sheets, dialogs). */
    val Card = Color(0xFF1D1D20)

    /**
     * `base/destructive`: errors. The web's `--destructive` (`oklch(0.628 0.258 29.234)`) is outside sRGB; this is
     * its nearest in-gamut colour, as on iOS.
     */
    val Destructive = Color(0xFFFB2C36)

    /** Text on the destructive fill. */
    val DestructiveForeground = Color(0xFFFEF2F2)
}

/**
 * The Pubky colours in Material 3's slots, so standard components draw with them without per-call colours. Slots the
 * design has no colour for keep Material's dark defaults.
 */
val PubkyColorScheme: ColorScheme = darkColorScheme(
    primary = PubkyColors.Brand,
    onPrimary = PubkyColors.PrimaryForeground,
    secondary = PubkyColors.Secondary,
    onSecondary = PubkyColors.SecondaryForeground,
    secondaryContainer = PubkyColors.Secondary,
    onSecondaryContainer = PubkyColors.Foreground,
    background = PubkyColors.Background,
    onBackground = PubkyColors.Foreground,
    surface = PubkyColors.Background,
    onSurface = PubkyColors.Foreground,
    surfaceVariant = PubkyColors.Card,
    onSurfaceVariant = PubkyColors.MutedForeground,
    surfaceContainerLowest = PubkyColors.Background,
    surfaceContainerLow = PubkyColors.Card,
    surfaceContainer = PubkyColors.Card,
    surfaceContainerHigh = PubkyColors.Card,
    surfaceContainerHighest = PubkyColors.Card,
    outline = PubkyColors.Border,
    outlineVariant = PubkyColors.Border,
    error = PubkyColors.Destructive,
    onError = PubkyColors.Foreground,
)
