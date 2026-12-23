package app.pubky.home

import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.compose.LocalOwnPosts
import app.pubky.media.AudioAttachment
import app.pubky.media.MediaPlayback
import app.pubky.media.VideoAttachment
import app.pubky.nexus.NexusFileDetails
import app.pubky.pictures.LocalPictures
import app.pubky.ui.PicturePhase
import app.pubky.ui.TestTags
import app.pubky.ui.rememberPicture
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.io.File

/**
 * A post's attachments ([PostMediaLayout]), after iOS's `MediaAttachmentsView`: a single picture whole at its own shape, at
 * most [SINGLE_MAX_HEIGHT] tall; several pictures and videos in two columns of [TILE_HEIGHT] tiles cropped to fill; then
 * a row for each audio and other file. While a picture loads, and when it fails, its place stays.
 *
 * With [opener] a tap on a picture opens the full-screen viewer on it, one on the "+N" does on the last tile, also when that
 * is a video, and one on a file opens it in the browser, which its download arrow says. It also makes a
 * video and an audio file play where they are; without it, or off the CDN, they only say what they are. A tap beside their buttons goes to whatever the
 * media is drawn on. To an accessibility
 * service the whole is one phrase, in the place it is drawn: how many of each there are and their names. The card offers
 * what can be opened as its actions ([rememberMediaActions]).
 */
@Composable
internal fun PostMedia(files: List<NexusFileDetails>, opener: MediaOpener? = null, showsAll: Boolean = false) {
    val layout = remember(files, showsAll) { PostMediaLayout(files, showsAll) }
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier.fillMaxWidth().testTag(TestTags.POST_MEDIA).spokenText(spoken(layout, opener)),
    ) {
        val single = layout.single
        when {
            single == null -> if (layout.shown.isNotEmpty()) MediaGrid(layout, opener)
            single.isImage -> SinglePicture(single, opener?.view(single))
            else -> Tile(single, hidden = 0, open = null, opener?.playback(single), Modifier.fillMaxWidth().aspectRatio(PLACEHOLDER_SHAPE))
        }
        for (file in layout.audios) {
            val playback = opener?.playback(file)
            if (playback != null) {
                AudioAttachment(file, playback, Modifier.testTag(TestTags.media(file.uri)))
                continue
            }
            FileRow(file, R.drawable.ic_music, iconSize = 16.dp, nameColour = PubkyColors.SecondaryForeground, size = null, open = null)
        }
        for (file in layout.others) {
            FileRow(file, R.drawable.ic_file, iconSize = 20.dp, nameColour = PubkyColors.Foreground, size = sizeLabel(file.size), open = opener?.download(file))
        }
    }
}

@Composable
private fun MediaGrid(layout: PostMediaLayout, opener: MediaOpener?) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        layout.rows.forEachIndexed { index, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s3)) {
                for (file in row) {
                    val last = index == layout.rows.lastIndex && file === row.last()
                    Tile(file, hidden = if (last) layout.hidden else 0, open = opener?.view(file), opener?.playback(file).takeIf { file.isVideo }, Modifier.weight(1f).height(TILE_HEIGHT))
                }
            }
        }
    }
}

/**
 * One picture, whole. Its place is held at the shape it had when it was last seen, or else at 16:10; it takes its own shape
 * when it loads, as on iOS, since Nexus does not say what that is.
 */
@Composable
private fun SinglePicture(file: NexusFileDetails, open: (() -> Unit)?) {
    val pictures = LocalPictures.current
    val url = pictures?.urls?.attachment(file)
    val phase = rememberPicture(url, SINGLE_MAX_HEIGHT, localFile(file))
    val shape = when (phase) {
        is PicturePhase.Loaded -> phase.image.width.toFloat() / phase.image.height
        else -> url?.let { pictures.shape(it) } ?: PLACEHOLDER_SHAPE
    }
    val place = Modifier
        .testTag(TestTags.media(file.uri))
        .layout { measurable, constraints ->
            val maxHeight = SINGLE_MAX_HEIGHT.roundToPx()
            val size = singlePictureSize(if (constraints.hasBoundedWidth) constraints.maxWidth else maxHeight, maxHeight, shape)
            val placeable = measurable.measure(Constraints.fixed(size.width, size.height))
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }
        .clip(CardShape)
        .opens(open)
    // A picture with transparent parts shows the card through them, as on iOS; only the placeholder has a fill.
    Picture(phase, ContentScale.Fit, if (phase is PicturePhase.Loaded) place else place.background(PubkyColors.Secondary))
}

/** The device's copy of [file], which the viewer published a moment ago; null when the CDN's is to be shown. */
@Composable
internal fun localFile(file: NexusFileDetails): File? = localFile(file.uri)

/** The same for the file at [address]. */
@Composable
internal fun localFile(address: String?): File? = address?.let { LocalOwnPosts.current?.localFile(it) }

@Composable
private fun Tile(file: NexusFileDetails, hidden: Int, open: (() -> Unit)?, playback: MediaPlayback?, modifier: Modifier) {
    // A video plays where it is: only its "+N" leads to the viewer.
    val place = modifier.testTag(TestTags.media(file.uri)).clip(CardShape).background(PubkyColors.Secondary)
    Box(if (file.isVideo) place else place.opens(open)) {
        if (playback != null) {
            VideoAttachment(file, playback, Modifier.fillMaxSize(), controlsInset = PaddingValues(bottom = if (hidden > 0) 64.dp else 0.dp))
        } else if (file.isVideo) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.s2, Alignment.CenterVertically),
                modifier = Modifier.fillMaxSize().padding(Spacing.s3),
            ) {
                Glyph(R.drawable.ic_video, 24.dp)
                FileName(file, PubkyColors.SecondaryForeground)
            }
        } else {
            val url = LocalPictures.current?.urls?.attachment(file)
            Picture(rememberPicture(url, TILE_POINTS, localFile(file)), ContentScale.Crop, Modifier.fillMaxSize())
        }
        if (hidden > 0) MoreBadge(hidden, Modifier.align(Alignment.BottomEnd).opens(open))
    }
}

