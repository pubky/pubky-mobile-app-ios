package app.pubky.compose

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.home.CaptionStyle
import app.pubky.home.LabelStyle
import app.pubky.home.TagStyle
import app.pubky.home.shortPubky
import app.pubky.nexus.NexusUserDetails
import app.pubky.ui.Avatar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.util.Locale

/**
 * What rides above the keyboard (iOS `ComposerAccessoryBar`): the last failure or what
 * was not attached, then the people suggested for the mention being typed, or
 * else the [toolbar]. An article has none, and on a low screen ([isLow]) it scrolls with the text. All that in [height] at most. A person chosen and
 * `@` go back to the text ([toText]).
 */
@Composable
internal fun ComposerBar(model: ComposerModel, toolbar: @Composable () -> Unit, message: String?, isLow: Boolean, height: Dp, toText: () -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(max = height)) {
        HorizontalDivider(thickness = Dp.Hairline, color = PubkyColors.Border)
        val suggested = model.mentions.suggestions
        if (message != null) {
            // Several lines of large text take what the toolbar leaves, or half beside the people suggested, and scroll.
            val most = if (suggested.isEmpty()) Modifier.weight(1f, fill = false) else Modifier.heightIn(max = height / 2)
            InlineMessage(message, most.verticalScroll(rememberScrollState()))
        }
        when {
            suggested.isNotEmpty() -> Suggestions(suggested, isLow) { if (model.choose(it)) toText() }
            !model.isArticle && !isLow -> toolbar()
        }
    }
}

/** What [inlineMessage] says. */
@Composable
internal fun InlineMessage(message: String, modifier: Modifier) = Text(
    text = message,
    style = CaptionStyle,
    color = PubkyColors.Destructive,
    modifier = modifier
        .fillMaxWidth()
        .padding(horizontal = Spacing.s4, vertical = Spacing.s2)
        .testTag(TestTags.COMPOSER_ERROR)
        .semantics { liveRegion = LiveRegionMode.Polite },
)

/** `@`, "Add image", "Add article" and the counter, none of which an article has. */
@Composable
internal fun ComposerToolbar(model: ComposerModel, pickers: ComposerPickers, toText: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = Spacing.s2),
    ) {
        IconButton(
            onClick = { if (model.startMention()) toText() },
            enabled = model.isEditable,
            modifier = Modifier.testTag(TestTags.COMPOSER_MENTION),
        ) {
            Icon(
                painterResource(R.drawable.ic_at_sign),
                contentDescription = stringResource(R.string.composer_mention),
                tint = PubkyColors.Foreground,
                modifier = Modifier.size(20.dp),
            )
        }
        if (model.attachesFiles) AddImageButton(model, pickers)
        if (model.offersArticle) {
            IconButton(
                onClick = model::startArticle,
                enabled = model.isEditable,
                modifier = Modifier.testTag(TestTags.COMPOSER_ADD_ARTICLE),
            ) {
                Icon(
                    painterResource(R.drawable.ic_newspaper),
                    contentDescription = stringResource(R.string.composer_add_article),
                    tint = PubkyColors.Foreground,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Spacer(Modifier.weight(1f))
        val spoken = counterPhrase(model)
        Text(
            text = stringResource(R.string.composer_counter, model.length, model.limits.postLength),
            // Figures of one width, so that it does not move while typing.
            style = TagStyle.copy(fontFeatureSettings = "tnum"),
            color = if (model.remaining <= 0) PubkyColors.Destructive else PubkyColors.MutedForeground,
            modifier = Modifier
                .padding(end = Spacing.s3)
                .testTag(TestTags.COMPOSER_COUNTER)
                .clearAndSetSemantics { contentDescription = spoken },
        )
    }
}

/** The people suggested, up to four at once (iOS `MentionSuggestionsView`). A flagged person's picture is covered here too. */
@Composable
private fun Suggestions(people: List<NexusUserDetails>, isLow: Boolean, choose: (NexusUserDetails) -> Unit) {
    // Where there is room for hardly one of them, the name is at its top.
    val rowHeight = if (isLow) 48.dp else 48.dp * maxOf(1f, LocalDensity.current.fontScale)
    val action = stringResource(R.string.composer_a11y_mentions)
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = rowHeight * VISIBLE_ROWS).testTag(TestTags.MENTION_SUGGESTIONS)) {
        items(people, key = { it.id }) { user ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(TestTags.mentionSuggestion(user.id))
                    .clickable(onClickLabel = action, role = Role.Button) { choose(user) }
                    .heightIn(min = rowHeight)
                    .padding(horizontal = Spacing.s4),
            ) {
                Avatar(name = user.name, size = 32.dp, user = user)
                Column {
                    Text(
                        text = user.name.ifEmpty { stringResource(R.string.post_unnamed) },
                        style = TagStyle,
                        color = PubkyColors.Foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = shortPubky(user.id).uppercase(Locale.ROOT),
                        style = LabelStyle,
                        color = PubkyColors.MutedForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private const val VISIBLE_ROWS = 4
