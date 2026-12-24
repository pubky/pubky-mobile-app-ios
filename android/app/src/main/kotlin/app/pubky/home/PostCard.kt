package app.pubky.home

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.compose.LocalOwnPosts
import app.pubky.linkpreview.LinkPreviewCard
import app.pubky.linkpreview.previewedLink
import app.pubky.moderation.LocalProtections
import app.pubky.moderation.Protections
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.CollectionContent
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import app.pubky.posttext.RichText
import app.pubky.ui.Avatar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * [post], as Nexus gave it, with what the viewer has done to it since ([app.pubky.compose.OwnPosts.shown]). It is asked here, so a list hands the
 * post over as it was loaded, which is also what the pills need ([PostActions]). The rest is [ShownPostCard]'s.
 */
@Composable
fun PostCard(
    post: TimelinePost,
    viewer: String?,
    now: Long,
    modifier: Modifier = Modifier,
    mentionNames: MentionNames? = null,
    textCache: PostTextCache = PostTextCache.shared,
    openPost: ((PostLink.Post) -> Unit)? = null,
    openProfile: ((PostLink.Profile) -> Unit)? = null,
    isExpanded: Boolean = false,
    /** Drawn in a collection's card, under its tags. */
    collectionActions: (@Composable () -> Unit)? = null,
) {
    val shown = LocalOwnPosts.current?.shown(post) ?: post
    ShownPostCard(shown, rememberCardPills(post), rememberPostMenu(post), viewer, now, modifier, mentionNames, textCache, openPost, openProfile, isExpanded, collectionActions)
}

/**
 * A post in the list, read only: the iPhone app's `PostCardView` (`PubkyApp/Views/Components/PostCardView.swift`) for a
 * regular post, Figma "Pubky / Post": the repost line, the author row, the text, the reposted post, the attachments
 * ([PostMedia]), then the tags and counts. With [openPost] the card is a button that opens its post ([openedPost]); the reposted post
 * in it opens itself, as do the links in the text that lead somewhere ([PostLinkHandler]), a picture and a file ([MediaOpener]),
 * the buttons that play a video or audio file,
 * and with [openProfile] the author opens their profile. Where the viewer can write ([LocalPostActions]) the counts of replies and reposts are pills
 * that open the composer, and the card has the "More" menu ([PostMenu]); the count of tags opens and closes their panel ([PostTags]). Elsewhere all three are plain figures. The
 * save pill opens the "Save post" sheet ([app.pubky.bookmarks.SaveSheet]).
 *
 * Its first web link has a card of its own under the rest ([LinkPreviewCard]). That link is among the actions its text brings, so the card adds none.
 *
 * An article shows [ArticleCard] in place of its text, attachments and reposted post (its own screen draws it with [ArticleTop] instead); a
 * collection is a card of its own, [CollectionCard]. One whose content is malformed is shown as any post is, its content as text.
 *
 * A moderated post shows [ModeratedContent] instead of its text and attachments until the viewer chooses to see it; the
 * author, the tags, the counts and the post it reposts stay, and the reposted post is judged by its own tags.
 *
 * [isExpanded] is the post on its own screen: all of its text and media, the full date and time under it in place of the age, and
 * no opening of itself.
 *
 * The card is one accessibility item whose text is one list in the order the card is drawn: the repost line, the author,
 * the date and time, the text, the reposted post (its author, date and time and text), the attachments, the link's card, each tag and the
 * counts. The parts drawn as figures and icons (the age, a tag, the counts) give that list a phrase ([spokenText]) rather
 * than a content description: a merged item keeps descriptions and text in two lists, and the descriptions would be read
 * first, out of order. The short keys are left out, and the compact age is said as the full date and time, as iOS's card
 * label says it. Activating the item opens the post. The author, the reposted post, the pictures of both posts, and each link,
 * file, video and audio file of both, up to [MAX_LINK_ACTIONS] at a time ([rememberLinkActions]), the pills and the menu are actions of the item and not controls inside it, so TalkBack
 * offers each once.
 */
