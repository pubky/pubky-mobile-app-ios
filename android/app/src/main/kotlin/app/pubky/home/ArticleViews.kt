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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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
import app.pubky.pictures.LocalPictures
import app.pubky.posttext.ArticleBlock
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.PostContentParser
import app.pubky.posttext.PostTextCache
import app.pubky.posttext.RichText
import app.pubky.ui.TestTags
import app.pubky.ui.rememberPicture
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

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
    val cover = articleCover(article, details, files, isFull = false)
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
        if (cover != null) ArticlePicture(cover, COVER_SHAPE, Modifier.testTag(TestTags.ARTICLE_COVER).spokenText(spokenCover))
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
 * The article to read, on its own screen (iOS `ArticleDetailView`, `MarkdownBlocksView`): the title, the cover, the body.
 *
 * Each part is an accessibility item of its own beside the card's, so a long text is read, and its headings and links are
 * reached, part by part. The links of a part are its actions.
 */
@Composable
internal fun ArticleDetail(
    article: ArticleContent,
    details: NexusPostDetails,
    files: List<NexusFileDetails>,
    mentionNames: MentionNames?,
    links: PostLinkHandler,
    cache: PostTextCache,
) {
    val cover = articleCover(article, details, files, isFull = true)
    val spokenCover = stringResource(R.string.article_cover)
    val blocks = remember(article, cache) { cache.blocks(article.body) }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4), modifier = Modifier.fillMaxWidth()) {
        Text(
            article.title,
            style = headingStyle(1),
            color = PubkyColors.Foreground,
            modifier = Modifier.testTag(TestTags.ARTICLE_TITLE).semantics(mergeDescendants = true) { heading() },
        )
        if (cover != null) ArticlePicture(cover, COVER_SHAPE, Modifier.testTag(TestTags.ARTICLE_COVER).picture(spokenCover))
        if (blocks.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3), modifier = Modifier.fillMaxWidth().testTag(TestTags.ARTICLE_BODY)) {
                blocks.forEachIndexed { index, block ->
                    Block(block, details, files, mentionNames, links, Modifier.testTag(TestTags.articleBlock(index)))
                }
            }
        }
    }
}

@Composable
private fun Block(
    block: ArticleBlock,
    details: NexusPostDetails,
    files: List<NexusFileDetails>,
    mentionNames: MentionNames?,
    links: PostLinkHandler,
    modifier: Modifier,
) {
    when (block) {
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
        is ArticleBlock.Image -> {
            val urls = LocalPictures.current?.urls
            val url = remember(block, details, files, urls) { urls?.let { PostCovers(it).inBody(block.address, details, files) } }
            val spoken = block.alt.ifBlank { stringResource(R.string.article_image) }
            if (url != null) ArticlePicture(url, PLACEHOLDER_SHAPE, modifier.picture(spoken))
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
    val actions = rememberLinkActions(listOf(text), links, mentionNames, reachesAll = true)
    Box(
        modifier.semantics(mergeDescendants = true) {
            if (isHeading) heading()
            if (actions.isNotEmpty()) customActions = actions
        },
    ) { around { PostText(text, mentionNames, links, maxLines = Int.MAX_VALUE, style = style, color = color) } }
}

@Composable
private fun articleCover(article: ArticleContent, details: NexusPostDetails, files: List<NexusFileDetails>, isFull: Boolean): String? {
    val urls = LocalPictures.current?.urls ?: return null
    return remember(article, details, files, isFull, urls) { PostCovers(urls).article(article, details, files, isFull) }
}

/** A picture cropped to [shape]; its place stays while it loads and when it fails. */
@Composable
private fun ArticlePicture(url: String, shape: Float, modifier: Modifier) =
    Picture(rememberPicture(url, PICTURE_POINTS), ContentScale.Crop, modifier.fillMaxWidth().aspectRatio(shape).clip(CardShape).background(PubkyColors.Secondary))

private fun Modifier.quoteBar(): Modifier = drawBehind {
    val width = 2.dp.toPx()
    drawRect(PubkyColors.Brand, topLeft = Offset(if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - width, 0f), size = Size(width, size.height))
}.padding(start = 2.dp + Spacing.s3)

/** An accessibility item of its own, not a part of the card's. */
private fun Modifier.picture(name: String): Modifier = semantics(mergeDescendants = true) {
    contentDescription = name
    role = Role.Image
}

/** `text-xl/bold`, for a card's title and a collection's name. */
internal val CardTitleStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 28.sp)

/** iOS `PostTextView.compactFont`: `text-base/medium`. */
internal val BodyStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp)
private val CodeStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp)

/** Tailwind's `3xl` to `lg`, as iOS's `headingFont`. */
private fun headingStyle(level: Int): TextStyle = when (level) {
    1 -> CardTitleStyle.copy(fontSize = 30.sp, lineHeight = 36.sp)
    2 -> CardTitleStyle.copy(fontSize = 24.sp, lineHeight = 32.sp)
    3 -> CardTitleStyle
    else -> CardTitleStyle.copy(fontSize = 18.sp, lineHeight = 28.sp)
}

private const val COVER_SHAPE = 16f / 9f
private const val EXCERPT_LINES = 3
private const val EXCERPT_LENGTH = 1_000

/** What iOS decodes a picture of no stated size at. */
internal val PICTURE_POINTS: Dp = 320.dp
