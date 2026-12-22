package app.pubky.media

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange

/** The fingers on one picture of the viewer, as [state] rules: pinch, double tap, drag. [close] when it is pulled far enough. */
internal fun Modifier.zoomGestures(state: ZoomState, close: () -> Unit): Modifier =
    // The drags are the inner of the two and see a finger first: a drag they take is no tap.
    pointerInput(state) { detectTapGestures(onDoubleTap = state::doubleTap) }
        .pointerInput(state) { detectDrags(state, close) }

/**
 * Follows one gesture at a time. The page is inside the pager, so it sees every movement before the pager does, and takes
 * those that are its own; what [ZoomState.dragFor] leaves to the pager is not touched again until every finger is up.
 */
private suspend fun PointerInputScope.detectDrags(state: ZoomState, close: () -> Unit) = awaitEachGesture {
    val velocity = VelocityTracker()
    velocity.addPointerInputChange(awaitFirstDown(requireUnconsumed = false))
    state.stop()
    var drag: Drag? = null
    var pinched = false
    var moved = Offset.Zero
    var released = false
    try {
        while (true) {
            val event = awaitPointerEvent()
            val fingers = event.changes.count { it.pressed }
            if (fingers == 0) {
                // A gesture the system took away ends consumed, and does nothing.
                if (event.changes.none { it.isConsumed }) {
                    event.changes.forEach(velocity::addPointerInputChange)
                    val speed = velocity.calculateVelocity()
                    when {
                        drag == Drag.PULL && state.closesAt(speed.y, density) -> {
                            released = true
                            close()
                        }
                        drag == Drag.PAN -> state.fling(Offset(speed.x, speed.y))
                    }
                }
                break
            }
            if (drag == Drag.PAGE) continue
            if (fingers > 1) {
                if (state.pull > 0f) state.returnToPlace()
                pinched = true
                drag = null
                state.transform(event.calculateCentroid(useCurrent = false), event.calculatePan(), event.calculateZoom())
                event.changes.forEach { it.consume() }
                continue
            }
            val finger = event.changes.first { it.pressed }
            val step = finger.positionChange()
            if (pinched) {
                // The finger left of a pinch moves the picture on and never turns the page.
                state.panBy(step)
                finger.consume()
                continue
            }
            velocity.addPointerInputChange(finger)
            if (drag == null) {
                moved += step
                if (moved.getDistance() < viewConfiguration.touchSlop) continue
                drag = state.dragFor(moved)
            }
            when (drag) {
                Drag.PAN -> state.panBy(step)
                Drag.PULL -> state.pullBy(step.y)
                Drag.PAGE, Drag.NONE -> continue
            }
            finger.consume()
        }
    } finally {
        if (!released && state.pull > 0f) state.returnToPlace()
    }
}