@Composable
private fun ShownPostCard(
    post: TimelinePost,
    pills: CardPills?,
    menu: PostMenu?,
    viewer: String?,
    now: Long,
    modifier: Modifier,
    /** Null shows every mention as its short pubky. */
    mentionNames: MentionNames?,
    textCache: PostTextCache,
    /** Null leaves the card, and the posts it leads to, without a way to open them. */
    openPost: ((PostLink.Post) -> Unit)?,
    /** Null leaves the author, and the people its text mentions, without a way to open them. */
    openProfile: ((PostLink.Profile) -> Unit)?,
    isExpanded: Boolean,
    collectionActions: (@Composable () -> Unit)?,
) {
    val deleted = post.isTombstone
    val protections = LocalProtections.current
    // Read in this composition, not set by an effect: neither the text nor the media is ever drawn first. Without the text there
    // are no links to offer and no mentions to look up; without the media no picture is requested.
    val blurred = !deleted && protections.isBlurred(post.id, post.post.tags)
    val collection = if (deleted) null else collectionOf(post.details, textCache)
    val article = if (deleted || blurred) null else articleOf(post.details, textCache)
    // Neither an article nor a collection shows a reposted post, or lists its attachments.
    val reposted = post.post.relationships.reposted != null && article == null && collection == null
    val embedded = if (deleted || !reposted) null else post.original?.takeUnless { it.isTombstone }?.asTimelinePost()
    val originalBlurred = embedded != null && protections.isBlurred(embedded.id, embedded.post.tags)
    val originalBody = if (originalBlurred) null else embedded?.let { shownBody(it.details, textCache) }
    // Before any return: a viewer open on the post follows it.
    val media = rememberMediaOpener(post, hidesMedia = deleted || blurred || article != null || collection != null)
    val originalMedia = rememberMediaOpener(
        if (deleted || !reposted) null else post.original?.asTimelinePost(),
        hidesMedia = embedded == null || originalBlurred || originalBody.isEnvelope,
    )
    if (collection != null) {
        if (blurred) {
            ModeratedCollection(post.id, modifier) { protections.reveal(post.id) }
        } else {
            OwnCollection(collection, post, now, modifier, openPost.takeUnless { isExpanded }, openProfile, isExpanded, collectionActions)
        }
        return
    }
    val links = rememberPostLinkHandler(openPost, openProfile)
    val opened = if (isExpanded) null else openedPost(post, viewer, textCache)
    val original = if (deleted || !reposted) null else post.original?.asTimelinePost()?.link
    val openOriginal: (() -> Unit)? = if (openPost != null && original != null) ({ openPost(original) }) else null
    val body = if (deleted || blurred) null else shownBody(post.details, textCache)
    val author = PostLink.Profile(post.details.author)
    val openAuthor: (() -> Unit)? = if (openProfile != null) ({ openProfile(author) }) else null
    val openAuthorLabel = stringResource(R.string.post_a11y_open_profile, displayName(post) ?: shortPubky(author.pubky))
    val openOriginalLabel = stringResource(R.string.post_a11y_open_original)
    val openOriginalOwner = embedded?.let { ownerOf(it, openProfile) }
    val revealLabel = stringResource(R.string.post_moderated_show)
    val revealOriginalLabel = stringResource(R.string.post_moderated_show_original)
    val files = remember(media, originalMedia) { fileActions(listOfNotNull(media, originalMedia)) }
    val playables = remember(media, originalMedia, isExpanded) { playables(media, originalMedia, isExpanded) }
    // Of a repost of the viewer's own whose original is gone, only the card and its menu are left.
    val target = if (deleted) null else actionTarget(post, viewer, textCache)
    val tagging = rememberPostTagging(target)
    val collectionTagging = rememberPostTagging(embedded.takeIf { originalBody is ShownBody.Collection }, isCollection = true)
    val linkLimit = MAX_LINK_ACTIONS - files.size - playables.mostActions - tagging.actionCount - collectionTagging.actionCount - pills.savingActionCount
    val texts = listOfNotNull(body?.text, originalBody?.text)
    val linkActions = rememberLinkActions(texts, links, mentionNames, author, linkLimit, reachesAll = isExpanded)
    val mediaActions = rememberMediaActions(media, originalMedia, files, isExpanded) + playbackActions(playables)
    val offered = remember(texts, links, author, linkLimit) {
        setOf(author.pubky) + linkActions(texts, links, author = author, limit = linkLimit).mapNotNull { (it.link as? PostLink.Profile)?.pubky }
    }
    val resources = LocalResources.current
    val pillActions = pillActions(pills.takeIf { target != null }, tagging) + pillActions(pills = null, collectionTagging) + menuAction(menu.takeUnless { deleted })
    val actions = buildList {
        if (openAuthor != null) add(CustomAccessibilityAction(openAuthorLabel) { openAuthor(); true })
        if (openOriginal != null && original != opened) add(CustomAccessibilityAction(openOriginalLabel) { openOriginal(); true })
        if (blurred) add(CustomAccessibilityAction(revealLabel) { protections.reveal(post.id); true })
        if (embedded != null && originalBlurred) {
            add(CustomAccessibilityAction(if (blurred) revealOriginalLabel else revealLabel) { protections.reveal(embedded.id); true })
        }
        addAll(linkActions)
        addAll(mediaActions)
        addAll(pillActions)
        if (originalBody is ShownBody.Collection && embedded != null) ownerAction(embedded, openOriginalOwner, offered, resources, this)
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            // Outside the padding: the item's bounds, which an accessibility service outlines, are the whole card.
            .testTag(TestTags.postCard(post.id))
            .semantics(mergeDescendants = true) { if (actions.isNotEmpty()) customActions = actions }
            .clip(CardShape)
            .background(PubkyColors.Card)
            .then(
                if (openPost == null || opened == null) {
                    Modifier
                } else {
                    Modifier.clickable(onClickLabel = stringResource(R.string.post_a11y_open), role = Role.Button) { openPost(opened) }
                },
            )
            .padding(Spacing.s6),
        verticalArrangement = Arrangement.spacedBy(Spacing.s4),
    ) {
        if (reposted && !deleted) RepostLine()
        AuthorRow(displayName(post), post.author, pubky = post.details.author, indexedAt = post.details.indexedAt.takeUnless { isExpanded }, now = now, open = openAuthor)
        if (deleted) {
            Text(
                text = stringResource(if (post.details.kind == COLLECTION) R.string.post_collection_deleted else R.string.post_deleted),
                style = CaptionStyle,
                color = PubkyColors.MutedForeground,
                modifier = Modifier.testTag(TestTags.POST_TOMBSTONE),
            )
        } else {
            // A malformed collection is a post here, and is called one.
            if (blurred) ModeratedContent(kind = "") { protections.reveal(post.id) }
            when (body) {
                is ShownBody.Words -> {
                    val lines = if (isExpanded) Int.MAX_VALUE else CARD_LINES
                    PostText(body.text, mentionNames, links, maxLines = lines, modifier = Modifier.testTag(TestTags.POST_TEXT))
                }
                is ShownBody.Article -> ArticleCard(body.article, body.text, post.details, post.attachments, mentionNames, links)
                is ShownBody.Collection, null -> Unit
            }
            if (reposted) {
                RepostPreview(
                    original = post.original,
                    now = now,
                    open = openOriginal,
                    reveal = if (originalBlurred) revealOf(protections, embedded) else null,
                ) { PreviewBody(it, originalBody, now, originalMedia, openOriginalOwner, mentionNames, links, tagging = collectionTagging, openProfile = openProfile) }
            }
            val attached = post.details.attachments.orEmpty().size
            if (!blurred && article == null) {
                if (post.attachments.isNotEmpty()) PostMedia(post.attachments, media, showsAll = isExpanded) else if (attached > 0) AttachmentCount(attached)
            }
            previewedLink(post, protections, textCache)?.let { LinkPreviewCard(it, links) }
        }
        if (isExpanded) Text(accessibleDateTime(post.details.indexedAt), style = LabelStyle, color = PubkyColors.MutedForeground)
        if (target != null) {
            PostTags(target, tagging, openProfile)
            Counts(target.post.counts, pills, menu, isCovered = blurred, tagging)
        } else if (menu != null && !deleted) {
            MorePill(menu, isCovered = blurred)
        }
    }
}

