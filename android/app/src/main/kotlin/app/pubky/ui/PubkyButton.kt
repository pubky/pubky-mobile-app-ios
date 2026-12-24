package app.pubky.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import app.pubky.ui.theme.Spacing

/** The Figma library's `Button` variants, as the iPhone app's `PubkyButtonStyle.Variant`. */
enum class PubkyButtonVariant(val container: Color, val content: Color, val border: Color?) {
    /** `variant=Action`: brand fill, dark text. The primary call to action. */
    Action(PubkyColors.Brand, PubkyColors.PrimaryForeground, null),

    /** `variant=Secondary`: `base/secondary` fill, light text. */
    Secondary(PubkyColors.Secondary, PubkyColors.SecondaryForeground, null),

    /** `variant=Outline`: a translucent fill with a `base/border` stroke. */
    Outline(PubkyColors.Foreground.copy(alpha = 0.05f), PubkyColors.Foreground, PubkyColors.Border),

    /** [Outline] for what deletes: iOS colours the label by hand. */
    DestructiveOutline(PubkyColors.Foreground.copy(alpha = 0.05f), PubkyColors.Destructive, PubkyColors.Border),

    /** `variant=Destructive`: what cannot be undone. */
    Destructive(PubkyColors.Destructive.copy(alpha = 0.6f), PubkyColors.DestructiveForeground, null),
}

/**
 * The Figma library's button sizes. The heights are the design's and are floors: the capsule grows with a label that
 * wraps at a large font size. Touch targets are at least 48 dp whatever the size (Material's minimum interactive
 * size), so the small and regular capsules sit in a taller touch area.
 */
enum class PubkyButtonSize(val minHeight: Dp, val horizontalPadding: Dp) {
    /** `Size=lg`. */
    Large(60.dp, Spacing.s8),

    /** The default size. */
    Regular(40.dp, Spacing.s4),

    /** `Size=sm`. */
    Small(32.dp, 14.dp),
}

/**
 * A Material button in the Pubky style: a capsule in [variant]'s colours, a label ([labelStyle], bold 14 sp) on up to two lines, and an
 * optional 16 dp icon 8 dp before it. A disabled button is drawn whole at half opacity, as on iOS; pressed feedback is
 * Material's ripple. The label is the button's accessible name, so the icon has no description of its own. [busy] draws a
 * spinner in the icon's place.
 */
@Composable
fun PubkyButton(
    text: String,
    onClick: () -> Unit,
    variant: PubkyButtonVariant,
    modifier: Modifier = Modifier,
    size: PubkyButtonSize = PubkyButtonSize.Regular,
    fullWidth: Boolean = true,
    enabled: Boolean = true,
    busy: Boolean = false,
    @DrawableRes icon: Int? = null,
    labelStyle: TextStyle = MaterialTheme.typography.labelLarge,
) {
    Button(
        onClick = onClick,
        modifier = modifier
            .then(if (fullWidth) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = size.minHeight)
            // Disabled, the whole button fades, as on iOS (`.opacity(0.5)`), so the label keeps its contrast with
            // its fill.
            .alpha(if (enabled) 1f else DISABLED_ALPHA),
        enabled = enabled,
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = variant.container,
            contentColor = variant.content,
            disabledContainerColor = variant.container,
            disabledContentColor = variant.content,
        ),
        border = variant.border?.let { BorderStroke(1.dp, it) },
        contentPadding = PaddingValues(horizontal = size.horizontalPadding, vertical = Spacing.s1),
    ) {
        if (busy || icon != null) {
            if (busy) {
                CircularProgressIndicator(
                    color = variant.content,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(16.dp).clearAndSetSemantics {},
                )
            } else if (icon != null) {
                Icon(painter = painterResource(icon), contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(Spacing.s2))
        }
        Text(
            text = text,
            style = labelStyle,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private const val DISABLED_ALPHA = 0.5f

@Preview(backgroundColor = 0xFF05050A, showBackground = true)
@Preview(backgroundColor = 0xFF05050A, showBackground = true, fontScale = 2f)
@Composable
private fun PubkyButtonPreview() {
    PubkyTheme {
        Column(Modifier.padding(Spacing.s4)) {
            val label = stringResource(R.string.destination_home)
            PubkyButton(label, {}, PubkyButtonVariant.Action, size = PubkyButtonSize.Large, icon = R.drawable.ic_house)
            PubkyButton(label, {}, PubkyButtonVariant.Secondary)
            PubkyButton(label, {}, PubkyButtonVariant.Outline, size = PubkyButtonSize.Small, fullWidth = false)
            PubkyButton(label, {}, PubkyButtonVariant.Action, enabled = false)
        }
    }
}
