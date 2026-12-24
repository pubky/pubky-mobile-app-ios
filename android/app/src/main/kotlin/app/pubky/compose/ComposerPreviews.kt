package app.pubky.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.home.AttachmentCount
import app.pubky.home.COLLECTION
import app.pubky.home.CaptionStyle
import app.pubky.home.CardShape
import app.pubky.home.FileRow
import app.pubky.home.INERT_LINKS
import app.pubky.home.LabelStyle
import app.pubky.home.MentionNames
import app.pubky.home.NameStyle
import app.pubky.home.Picture
import app.pubky.home.PostMedia
import app.pubky.home.PostText
import app.pubky.home.RepostedPost
import app.pubky.home.ShownBody
import app.pubky.home.bodyOf
import app.pubky.home.displayName
import app.pubky.home.isAudio
import app.pubky.home.isVideo
import app.pubky.home.localFile
import app.pubky.home.mediaPhrase
import app.pubky.home.shortPubky
import app.pubky.home.sizeLabel
import app.pubky.linkpreview.LinkPreviewCard
import app.pubky.linkpreview.previewedLink
import app.pubky.moderation.LocalProtections
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.LocalPictures
import app.pubky.posttext.PostTextCache
import app.pubky.ui.Avatar
import app.pubky.ui.TestTags
import app.pubky.ui.rememberPicture
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.util.Locale

/**
 * [content] to look at only: a tap on it goes to what it lies on, a keyboard's focus passes it by, and an accessibility service finds
 * one item that says [spoken]. So nothing in it opens behind the composer, or shows there what is covered.
 */
@Composable
internal fun ReadOnly(spoken: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier
            .clearAndSetSemantics { contentDescription = spoken }
            .focusProperties { onEnter = { cancelFocusChange() } }
            .focusGroup(),
    ) {
        content()
        // Over the content: what lies beside it in one box does not get what this is given, the parent does.
        Box(Modifier.matchParentSize().pointerInput(Unit) {})
    }
}

/**
 * The post a reply answers, above the reply (iOS `ComposerParentPreview`): short, so that the text keeps its room, and joined to the
 * viewer's avatar by a line. What is moderated and was not shown yet is covered as in a card: neither its text nor a request for its pictures.
 */
@Composable
internal fun ComposerParent(answered: TimelinePost, mentionNames: MentionNames) {
    val parent = withOwnFiles(answered)
    val blurred = LocalProtections.current.isBlurred(parent.id, parent.post.tags)
    val body = remember(parent) { bodyOf(parent.details, PostTextCache.shared) }
    val name = displayName(parent) ?: stringResource(R.string.post_unnamed)
    val spoken = spokenPost(parent, body, blurred)
    ReadOnly(if (parent.isTombstone) spoken else stringResource(R.string.composer_a11y_replying, name, spoken), Modifier.testTag(TestTags.COMPOSER_PARENT)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Spacing.s3)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.s1)) {
                Avatar(name = displayName(parent), size = AVATAR, user = parent.author)
                Box(Modifier.width(2.dp).weight(1f).padding(bottom = Spacing.s1).background(PubkyColors.Border, CardShape))
            }
            Column(Modifier.weight(1f).padding(bottom = Spacing.s4), verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                if (parent.isTombstone) {
                    Box(Modifier.heightIn(min = AVATAR), contentAlignment = Alignment.CenterStart) { Note(stringResource(R.string.post_deleted)) }
                } else {
                    ParentAuthor(name, parent.details.author)
                    if (blurred) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                            Icon(painterResource(R.drawable.ic_eye_off), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
                            Note(moderated(parent))
                        }
                    } else {
                        ParentBody(parent, body, mentionNames)
                    }
                }
            }
        }
    }
}

@Composable
private fun ParentAuthor(name: String, pubky: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier.heightIn(min = AVATAR),
    ) {
        Text(name, style = NameStyle, color = PubkyColors.Foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Text(shortPubky(pubky).uppercase(Locale.ROOT), style = LabelStyle, color = PubkyColors.MutedForeground, maxLines = 1)
    }
}

