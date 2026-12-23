package app.pubky.profile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.pubky.R
import app.pubky.home.NameStyle
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlin.math.roundToInt

/**
 * The crop of a picked avatar (iOS `AvatarCropView`), over the whole screen: the picture is dragged and spread behind a circle, and Done
 * hands over the square around that. The circle is only drawn; what is uploaded is the square. Without a touch on the picture Done takes the
 * largest square in the middle, so it can be used without seeing or dragging. Back is Cancel. A rotation keeps the crop.
 */
@Composable
internal fun AvatarCropScreen(source: AvatarSource, done: (CropArea) -> Unit, cancel: () -> Unit) {
    val width = source.width.toFloat()
    val height = source.height.toFloat()
    // Outside the dialog, whose own saved state is another.
    val frame = rememberSaveable(source, saver = CropFrame.saver(width, height)) { CropFrame(width, height) }
    Dialog(
        onDismissRequest = cancel,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, windowTitle = stringResource(R.string.avatar_crop_title)),
    ) { CropContent(source, frame, { done(frame.area) }, cancel) }
}

/** Split from the dialog so a test can size it. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun CropContent(source: AvatarSource, frame: CropFrame, done: () -> Unit, cancel: () -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s4),
        modifier = Modifier
            .fillMaxSize()
            // Another window than the app's, so it says again that tags double as resource IDs.
            .semantics { testTagsAsResourceId = true }
            .testTag(TestTags.SCREEN_AVATAR_CROP)
            .background(PubkyColors.Background)
            .safeDrawingPadding()
            .padding(Spacing.s4),
    ) {
        Text(stringResource(R.string.avatar_crop_title), style = NameStyle, color = PubkyColors.Foreground, modifier = Modifier.semantics { heading() })
        val picture = stringResource(R.string.avatar_crop_picture)
        Canvas(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .testTag(TestTags.AVATAR_CROP_PICTURE)
                .semantics {
                    contentDescription = picture
                    role = Role.Image
                }
                .pointerInput(frame) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val square = squareIn(size.toSize())
                        frame.transform(centroid - square.topLeft, pan, zoom, square.width)
                    }
                },
        ) {
            val square = squareIn(size)
            val scale = square.width / frame.area.side
            drawImage(
                source.image,
                dstOffset = IntOffset((square.left - frame.area.left * scale).roundToInt(), (square.top - frame.area.top * scale).roundToInt()),
                dstSize = IntSize((source.width * scale).roundToInt(), (source.height * scale).roundToInt()),
                filterQuality = FilterQuality.Medium,
            )
            val circle = Path().apply { addOval(square) }
            clipPath(circle, ClipOp.Difference) { drawRect(PubkyColors.Background, alpha = 0.7f) }
            drawPath(circle, PubkyColors.Foreground, style = Stroke(1.dp.toPx()))
        }
        Sharing(LocalDensity.current.fontScale >= REFLOW_FONT_SCALE, Spacing.s4) { share ->
            PubkyButton(
                text = stringResource(R.string.avatar_crop_cancel),
                onClick = cancel,
                variant = PubkyButtonVariant.Outline,
                size = PubkyButtonSize.Large,
                modifier = share.testTag(TestTags.AVATAR_CROP_CANCEL),
            )
            PubkyButton(
                text = stringResource(R.string.avatar_crop_done),
                onClick = done,
                variant = PubkyButtonVariant.Action,
                size = PubkyButtonSize.Large,
                modifier = share.testTag(TestTags.AVATAR_CROP_DONE),
            )
        }
    }
}

/** The largest square in the middle of what is drawn on. */
private fun squareIn(size: Size): Rect {
    val side = size.minDimension
    return Rect(size.center - Offset(side / 2, side / 2), Size(side, side))
}
