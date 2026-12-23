package app.pubky.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset

/**
 * Which square of a picture of [width] by [height] is cut out: the largest in the middle to begin with, up to [MAX_ZOOM] times smaller, as
 * on web and iOS, and never past an edge. Knows no screen: the frame it is seen through is given with each gesture.
 */
class CropFrame(private val width: Float, private val height: Float) {
    var area: CropArea by mutableStateOf(minOf(width, height).let { CropArea((width - it) / 2, (height - it) / 2, it) })
        private set

    /**
     * The picture is dragged by [pan] and spread by [zoom] around [centroid], where the fingers were before: in pixels of the frame, whose
     * side is [size], from its top left corner. What is under the fingers stays under them, as far as the edges let it.
     */
    fun transform(centroid: Offset, pan: Offset, zoom: Float, size: Float) {
        if (size <= 0f || !zoom.isFinite() || zoom <= 0f) return
        val largest = minOf(width, height)
        val before = area.side / size
        val side = (area.side / zoom).coerceIn(largest / MAX_ZOOM, largest)
        val now = side / size
        show(
            left = area.left + centroid.x * before - (centroid.x + pan.x) * now,
            top = area.top + centroid.y * before - (centroid.y + pan.y) * now,
            side,
        )
    }

    private fun show(left: Float, top: Float, side: Float) {
        area = CropArea(left.coerceIn(0f, maxOf(width - side, 0f)), top.coerceIn(0f, maxOf(height - side, 0f)), side)
    }

    companion object {
        const val MAX_ZOOM = 3f

        /** For a rotation, over the same picture. */
        fun saver(width: Float, height: Float) = Saver<CropFrame, FloatArray>(
            save = { floatArrayOf(it.area.left, it.area.top, it.area.side) },
            restore = { (left, top, side) -> CropFrame(width, height).apply { show(left, top, side) } },
        )
    }
}