/** The card of a moderated collection, all of it the placeholder (iOS `blurredCollection`): activating it shows the collection. */
@Composable
private fun ModeratedCollection(id: String, modifier: Modifier, reveal: () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .testTag(TestTags.postCard(id))
            .clip(CardShape)
            .background(PubkyColors.Card)
            .clickable(onClickLabel = stringResource(R.string.post_moderated_show), role = Role.Button, onClick = reveal)
            .padding(Spacing.s6),
    ) { ModeratedContent(COLLECTION, reveal) }
}

/** A collection's own card: one item and one button, as any card, that offers its tags and its owner's profile as actions. */
@Composable
private fun OwnCollection(
    collection: CollectionContent,
    post: TimelinePost,
    now: Long,
    modifier: Modifier,
    openPost: ((PostLink.Post) -> Unit)?,
    openProfile: ((PostLink.Profile) -> Unit)?,
    isHero: Boolean,
    actionRow: (@Composable () -> Unit)?,
) {
    val openOwner = ownerOf(post, openProfile)
    val resources = LocalResources.current
    val tagging = rememberPostTagging(post, isCollection = true)
    val tagActions = pillActions(pills = null, tagging)
    val actions = buildList {
        addAll(tagActions)
        ownerAction(post, openOwner, emptySet(), resources, this)
    }
    Box(
        modifier
            .fillMaxWidth()
            .testTag(TestTags.postCard(post.id))
            .semantics(mergeDescendants = true) { if (actions.isNotEmpty()) customActions = actions }
            .clip(CardShape)
            .then(
                if (openPost == null) {
                    Modifier
                } else {
                    Modifier.clickable(onClickLabel = stringResource(R.string.post_a11y_open), role = Role.Button) { openPost(post.link) }
                },
            ),
    ) { CollectionCard(collection, post, now, openOwner, tagging = tagging, openProfile = openProfile, isHero = isHero, actions = actionRow) }
}

