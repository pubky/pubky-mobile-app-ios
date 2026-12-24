package app.pubky.media

import android.text.format.DateUtils
import android.view.TextureView
import android.view.View
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.pubky.R
import app.pubky.home.CaptionStyle
import app.pubky.home.previewSurface
import app.pubky.nexus.NexusFileDetails
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * A video where it is shown (iOS `VideoAttachment`): its name and a Play button, and once played the video with its controls, which take
 * the taps on it. [playback] is let go when this leaves the composition or is scrolled out of sight.
 */
@Composable
internal fun VideoAttachment(
    file: NexusFileDetails,
    playback: MediaPlayback,
    modifier: Modifier = Modifier,
    /** Kept free around the controls, for what is drawn over the video. */
    controlsInset: PaddingValues = PaddingValues(0.dp),
) {
    Box(modifier.follows(playback, file.uri), contentAlignment = Alignment.Center) {
        val engine = playback.engine
        if (engine == null) {
            VideoPlace(file, playback)
        } else {
            Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures {} })
            if (engine is ExoEngine) key(engine) { VideoSurface(engine, playback) }
            if (playback.isWaiting && playback.isPlaying) {
                CircularProgressIndicator(color = PubkyColors.MutedForeground, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
            }
            VideoControls(file, playback, engine, Modifier.align(Alignment.BottomCenter).padding(controlsInset))
        }
    }
}

@Composable
private fun VideoPlace(file: NexusFileDetails, playback: MediaPlayback) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        // With large text the failure is taller than a tile, which keeps its shape.
        modifier = Modifier.verticalScroll(rememberScrollState()).padding(Spacing.s3),
    ) {
        PlayButton(R.drawable.ic_play, stringResource(R.string.media_play_video, file.name), TestTags.mediaPlay(file.uri), size = 64.dp, icon = 32.dp, onClick = playback::play)
        Text(file.name, style = CaptionStyle, color = PubkyColors.SecondaryForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (playback.hasFailed) FailureLine(file, TextAlign.Center)
    }
}

@Composable
private fun FailureLine(file: NexusFileDetails, align: TextAlign) = Text(
    text = stringResource(R.string.media_failed),
    style = CaptionStyle,
    color = PubkyColors.MutedForeground,
    textAlign = align,
    modifier = Modifier.testTag(TestTags.mediaFailed(file.uri)).semantics { liveRegion = LiveRegionMode.Polite },
)

@Composable
private fun VideoSurface(engine: ExoEngine, playback: MediaPlayback) {
    val shape = playback.shape
    val isPlaying = playback.isPlaying
    AndroidView(
        factory = { context ->
            TextureView(context).also {
                it.isOpaque = false
                it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                engine.showOn(it)
            }
        },
        modifier = if (shape == null) Modifier.fillMaxSize() else Modifier.aspectRatio(shape),
        onRelease = engine::hideFrom,
        // As iOS's player does while a video plays.
        update = { it.keepScreenOn = isPlaying },
    )
}

@Composable
private fun VideoControls(file: NexusFileDetails, playback: MediaPlayback, engine: PlaybackEngine, modifier: Modifier) {
    var position by remember(engine) { mutableLongStateOf(engine.position) }
    var duration by remember(engine) { mutableStateOf(engine.duration) }
    LaunchedEffect(engine, playback.isPlaying, playback.jumps) {
        do {
            position = engine.position
            duration = engine.duration
            delay(POSITION_MILLIS)
            // Paused before the file was ready, its length is still to come.
        } while (playback.isPlaying || duration == null)
    }
    val length = duration
    // Where the thumb is held; the video jumps there when it is let go.
    var held by remember(engine) { mutableStateOf<Float?>(null) }
    val shown = held ?: if (length == null) 0f else (position.toFloat() / length).coerceIn(0f, 1f)
    val slider = remember(engine) { SliderState() }
    val colours = SliderDefaults.colors(
        thumbColor = PubkyColors.Foreground,
        activeTrackColor = PubkyColors.Foreground,
        inactiveTrackColor = PubkyColors.MutedForeground,
    )
    slider.value = shown
    val label = stringResource(R.string.media_position)
    val spoken = if (length == null) "" else stringResource(R.string.media_position_of, clock((shown * length).toLong()), clock(length))
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.6f)).padding(end = Spacing.s3),
    ) {
        PlayPauseButton(file, playback, stringResource(R.string.media_play_video, file.name))
        Slider(
            state = slider,
            onValueChange = { held = it },
            onValueChangeFinished = {
                held?.let { if (length != null) playback.seekTo((it * length).toLong()) }
                position = playback.position
                held = null
            },
            enabled = length != null,
            colors = colours,
            // A plain one, as on iOS: Material would leave a gap around the thumb and draw a dot at the end.
            track = {
                SliderDefaults.Track(
                    it,
                    enabled = length != null,
                    colors = colours,
                    drawStopIndicator = null,
                    thumbTrackGapSize = 0.dp,
                    trackInsideCornerSize = 0.dp,
                )
            },
            modifier = Modifier.weight(1f).testTag(TestTags.mediaSeek(file.uri)).semantics {
                contentDescription = label
                stateDescription = spoken
            },
        )
    }
}

