package app.pubky.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.ui.CAN_BLUR
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Where the blur of a moderated post's placeholder ends. */
@RunWith(AndroidJUnit4::class)
class ModeratedContentTest {
    @get:Rule
    val compose = createComposeRule()

    /** As iOS: the filler fades out over the padding around it and is cut at the placeholder's own edge, never past it. */
    @Test
    fun theBlurGoesOnIntoThePaddingAndStopsAtThePlaceholdersEdge() {
        assumeTrue("nothing is blurred before Android 12", CAN_BLUR)
        compose.setContent {
            PubkyTheme {
                Box(Modifier.fillMaxSize().background(PubkyColors.Background).padding(48.dp)) { ModeratedContent(kind = "") {} }
            }
        }
        val placeholder = compose.onNodeWithTag(TestTags.POST_MODERATED, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val dp = with(compose.density) { 1.dp.toPx() }

        // Between the placeholder's edge and the filler, whose padding is 16 dp.
        val padding = Rect(placeholder.left + 8 * dp, placeholder.top + 24 * dp, placeholder.left + 14 * dp, placeholder.bottom - 24 * dp)
        assertTrue("the blur is cut at the filler's edge", brightest(pixels, padding) > 0.03f)

        val margin = 24 * dp
        val around = mapOf(
            "left" to Rect(placeholder.left - margin, placeholder.top, placeholder.left - 1, placeholder.bottom),
            "right" to Rect(placeholder.right + 1, placeholder.top, placeholder.right + margin, placeholder.bottom),
            "top" to Rect(placeholder.left, placeholder.top - margin, placeholder.right, placeholder.top - 1),
            "bottom" to Rect(placeholder.left, placeholder.bottom + 1, placeholder.right, placeholder.bottom + margin),
        )
        for ((side, area) in around) assertEquals("drawn past the $side edge", 0f, brightest(pixels, area), 0.005f)
    }

    /** How far the pixel in [area] that differs most from the background is from it, in one channel. */
    private fun brightest(pixels: PixelMap, area: Rect): Float {
        var most = 0f
        for (y in ceil(area.top).toInt() until floor(area.bottom).toInt()) {
            for (x in ceil(area.left).toInt() until floor(area.right).toInt()) {
                most = maxOf(most, distance(pixels[x, y], PubkyColors.Background))
            }
        }
        return most
    }

    private fun distance(one: Color, other: Color): Float =
        maxOf(abs(one.red - other.red), abs(one.green - other.green), abs(one.blue - other.blue))
}