private fun ownerOf(post: TimelinePost, openProfile: ((PostLink.Profile) -> Unit)?): (() -> Unit)? =
    openProfile?.let { open -> { open(PostLink.Profile(post.details.author)) } }

/** Adds the action that opens the owner of the collection [post], unless they are among the people [offered] already. */
private fun ownerAction(post: TimelinePost, open: (() -> Unit)?, offered: Set<String>, resources: Resources, actions: MutableList<CustomAccessibilityAction>) {
    if (open == null || post.details.author in offered) return
    val name = displayName(post) ?: shortPubky(post.details.author)
    fun label(name: String) = resources.getString(R.string.post_a11y_open_profile, name)
    // Compose runs the first action with a given label: someone else of the same name is told apart, as in [linkActions].
    val taken = actions.any { it.label == label(name) }
    actions += CustomAccessibilityAction(label(if (taken) "$name, ${shortPubky(post.details.author)}" else name)) { open(); true }
}

private fun revealOf(protections: Protections, post: TimelinePost?): (() -> Unit)? = post?.let { { protections.reveal(it.id) } }

/** What a post's content is shown as; [text] is the part of it whose links the card offers. */
internal sealed interface ShownBody {
    val text: RichText?

    data class Words(override val text: RichText) : ShownBody

    /** [text] is what a card shows of its first paragraph. */
    data class Article(val article: ArticleContent, override val text: RichText?) : ShownBody

    data class Collection(val collection: CollectionContent) : ShownBody {
        override val text: RichText? get() = null
    }
}

/** An article and a collection name their own pictures: the post's attachments are not listed under them. */
private val ShownBody?.isEnvelope: Boolean get() = this is ShownBody.Article || this is ShownBody.Collection

/** [details]' content by its kind, or as words when it is malformed; null when there is none. */
internal fun bodyOf(details: NexusPostDetails, cache: PostTextCache): ShownBody? {
    if (details.isTombstone || details.content.isEmpty()) return null
    articleOf(details, cache)?.let { return ShownBody.Article(it, excerptOf(it, cache)) }
    collectionOf(details, cache)?.let { return ShownBody.Collection(it) }
    return ShownBody.Words(cache.text(details.content))
}

@Composable
private fun shownBody(details: NexusPostDetails, cache: PostTextCache): ShownBody? = remember(details, cache) { bodyOf(details, cache) }

/** The repost line above the author: Lucide repeat and "Reposted", bold. */
@Composable
private fun RepostLine() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        Icon(painterResource(R.drawable.ic_repeat), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(16.dp))
        Text(stringResource(R.string.post_reposted), style = NameStyle, color = PubkyColors.Foreground)
    }
}

/**
 * The author row: avatar, name and short key, and how long ago on the right. At large font sizes the age goes under the
 * author and the name may wrap, instead of truncating the name (iOS reflows at its accessibility sizes). No age without
 * [indexedAt]. A tap on the author, not on the empty row beside them, runs [open]; as in [RepostPreview], the control
 * lies behind the content and without semantics, and the card offers it as an action.
 */