@Composable
private fun PlayPauseButton(file: NexusFileDetails, playback: MediaPlayback, play: String) {
    val pause = stringResource(R.string.media_pause, file.name)
    if (playback.isPlaying) {
        PlayButton(R.drawable.ic_pause, pause, TestTags.mediaPause(file.uri), size = 48.dp, icon = 16.dp, onClick = playback::pause)
    } else {
        PlayButton(R.drawable.ic_play, play, TestTags.mediaPlay(file.uri), size = 48.dp, icon = 16.dp, onClick = playback::play)
    }
}

@Composable
private fun PlayButton(image: Int, label: String, tag: String, size: Dp, icon: Dp, disc: Color = Color.Transparent, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .testTag(tag)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
    ) {
        Box(Modifier.size(32.dp).background(disc, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(image), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(icon))
        }
    }
}

/** An audio file: Play or Pause, and its name (iOS `AudioAttachmentRow`). A tap beside the button goes to what the row is drawn on. */
@Composable
internal fun AudioAttachment(file: NexusFileDetails, playback: MediaPlayback, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = modifier.fillMaxWidth().follows(playback, file.uri).previewSurface().padding(horizontal = Spacing.s1, vertical = Spacing.s1),
    ) {
        PlayPauseButton(file, playback, stringResource(R.string.media_play, file.name))
        Icon(painterResource(R.drawable.ic_music), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
        Column(Modifier.weight(1f)) {
            Text(file.name, style = CaptionStyle, color = PubkyColors.SecondaryForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (playback.hasFailed) FailureLine(file, TextAlign.Start)
        }
    }
}

/**
 * Ties [playback] to the place that shows it. It is let go when that leaves the composition, and when it is scrolled out of sight in an
 * item that stays (a long post on its own screen): once the whole tile or row is, not its controls alone, as on iOS. One started from an
 * action of its card while out of sight is scrolled to, and let go when that does not bring it into sight.
 *
 * It pauses when the activity stops and does not go on by itself. When the activity is then built anew, by a rotation or after process
 * death, the player is gone with the old one, and the next Play starts where it was: the position alone is in the saved state, and only
 * while the activity is stopped, so that scrolling away and back starts from the beginning, as on iOS.
 */
@Composable
private fun Modifier.follows(playback: MediaPlayback, uri: String): Modifier {
    // The activity's, not the screen's in the navigation.
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle
    var stoppedAt by rememberSaveable(uri) { mutableLongStateOf(0) }
    DisposableEffect(playback, lifecycle) {
        if (stoppedAt > 0) playback.resumeAt(stoppedAt)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) stoppedAt = 0
            if (event == Lifecycle.Event.ON_STOP) stoppedAt = playback.activityStopped()
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            playback.release()
        }
    }
    val engine = playback.engine ?: return this
    val requester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    val sight = remember(engine) { Sight() }
    return bringIntoViewRequester(requester).onGloballyPositioned { place ->
        when {
            !place.boundsInWindow().isEmpty -> sight.wasSeen = true
            sight.wasSeen -> playback.release()
            !sight.isSought -> {
                sight.isSought = true
                scope.launch {
                    try {
                        requester.bringIntoView()
                    } catch (_: CancellationException) {
                        // Another scroll took over, unless it is this that is over.
                        ensureActive()
                    }
                    // Where it is now is told with the next frame.
                    repeat(2) { withFrameNanos {} }
                    if (!sight.wasSeen && playback.engine === engine) playback.release()
                }
            }
        }
    }
}

/** Not state: only the callback that sets it reads it. */
private class Sight {
    var wasSeen = false
    var isSought = false
}

private fun clock(millis: Long): String = DateUtils.formatElapsedTime(millis / 1000)

/** How often the thumb moves. */
private const val POSITION_MILLIS = 250L
