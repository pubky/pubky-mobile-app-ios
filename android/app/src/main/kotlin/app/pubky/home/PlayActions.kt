package app.pubky.home

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.CustomAccessibilityAction
import app.pubky.R
import app.pubky.media.MediaPlayback

/** A video or audio file a card offers TalkBack to play: what to call it, and what plays it. */
internal class Playable(val name: String, val isVideo: Boolean, val playback: MediaPlayback)

/** The most videos and audio files a card offers TalkBack to play. */
internal const val MAX_PLAY_ACTIONS = 6

/** What can be played of the attachments drawn in a card, its [own] and the reposted post's, in order; same names are numbered. */
internal fun playables(own: MediaOpener?, original: MediaOpener?, isExpanded: Boolean): List<Playable> {
    fun of(opener: MediaOpener, showsAll: Boolean) = PostMediaLayout(opener.files, showsAll).run { shown.filter { it.isVideo } + audios }
        .mapNotNull { file -> opener.playback(file)?.let { file to it } }
    val all = (own?.let { of(it, isExpanded) }.orEmpty() + original?.let { of(it, showsAll = false) }.orEmpty()).take(MAX_PLAY_ACTIONS)
    return numbered(all.map { it.first.name }).zip(all) { name, (file, playback) -> Playable(name, file.isVideo, playback) }
}

/**
 * The most actions [playbackActions] makes of these, whatever plays: they come out of [MAX_LINK_ACTIONS], so that what is left for
 * links does not change with a tap on Play.
 */
internal val List<Playable>.mostActions: Int get() = size + if (any { it.isVideo }) 2 else 0

/** Play or Pause for each of [playables], and, for the video that plays or else the first one open, a jump either way. */
@Composable
internal fun playbackActions(playables: List<Playable>): List<CustomAccessibilityAction> {
    val resources = LocalResources.current
    val videos = playables.filter { it.isVideo && it.playback.engine != null }
    val open = videos.firstOrNull { it.playback.isPlaying } ?: videos.firstOrNull()
    return buildList {
        for (each in playables) {
            val label = if (each.playback.isPlaying) R.string.media_pause else if (each.isVideo) R.string.media_play_video else R.string.media_play
            add(CustomAccessibilityAction(resources.getString(label, each.name)) { each.playback.toggle(); true })
        }
        if (open != null) {
            add(CustomAccessibilityAction(resources.getString(R.string.media_a11y_forward, open.name)) { open.playback.seekBy(JUMP_MILLIS); true })
            add(CustomAccessibilityAction(resources.getString(R.string.media_a11y_back, open.name)) { open.playback.seekBy(-JUMP_MILLIS); true })
        }
    }
}

private const val JUMP_MILLIS = 10_000L
