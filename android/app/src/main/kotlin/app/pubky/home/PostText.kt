package app.pubky.home

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.nexus.NexusPostDetails
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import app.pubky.posttext.RichText
import app.pubky.posttext.TextStyleMark
import app.pubky.posttext.WebUrl
import app.pubky.ui.theme.PubkyColors

/**
 * Where tapping a link in post text leads. [actionFor] is the one place that decides which kinds of link can be used: a
 * kind without an action is drawn as the text around it, takes no taps and is not offered to TalkBack. Profiles, tags
 * and posts have no screen yet; the slice that brings one gives its kind an action here.
 */
class PostLinkHandler(private val openWeb: (WebUrl) -> Unit) {
    fun actionFor(link: PostLink): (() -> Unit)? = when (link) {
        is PostLink.External -> ({ openWeb(link.url) })
        is PostLink.Profile, is PostLink.Tag, is PostLink.Post -> null
    }
}

/** The handler for the screen: web links go to the browser. */
@Composable
internal fun rememberPostLinkHandler(): PostLinkHandler {
    val context = LocalContext.current
    return remember(context) { PostLinkHandler { context.openInBrowser(it) } }
}

/** Takes a [WebUrl], so only `http` and `https` addresses ever become an intent. */
private fun Context.openInBrowser(url: WebUrl) {
    val intent = Intent(Intent.ACTION_VIEW, url.address.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.post_link_no_browser, Toast.LENGTH_SHORT).show()
    }
}

/** The text to show for a post; articles and collections, whose content is an envelope, stay raw until their own slice. */
internal fun postText(details: NexusPostDetails, cache: PostTextCache): RichText =
    if (details.kind == "long" || details.kind == "collection") RichText.plain(details.content) else cache.text(details.content)

/** A post's text (iOS `PostTextView`): its looks, the names of the people it mentions once known, and its links. */
@Composable
internal fun PostText(
    text: RichText,
    mentionNames: MentionNames?,
    links: PostLinkHandler,
    maxLines: Int,
    modifier: Modifier = Modifier,
) {
    val named = if (mentionNames == null) text else withNames(text, mentionNames)
    val annotated = remember(named, links) { annotated(named, links) }
    Text(
        text = annotated,
        style = MaterialTheme.typography.bodyLarge,
        color = PubkyColors.Foreground,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun withNames(text: RichText, mentionNames: MentionNames): RichText {
    val mentioned = remember(text) { text.mentionedPubkys }
    if (mentioned.isEmpty()) return text
    LaunchedEffect(mentionNames, mentioned) { mentionNames.request(mentioned) }
    val names by mentionNames.names.collectAsStateWithLifecycle()
    return remember(text, names) { text.withMentionNames(names) }
}

private fun annotated(text: RichText, links: PostLinkHandler): AnnotatedString = buildAnnotatedString {
    for (run in text.runs) {
        val action = run.link?.let(links::actionFor)
        when {
            action != null -> withLink(LinkAnnotation.Clickable(LINK_TAG, LinkStyles) { action() }) { append(run.text) }
            run.marks.isEmpty() -> append(run.text)
            else -> withStyle(spanStyle(run.marks)) { append(run.text) }
        }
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
