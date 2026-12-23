package app.pubky.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.CustomAccessibilityAction
import app.pubky.R
import app.pubky.compose.LocalOwnPosts
import app.pubky.media.LocalMediaViewer
import app.pubky.media.MediaPlayback
import app.pubky.media.MediaViewerHolder
import app.pubky.media.ViewedMedia
import app.pubky.navigation.LocalExternalLinks
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.LocalPictures
import app.pubky.pictures.PictureUrls
import app.pubky.posttext.WebUrl

/**
 * What can be opened and played of the attachments [files] of the post [postId]: its pictures and videos in the full-screen viewer, a
 * file in the browser, and a video or audio file where it is, at an address of the CDN and no other. Made only for a post that is not covered, so nothing hidden
 * can be opened by touch or by an accessibility service.
 */
internal class MediaOpener(
    val postId: String,
    val files: List<NexusFileDetails>,
    private val viewer: MediaViewerHolder?,
    private val urls: PictureUrls?,
    private val newPlayback: (NexusFileDetails) -> MediaPlayback? = { null },
    private val openWeb: (WebUrl) -> Unit,
) {
    private val playbacks = HashMap<String, MediaPlayback?>()

    /** The one playback of the video or audio file [file] in this card, for its place and the card's actions; null when it cannot be played. */
    fun playback(file: NexusFileDetails): MediaPlayback? = playbacks.getOrPut(file.uri) { newPlayback(file) }

    /** Opens the viewer on [file]; null where it cannot be. */
    fun view(file: NexusFileDetails): (() -> Unit)? {
        val holder = viewer ?: return null
        val media = ViewedMedia.of(postId, files, file) ?: return null
        return { holder.open(media) }
    }

    /** Opens [file] in the browser; null when its address is not one of the CDN's. */
    fun download(file: NexusFileDetails): (() -> Unit)? = urls?.download(file)?.let { url -> { openWeb(url) } }

    /** Opens the viewer for a listener: on the first picture, or, of videos alone, only when the card leaves some out ("+N"). */
    fun viewAll(isExpanded: Boolean): (() -> Unit)? {
        val layout = PostMediaLayout(files, isExpanded)
        val first = files.firstOrNull { it.isImage } ?: layout.shown.lastOrNull()?.takeIf { layout.hidden > 0 }
        return first?.let(::view)
    }
}

/**
 * The opener of the attachments [post] shows; null when there are none, as in a post that [hidesMedia], being covered or deleted. A
 * viewer open on the post gets what it shows now, and closes when its picture is gone, or the post from this card.
 */
@Composable
internal fun rememberMediaOpener(post: TimelinePost?, hidesMedia: Boolean): MediaOpener? {
    val viewer = LocalMediaViewer.current
    val pictures = LocalPictures.current
    val external = LocalExternalLinks.current
    val own = LocalOwnPosts.current
    val shown = if (hidesMedia) emptyList() else post?.attachments.orEmpty()
    val before = remember { arrayOfNulls<String>(1) }
    LaunchedEffect(viewer, post?.id, shown) {
        before[0]?.takeIf { it != post?.id }?.let { viewer?.update(it, emptyList()) }
        post?.let { viewer?.update(it.id, shown) }
        before[0] = post?.id
    }
    if (post == null || shown.isEmpty()) return null
    // Made anew when the device's copies go: what plays then is the CDN's.
    val local = shown.map { own?.localFile(it.uri) }
    return remember(post.id, post.attachments, local, viewer, pictures, external) {
        MediaOpener(post.id, post.attachments, viewer, pictures?.urls, { pictures?.players?.playback(it, own?.localFile(it.uri)) }, external::open)
    }
}

/** A file a card offers TalkBack as an action: what to call it, and what opens it. */
internal class FileAction(val name: String, val open: () -> Unit)

/** The most files a card offers TalkBack; they come out of [MAX_LINK_ACTIONS], which its links share with them. */
internal const val MAX_FILE_ACTIONS = 12

/**
 * The files of a card's [openers] (its own and the reposted post's) that can be opened, in order, each by its name. Compose
 * runs the first action with a given label, so files that share a name are numbered.
 */
internal fun fileActions(openers: List<MediaOpener>): List<FileAction> {
    val usable = openers.flatMap { opener ->
        PostMediaLayout(opener.files, showsAll = true).others.mapNotNull { file -> opener.download(file)?.let { file.name to it } }
    }.take(MAX_FILE_ACTIONS)
    return numbered(usable.map { it.first }).zip(usable) { name, (_, open) -> FileAction(name, open) }
}

/** [names], with a number after each that is there more than once. */
internal fun numbered(names: List<String>): List<String> {
    val uses = names.groupingBy { it }.eachCount()
    return names.mapIndexed { index, name -> if (uses.getValue(name) > 1) "$name, ${names.take(index + 1).count { it == name }}" else name }
}

/**
 * The attachments of a card's own post and of the one it reposts as accessibility actions of the card: the pictures and
 * videos of each, opened together, then [files].
 */
@Composable
internal fun rememberMediaActions(
    own: MediaOpener?,
    original: MediaOpener?,
    files: List<FileAction>,
    isExpanded: Boolean,
): List<CustomAccessibilityAction> {
    val resources = LocalResources.current
    return remember(own, original, files, isExpanded, resources) {
        fun viewed(opener: MediaOpener, label: Int, isExpanded: Boolean): CustomAccessibilityAction? {
            val open = opener.viewAll(isExpanded) ?: return null
            val layout = PostMediaLayout(opener.files, showsAll = true)
            val counts = listOf(R.plurals.post_a11y_pictures to layout.pictureCount, R.plurals.post_a11y_videos to layout.videoCount)
                .filter { it.second > 0 }
                .joinToString(", ") { (plural, count) -> resources.getQuantityString(plural, count, count) }
            return CustomAccessibilityAction(resources.getString(label, counts)) { open(); true }
        }
        // Told apart only when both posts have some.
        val ofOwn = own?.let { viewed(it, R.string.post_a11y_open_media, isExpanded) }
        val label = if (ofOwn == null) R.string.post_a11y_open_media else R.string.post_a11y_open_original_media
        val ofOriginal = original?.let { viewed(it, label, isExpanded = false) }
        listOfNotNull(ofOwn, ofOriginal) + files.map { file ->
            CustomAccessibilityAction(resources.getString(R.string.post_a11y_open_file, file.name)) { file.open(); true }
        }
    }
}
