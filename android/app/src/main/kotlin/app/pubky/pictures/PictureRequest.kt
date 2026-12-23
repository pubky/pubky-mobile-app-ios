package app.pubky.pictures

import java.io.File
import kotlin.math.ceil

/**
 * One picture at the size it is drawn at: the iPhone app's `ImageRequest` (`PubkyApp/Views/Components/ImageLoader.swift`).
 * [maxPixelSize] is the longest side it is decoded at, one of [STEPS], so that views of nearly the same size share a
 * decoded picture. It is also the picture's identity in memory: two sizes of one address are two pictures.
 *
 * [file] is the app's own copy of it: that is read, and nothing is requested, whatever [url] is. In memory both are one picture.
 */
data class PictureRequest(val url: String, val maxPixelSize: Int, val file: File? = null) {
    /** What the decoded picture is kept under. The address comes last, so no address can be taken for another's size. */
    val memoryKey: String get() = "$maxPixelSize $url"

    override fun toString(): String = "PictureRequest(<redacted>)"

    companion object {
        /** iOS `ImageRequest.steps`. */
        val STEPS = listOf(64, 128, 256, 512, 768, 1024, 1280, 1536, 2048)

        /** A picture as large as any is decoded, for the full-screen viewer. */
        fun largest(url: String, file: File? = null): PictureRequest = PictureRequest(url, STEPS.last(), file)

        /** A picture whose longest side is drawn [points] dp long at [density]. */
        fun of(url: String, points: Float, density: Float, file: File? = null): PictureRequest {
            val pixels = ceil(points * density)
            return PictureRequest(url, STEPS.firstOrNull { it >= pixels } ?: STEPS.last(), file)
        }
    }
}
