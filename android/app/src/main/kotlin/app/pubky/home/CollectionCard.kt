package app.pubky.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.LocalPictures
import app.pubky.posttext.CollectionContent
import app.pubky.posttext.PostLink
import app.pubky.ui.Avatar
import app.pubky.ui.PicturePhase
import app.pubky.ui.TestTags
import app.pubky.ui.rememberPicture
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * A collection (iOS `CollectionCardView`, Figma "Pubky / Post / Collection"): its icon and name, how many posts it has, its
 * owner's picture, its age, its description and its tags, over its cover when it has one that may be shown ([PostCovers]).
 * A tap on the owner's picture runs [openOwner] ([OwnerPicture]); like every control inside a card it has no semantics, and the card offers it as
 * an action. What a tap anywhere else does is for whatever holds this to say.
 *
 * With [tagging] the tags are the chips or the panel of any card ([PostTags]), else labels. [isHero] is the collection on its own page, where
 * the chips stay on one row, which scrolls.
 */
@Composable
internal fun CollectionCard(
    collection: CollectionContent,
    post: TimelinePost,
    now: Long,
    openOwner: (() -> Unit)?,
    modifier: Modifier = Modifier,
    tagging: PostTagging? = null,
    openProfile: ((PostLink.Profile) -> Unit)? = null,
    isHero: Boolean = false,
    actions: (@Composable () -> Unit)? = null,
) {
    val urls = LocalPictures.current?.urls
    val cover = remember(collection, urls) { urls?.let { PostCovers(it).collection(collection) } }
    val count = collection.items.size
    Box(modifier.fillMaxWidth().clip(CardShape).background(PubkyColors.Card).testTag(TestTags.COLLECTION_CARD)) {
        val picture = rememberPicture(cover, PICTURE_POINTS, localFile(collection.coverImage))
        if (picture is PicturePhase.Loaded) {
            Image(picture.image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize().testTag(TestTags.COLLECTION_COVER))
            // Keeps the text readable on any picture.
            Box(Modifier.matchParentSize().background(Wash))
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3), modifier = Modifier.fillMaxWidth().padding(Spacing.s6)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
                modifier = Modifier.spokenText(stringResource(R.string.collection_a11y_name, collection.name)),
            ) {
                Icon(painterResource(R.drawable.ic_library), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(24.dp))
                Text(collection.name, style = CardTitleStyle, color = PubkyColors.Foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val reflows = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                PostCount(count)
                OwnerPicture(post, openOwner)
                if (!reflows) {
                    Spacer(Modifier.weight(1f))
                    Age(post.details.indexedAt, now, iconSize = 16)
                }
            }
            if (reflows) Age(post.details.indexedAt, now, iconSize = 16)
            val description = collection.description
            if (!description.isNullOrEmpty()) Text(description, style = BodyStyle, color = PubkyColors.SecondaryForeground)
            PostTags(post, tagging, openProfile, isSingleRow = isHero)
            actions?.invoke()
        }
    }
}

/**
 * The owner's picture, 24 dp to look at. What takes its taps is 48 dp high, up to the rows above and below, but only as wide as the picture and the
 * gap on either side of it: it stands near the middle of a narrow card, where a tap is meant for the collection. Compose would widen a control
 * of that width to 48 dp by itself, hence the [ViewConfiguration].
 */
@Composable
private fun OwnerPicture(post: TimelinePost, open: (() -> Unit)?) {
    val usual = LocalViewConfiguration.current
    val exact = remember(usual) {
        object : ViewConfiguration by usual {
            override val minimumTouchTargetSize = DpSize.Zero
        }
    }
    val interactions = remember { MutableInteractionSource() }
    CompositionLocalProvider(LocalViewConfiguration provides exact) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.testTag(TestTags.COLLECTION_OWNER).size(OWNER_SIZE)) {
            if (open != null) {
                Box(
                    Modifier
                        .requiredSize(width = OWNER_SIZE + Spacing.s2 * 2, height = 48.dp)
                        .clearAndSetSemantics {}
                        .clickable(interactions, indication = null, onClick = open),
                )
            }
            Avatar(name = displayName(post), size = OWNER_SIZE, user = post.author, modifier = Modifier.clip(CircleShape).indication(interactions, ripple()))
        }
    }
}

private val OWNER_SIZE = 24.dp

/** "3 POSTS" with the note icon, in a capsule. */
@Composable
private fun PostCount(count: Int) =
    CountCapsule(pluralStringResource(R.plurals.collection_posts, count, count), pluralStringResource(R.plurals.collection_a11y_posts, count, count))

/** [shown], which a listener hears as [spoken]. */
@Composable
internal fun CountCapsule(shown: String, spoken: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s1),
        modifier = Modifier
            .defaultMinSize(minHeight = 24.dp)
            .background(PubkyColors.Background, CircleShape)
            .padding(horizontal = Spacing.s2, vertical = 2.dp)
            .spokenText(spoken),
    ) {
        Icon(painterResource(R.drawable.ic_sticky_note), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
        Text(shown, style = LabelStyle, color = PubkyColors.MutedForeground, maxLines = 1)
    }
}

/** iOS: the card's colour at 90% on the left, 50% on the right. */
private val Wash = Brush.horizontalGradient(listOf(PubkyColors.Card.copy(alpha = 0.9f), PubkyColors.Card.copy(alpha = 0.5f)))
