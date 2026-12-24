package app.pubky.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.bookmarks.LocalBookmarks
import app.pubky.collections.LocalCollectionCuration
import app.pubky.compose.ComposeContext
import app.pubky.compose.Composers
import app.pubky.compose.LocalOwnPosts
import app.pubky.compose.OwnPosts
import app.pubky.compose.viewerDetails
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * What the viewer can do to a post from its card and its screen: iOS's `compose` environment. Each takes the post as Nexus gave it, without
 * what [OwnPosts] adds.
 */
interface PostActions {
    /** The reply pill of [post]'s card: answers what the card's counts belong to ([actionTarget]). */
    fun reply(post: TimelinePost)

    /** The repost pill, of the same post. */
    fun repost(post: TimelinePost)

    /** The reply bar of [post]'s own screen: answers that post, also a plain repost of the viewer's, as on iOS. */
    fun replyTo(post: TimelinePost)

    /** What the "More" menu of [post]'s card offers. It and what follows are about the card's own post, also when its pills act on another. */
    fun menu(post: TimelinePost): PostMenuEntries

    fun edit(post: TimelinePost)

    /** The user has confirmed it. */
    fun delete(post: TimelinePost)

    /** Opens the form for it. */
    fun report(post: TimelinePost)

    /** Null when Nexus has no profile of theirs, or cannot be reached. */
    suspend fun viewer(): NexusUserDetails?
}

/**
 * Those of a login that can write: they open its composer, or start a deletion there. The composer shows the text the viewer gave the post since, and takes Nexus's counts, to
 * which [OwnPosts] adds what the composer records.
 */
class ComposerActions(
    private val composers: Composers,
    private val ownPosts: OwnPosts,
    private val reader: NexusReader,
    /** Closes the screen of a post that is being deleted, when it is the one shown. */
    private val leave: (PostLink.Post) -> Unit = {},
) : PostActions {
    override fun reply(post: TimelinePost) {
        targetOf(post)?.let { composers.start(ComposeContext.Reply(it)) }
    }

    override fun repost(post: TimelinePost) {
        targetOf(post)?.let { composers.start(ComposeContext.Repost(it)) }
    }

    override fun replyTo(post: TimelinePost) = composers.start(ComposeContext.Reply(ownPosts.edited.shown(post)))

    override fun menu(post: TimelinePost): PostMenuEntries = PostMenuEntries.of(
        ownPosts.edited.shown(post),
        viewer = reader.viewer,
        isDeleted = ownPosts.deleted.isDeleted(post),
        takesNoEdit = ownPosts.deleted.takesNoEdit(post.id),
    ).let { if (composers.support == null) it.copy(canReport = false) else it }

    override fun edit(post: TimelinePost) = composers.start(ComposeContext.Edit(ownPosts.edited.shown(post)))

    override fun delete(post: TimelinePost) {
        if (composers.delete(ownPosts.edited.shown(post))) leave(post.link)
    }

    override fun report(post: TimelinePost) {
        val entries = menu(post)
        if (entries.canReport) composers.support?.openReport(entries.link)
    }

    override suspend fun viewer(): NexusUserDetails? = reader.viewerDetails()

    private fun targetOf(post: TimelinePost): TimelinePost? = actionTarget(ownPosts.edited.shown(post), reader.viewer)
}

/** Null where nothing can be written: cards then show their counts as plain figures, and a post's screen has no reply bar. */
val LocalPostActions = staticCompositionLocalOf<PostActions?> { null }

/** What the pills of one card do. [save] opens the "Save post" sheet; null leaves its pill out. */
internal class CardPills(
    val reply: () -> Unit,
    val repost: () -> Unit,
    val save: (() -> Unit)?,
    /** The viewer bookmarked the post, or a collection of theirs holds it. */
    val isSaved: Boolean,
    /** How many collections hold it, anyone's; 0 also where the viewer cannot change theirs. */
    val collections: Long = 0,
)

/**
 * For the card of [loaded], which has a post to answer; null where nothing can be written. What it saves is the card's own post, also when the
 * other pills act on another, as on iOS.
 */
@Composable
internal fun rememberCardPills(loaded: TimelinePost): CardPills? {
    val actions = LocalPostActions.current ?: return null
    val bookmarks = LocalBookmarks.current
    val curation = LocalCollectionCuration.current
    val isSaved = bookmarks?.isSaved(loaded) == true || curation?.isSaved(loaded) == true
    val collections = if (curation == null) 0 else LocalOwnPosts.current?.collections?.count(loaded) ?: 0
    return remember(actions, loaded, bookmarks, isSaved, collections) {
        CardPills(reply = { actions.reply(loaded) }, repost = { actions.repost(loaded) }, save = bookmarks?.let { { it.openSheet(loaded) } }, isSaved, collections)
    }
}

/** The save pill's action comes out of those the card's links and files share, as the tag pill's does ([MAX_LINK_ACTIONS]). */
internal val CardPills?.savingActionCount: Int get() = if (this?.save == null) 0 else 1

/** The pills as actions of the card's one accessibility item, in iOS's words. */
@Composable
internal fun pillActions(pills: CardPills?, tagging: PostTagging?): List<CustomAccessibilityAction> {
    val tags = tagging.actionLabel()
    val reply = stringResource(R.string.post_a11y_reply)
    val repost = stringResource(R.string.post_a11y_repost)
    val count = pills?.collections ?: 0
    val save = if (count > 0) stringResource(R.string.post_a11y_save_count, count.toInt()) else stringResource(R.string.save_title)
    return buildList {
        if (tagging != null && tags != null) add(CustomAccessibilityAction(tags) { tagging.toggle(); true })
        if (pills != null) {
            add(CustomAccessibilityAction(reply) { pills.reply(); true })
            add(CustomAccessibilityAction(repost) { pills.repost(); true })
            if (pills.save != null) add(CustomAccessibilityAction(save) { pills.save(); true })
        }
    }
}

/**
 * A count, or an icon alone, that is a button (iOS `PostActionPill`): 32 dp high to look at, and at least 48 dp each way to touch. Without semantics, as every control
 * inside a card, except what is [spoken] in its place; the card says the count and offers the action ([pillActions]).
 */
@Composable
internal fun PostPill(icon: Int, count: Long?, tag: String, spoken: String? = null, tint: Color = PubkyColors.MutedForeground, act: () -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    Box(Modifier.testTag(tag).clearAndSetSemantics { if (spoken != null) text = AnnotatedString(spoken) }) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .defaultMinSize(minWidth = PILL_TARGET, minHeight = PILL_TARGET)
                .clickable(interactions, indication = null, onClick = act),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(PubkyColors.Secondary)
                    .indication(interactions, ripple())
                    .heightIn(min = 32.dp)
                    .padding(horizontal = 14.dp, vertical = Spacing.s1),
            ) {
                Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
                if (count != null) Text(count.toString(), style = CountStyle, color = PubkyColors.MutedForeground, maxLines = 1)
            }
        }
    }
}

private val PILL_TARGET = 48.dp
