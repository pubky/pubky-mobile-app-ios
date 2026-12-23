package app.pubky.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.compose.LocalOwnPosts
import app.pubky.navigation.LocalExternalLinks
import app.pubky.posttext.InAppLinkResolver
import app.pubky.posttext.PostLink
import app.pubky.posttext.RichText
import app.pubky.posttext.TextStyleMark
import app.pubky.posttext.WebUrl
import app.pubky.ui.theme.PubkyColors

/**
 * Where tapping a link in post text leads. [actionFor] is the one place that decides which kinds of link can be used: a
 * kind without an action is drawn as the text around it, takes no taps and is not offered to TalkBack.
 */
class PostLinkHandler(
    /** Null where no post can be opened. */
    private val openPost: ((PostLink.Post) -> Unit)? = null,
    /** Null where no profile can be opened. */
    private val openProfile: ((PostLink.Profile) -> Unit)? = null,
    /** Null where no tag can be searched for. */
    private val openTag: ((String) -> Unit)? = null,
    private val openWeb: (WebUrl) -> Unit,
) {
    fun actionFor(link: PostLink): (() -> Unit)? = when (link) {
        is PostLink.External -> ({ openWeb(link.url) })
        is PostLink.Post -> openPost?.let { open -> { open(link) } }
        is PostLink.Profile -> openProfile?.let { open -> { open(link) } }
        is PostLink.Tag -> openTag?.let { open -> { open(link.label) } }
    }
}

/** A link of a card that TalkBack is offered as an action: what to call it, where it leads, and what it does. */
internal class LinkAction(val name: String, val link: PostLink, val open: () -> Unit)

/**
 * The most links a card offers TalkBack at a time; on a post's own screen the others follow ([rememberLinkActions]). Compose throws while describing an item with 32 custom actions or more
 * (`AndroidComposeViewAccessibilityDelegateCompat`, ui 1.13.1), and a post of short links can hold hundreds. The files it offers
 * ([MAX_FILE_ACTIONS]) come out of these; the card's own actions, seven at most, come on top: its
 * author, the post it reposts, for each of the two posts what shows it when it is covered, or else opens its pictures, the reply and repost pills and "More".
 * The tag and save pills' actions come out of these too.
 */
internal const val MAX_LINK_ACTIONS = 24

/**
 * The usable links of a card's [texts] (its own and the reposted post's, together), once per address and in order, each
 * named by its host, or by its address when another link shares the host; a post by its author, with its id when another
 * link shares the author; a profile, mentioned or linked, by the name in [mentionNames], else its short pubky, with the pubky when
 * another shares the name. Only the first [limit]. Links to [author], whom the card offers itself, are left out.
 */
internal fun linkActions(
    texts: List<RichText>,
    links: PostLinkHandler,
    mentionNames: Map<String, String> = emptyMap(),
    author: PostLink.Profile? = null,
    limit: Int = MAX_LINK_ACTIONS,
): List<LinkAction> {
    val usable = texts.flatMap { it.runs }.mapNotNull { it.link }.distinct().filter { it != author }
        .mapNotNull { link -> links.actionFor(link)?.let { link to it } }
    val names = usable.map { (link, _) ->
        if (link is PostLink.Profile) mentionNames[link.pubky] ?: shortPubky(link.pubky) else InAppLinkResolver.PRODUCTION.label(link)
    }
    val uses = names.groupingBy { it }.eachCount()
    return usable.take(limit).mapIndexed { index, (link, open) ->
        val name = names[index]
        val shared = uses.getValue(name) > 1
        val distinct = when {
            shared && link is PostLink.External -> link.url.address
            shared && link is PostLink.Post -> "$name, ${link.id}"
            shared && link is PostLink.Profile -> "$name, ${shortPubky(link.pubky)}"
            else -> name
        }
        LinkAction(distinct, link, open)
    }
}

/** Opens Search with a tag, by its label (iOS `PostLinkHandler`'s `.tag`); null where there is no Search. */
val LocalOpenTag = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** The handler for the screen: web links go through [LocalExternalLinks], tags to [LocalOpenTag], posts to [openPost], mentions and profile links to [openProfile]. */
@Composable
internal fun rememberPostLinkHandler(
    openPost: ((PostLink.Post) -> Unit)?,
    openProfile: ((PostLink.Profile) -> Unit)?,
): PostLinkHandler {
    val external = LocalExternalLinks.current
    val openTag = LocalOpenTag.current
    return remember(external, openPost, openProfile, openTag) { PostLinkHandler(openPost, openProfile, openTag, external::open) }
}

/**
 * [all] of the links, [limit] at a time: of more than that, page [page] holds one fewer, which leaves room for the action
 * that turns to the next page, the first after the last.
 */
internal fun <T> linkPage(all: List<T>, limit: Int, page: Int): List<T> =
    if (all.size <= limit) all else all.chunked(limit - 1).let { it[page % it.size] }

/**
 * The links of [texts] as accessibility actions of the item that holds them ([linkActions]). With [reachesAll], as on a post's
 * own screen, a last action "More links" puts the next ones in their place when there are more than [limit]; the number of
 * actions Compose allows stays the same. Without, the links after the first [limit] are not offered.
 */
