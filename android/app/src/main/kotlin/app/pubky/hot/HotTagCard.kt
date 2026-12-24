package app.pubky.hot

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.home.CardShape
import app.pubky.home.NameStyle
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.TagLabel
import app.pubky.home.TagShape
import app.pubky.home.TagStyle
import app.pubky.home.shortPubky
import app.pubky.home.tagColour
import app.pubky.home.tagPhrase
import app.pubky.nexus.HotTimeframe
import app.pubky.nexus.NexusHotTag
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUserDetails
import app.pubky.posttext.PostLink
import app.pubky.profile.shownName
import app.pubky.ui.Avatar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * iOS `HotTagCard`: the tag's place and name on its own colour, up to three of the people who applied it with how many more, and
 * how many posts carry it. The people are beside each other, each in a target of its own, where iOS overlaps their pictures; they
 * go under the name where they do not fit beside it.
 */
@Composable
internal fun HotTagCard(
    rank: Int,
    tag: NexusHotTag,
    timeframe: HotTimeframe,
    taggers: Map<String, NexusUserDetails>,
    openProfile: (PostLink.Profile) -> Unit,
    /** Null leaves the card a label. */
    open: ((String) -> Unit)?,
) {
    val posts = pluralStringResource(timeframe.postsRes, tag.taggedCount.toInt(), tag.taggedCount)
    val spoken = stringResource(R.string.hot_a11y_tag_card, rank, tag.label, posts)
    val colour = remember(tag.label) { tagColour(tag.label) }
    val large = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s1),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.hotTagCard(rank))
            // What is drawn in it says nothing of its own; the people are items of their own.
            .semantics(mergeDescendants = true) { contentDescription = spoken }
            .clip(CardShape)
            .background(colour)
            .background(PubkyColors.Background.copy(alpha = 0.7f))
            .then(if (open == null) Modifier else Modifier.clickable(role = Role.Button) { open(tag.label) })
            .padding(Spacing.s6),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(end = Spacing.s2).clearAndSetSemantics {},
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.border(1.dp, PubkyColors.Foreground.copy(alpha = 0.9f), CircleShape).defaultMinSize(24.dp, 24.dp)) {
                    Text(rank.toString(), style = TagStyle, color = PubkyColors.Foreground)
                }
                Text(
                    text = tag.label,
                    style = NameStyle.copy(fontSize = 20.sp, lineHeight = 28.sp),
                    color = PubkyColors.Foreground,
                    maxLines = if (large) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Taggers(tag, taggers, openProfile)
        }
        Text(
            text = posts,
            style = NameStyle.copy(fontWeight = FontWeight.Medium),
            color = PubkyColors.SecondaryForeground,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

@Composable
private fun Taggers(tag: NexusHotTag, details: Map<String, NexusUserDetails>, openProfile: (PostLink.Profile) -> Unit) {
    val more = tag.taggersCount - NexusPolicy.HOT_TAGGERS_PER_TAG
    Row(verticalAlignment = Alignment.CenterVertically) {
        for (pubky in tag.taggersId.distinct().take(NexusPolicy.HOT_TAGGERS_PER_TAG)) {
            val user = details[pubky]
            val spoken = stringResource(R.string.post_a11y_open_profile, user?.let { shownName(it) } ?: shortPubky(pubky))
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .testTag(TestTags.hotTagger(tag.label, pubky))
                    .size(TARGET)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { openProfile(PostLink.Profile(pubky)) }
                    .semantics { contentDescription = spoken },
            ) {
                Avatar(name = if (user == null) pubky else user.name.trim().ifEmpty { null }, size = PICTURE, user = user)
            }
        }
        if (more > 0) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .defaultMinSize(PICTURE, PICTURE)
                    .background(PubkyColors.Background, CircleShape)
                    .border(1.dp, PubkyColors.MutedForeground, CircleShape)
                    .padding(horizontal = Spacing.s1)
                    .clearAndSetSemantics {},
            ) {
                Text(stringResource(R.string.profile_more_taggers, more), style = TagStyle.copy(fontWeight = FontWeight.Medium), color = PubkyColors.Foreground)
            }
        }
    }
}

/** A tag of the cloud and how many posts carry it. */
@Composable
internal fun HotTagChip(tag: NexusHotTag, open: ((String) -> Unit)?) =
    TagButton(NexusTag(tag.label, emptyList(), tag.taggedCount), TestTags.tagChip(tag.label), open = open)

/**
 * A tag that leads somewhere (iOS `TagChipView`): 32 dp high to look at and 48 dp to touch. With a count of 0 it shows and says none. One that
 * [isOwn], the viewer's too, has the border and is said to be selected, as in [app.pubky.home.TagChip].
 */
@Composable
internal fun TagButton(tag: NexusTag, testTag: String, isOwn: Boolean = false, open: ((String) -> Unit)?) {
    val interactions = remember { MutableInteractionSource() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .testTag(testTag)
            .defaultMinSize(TARGET, TARGET)
            .then(if (open == null) Modifier.semantics(mergeDescendants = true) {} else Modifier.clickable(interactions, indication = null, role = Role.Button) { open(tag.label) })
            .then(if (isOwn) Modifier.semantics { selected = true } else Modifier),
    ) {
        TagLabel(tag, Modifier.clip(TagShape).indication(interactions, ripple()), isOwn, spoken = if (tag.taggersCount > 0) tagPhrase(tag) else tag.label)
    }
}

private val TARGET = 48.dp
private val PICTURE = 32.dp