/** A tap runs [open]; without one it goes to what is under this. */
private fun Modifier.opens(open: (() -> Unit)?): Modifier = if (open == null) this else clickable(onClick = open)

/** The picture, or in its place a spinner while it loads and the picture icon when it cannot be shown. */
@Composable
internal fun Picture(phase: PicturePhase, scale: ContentScale, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        when (phase) {
            is PicturePhase.Loaded -> Image(
                bitmap = phase.image,
                contentDescription = null,
                contentScale = scale,
                modifier = Modifier.fillMaxSize().testTag(TestTags.PICTURE_LOADED),
            )
            PicturePhase.Loading -> CircularProgressIndicator(
                color = PubkyColors.MutedForeground,
                strokeWidth = 2.dp,
                modifier = Modifier.size(24.dp).testTag(TestTags.PICTURE_LOADING),
            )
            PicturePhase.Failed -> Glyph(R.drawable.ic_picture, 24.dp, Modifier.testTag(TestTags.PICTURE_FAILED))
        }
    }
}

/** iOS `MoreMediaBadge`: how many more pictures and videos the post has. Its margin is part of what takes a tap. */
@Composable
private fun MoreBadge(hidden: Int, modifier: Modifier) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .padding(Spacing.s3)
            .defaultMinSize(minWidth = 40.dp, minHeight = 40.dp)
            .background(Color.Black.copy(alpha = 0.8f), CircleShape)
            .border(1.dp, PubkyColors.SecondaryForeground.copy(alpha = 0.4f), CircleShape)
            .testTag(TestTags.POST_MEDIA_MORE),
    ) {
        Text(stringResource(R.string.post_media_more, hidden), style = NameStyle, color = Color.White, maxLines = 1)
    }
}

/**
 * An attachment by name (iOS `FileAttachmentRow`, `AudioAttachmentRow`); its size when Nexus knows it, and the download arrow
 * when a tap opens it.
 */
@Composable
internal fun FileRow(file: NexusFileDetails, icon: Int, iconSize: Dp, nameColour: Color, size: String?, open: (() -> Unit)?) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.media(file.uri))
            .previewSurface()
            .opens(open)
            .heightIn(min = if (open == null) 0.dp else 48.dp)
            .padding(Spacing.s3),
    ) {
        Glyph(icon, iconSize)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.weight(1f)) {
            FileName(file, nameColour)
            if (size != null) Text(size, style = LabelStyle, color = PubkyColors.MutedForeground)
        }
        if (open != null) Glyph(R.drawable.ic_download, 16.dp)
    }
}

@Composable
private fun FileName(file: NexusFileDetails, colour: Color) =
    Text(file.name, style = CaptionStyle, color = colour, maxLines = 1, overflow = TextOverflow.Ellipsis)

@Composable
private fun Glyph(icon: Int, size: Dp, modifier: Modifier = Modifier) =
    Icon(painterResource(icon), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = modifier.size(size))

/** "1.2 MB"; null when the size is unknown, as it is for every v1 file. */
@Composable
internal fun sizeLabel(bytes: Long): String? = if (bytes > 0) Formatter.formatShortFileSize(LocalContext.current, bytes) else null

/** What a listener hears for all of [files]; empty for none. */
@Composable
internal fun mediaPhrase(files: List<NexusFileDetails>): String = spoken(remember(files) { PostMediaLayout(files, showsAll = true) })

/** "2 pictures: a.png, b.png", then the videos, how many of both are left out, the audio files and the other files; then what could not be played. */
@Composable
private fun spoken(layout: PostMediaLayout, opener: MediaOpener? = null): String {
    val failed = (layout.shown.filter { it.isVideo } + layout.audios).filter { opener?.playback(it)?.hasFailed == true }
    val phrases = listOf(
        named(R.plurals.post_a11y_pictures, layout.pictureCount, layout.shown.filter { it.isImage }),
        named(R.plurals.post_a11y_videos, layout.videoCount, layout.shown.filter { it.isVideo }),
        if (layout.hidden > 0) pluralStringResource(R.plurals.post_a11y_media_more, layout.hidden, layout.hidden) else null,
        named(R.plurals.post_a11y_audio, layout.audios.size, layout.audios),
        named(R.plurals.post_a11y_files, layout.others.size, layout.others),
    )
    return (phrases.filterNotNull() + failed.map { stringResource(R.string.media_a11y_failed, it.name) }).joinToString(", ")
}

/** How many there are and the names of those that are drawn; null for none. */
@Composable
private fun named(plural: Int, count: Int, drawn: List<NexusFileDetails>): String? {
    if (count == 0) return null
    val counted = pluralStringResource(plural, count, count)
    if (drawn.isEmpty()) return counted
    return stringResource(R.string.post_a11y_media_named, counted, drawn.joinToString(", ") { it.name })
}

/** Web `max-h-96`, `h-52`; what a tile is decoded at is iOS's `tilePoints`. */
internal val SINGLE_MAX_HEIGHT = 384.dp
private val TILE_HEIGHT = 208.dp
internal val TILE_POINTS = TILE_HEIGHT * 1.6f

/** iOS: 16:10, a video on its own and a picture whose shape is not known yet. */
internal const val PLACEHOLDER_SHAPE = 1.6f
