package app.pubky.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import app.pubky.home.isVideo
import app.pubky.nexus.NexusFileDetails

/** What the full-screen viewer holds: every picture and video of the post [postId], and which of them it opens on. */
class ViewedMedia private constructor(val postId: String, val files: List<NexusFileDetails>, val start: Int) {
    companion object {
        /** The viewer of the post [postId] with the attachments [all], open on [file]; null when that is neither a picture nor a video of it. */
        fun of(postId: String, all: List<NexusFileDetails>, file: NexusFileDetails): ViewedMedia? {
            val visual = all.filter { it.isImage || it.isVideo }
            val start = visual.indexOfFirst { it.uri == file.uri }
            return if (start < 0) null else ViewedMedia(postId, visual, start)
        }
    }
}

/**
 * The one viewer of the app and what it shows; null while it is closed. Above the lists and not in a card, as iOS has it,
 * because a rotation can leave the card outside the window, and the viewer with it. A `ViewModel` of the activity, so it
 * survives that and nothing is saved: after process death, when a moderated post the reader had shown is covered again,
 * the viewer is closed.
 *
 * It follows its post through the card that shows it ([update]): a refresh that changes what the post has attached changes the
 * viewer. Only a card that is composed does so. One that is not, scrolled or rotated out of the window or of a post gone from
 * the list, leaves the viewer as it is until it is composed again.
 */
class MediaViewerHolder : ViewModel() {
    var shown: ViewedMedia? by mutableStateOf(null)
        private set

    /** The file on screen; not state, as only [update] asks. */
    private var current: NexusFileDetails? = null

    /** Opens the viewer, unless it is open: a second quick tap changes nothing. */
    fun open(media: ViewedMedia) {
        if (shown != null) return
        shown = media
        current = media.files[media.start]
    }

    fun close() {
        shown = null
    }

    /** The viewer shows the page of [file] now. */
    fun turnedTo(file: NexusFileDetails) {
        current = file
    }

    /**
     * What the post [postId] has to view is [files] now; nothing when it is covered or deleted. The viewer, if it is that
     * post's, goes on with them on the file it shows, and closes when that is no longer among them.
     */
    fun update(postId: String, files: List<NexusFileDetails>) {
        val open = shown?.takeIf { it.postId == postId } ?: return
        val now = current?.let { ViewedMedia.of(postId, files, it) }
        if (now?.files == open.files) return
        shown = now
        current = now?.run { this.files[start] }
    }
}

/** The viewer of the screens below; null where there is none, and so no way to open a picture. */
val LocalMediaViewer = staticCompositionLocalOf<MediaViewerHolder?> { null }
