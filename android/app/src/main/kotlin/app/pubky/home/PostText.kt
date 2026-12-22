package app.pubky.home

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.nexus.NexusPostDetails
import app.pubky.posttext.InAppLinkResolver
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import app.pubky.posttext.RichText
import app.pubky.posttext.TextStyleMark
import app.pubky.posttext.WebUrl
import app.pubky.ui.theme.PubkyColors

/**
 * Where tapping a link in post text leads. [actionFor] is the one place that decides which kinds of link can be used: a
 * kind without an action is drawn as the text around it, takes no taps and is not offered to TalkBack. Tags have no
 * screen yet; the slice that brings it gives them an action here.
 */
class PostLinkHandler(
    /** Null where no post can be opened. */
    private val openPost: ((PostLink.Post) -> Unit)? = null,
    /** Null where no profile can be opened. */
    private val openProfile: ((PostLink.Profile) -> Unit)? = null,
    private val openWeb: (WebUrl) -> Unit,
) {
    fun actionFor(link: PostLink): (() -> Unit)? = when (link) {
        is PostLink.External -> ({ openWeb(link.url) })
        is PostLink.Post -> openPost?.let { open -> { open(link) } }
        is PostLink.Profile -> openProfile?.let { open -> { open(link) } }
        is PostLink.Tag -> null
    }
}

/** A link of a card that TalkBack is offered as an action: what to call it, where it leads, and what it does. */
internal class LinkAction(val name: String, val link: PostLink, val open: () -> Unit)

/**
 * The most links a card offers TalkBack. Compose throws while describing an item with 32 custom actions or more
 * (`AndroidComposeViewAccessibilityDelegateCompat`, ui 1.13.1), and a post of short links can hold hundreds. The files it offers
 * ([MAX_FILE_ACTIONS]) come out of these; the card's own actions, four at most, come on top: its
 * author, the post it reposts, and for each of the two posts what shows it when it is covered, or else opens its pictures.
 */
internal const val MAX_LINK_ACTIONS = 24

/**
 * The usable links of a card's [texts] (its own and the reposted post's, together), once per address and in order, each
 * named by its host, or by its address when another link shares the host; a post by its author, with its id when another
 * link shares the author; a profile, mentioned or linked, by the name in [mentionNames], else its short pubky, with the pubky when
 * another shares the name. Only the first [limit]: the links after them can be tapped but are not offered to
 * TalkBack. Links to [author], whom the card offers itself, are left out.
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

/** The handler for the screen: web links go to the browser, posts to [openPost], mentions and profile links to [openProfile]. */
@Composable
internal fun rememberPostLinkHandler(
    openPost: ((PostLink.Post) -> Unit)?,
    openProfile: ((PostLink.Profile) -> Unit)?,
): PostLinkHandler {
    val context = LocalContext.current
    return remember(context, openPost, openProfile) { PostLinkHandler(openPost, openProfile) { context.openInBrowser(it) } }
}

/** The links of [texts] as accessibility actions of the item that holds them ([linkActions]). */
@Composable
internal fun rememberLinkActions(
    texts: List<RichText>,
    links: PostLinkHandler,
    mentionNames: MentionNames?,
    author: PostLink.Profile? = null,
    limit: Int = MAX_LINK_ACTIONS,
): List<CustomAccessibilityAction> {
    val resources = LocalResources.current
    val names = mentionNames?.names?.collectAsStateWithLifecycle()?.value.orEmpty()
    return remember(texts, links, resources, names, author, limit) {
        linkActions(texts, links, names, author, limit).map { action ->
            val label = if (action.link is PostLink.Profile) R.string.post_a11y_open_profile else R.string.post_a11y_open_link
            CustomAccessibilityAction(resources.getString(label, action.name)) {
                action.open()
                true
            }
        }
    }
}

/**
 * Takes a [WebUrl], so only `http` and `https` addresses ever become an intent. The browser gets a task of its own: inside
 * the app's, it would be closed when the reader comes back from the launcher once the activity is `singleTask`.
 */
internal fun Context.openInBrowser(url: WebUrl) {
    val intent = Intent(Intent.ACTION_VIEW, url.address.toUri())
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.post_link_no_browser, Toast.LENGTH_SHORT).show()
    }
}

/** The text to show for a post; articles and collections, whose content is an envelope, stay raw until their own slice. */
internal fun postText(details: NexusPostDetails, cache: PostTextCache): RichText =
    if (details.kind == "long" || details.kind == "collection") RichText.plain(details.content) else cache.text(details.content)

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
) {
    val named = if (mentionNames == null) text else withNames(text, mentionNames)
    // Known once the text is laid out; dropping the links after it changes no line.
    var shownEnd by remember { mutableIntStateOf(Int.MAX_VALUE) }
    val annotated = remember(named, links, shownEnd) { annotated(named, links, shownEnd) }
    val words = remember(named) { AnnotatedString(named.text) }
    LinksTakeTheirOwnTaps {
        Text(
            text = annotated,
            style = MaterialTheme.typography.bodyLarge,
            color = PubkyColors.Foreground,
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
    val names by mentionNames.names.collectAsStateWithLifecycle()
    return remember(text, names) { text.withMentionNames(names) }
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