@Composable
internal fun AuthorRow(name: String?, user: NexusUserDetails?, pubky: String, indexedAt: Long?, now: Long, open: (() -> Unit)?) {
    val reflows = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    val shownName = name ?: stringResource(R.string.post_unnamed)
    val author = @Composable {
        Box {
            if (open != null) BehindTap(open)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                Avatar(name = name, size = 40.dp, user = user)
                Column {
                    Text(
                        text = shownName,
                        style = NameStyle,
                        color = PubkyColors.Foreground,
                        maxLines = if (reflows) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag(TestTags.POST_AUTHOR),
                    )
                    Text(
                        text = shortPubky(pubky).uppercase(Locale.ROOT),
                        style = LabelStyle,
                        color = PubkyColors.MutedForeground,
                        maxLines = if (reflows) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                        // A key read out letter by letter tells a listener nothing the name does not.
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
        }
    }
    if (reflows) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
            author()
            if (indexedAt != null) Age(indexedAt, now, iconSize = 16)
        }
    } else {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
            Row(modifier = Modifier.weight(1f)) { author() }
            if (indexedAt != null) Age(indexedAt, now, iconSize = 16)
        }
    }
}

/** Lucide clock and the compact age; said as the full date and time. */
@Composable
internal fun Age(indexedAt: Long, now: Long, iconSize: Int) {
    val spoken = accessibleDateTime(indexedAt)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s1),
        modifier = Modifier.spokenText(spoken),
    ) {
        Icon(painterResource(R.drawable.ic_clock), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(iconSize.dp))
        Text(text = ageText(PostAge.of(indexedAt, now)), style = LabelStyle, color = PubkyColors.MutedForeground)
    }
}

/** Takes the taps on the content drawn after it in the same box, unseen by accessibility services. */
@Composable
internal fun BoxScope.BehindTap(open: () -> Unit) =
    Box(Modifier.matchParentSize().clearAndSetSemantics {}) { Box(Modifier.fillMaxSize().clickable(onClick = open)) }

/**
 * The reposted post in its card (iOS `RepostPreviewCard`, web `PostPreviewCard`). A tap on it opens it, a deleted one too,
 * whose thread is there; one Nexus does not have leaves the tap to the card. The control lies behind the content, as iOS's
 * `CardOpenButton` does, and without semantics: a control around the content would take the reposted post out of
 * the card's one accessibility item, which offers this as an action instead.
 */
@Composable
private fun RepostPreview(
    original: EmbeddedPost?,
    now: Long,
    open: (() -> Unit)?,
    reveal: (() -> Unit)?,
    body: @Composable (TimelinePost) -> Unit,
) {
    Box(Modifier.fillMaxWidth().testTag(TestTags.POST_REPOST_PREVIEW).previewSurface()) {
        if (open != null) BehindTap(open)
        PreviewContent(original, now, reveal, body)
    }
}

/**
 * The post a reply answers, above it on its screen: one accessibility item that opens the parent, with the links of its
 * text as actions. [parent] is null when Nexus does not have it, which cannot be opened.
 */
@Composable
internal fun ParentPreview(
    parent: EmbeddedPost?,
    now: Long,
    mentionNames: MentionNames?,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    modifier: Modifier = Modifier,
    textCache: PostTextCache = PostTextCache.shared,
) {
    val links = rememberPostLinkHandler(openPost, openProfile)
    val protections = LocalProtections.current
    val shown = parent?.takeUnless { it.isTombstone }?.asTimelinePost()
    val reveal = if (shown != null && protections.isBlurred(shown.id, shown.post.tags)) revealOf(protections, shown) else null
    val revealLabel = stringResource(R.string.post_moderated_show)
    val body = if (reveal != null) null else shown?.let { shownBody(it.details, textCache) }
    val media = rememberMediaOpener(parent?.asTimelinePost(), hidesMedia = shown == null || reveal != null || body.isEnvelope)
    val files = remember(media) { fileActions(listOfNotNull(media)) }
    val playables = remember(media) { playables(media, original = null, isExpanded = false) }
    val linkLimit = MAX_LINK_ACTIONS - files.size - playables.mostActions
    val linkActions = rememberLinkActions(listOfNotNull(body?.text), links, mentionNames, limit = linkLimit)
    val mediaActions = rememberMediaActions(media, original = null, files, isExpanded = false) + playbackActions(playables)
    val openOwner = shown?.let { ownerOf(it, openProfile) }
    val resources = LocalResources.current
    val ownerActions = buildList { if (shown != null && body is ShownBody.Collection) ownerAction(shown, openOwner, emptySet(), resources, this) }
    val actions = if (reveal != null) listOf(CustomAccessibilityAction(revealLabel) { reveal(); true }) else linkActions + mediaActions + ownerActions
    val open = parent?.asTimelinePost()?.link
    Box(
        modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { if (actions.isNotEmpty()) customActions = actions }
            .previewSurface()
            .then(
                if (open == null) {
                    Modifier
                } else {
                    Modifier.clickable(onClickLabel = stringResource(R.string.post_a11y_open), role = Role.Button) { openPost(open) }
                },
            ),
    ) {
        PreviewContent(parent, now, reveal) { PreviewBody(it, body, now, media, openOwner, mentionNames, links) }
    }
}

