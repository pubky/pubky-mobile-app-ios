package app.pubky.media

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/** What one finger dragging a picture does. */
internal enum class Drag {
    /** Left to the pager. */
    PAGE,

    /** Moves the zoomed picture. */
    PAN,

    /** Pulls the picture down, to close the viewer. */
    PULL,

    /** Nothing: a picture at its normal size does not go up. */
    NONE,
}

/**
 * How one picture of the viewer is zoomed, moved and pulled: the rules of iOS's `ZoomableImage` and the scroll view under
 * it. At [scale] 1 the picture is whole, in the middle of its page. [offset] is how far the picture's middle is from the
 * page's; the edges of a picture larger than the page never leave the page's edges. [pulled] is the viewer's: how far the
 * picture on screen is pulled down. Points are in pixels from the page's top left corner.
 *
 * What moves by itself runs in [scope], the viewer's, so that a picture let go returns even when its page is gone.
 */
internal class ZoomState(private val pulled: MutableFloatState, private val scope: CoroutineScope) {
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    val pull: Float get() = pulled.floatValue

    private val isZoomed: Boolean get() = scale > 1f
    private var page = Size.Zero

    /** Height over width; 0 until there is a picture, which cannot be zoomed. */
    private var shape = 0f
    private var running: Job? = null

    /** The way back of a pulled picture: apart from [running], as only a finger may leave it halfway. */
    private var returning: Job? = null

    /**
     * The page's size and that of the picture in it. A picture of the same shape keeps the zoom: it is the full one taking
     * the place of the card's. Another picture, or a page of another size (a rotation), starts from the whole picture; one on
     * its way back from a pull still gets there.
     */
    fun layout(page: Size, picture: Size) {
        val shape = picture.height / picture.width
        if (page == this.page && abs(shape - this.shape) < SAME_SHAPE) return
        running?.cancel()
        this.page = page
        this.shape = shape
        scale = 1f
        offset = Offset.Zero
    }

    /** Two fingers: zooms by [zoom] about their middle [centroid], and moves by [pan]. */
    fun transform(centroid: Offset, pan: Offset, zoom: Float) {
        if (shape <= 0f) return
        val next = (scale * zoom).coerceIn(1f, MAX_SCALE)
        val fromMiddle = centroid - middle
        val moved = fromMiddle + pan - (fromMiddle - offset) * (next / scale)
        scale = next
        offset = within(moved, next)
    }

    /** What a drag that starts by going [moved] does. A zoomed picture goes on to the next page only from its own edge. */
    fun dragFor(moved: Offset): Drag {
        val sideways = abs(moved.x) > abs(moved.y)
        return when {
            sideways && isAtEdge(moved.x) -> Drag.PAGE
            isZoomed -> Drag.PAN
            moved.y > 0 -> Drag.PULL
            else -> Drag.NONE
        }
    }

    fun panBy(delta: Offset) {
        offset = within(offset + delta, scale)
    }

    fun pullBy(delta: Float) {
        pulled.floatValue = (pull + delta).coerceAtLeast(0f)
    }

    /** Whether letting the picture go now, moving down at [velocity] pixels a second, closes the viewer. */
    fun closesAt(velocity: Float, density: Float): Boolean {
        val distance = pull / density
        return distance > CLOSE_DISTANCE || (distance > FLICK_DISTANCE && velocity / density > FLICK_VELOCITY)
    }

    /** The pulled picture goes back to its place. */
    fun returnToPlace() {
        stop()
        returning = scope.launch { animate(pull, 0f) { value, _ -> pulled.floatValue = value } }
    }

    /** The picture goes on from the end of a drag at [velocity] pixels a second, and slows down. */
    fun fling(velocity: Offset) = run {
        AnimationState(Offset.VectorConverter, offset, velocity).animateDecay(exponentialDecay<Offset>()) {
            offset = within(value, scale)
            // At an edge on one side only, it goes on along it.
            if (offset.x != value.x && offset.y != value.y) cancelAnimation()
        }
    }

    /** A double tap at [point]: zooms in with that point in the middle, or back out. */
    fun doubleTap(point: Offset) {
        if (shape <= 0f) return
        val (toScale, toOffset) = afterDoubleTap(point)
        val fromScale = scale
        val fromOffset = offset
        run {
            animate(0f, 1f) { value, _ ->
                scale = fromScale + (toScale - fromScale) * value
                offset = within(lerp(fromOffset, toOffset, value), scale)
            }
        }
    }

    internal fun afterDoubleTap(point: Offset): Pair<Float, Offset> {
        if (isZoomed) return 1f to Offset.Zero
        return DOUBLE_TAP_SCALE to within((middle - point) * DOUBLE_TAP_SCALE, DOUBLE_TAP_SCALE)
    }

    /** A finger is down: what moves by itself stops where it is. */
    fun stop() {
        running?.cancel()
        returning?.cancel()
    }

    private fun run(animation: suspend () -> Unit) {
        running?.cancel()
        running = scope.launch { animation() }
    }

    private val middle: Offset get() = Offset(page.width / 2, page.height / 2)

    /** How far the picture's middle can be from the page's, to either side, at [scale]. */
    private fun room(scale: Float): Offset {
        if (shape <= 0f) return Offset.Zero
        val width = minOf(page.width, page.height / shape)
        return Offset(
            ((width * scale - page.width) / 2).coerceAtLeast(0f),
            ((width * shape * scale - page.height) / 2).coerceAtLeast(0f),
        )
    }

    private fun within(offset: Offset, scale: Float): Offset {
        val room = room(scale)
        return Offset(offset.x.coerceIn(-room.x, room.x), offset.y.coerceIn(-room.y, room.y))
    }

    /** Whether the picture cannot follow a finger going [dx] sideways. */
    private fun isAtEdge(dx: Float): Boolean {
        val room = room(scale).x
        return if (dx > 0) offset.x >= room - EDGE else offset.x <= EDGE - room
    }

    companion object {
        /** iOS's `maximumZoomScale`, and the scale a double tap goes to. */
        const val MAX_SCALE = 4f
        const val DOUBLE_TAP_SCALE = 2.5f

        /** iOS: let go further down than this (dp), or past the second and faster than the third (dp a second), the viewer closes. */
        const val CLOSE_DISTANCE = 120f
        const val FLICK_DISTANCE = 20f
        const val FLICK_VELOCITY = 1500f

        private const val SAME_SHAPE = 0.01f

        /** Pixels: closer to its edge than this, a picture is at it. */
        private const val EDGE = 1f
    }
}
