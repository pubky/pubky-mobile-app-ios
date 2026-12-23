package app.pubky.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.pubky.R
import app.pubky.home.CaptionStyle
import app.pubky.home.CardShape
import app.pubky.home.PLACEHOLDER_SHAPE
import app.pubky.home.SINGLE_MAX_HEIGHT
import app.pubky.home.TILE_POINTS
import app.pubky.home.isVideo
import app.pubky.home.localFile
import app.pubky.nexus.NexusFileDetails
import app.pubky.pictures.LocalPictures
import app.pubky.pictures.PictureRequest
import app.pubky.ui.PicturePhase
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.CoroutineScope

/**
 * A post's pictures and videos over the whole screen, one to a page (iOS `MediaViewer`): each picture whole and as large as
 * it was uploaded, zoomed by [zoomGestures], with a "2/3" counter and a close button. Pulling a picture down lets the screen
 * under it through and, far enough, closes. A video plays on its page as in a card, with a player of its own.
 *
 * A dialog, so a window of its own, as the filter drawer is: system back closes it, and nothing behind it can be reached.
 */
@Composable
internal fun MediaViewer(media: ViewedMedia, close: () -> Unit, turnedTo: (NexusFileDetails) -> Unit) {
    // Outside the dialog, whose own saved state is another: the page shown survives rotation.
    val pager = rememberPagerState(initialPage = media.start) { media.files.size }
    // By file, so the pager stays on the one it shows when others come or go. A post can have the same one twice.
    val keys = remember(media) {
        val seen = HashMap<String, Int>()
        media.files.map { file -> "${seen.merge(file.uri, 1, Int::plus)} ${file.uri}" }
    }
    val files by rememberUpdatedState(media.files)
    val turned by rememberUpdatedState(turnedTo)
    LaunchedEffect(pager) { snapshotFlow { files.getOrNull(pager.currentPage) }.collect { if (it != null) turned(it) } }
    // What plays in the card would sound on behind the viewer, with no control in sight.
    val coordinator = LocalPictures.current?.players?.coordinator
    LaunchedEffect(coordinator) { coordinator?.pause() }
    val pulled = remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            windowTitle = stringResource(R.string.media_viewer_title),
        ),
    ) {
        // The backdrop dims what is behind, as far as the picture is pulled.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { window?.setDimAmount(0f) }
        ViewerContent(pulled, position = minOf(pager.currentPage + 1, media.files.size), count = media.files.size, close) {
            HorizontalPager(pager, Modifier.fillMaxSize(), key = keys::get) { page ->
                val file = media.files[page]
                if (file.isVideo) VideoPage(file, hasCounter = media.files.size > 1) else PicturePage(file, pulled, scope, close)
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ViewerContent(pulled: MutableFloatState, position: Int, count: Int, close: () -> Unit, pages: @Composable () -> Unit) {
    val density = LocalDensity.current.density
    val controls = Modifier.graphicsLayer { alpha = if (pulled.floatValue > 0f) 0f else 1f }
    Box(
        Modifier
            .fillMaxSize()
            // Another window than the app's, so it says again that tags double as resource IDs.
            .semantics { testTagsAsResourceId = true }
            .testTag(TestTags.MEDIA_VIEWER)
            .drawBehind { drawRect(Color.Black, alpha = 1f - minOf(pulled.floatValue / density / 400f, 0.6f)) },
    ) {
        pages()
        if (count > 1) {
            val spoken = stringResource(R.string.media_viewer_position, position, count)
            Text(
                text = stringResource(R.string.media_viewer_counter, position, count),
                style = CaptionStyle,
                color = PubkyColors.MutedForeground,
                modifier = controls
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(bottom = Spacing.s4)
                    .testTag(TestTags.MEDIA_VIEWER_COUNTER)
                    // Said when the page turns, too.
                    .clearAndSetSemantics {
                        text = AnnotatedString(spoken)
                        liveRegion = LiveRegionMode.Polite
                    },
            )
        }
        CloseButton(close, controls.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.safeDrawing).padding(Spacing.s2))
    }
}

/** iOS's: an X on a dark disc of 32 dp, which stays readable on a white picture, in a target of 48. */
@Composable
private fun CloseButton(close: () -> Unit, modifier: Modifier) {
    val label = stringResource(R.string.media_viewer_close)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .testTag(TestTags.MEDIA_VIEWER_CLOSE)
            .clickable(role = Role.Button, onClick = close)
            .semantics { contentDescription = label },
    ) {
        Box(Modifier.size(32.dp).background(PubkyColors.Background.copy(alpha = 0.6f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_x), contentDescription = null, tint = PubkyColors.SecondaryForeground, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun PicturePage(file: NexusFileDetails, pulled: MutableFloatState, scope: CoroutineScope, close: () -> Unit) {
    val phase = rememberFullPicture(file)
    val zoom = remember(file.uri) { ZoomState(pulled, scope) }
    var page by remember { mutableStateOf(Size.Zero) }
    if (phase is PicturePhase.Loaded) {
        val picture = Size(phase.image.width.toFloat(), phase.image.height.toFloat())
        LaunchedEffect(zoom, page, picture) { zoom.layout(page, picture) }
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            // A zoomed picture stays off its neighbours while the pages turn.
            .clipToBounds()
            .testTag(TestTags.viewerPage(file.uri))
            .onSizeChanged { page = it.toSize() }
            .zoomGestures(zoom, close)
            .clearAndSetSemantics {
                contentDescription = file.name
                role = Role.Image
            },
    ) {
        when (phase) {
            is PicturePhase.Loaded -> Image(
                bitmap = phase.image,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag(TestTags.PICTURE_LOADED)
                    .graphicsLayer {
                        scaleX = zoom.scale
                        scaleY = zoom.scale
                        translationX = zoom.offset.x
                        translationY = zoom.offset.y + zoom.pull
                    },
            )
            PicturePhase.Loading -> CircularProgressIndicator(
                color = PubkyColors.MutedForeground,
                strokeWidth = 2.dp,
                modifier = Modifier.size(24.dp).testTag(TestTags.PICTURE_LOADING),
            )
            PicturePhase.Failed -> Icon(
                painterResource(R.drawable.ic_picture),
                contentDescription = null,
                tint = PubkyColors.MutedForeground,
                modifier = Modifier.size(24.dp).testTag(TestTags.PICTURE_FAILED),
            )
        }
    }
}

/**
 * The picture [file] as large as pictures are decoded. Until it is there, the smaller one its card drew, if that is still in
 * memory, which also stays when the full one cannot be had. A failure is tried again when the page is next shown.
 */
@Composable
private fun rememberFullPicture(file: NexusFileDetails): PicturePhase {
    val pictures = LocalPictures.current ?: return PicturePhase.Failed
    val density = LocalDensity.current.density
    val local = localFile(file)
    val full = remember(file, local, pictures) { PictureRequest.largest(pictures.urls.full(file), local) }
    var phase by remember(full) {
        val small = pictures.urls.attachment(file)
        val requests = listOf(full) + listOf(SINGLE_MAX_HEIGHT, TILE_POINTS).map { PictureRequest.of(small, it.value, density) }
        mutableStateOf(requests.firstNotNullOfOrNull(pictures::cached)?.let(PicturePhase::Loaded) ?: PicturePhase.Loading)
    }
    LaunchedEffect(full) {
        val loaded = pictures.load(full)
        if (loaded != null) phase = PicturePhase.Loaded(loaded) else if (phase == PicturePhase.Loading) phase = PicturePhase.Failed
    }
    return phase
}

/**
 * How far from its edges the controls of a video stay, on a page of this size, for what is taken of the page at its [left], [right] and [bottom]:
 * nothing where the video ends before that.
 */
internal fun controlsInset(width: Dp, height: Dp, left: Dp, right: Dp, bottom: Dp): PaddingValues {
    val beside = (width - minOf(width, height * PLACEHOLDER_SHAPE)) / 2
    val under = (height - minOf(height, width / PLACEHOLDER_SHAPE)) / 2
    return PaddingValues.Absolute(left = maxOf(0.dp, left - beside), right = maxOf(0.dp, right - beside), bottom = maxOf(0.dp, bottom - under))
}

/** A video, let go when the page is turned; one that cannot be played says what it is. */
@Composable
private fun VideoPage(file: NexusFileDetails, hasCounter: Boolean) {
    val players = LocalPictures.current?.players
    val local = localFile(file)
    val playback = remember(players, file, local) { players?.playback(file, local) }
    if (playback != null) {
        BoxWithConstraints(Modifier.fillMaxSize().testTag(TestTags.viewerPage(file.uri)), contentAlignment = Alignment.Center) {
            // On a phone on its side the video reaches down to the system's bar and the counter, and on one that is not long also to a bar or a cutout
            // at the side. Its controls stay clear of them all.
            val taken = WindowInsets.safeDrawing
            val direction = LocalLayoutDirection.current
            val inset = with(LocalDensity.current) {
                controlsInset(
                    maxWidth,
                    maxHeight,
                    left = taken.getLeft(this, direction).toDp(),
                    right = taken.getRight(this, direction).toDp(),
                    bottom = taken.getBottom(this).toDp() + if (hasCounter) Spacing.s4 + CaptionStyle.lineHeight.toDp() + Spacing.s2 else 0.dp,
                )
            }
            VideoAttachment(
                file,
                playback,
                Modifier.aspectRatio(PLACEHOLDER_SHAPE).clip(CardShape).background(PubkyColors.Secondary),
                controlsInset = inset,
            )
        }
        return
    }
    val spoken = stringResource(R.string.media_viewer_video, file.name)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.fillMaxSize().testTag(TestTags.viewerPage(file.uri)).clearAndSetSemantics { contentDescription = spoken },
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.s2, Alignment.CenterVertically),
            modifier = Modifier.aspectRatio(PLACEHOLDER_SHAPE).clip(CardShape).background(PubkyColors.Secondary).padding(Spacing.s3),
        ) {
            Icon(painterResource(R.drawable.ic_video), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(24.dp))
            Text(file.name, style = CaptionStyle, color = PubkyColors.SecondaryForeground, textAlign = TextAlign.Center)
        }
    }
}
