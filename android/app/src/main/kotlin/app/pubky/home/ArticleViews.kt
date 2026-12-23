package app.pubky.home

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.LocalPictures
import app.pubky.posttext.ArticleBlock
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.PostContentParser
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import app.pubky.posttext.RichText
import app.pubky.social.LocalTagging
import app.pubky.social.TagTarget
import app.pubky.ui.PicturePhase
import app.pubky.ui.TestTags
import app.pubky.ui.rememberPicture
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.io.File

/**
 * An article in a list, in a repost and above a reply (iOS `ArticleCardView`, web `PostArticle`): the newspaper icon and the
 * title, the start of its first paragraph, and its cover. Part of the card's one accessibility item, in the order it is drawn.
 */
@Composable
internal fun ArticleCard(
    article: ArticleContent,
    excerpt: RichText?,
    details: NexusPostDetails,
    files: List<NexusFileDetails>,
    mentionNames: MentionNames?,
    links: PostLinkHandler,
) {
    val urls = LocalPictures.current?.urls
    val cover = remember(article, details, files, urls) { urls?.let { PostCovers(it).article(article, details, files, isFull = false) } }
    val spokenCover = stringResource(R.string.article_cover)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3), modifier = Modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
            Icon(
                painterResource(R.drawable.ic_newspaper),
                contentDescription = null,
                tint = PubkyColors.Foreground,
                modifier = Modifier.padding(top = 4.dp).size(20.dp),
            )
            Text(article.title, style = CardTitleStyle, color = PubkyColors.Foreground, modifier = Modifier.testTag(TestTags.ARTICLE_TITLE))
        }
        if (excerpt != null) {
            PostText(excerpt, mentionNames, links, maxLines = EXCERPT_LINES, modifier = Modifier.testTag(TestTags.ARTICLE_EXCERPT))
        }
        if (cover != null) {
            val file = localFile(remember(article, details) { PostCovers.coverAddress(article, details) })
            ArticlePicture(cover, COVER_SHAPE, Modifier.testTag(TestTags.ARTICLE_COVER).spokenText(spokenCover), file)
        }
    }
}

/** What a card shows of [article]'s first paragraph; null when it has none. Cut well past the lines drawn, at a space near the cut if there is one. */
internal fun excerptOf(article: ArticleContent, cache: PostTextCache): RichText? {
    val excerpt = article.excerpt
    if (excerpt.length <= EXCERPT_LENGTH) return excerpt.takeIf { it.isNotEmpty() }?.let(cache::text)
    val space = excerpt.lastIndexOf(' ', EXCERPT_LENGTH)
    val end = when {
        space >= EXCERPT_LENGTH / 2 -> space
        // No spaces between words, as in Chinese and Japanese: anywhere but inside a character.
        excerpt[EXCERPT_LENGTH - 1].isHighSurrogate() -> EXCERPT_LENGTH - 1
        else -> EXCERPT_LENGTH
    }
    val cut = cache.text(excerpt.take(end))
    if (cut.runs.none { it.link != null }) return cut
    // An address, a mention or a labelled link the cut goes through would lead elsewhere: a link stays only if the
    // complete paragraph offers the same one at the same place in the order.
    val whole = PostContentParser.read(excerpt).runs.mapNotNull { it.link }
    var position = 0
    return RichText(cut.runs.map { run -> if (run.link == null || run.link == whole.getOrNull(position++)) run else run.copy(link = null, mention = null) })
}

/**
 * The top of an article to read, on its own screen (iOS `ArticleDetailView`): the author, the title and the cover. The body
 * ([ArticlePartRow]) and [ArticleEnd] are rows of their own in the screen's list, so that only what is near the screen of a long
 * one is drawn and only its pictures are asked for; together they look like one card ([cardPart]).
 *
 * The author's row is the card's accessibility item, and says what the rest of a card would: the date and time, the tags and the counts.
 * The title, the cover and each block are items of their own after it, so a long text is read, and its headings and links are
 * reached, part by part. The links of a block are its actions.
 */
