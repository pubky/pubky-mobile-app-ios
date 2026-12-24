package app.pubky.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import app.pubky.pictures.LocalPictures
import app.pubky.pictures.PictureRequest
import java.io.File

/** What there is to draw of a picture now. */
sealed interface PicturePhase {
    data object Loading : PicturePhase

    data object Failed : PicturePhase

    class Loaded(val image: ImageBitmap) : PicturePhase
}

/**
 * The picture at [url], decoded for a longest side of [points] (iOS `CachedAsyncImage`). One in memory is [PicturePhase.Loaded]
 * from the first composition on. The phase belongs to the request: when a row is reused for another picture it starts
 * over, and what the earlier one still brings goes nowhere. Without a [url], or without pictures ([LocalPictures]),
 * there is none to wait for: [PicturePhase.Failed]. A failed picture is asked for again when it next comes on screen.
 * The device's own copy is read from [file] instead. [isOfLink] is the picture of a link's preview ([PictureRequest.isOfLink]).
 */
@Composable
fun rememberPicture(url: String?, points: Dp, file: File? = null, isOfLink: Boolean = false): PicturePhase {
    val pictures = LocalPictures.current
    val density = LocalDensity.current.density
    val request = remember(url, points, density, file, isOfLink) { url?.let { PictureRequest.of(it, points.value, density, file, isOfLink) } }
    val shown = remember(request, pictures) { ShownPicture(startOf(request?.let { pictures?.cached(it) }, waits = request != null && pictures != null)) }
    LaunchedEffect(shown) {
        if (shown.phase == PicturePhase.Loading && request != null && pictures != null) {
            shown.phase = pictures.load(request)?.let(PicturePhase::Loaded) ?: PicturePhase.Failed
        }
    }
    return shown.phase
}

private fun startOf(cached: ImageBitmap?, waits: Boolean): PicturePhase = when {
    cached != null -> PicturePhase.Loaded(cached)
    waits -> PicturePhase.Loading
    else -> PicturePhase.Failed
}

private class ShownPicture(start: PicturePhase) {
    var phase: PicturePhase by mutableStateOf(start)
}
