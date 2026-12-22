package app.pubky.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import app.pubky.R

/**
 * Inter Tight, the design system's `font/font-sans`: the iPhone app's static OFL fonts (`PubkyApp/Resources/Fonts`),
 * licence in `assets/licenses/InterTight-OFL.txt`. Only the weights the app draws with are bundled.
 */
val InterTight = FontFamily(
    Font(R.font.inter_tight_light, FontWeight.Light),
    Font(R.font.inter_tight_regular, FontWeight.Normal),
    Font(R.font.inter_tight_medium, FontWeight.Medium),
    Font(R.font.inter_tight_bold, FontWeight.Bold),
)

private val Defaults = Typography()

/**
 * Material 3's type scale in Inter Tight. The styles the iPhone app defines (`PubkyFont` in
 * `PubkyApp/DesignSystem/Theme.swift`) take its sizes and weights, with the Tailwind line heights of the Figma
 * library; every other Material style keeps Material's size in Inter Tight. Sizes are in `sp`, so they follow the
 * system font size.
 */
val PubkyTypography: Typography = Typography(
    displayLarge = Defaults.displayLarge.inInterTight(),
    displayMedium = Defaults.displayMedium.inInterTight(),
    displaySmall = Defaults.displaySmall.inInterTight(),
    // `text-3xl/bold`, `PubkyFont.heading`: screen titles.
    headlineLarge = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 30.sp, lineHeight = 36.sp),
    headlineMedium = Defaults.headlineMedium.inInterTight(),
    headlineSmall = Defaults.headlineSmall.inInterTight(),
    titleLarge = Defaults.titleLarge.inInterTight(),
    titleMedium = Defaults.titleMedium.inInterTight(),
    titleSmall = Defaults.titleSmall.inInterTight(),
    // `text-base/regular`, `PubkyFont.body`.
    bodyLarge = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = Defaults.bodyMedium.inInterTight(),
    bodySmall = Defaults.bodySmall.inInterTight(),
    // `text-sm/bold`, `PubkyFont.buttonLabel`: Material's button label style.
    labelLarge = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 14.sp, lineHeight = 20.sp),
    // `text-xs/medium`, `PubkyFont.label` without its uppercase: the bottom bar's labels.
    labelMedium = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = Defaults.labelSmall.inInterTight(),
)

/** `PubkyFont.lead`: `text-xl/light`. */
val LeadStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Light, fontSize = 20.sp, lineHeight = 28.sp)

/** `PubkyFont.caption`: `text-sm/medium`. */
val CaptionStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)

private fun TextStyle.inInterTight(): TextStyle = copy(fontFamily = InterTight)
