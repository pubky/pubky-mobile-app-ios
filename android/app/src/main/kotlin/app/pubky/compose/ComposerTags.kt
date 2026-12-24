package app.pubky.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.home.CaptionStyle
import app.pubky.home.TagShape
import app.pubky.home.TagStyle
import app.pubky.home.tagColour
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * The tags the post will get (iOS `ComposerTagsRow`): the added ones, which a tap removes; those of the hashtags in the text, muted,
 * which are removed there; and the field for the next one, whose Done adds it and goes back to the text ([toText]).
 */
@Composable
internal fun ComposerTags(model: ComposerModel, modifier: Modifier, toText: () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
            // Belongs to no tag: a tap that misses both rows removes nothing.
            verticalArrangement = Arrangement.spacedBy(Spacing.s2),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            for (label in model.explicitTags) AddedTag(label, model.isEditable) { model.removeTag(label) }
            for (label in model.derivedTags) DerivedTag(label)
            TagField(model, toText)
        }
        model.tagProblem?.let { problem ->
            Text(
                text = when (problem) {
                    ComposerModel.TagProblem.INVALID -> pluralStringResource(R.plurals.composer_tag_invalid, model.limits.tagLength, model.limits.tagLength)
                    ComposerModel.TagProblem.TOO_MANY -> pluralStringResource(R.plurals.composer_tag_too_many, model.limits.tags, model.limits.tags)
                },
                style = CaptionStyle,
                color = PubkyColors.Destructive,
                modifier = Modifier.testTag(TestTags.COMPOSER_TAG_MESSAGE).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/** 32 dp high to look at and 48 dp to touch, as [app.pubky.home.TagChip]. */
@Composable
private fun AddedTag(label: String, isEnabled: Boolean, remove: () -> Unit) {
    val spoken = stringResource(R.string.composer_a11y_tag, label)
    val hint = stringResource(R.string.composer_a11y_remove_tag)
    val colour = remember(label) { tagColour(label) }
    val interactions = remember { MutableInteractionSource() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .testTag(TestTags.composerTag(label))
            .clickable(interactions, indication = null, enabled = isEnabled, onClickLabel = hint, role = Role.Button, onClick = remove)
            .semantics { contentDescription = spoken }
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(TagShape)
                .indication(interactions, ripple())
                .background(colour)
                .background(PubkyColors.Background.copy(alpha = 0.7f))
                .heightIn(min = 32.dp)
                .padding(horizontal = Spacing.s3, vertical = 6.dp),
        ) {
            Text(label, style = TagStyle, color = PubkyColors.Foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).clearAndSetSemantics {})
            Icon(painterResource(R.drawable.ic_x), contentDescription = null, tint = PubkyColors.Foreground.copy(alpha = 0.5f), modifier = Modifier.size(12.dp))
        }
    }
}

@Composable
private fun DerivedTag(label: String) {
    val spoken = stringResource(R.string.composer_a11y_derived_tag, label)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .testTag(TestTags.composerDerivedTag(label))
            .clearAndSetSemantics { contentDescription = spoken }
            .background(PubkyColors.Secondary.copy(alpha = 0.5f), TagShape)
            .heightIn(min = 32.dp)
            .padding(horizontal = Spacing.s3, vertical = 6.dp),
    ) {
        Text(stringResource(R.string.composer_derived_tag, label), style = TagStyle, color = PubkyColors.MutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Figma "Pubky / Post / Tags / New Tag". [ComposerModel.tagDraft] never has what no tag can hold. In the field that goes once the keyboard
 * no longer composes it: written over any earlier, the word would break off.
 */
@Composable
private fun TagField(model: ComposerModel, toText: () -> Unit) {
    val label = stringResource(R.string.composer_a11y_add_tag)
    val typed = remember(model) { TextFieldState(model.tagDraft) }
    val take = {
        val text = typed.text.toString()
        model.tagDraft = text
        if (typed.composition == null && model.tagDraft != text) typed.setTextAndPlaceCursorAtEnd(model.tagDraft)
    }
    LaunchedEffect(typed) { snapshotFlow { typed.text.toString() to typed.composition }.collect { take() } }
    BasicTextField(
        state = typed,
        readOnly = !model.isEditable,
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = TagStyle.copy(color = PubkyColors.Foreground),
        cursorBrush = SolidColor(PubkyColors.Brand),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        onKeyboardAction = {
            take()
            model.addTag()
            // A refused one stays in the field with its message.
            if (model.tagProblem == null) {
                typed.clearText()
                toText()
            }
        },
        modifier = Modifier.width(128.dp).testTag(TestTags.COMPOSER_TAG_FIELD).semantics { contentDescription = label },
        decorator = { field ->
            Box(
                contentAlignment = Alignment.CenterStart,
                // The chips' own, without which the frame lies on the letters in large text.
                modifier = Modifier.border(1.dp, PubkyColors.Border, TagShape).heightIn(min = 32.dp).padding(horizontal = Spacing.s3, vertical = 6.dp),
            ) {
                if (typed.text.isEmpty()) {
                    Text(stringResource(R.string.composer_tag_hint), style = TagStyle, color = PubkyColors.MutedForeground, maxLines = 1, modifier = Modifier.clearAndSetSemantics {})
                }
                field()
            }
        },
    )
}
