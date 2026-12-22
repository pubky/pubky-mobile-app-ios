package app.pubky.home

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.debug.SyntheticNexus
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.NexusFileDetails
import app.pubky.pictures.LocalPictures
import app.pubky.pictures.PictureHttp
import app.pubky.pictures.PictureRequest
import app.pubky.pictures.PictureSource
import app.pubky.pictures.PictureUrls
import app.pubky.pictures.Pictures
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** A post's only picture, laid out for real, when its shape is one nobody would expect. */
@RunWith(AndroidJUnit4::class)
class SinglePictureTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val density = context.resources.displayMetrics.density
    private val directory = File(context.cacheDir, "single-picture-${UUID.randomUUID()}")
    private val file: NexusFileDetails = SyntheticNexus(latencyMillis = 0)
        .filesOf(SyntheticNexus.compositeId(SyntheticNexus.ADA, 10)).first()
        .let { it.details ?: checkNotNull(NexusFileDetails.v1Media(it.uri, CrateV1MediaNames)) }

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun anExtremelyWidePictureIsAsWideAsThereIsAndStillThere() = assertStaysInPlace(Shape.WIDE)

    @Test
    fun anExtremelyTallPictureIsAsTallAsAllowedAndStillThere() = assertStaysInPlace(Shape.TALL)

    /** Seen before at another size: its place is held at the remembered shape while it loads, then the picture fills it. */
    @Test
    fun anExtremelyWidePictureSeenBeforeHoldsItsPlace() = assertStaysInPlace(Shape.WIDE, seenBefore = true)

    @Test
    fun anExtremelyTallPictureSeenBeforeHoldsItsPlace() = assertStaysInPlace(Shape.TALL, seenBefore = true)

    private fun assertStaysInPlace(shape: Shape, seenBefore: Boolean = false) {
        val urls = PictureUrls(SyntheticNexus.CONFIGURATION)
        val pictures = Pictures(context, urls, PictureSource(serving(shape), directory))
        if (seenBefore) {
            val url = checkNotNull(urls.attachment(file))
            // Not the size the post asks for, which would be in memory and leave nothing to wait for.
            val asked = PictureRequest.of(url, MAX_HEIGHT, density).maxPixelSize
            runBlocking { checkNotNull(pictures.load(PictureRequest(url, if (asked == 1024) 2048 else 1024))) }
            assertEquals(shape.width.toFloat() / shape.height, checkNotNull(pictures.shape(url)), 0f)
            // Stops at the first frame, before the picture can arrive.
            compose.mainClock.autoAdvance = false
        }
        compose.setContent {
            CompositionLocalProvider(LocalPictures provides pictures) {
                PubkyTheme { Box(Modifier.width(WIDTH.dp)) { PostMedia(listOf(file)) } }
            }
        }
        if (seenBefore) {
            assertEquals(1, count(TestTags.PICTURE_LOADING))
            assertPlace(shape)
            compose.mainClock.autoAdvance = true
        }
        compose.waitUntil(10_000) { count(TestTags.PICTURE_LOADED) == 1 }
        assertPlace(shape)
    }

    private fun assertPlace(shape: Shape) {
        val place = compose.onNodeWithTag(TestTags.media(file.uri), useUnmergedTree = true).getBoundsInRoot()
        val long = if (shape == Shape.WIDE) place.width else place.height
        val short = if (shape == Shape.WIDE) place.height else place.width
        assertEquals(if (shape == Shape.WIDE) WIDTH else MAX_HEIGHT, long.value, 1f)
        assertTrue("$short", short > 0.dp && short < 4.dp)
    }

    private fun count(tag: String): Int = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size

    /** The app's own picture client with one PNG for every address in front of the network. */
    private fun serving(shape: Shape): OkHttpClient {
        val png = ByteArrayOutputStream()
            .also { Bitmap.createBitmap(shape.width, shape.height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
            .toByteArray()
        return PictureHttp.client().newBuilder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("synthetic")
                .body(png.toResponseBody("image/png".toMediaType()))
                .build()
        }.build()
    }

    private enum class Shape(val width: Int, val height: Int) { WIDE(1024, 1), TALL(1, 1024) }

    private companion object {
        const val WIDTH = 300f
        const val MAX_HEIGHT = 384f
    }
}