@Composable
internal fun ArticleTop(post: TimelinePost, article: OpenArticle, now: Long, openProfile: (PostLink.Profile) -> Unit) {
    // A picture of the post that is open in the viewer closes when an edit made the post an article.
    rememberMediaOpener(post, hidesMedia = true)
    val author = PostLink.Profile(post.details.author)
    val openAuthorLabel = stringResource(R.string.post_a11y_open_profile, displayName(post) ?: shortPubky(author.pubky))
    val spokenCover = stringResource(R.string.article_cover)
    val tags = LocalTagging.current?.own?.shown(TagTarget.of(post), post.post.tags) ?: post.post.tags
    val spokenRest = listOf(accessibleDateTime(post.details.indexedAt)) + tags.map { tagPhrase(it) } + countsPhrase(post.post.counts)
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s4),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.postCard(post.id))
            .semantics(mergeDescendants = true) {
                customActions = listOf(CustomAccessibilityAction(openAuthorLabel) { openProfile(author); true })
            }
            .cardPart(isFirst = true)
            .padding(start = Spacing.s6, top = Spacing.s6, end = Spacing.s6),
    ) {
        Box {
            AuthorRow(displayName(post), post.author, pubky = author.pubky, indexedAt = null, now = now, open = { openProfile(author) })
            Box(Modifier.semantics { this[SemanticsProperties.Text] = spokenRest.map(::AnnotatedString) })
        }
        Text(
            article.content.title,
            style = headingStyle(1),
            color = PubkyColors.Foreground,
            modifier = Modifier.testTag(TestTags.ARTICLE_TITLE).semantics(mergeDescendants = true) { heading() },
        )
        if (article.cover != null) {
            ArticlePicture(article.cover, COVER_SHAPE, Modifier.testTag(TestTags.ARTICLE_COVER).picture(spokenCover), localFile(article.coverAddress))
        }
    }
}

/** One block of an open article's body (iOS `MarkdownBlocksView`), as a row of its screen's list. */
@Composable
internal fun ArticlePartRow(part: ArticlePart, isFirst: Boolean, mentionNames: MentionNames?, links: PostLinkHandler) =
    Box(
        Modifier
            .fillMaxWidth()
            .cardPart()
            .padding(start = Spacing.s6, top = if (isFirst) PART_GAP else 0.dp, end = Spacing.s6),
    ) { Block(part, mentionNames, links, Modifier.testTag(TestTags.articleBlock(part.index))) }

/** The same block in the composer's preview, which is no card and whose links do nothing. */
@Composable
internal fun PreviewedPart(part: ArticlePart, mentionNames: MentionNames) = Block(part, mentionNames, INERT_LINKS, Modifier.testTag(TestTags.articleBlock(part.index)))

/**
 * What follows an open article's body in its card: the full date and time, the tags and the counts, as one accessibility item that offers the
 * [pills], the [tagging] and the [menu] as actions.
 */
@Composable
internal fun ArticleEnd(post: TimelinePost, pills: CardPills?, menu: PostMenu?, openProfile: (PostLink.Profile) -> Unit) {
    val tagging = rememberPostTagging(post)
    val actions = pillActions(pills, tagging) + menuAction(menu)
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s4),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.ARTICLE_END)
            .semantics(mergeDescendants = true) { if (actions.isNotEmpty()) customActions = actions }
            .cardPart(isLast = true)
            .padding(start = Spacing.s6, top = PART_GAP, end = Spacing.s6, bottom = Spacing.s6),
    ) {
        Text(accessibleDateTime(post.details.indexedAt), style = LabelStyle, color = PubkyColors.MutedForeground)
        PostTags(post, tagging, openProfile)
        Counts(post.post.counts, pills, menu, tagging = tagging)
    }
}

/**
 * The surface of a card drawn over several rows of a list whose rows stand [Spacing.s3] apart, as an article's blocks do in one card:
 * it reaches over that space towards the rows of the card before and after, both ways, as the other row may be off screen.
 */
private fun Modifier.cardPart(isFirst: Boolean = false, isLast: Boolean = false): Modifier = drawBehind {
    val gap = Spacing.s3.roundToPx().toFloat()
    val top = if (isFirst) 0f else -gap
    val height = size.height - top + if (isLast) 0f else gap
    val corner = CornerRadius(8.dp.toPx())
    val card = RoundRect(
        Rect(Offset(0f, top), Size(size.width, height)),
        topLeft = if (isFirst) corner else CornerRadius.Zero,
        topRight = if (isFirst) corner else CornerRadius.Zero,
        bottomRight = if (isLast) corner else CornerRadius.Zero,
        bottomLeft = if (isLast) corner else CornerRadius.Zero,
    )
    drawPath(Path().apply { addRoundRect(card) }, PubkyColors.Card)
}