/**
 * The card a repost of [original] has it in, to look at only (iOS's `RepostPreviewCard` in the composer): nothing in it is to be tapped, so
 * it needs [app.pubky.compose.ReadOnly] around it. What is moderated and was not shown yet stays covered, and its pictures are not requested.
 */
@Composable
internal fun RepostedPost(original: TimelinePost, mentionNames: MentionNames?, textCache: PostTextCache = PostTextCache.shared) {
    val now = remember(original) { System.currentTimeMillis() }
    val blurred = LocalProtections.current.isBlurred(original.id, original.post.tags)
    val body = if (blurred) null else shownBody(original.details, textCache)
    val embedded = remember(original) { EmbeddedPost(original.post, original.author, original.attachments) }
    RepostPreview(embedded, now, open = null, reveal = if (blurred) ({}) else null) { PreviewBody(it, body, now, media = null, openOwner = null, mentionNames, INERT_LINKS, isInComposer = true) }
}

/** Draws links as links that lead nowhere. */
internal val INERT_LINKS = PostLinkHandler(openPost = {}, openProfile = {}, openTag = {}, openWeb = {})

/** What a preview shows under its author's row: the text and attachments of [post], or its article or collection. */
@Composable
private fun PreviewBody(
    post: TimelinePost,
    body: ShownBody?,
    now: Long,
    media: MediaOpener?,
    openOwner: (() -> Unit)?,
    mentionNames: MentionNames?,
    links: PostLinkHandler,
    isInComposer: Boolean = false,
    /** Of a collection, whose tags are labels without it. */
    tagging: PostTagging? = null,
    openProfile: ((PostLink.Profile) -> Unit)? = null,
) {
    when (body) {
        is ShownBody.Collection -> CollectionCard(body.collection, post, now, openOwner, tagging = tagging, openProfile = openProfile)
        is ShownBody.Article -> ArticleCard(body.article, body.text, post.details, post.attachments, mentionNames, links)
        is ShownBody.Words -> PostText(body.text, mentionNames, links, maxLines = PREVIEW_LINES, modifier = Modifier.testTag(TestTags.POST_PREVIEW_TEXT))
        null -> Unit
    }
    if (!body.isEnvelope && post.attachments.isNotEmpty()) PostMedia(post.attachments, media)
    previewedLink(post, LocalProtections.current)?.let { LinkPreviewCard(it, links, isCompact = isInComposer) }
}

/** The muted surface a post inside or above another is drawn on. */
internal fun Modifier.previewSurface(): Modifier = clip(CardShape).background(PubkyColors.Secondary.copy(alpha = 0.5f))

/**
 * What a preview shows: the post's author and age, then its [body] ([PreviewBody]). A deleted post is the deleted line alone; one Nexus
 * does not have says "Post not found.". With [reveal] the post is moderated: a placeholder stands in for the body.
 */
