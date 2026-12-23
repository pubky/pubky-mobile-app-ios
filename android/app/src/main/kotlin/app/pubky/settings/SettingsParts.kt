package app.pubky.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.home.CardShape
import app.pubky.profile.MediumBody
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** iOS `SettingsCard`: the tab's icon and title, what it is for, then its rows. */
@Composable
internal fun SettingsCard(section: SettingsSection, @StringRes description: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s6),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SettingsTags.section(section))
            .background(PubkyColors.Card, CardShape)
            .padding(horizontal = Spacing.s6, vertical = Spacing.s8),
    ) {
        IconHeading(section.title, section.icon)
        Paragraph(description)
        content()
    }
}

/** `text-2xl/bold` after its icon, or under it where the longest word would break beside it: on a narrow screen in large text. */
@Composable
internal fun IconHeading(@StringRes text: Int, @DrawableRes icon: Int) = Layout(
    content = {
        Icon(painterResource(icon), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(24.dp))
        Text(
            text = stringResource(text),
            style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 32.sp),
            color = PubkyColors.Foreground,
            modifier = Modifier.semantics { heading() },
        )
    },
) { (image, words), constraints ->
    val drawn = image.measure(Constraints())
    val before = drawn.width + Spacing.s3.roundToPx()
    val isBeside = before + words.minIntrinsicWidth(Constraints.Infinity) <= constraints.maxWidth
    val title = words.measure(Constraints(maxWidth = if (isBeside) constraints.maxWidth - before else constraints.maxWidth))
    if (isBeside) {
        val height = maxOf(drawn.height, title.height)
        layout(before + title.width, height) {
            drawn.placeRelative(0, (height - drawn.height) / 2)
            title.placeRelative(before, (height - title.height) / 2)
        }
    } else {
        val over = drawn.height + Spacing.s2.roundToPx()
        layout(maxOf(drawn.width, title.width), over + title.height) {
            drawn.placeRelative(0, 0)
            title.placeRelative(0, over)
        }
    }
}

@Composable
internal fun Paragraph(@StringRes text: Int, modifier: Modifier = Modifier) =
    Text(stringResource(text), style = MediumBody, color = PubkyColors.SecondaryForeground, modifier = modifier)

/** `text-xl/bold`. */
@Composable
internal fun OptionHeading(@StringRes text: Int) = Text(
    text = stringResource(text),
    style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 28.sp),
    color = PubkyColors.Foreground,
    modifier = Modifier.semantics { heading() },
)

@Composable
internal fun Divider() = HorizontalDivider(color = PubkyColors.Border)

@Composable
internal fun SettingsButton(@StringRes text: Int, @DrawableRes icon: Int, modifier: Modifier = Modifier, onClick: () -> Unit) =
    PubkyButton(stringResource(text), onClick, PubkyButtonVariant.Secondary, modifier, icon = icon)

/** iOS `SettingsToggleRow` with the design's 36 x 20 switch: the whole row is the switch, to touch and to TalkBack. */
@Composable
internal fun ToggleRow(@StringRes label: Int, isOn: Boolean, tag: String, change: (Boolean) -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .toggleable(value = isOn, role = Role.Switch, onValueChange = change)
            .heightIn(min = 48.dp)
            // Between labels of several lines. One line leaves the row its 48 dp, in large text too.
            .padding(vertical = 6.dp),
    ) {
        Text(stringResource(label), style = CaptionStyle, color = PubkyColors.Foreground, modifier = Modifier.weight(1f))
        Box(
            contentAlignment = if (isOn) Alignment.CenterEnd else Alignment.CenterStart,
            modifier = Modifier
                .size(width = 36.dp, height = 20.dp)
                .background(if (isOn) PubkyColors.Brand else PubkyColors.Secondary, CircleShape)
                .padding(2.dp),
        ) {
            Box(Modifier.size(16.dp).background(PubkyColors.Background, CircleShape))
        }
    }
}