@Composable
private fun Block(part: ArticlePart, mentionNames: MentionNames?, links: PostLinkHandler, modifier: Modifier) {
    when (val block = part.block) {
        is ArticleBlock.Heading ->
            BlockText(block.text, mentionNames, links, modifier.padding(top = Spacing.s2), PubkyColors.Foreground, headingStyle(block.level), isHeading = true)
        is ArticleBlock.Paragraph -> BlockText(block.text, mentionNames, links, modifier)
        is ArticleBlock.ListItem -> BlockText(block.text, mentionNames, links, modifier.padding(start = Spacing.s4 * (block.depth - 1))) { text ->
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                Text(
                    text = block.ordinal?.let { stringResource(R.string.article_ordinal, it) } ?: stringResource(R.string.article_bullet),
                    style = BodyStyle,
                    color = PubkyColors.MutedForeground,
                    textAlign = TextAlign.End,
                    modifier = Modifier.defaultMinSize(minWidth = 16.dp),
                )
                text()
            }
        }
        is ArticleBlock.Quote -> BlockText(block.text, mentionNames, links, modifier.quoteBar(), PubkyColors.MutedForeground)
        is ArticleBlock.Code -> Box(modifier.semantics(mergeDescendants = true) {}.previewSurface().horizontalScroll(rememberScrollState())) {
            Text(
                block.text,
                style = CodeStyle,
                color = PubkyColors.SecondaryForeground,
                softWrap = false,
                modifier = Modifier.padding(Spacing.s3),
            )
        }
        is ArticleBlock.Image -> part.picture?.let { url ->
            ArticlePicture(url, PLACEHOLDER_SHAPE, modifier.picture(block.alt.ifBlank { stringResource(R.string.article_image) }))
        }
        ArticleBlock.Rule -> Box(modifier.fillMaxWidth().padding(vertical = Spacing.s2).height(1.dp).background(PubkyColors.Border))
    }
}

/** The text of a block as one accessibility item that offers its links; [around] draws what stands beside it. */
@Composable
private fun BlockText(
    text: RichText,
    mentionNames: MentionNames?,
    links: PostLinkHandler,
    modifier: Modifier,
    color: Color = PubkyColors.SecondaryForeground,
    style: TextStyle = BodyStyle,
    isHeading: Boolean = false,
    around: @Composable (text: @Composable () -> Unit) -> Unit = { it() },
) {
    val actions = if (links === INERT_LINKS) emptyList() else rememberLinkActions(listOf(text), links, mentionNames, reachesAll = true)
    Box(
        modifier.semantics(mergeDescendants = true) {
            if (isHeading) heading()
            if (actions.isNotEmpty()) customActions = actions
        },
    ) { around { PostText(text, mentionNames, links, maxLines = Int.MAX_VALUE, style = style, color = color) } }
}

/** A picture cropped to [shape], from [file] if the device has it; its place stays while it loads and when it fails. */
@Composable
internal fun ArticlePicture(url: String, shape: Float, modifier: Modifier, file: File? = null) =
    ArticlePicture(rememberPicture(url, PICTURE_POINTS, file), shape, modifier)

@Composable
internal fun ArticlePicture(phase: PicturePhase, shape: Float, modifier: Modifier) =
    Picture(phase, ContentScale.Crop, modifier.fillMaxWidth().aspectRatio(shape).clip(CardShape).background(PubkyColors.Secondary))

private fun Modifier.quoteBar(): Modifier = drawBehind {
    val width = 2.dp.toPx()
    drawRect(PubkyColors.Brand, topLeft = Offset(if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - width, 0f), size = Size(width, size.height))
}.padding(start = 2.dp + Spacing.s3)

/** An accessibility item of its own, not a part of the card's. */
internal fun Modifier.picture(name: String): Modifier = semantics(mergeDescendants = true) {
    contentDescription = name
    role = Role.Image
}

/** `text-xl/bold`, for a card's title and a collection's name. */
internal val CardTitleStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 28.sp)

/** iOS `PostTextView.compactFont`: `text-base/medium`. */
internal val BodyStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp)
private val CodeStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp)

/** Tailwind's `3xl` to `lg`, as iOS's `headingFont`. */
internal fun headingStyle(level: Int): TextStyle = when (level) {
    1 -> CardTitleStyle.copy(fontSize = 30.sp, lineHeight = 36.sp)
    2 -> CardTitleStyle.copy(fontSize = 24.sp, lineHeight = 32.sp)
    3 -> CardTitleStyle
    else -> CardTitleStyle.copy(fontSize = 18.sp, lineHeight = 28.sp)
}

/** What stands between the title or the cover and the body, and between that and [ArticleEnd], beyond the list's own space. */
private val PART_GAP = Spacing.s4 - Spacing.s3

internal const val COVER_SHAPE = 16f / 9f
private const val EXCERPT_LINES = 3
private const val EXCERPT_LENGTH = 1_000

/** What iOS decodes a picture of no stated size at. */
internal val PICTURE_POINTS: Dp = 320.dp