@Composable
private fun PreviewContent(original: EmbeddedPost?, now: Long, reveal: (() -> Unit)?, body: @Composable (TimelinePost) -> Unit) {
    val box = Modifier.fillMaxWidth().padding(Spacing.s4)
    when {
        original == null -> Text(stringResource(R.string.post_not_found), style = CaptionStyle, color = PubkyColors.MutedForeground, modifier = box)
        original.isTombstone -> Text(
            text = stringResource(R.string.post_deleted),
            style = CaptionStyle,
            color = PubkyColors.MutedForeground,
            modifier = box.testTag(TestTags.POST_TOMBSTONE),
        )
        else -> {
            val post = original.asTimelinePost()
            val name = displayName(post)
            val reflows = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
            Column(modifier = box, verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                    Avatar(name = name, size = 32.dp, user = post.author)
                    Column {
                        Text(
                            text = name ?: shortPubky(post.details.author).uppercase(Locale.ROOT),
                            style = NameStyle.copy(fontSize = 14.sp, lineHeight = 20.sp),
                            color = PubkyColors.Foreground,
                            maxLines = if (reflows) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // iOS: the short pubky beside the age, stacked at the large sizes.
                        val handle = @Composable {
                            Text(
                                text = shortPubky(post.details.author).uppercase(Locale.ROOT),
                                style = LabelStyle,
                                color = PubkyColors.MutedForeground,
                                maxLines = if (reflows) Int.MAX_VALUE else 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                        if (reflows) {
                            handle()
                            Age(post.details.indexedAt, now, iconSize = 12)
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                                handle()
                                Age(post.details.indexedAt, now, iconSize = 12)
                            }
                        }
                    }
                }
                if (reveal != null) {
                    ModeratedContent(post.details.kind, reveal)
                } else {
                    body(post)
                }
            }
        }
    }
}

/** iOS's line for attachments Nexus has no details for, so that there is nothing to draw: Lucide paperclip and the count. */
@Composable
internal fun AttachmentCount(count: Int) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        Icon(painterResource(R.drawable.ic_paperclip), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
        Text(pluralStringResource(R.plurals.post_attachments, count, count), style = CaptionStyle, color = PubkyColors.MutedForeground)
    }
}

/**
 * The post's tags, Figma "Pubky / Post / Tag": the label and its count on the tag's colour under a 70% background wash.
 * Labels, not chips ([TagChip]): tapping one does nothing, so it has no ripple, border or other button cue.
 */
@Composable
internal fun Tags(tags: List<NexusTag>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s2), verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        for (tag in tags) TagLabel(tag)
    }
}

/**
 * One tag and its count, as [Tags] draws it; with a border when it [isOwn], the viewer's too. It needs a greatest width: in a row that scrolls
 * sideways, which has none, the label would get no room.
 */
@Composable
internal fun TagLabel(tag: NexusTag, modifier: Modifier = Modifier, isOwn: Boolean = false, spoken: String = tagPhrase(tag)) {
    val colour = remember(tag.label) { tagColour(tag.label) }
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .heightIn(min = 32.dp)
            .background(colour, TagShape)
            .background(PubkyColors.Background.copy(alpha = 0.7f), TagShape)
            .then(if (isOwn) Modifier.border(1.dp, colour, TagShape) else Modifier)
            .padding(horizontal = Spacing.s3, vertical = 6.dp)
            .spokenText(spoken),
    ) {
        // Measured after the count, which a long label would push out.
        Text(
            tag.label,
            style = TagStyle,
            color = PubkyColors.Foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (tag.taggersCount > 0) {
            Text(tag.taggersCount.toString(), style = TagStyle.copy(fontWeight = FontWeight.Medium), color = PubkyColors.Foreground.copy(alpha = 0.5f))
        }
    }
}

/** What a listener hears for a tag. */
@Composable
internal fun tagPhrase(tag: NexusTag): String = stringResource(R.string.post_a11y_tag, tag.label, tag.taggersCount.toInt())