@Composable
private fun ParentBody(parent: TimelinePost, body: ShownBody?, mentionNames: MentionNames) {
    @Composable
    fun words(text: String, maxLines: Int = LINES) =
        Text(text, style = TextFieldStyle, color = PubkyColors.SecondaryForeground, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    when (body) {
        is ShownBody.Words -> PostText(body.text, mentionNames, INERT_LINKS, maxLines = LINES, style = TextFieldStyle)
        is ShownBody.Article -> {
            Text(body.article.title, style = NameStyle, color = PubkyColors.Foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
            body.text?.let { PostText(it, mentionNames, INERT_LINKS, maxLines = 2, style = TextFieldStyle, color = PubkyColors.SecondaryForeground) }
        }
        is ShownBody.Collection -> words(body.collection.name)
        null -> if (parent.post.relationships.reposted != null) words(stringResource(R.string.composer_parent_repost))
    }
    // An article and a collection name their own pictures.
    if (body is ShownBody.Article || body is ShownBody.Collection) return
    val (visuals, files) = remember(parent) { parent.attachments.partition { it.isImage || it.isVideo } }
    if (visuals.isNotEmpty()) Thumbnails(visuals)
    for (file in files.take(MAX_FILES)) {
        FileRow(
            file,
            if (file.isAudio) R.drawable.ic_music else R.drawable.ic_file,
            iconSize = 16.dp,
            nameColour = PubkyColors.SecondaryForeground,
            size = sizeLabel(file.size),
            open = null,
        )
    }
    val listed = parent.details.attachments.orEmpty().size
    if (parent.attachments.isEmpty() && listed > 0) AttachmentCount(listed)
    previewedLink(parent, LocalProtections.current)?.let { LinkPreviewCard(it, INERT_LINKS, isCompact = true) }
}

/** The parent's pictures and videos as small squares, four at most; how many more there are is on the last. */
@Composable
private fun Thumbnails(files: List<NexusFileDetails>) {
    val shown = files.take(MAX_THUMBNAILS)
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        shown.forEachIndexed { index, file ->
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .widthIn(max = THUMBNAIL)
                    .aspectRatio(1f)
                    .clip(CardShape)
                    .background(PubkyColors.Secondary),
            ) {
                if (file.isVideo) {
                    Icon(
                        painterResource(R.drawable.ic_play),
                        contentDescription = null,
                        tint = PubkyColors.Foreground,
                        modifier = Modifier.testTag(TestTags.COMPOSER_PARENT_VIDEO).size(24.dp),
                    )
                } else {
                    Picture(rememberPicture(LocalPictures.current?.urls?.attachment(file), THUMBNAIL, localFile(file)), ContentScale.Crop, Modifier.fillMaxSize())
                }
                val hidden = files.size - shown.size
                if (hidden > 0 && index == shown.lastIndex) {
                    Box(Modifier.fillMaxSize().background(PubkyColors.Background.copy(alpha = 0.7f)), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.post_media_more, hidden), style = NameStyle, color = PubkyColors.Foreground)
                    }
                }
            }
        }
        Spacer(Modifier)
    }
}

/** The post a repost has under its text: its card. */
@Composable
internal fun ComposerOriginal(reposted: TimelinePost, mentionNames: MentionNames, modifier: Modifier) {
    val original = withOwnFiles(reposted)
    val blurred = LocalProtections.current.isBlurred(original.id, original.post.tags)
    val body = remember(original) { bodyOf(original.details, PostTextCache.shared) }
    val spoken = spokenPost(original, body, blurred)
    val name = displayName(original) ?: shortPubky(original.details.author)
    ReadOnly(
        if (original.isTombstone) spoken else stringResource(R.string.composer_a11y_reposting, name, spoken),
        modifier.testTag(TestTags.COMPOSER_REPOST_PREVIEW),
    ) { RepostedPost(original, mentionNames) }
}

/** [post] with the files its card shows: those the viewer published a moment ago, else Nexus's. */
@Composable
internal fun withOwnFiles(post: TimelinePost): TimelinePost {
    val files = LocalOwnPosts.current?.attachments(post) ?: return post
    return if (files === post.attachments) post else post.copy(attachments = files)
}

/** The files of the post that is edited, which stay as they are. */
@Composable
internal fun EditedFiles(post: TimelinePost, modifier: Modifier) {
    val files = withOwnFiles(post).attachments
    if (files.isEmpty()) return
    val names = files.joinToString(", ") { it.name }
    ReadOnly(stringResource(R.string.composer_a11y_attached, names), modifier.testTag(TestTags.COMPOSER_EDIT_ATTACHMENTS)) {
        PostMedia(files, showsAll = true)
    }
}

/** What a listener hears of [post], as much as is shown of it (iOS `ComposerParentContent.spokenSummary`). */
@Composable
private fun spokenPost(post: TimelinePost, body: ShownBody?, isBlurred: Boolean): String {
    if (post.isTombstone) return stringResource(R.string.post_deleted)
    if (isBlurred) return moderated(post)
    val listed = post.details.attachments.orEmpty().size
    return buildList {
        when (body) {
            is ShownBody.Words -> add(body.text.text)
            is ShownBody.Article -> {
                add(stringResource(R.string.composer_a11y_article, body.article.title))
                body.text?.let { add(it.text) }
            }
            is ShownBody.Collection -> add(stringResource(R.string.composer_a11y_collection, body.collection.name))
            null -> if (post.post.relationships.reposted != null) add(stringResource(R.string.composer_parent_repost))
        }
        if (body is ShownBody.Article || body is ShownBody.Collection) return@buildList
        if (post.attachments.isNotEmpty()) add(mediaPhrase(post.attachments)) else if (listed > 0) add(pluralStringResource(R.plurals.post_attachments, listed, listed))
        previewedLink(post, LocalProtections.current)?.let { add(stringResource(R.string.link_preview_a11y_link, it.label)) }
    }.joinToString(". ")
}

@Composable
private fun moderated(post: TimelinePost): String =
    stringResource(if (post.details.kind == COLLECTION) R.string.post_collection_moderated else R.string.post_moderated)

@Composable
private fun Note(text: String) = Text(text, style = CaptionStyle, color = PubkyColors.MutedForeground)

/** iOS's sizes: lines of the parent's text, thumbnails and files, and a thumbnail's side. */
private const val LINES = 3
private const val MAX_THUMBNAILS = 4
private const val MAX_FILES = 2
private val THUMBNAIL = 72.dp