@Composable
internal fun rememberLinkActions(
    texts: List<RichText>,
    links: PostLinkHandler,
    mentionNames: MentionNames?,
    author: PostLink.Profile? = null,
    limit: Int = MAX_LINK_ACTIONS,
    reachesAll: Boolean = false,
): List<CustomAccessibilityAction> {
    val resources = LocalResources.current
    val names = mentionNames?.let { shownNames(it) }.orEmpty()
    var page by remember(texts, limit) { mutableIntStateOf(0) }
    return remember(texts, links, resources, names, author, limit, reachesAll, page) {
        val all = linkActions(texts, links, names, author, limit = if (reachesAll) Int.MAX_VALUE else limit)
        val shown = linkPage(all, limit, page).map { action ->
            val label = if (action.link is PostLink.Profile) R.string.post_a11y_open_profile else R.string.post_a11y_open_link
            CustomAccessibilityAction(resources.getString(label, action.name)) {
                action.open()
                true
            }
        }
        if (all.size <= limit) shown else shown + CustomAccessibilityAction(resources.getString(R.string.post_a11y_more_links)) { page += 1; true }
    }
}

/**
 * A post's text (iOS `PostTextView`): its looks, the names of the people it mentions once known, and its links.
 *
 * To accessibility services it is the words alone: the card offers its links as actions ([linkActions]), and a link left
 * in the text would be offered a second time. A link, or the part of one, cut off by [maxLines] takes no taps: Compose
 * counts everything after the ellipsis as part of the last line, so it is left out here. A link takes the taps on its own
 * words only ([LinksTakeTheirOwnTaps]).
 */
@Composable
internal fun PostText(
    text: RichText,
    mentionNames: MentionNames?,
    links: PostLinkHandler,
    maxLines: Int,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = PubkyColors.Foreground,
) {
    val named = if (mentionNames == null) text else withNames(text, mentionNames)
    // Known once the text is laid out; dropping the links after it changes no line.
    var shownEnd by remember { mutableIntStateOf(Int.MAX_VALUE) }
    val annotated = remember(named, links, shownEnd) { annotated(named, links, shownEnd) }
    val words = remember(named) { AnnotatedString(named.text) }
    LinksTakeTheirOwnTaps {
        Text(
            text = annotated,
            style = style,
            color = color,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { shownEnd = it.getLineEnd(it.lineCount - 1, visibleEnd = true) },
            modifier = modifier.semantics { this.text = words },
        )
    }
}

/**
 * Compose lays a clickable node over each link and, as for any control smaller than 48 dp, gives it the taps near it too:
 * on the words of the lines above and below. No minimum target for [text] leaves those taps to the card. It is what
 * Compose does itself behind `ComposeFoundationFlags.isLinkMinimumTouchTargetSizeZeroEnabled`, off in foundation 1.13.1;
 * this can go once that is the default.
 */
@Composable
private fun LinksTakeTheirOwnTaps(text: @Composable () -> Unit) {
    val configuration = LocalViewConfiguration.current
    val withoutMinimum = remember(configuration) {
        object : ViewConfiguration by configuration {
            override val minimumTouchTargetSize: DpSize get() = DpSize.Zero
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides withoutMinimum, content = text)
}

@Composable
private fun withNames(text: RichText, mentionNames: MentionNames): RichText {
    val mentioned = remember(text) { text.mentionedPubkys }
    if (mentioned.isEmpty()) return text
    LaunchedEffect(mentionNames, mentioned) { mentionNames.request(mentioned) }
    val names = shownNames(mentionNames)
    return remember(text, names) { text.withMentionNames(names) }
}

/** The names known by now, the viewer's own as they last saved it. */
@Composable
private fun shownNames(mentionNames: MentionNames): Map<String, String> {
    val names by mentionNames.names.collectAsStateWithLifecycle()
    return LocalOwnPosts.current?.profile?.shown(names) ?: names
}

/** [text] to draw, its usable links ending at [shownEnd]. */
private fun annotated(text: RichText, links: PostLinkHandler, shownEnd: Int): AnnotatedString = buildAnnotatedString {
    for (run in text.runs) {
        val start = length
        append(run.text)
        val action = run.link?.let(links::actionFor)
        val end = minOf(length, shownEnd)
        if (action != null && start < end) addLink(LinkAnnotation.Clickable(LINK_TAG, LinkStyles) { action() }, start, end)
        if (run.marks.isNotEmpty()) addStyle(spanStyle(run.marks), start, length)
    }
}

private fun spanStyle(marks: Set<TextStyleMark>) = SpanStyle(
    color = if (TextStyleMark.NOTE in marks) PubkyColors.MutedForeground else Color.Unspecified,
    fontWeight = if (TextStyleMark.BOLD in marks) FontWeight.Bold else null,
    fontStyle = if (TextStyleMark.ITALIC in marks) FontStyle.Italic else null,
    fontFamily = if (TextStyleMark.CODE in marks) FontFamily.Monospace else null,
    textDecoration = if (TextStyleMark.STRIKETHROUGH in marks) TextDecoration.LineThrough else null,
)

private const val LINK_TAG = "post-link"

/** iOS's tint; underlined while a keyboard has it focused. */
private val LinkStyles = TextLinkStyles(
    style = SpanStyle(color = PubkyColors.Brand),
    focusedStyle = SpanStyle(textDecoration = TextDecoration.Underline),
)