/** Tags, replies and reposts with their Lucide icons, as plain figures or, with [pills], the last two as buttons and [menu] after them, and with [tagging] the first too; said as one phrase. */
@Composable
internal fun Counts(counts: NexusPostCounts, pills: CardPills?, menu: PostMenu?, isCovered: Boolean = false, tagging: PostTagging? = null) {
    val spoken = countsPhrase(counts)
    if (pills != null) {
        // Each pill brings the space above and below it. They wrap when the text is large, as iOS's.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s2), itemVerticalAlignment = Alignment.CenterVertically) {
            if (tagging == null) {
                Box(Modifier.spokenText(spoken).padding(end = Spacing.s1)) { Count(R.drawable.ic_tag, counts.uniqueTags) }
            } else {
                PostPill(R.drawable.ic_tag, counts.uniqueTags, TestTags.POST_TAGS, spoken, act = tagging.toggle)
            }
            PostPill(R.drawable.ic_message_circle, counts.replies, TestTags.POST_REPLY, act = pills.reply)
            PostPill(R.drawable.ic_repeat, counts.reposts, TestTags.POST_REPOST, act = pills.repost)
            if (pills.save != null) {
                val isHeld = pills.collections > 0
                val icon = if (pills.isSaved || isHeld) R.drawable.ic_square_library else R.drawable.ic_library
                val tint = if (pills.isSaved) PubkyColors.Brand else if (isHeld) PubkyColors.Foreground else PubkyColors.MutedForeground
                PostPill(icon, pills.collections.takeIf { isHeld }, TestTags.POST_SAVE, if (pills.isSaved) stringResource(R.string.post_a11y_saved) else null, tint, pills.save)
            }
            if (menu != null) MorePill(menu, isCovered)
        }
        return
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Spacing.s4),
        verticalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier.spokenText(spoken),
    ) {
        Count(R.drawable.ic_tag, counts.uniqueTags)
        Count(R.drawable.ic_message_circle, counts.replies)
        Count(R.drawable.ic_repeat, counts.reposts)
    }
}

@Composable
internal fun countsPhrase(counts: NexusPostCounts): String = listOf(
    pluralStringResource(R.plurals.post_a11y_tags, counts.uniqueTags.toInt(), counts.uniqueTags.toInt()),
    pluralStringResource(R.plurals.post_a11y_replies, counts.replies.toInt(), counts.replies.toInt()),
    pluralStringResource(R.plurals.post_a11y_reposts, counts.reposts.toInt(), counts.reposts.toInt()),
).joinToString(", ")

@Composable
private fun Count(icon: Int, value: Long) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(icon), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
        Text(value.toString(), style = CountStyle, color = PubkyColors.MutedForeground, maxLines = 1)
    }
}

@Composable
internal fun ageText(age: PostAge): String = when (age) {
    PostAge.Now -> stringResource(R.string.post_age_now)
    is PostAge.Minutes -> stringResource(R.string.post_age_minutes, age.count)
    is PostAge.Hours -> stringResource(R.string.post_age_hours, age.count)
    is PostAge.Days -> stringResource(R.string.post_age_days, age.count)
    is PostAge.OnDate -> {
        val locale = currentLocale()
        remember(age.epochMillis, locale) {
            DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
                .format(Instant.ofEpochMilli(age.epochMillis).atZone(ZoneId.systemDefault()))
        }
    }
}

/** The date and time a listener hears for a post (iOS `RelativeTime.accessibleString`). */
@Composable
internal fun accessibleDateTime(epochMillis: Long): String {
    val locale = currentLocale()
    return remember(epochMillis, locale) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale)
            .format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
    }
}

/**
 * Replaces what this part of the card says with [phrase], as text: in the card's merged item it then takes its place in
 * the one list of text, in drawing order (see [PostCard]).
 */
internal fun Modifier.spokenText(phrase: String): Modifier = clearAndSetSemantics { text = AnnotatedString(phrase) }

@Composable
private fun currentLocale(): Locale = LocalLocale.current.platformLocale

internal fun tagColour(label: String): Color = Color(("FF" + TagColor.hex(label).removePrefix("#")).toLong(16))

/** iOS's feed card shows up to 12 lines of text, a reposted post 8. */
private const val CARD_LINES = 12
private const val PREVIEW_LINES = 8

/** From one and a half times the default text size the author rows reflow (iOS: its accessibility sizes). */
internal const val REFLOW_FONT_SCALE = 1.5f

internal val CardShape = RoundedCornerShape(8.dp)
internal val TagShape = RoundedCornerShape(8.dp)

/** `text-base/bold`: names and the repost line. */
internal val NameStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 24.sp)

/** `PubkyFont.caption`: `text-sm/medium`. */
internal val CaptionStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)

/** `PubkyFont.label`: `text-xs/medium`, tracked. */
internal val LabelStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 1.2.sp)

/** Tag labels: `text-sm/bold`. */
internal val TagStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 14.sp, lineHeight = 20.sp)

/** Counts: `text-xs/bold`. */
internal val CountStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 12.sp, lineHeight = 16.sp)
