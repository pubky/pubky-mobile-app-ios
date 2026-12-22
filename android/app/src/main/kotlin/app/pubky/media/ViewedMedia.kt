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
 */
class MediaViewerHolder : ViewModel() {
    var shown: ViewedMedia? by mutableStateOf(null)
        private set

    /** Opens the viewer, unless it is open: a second quick tap changes nothing. */
    fun open(media: ViewedMedia) {
        if (shown == null) shown = media
    }

    fun close() {
        shown = null
    }

    /** Closes the viewer if it shows the post [postId], which has just been covered. */
    fun cover(postId: String) {
        if (shown?.postId == postId) shown = null
    }
}

/** The viewer of the screens below; null where there is none, and so no way to open a picture. */
val LocalMediaViewer = staticCompositionLocalOf<MediaViewerHolder?> { null }
