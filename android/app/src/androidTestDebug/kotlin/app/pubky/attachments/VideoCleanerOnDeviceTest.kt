package app.pubky.attachments

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.media.ExoEngine
import app.pubky.media.PlaybackEngine
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A video of the platform's own encoders and muxer, turned and with a place, before and after [VideoCleaner]: what the platform and the app's player read
 * in it. The rules by themselves are `VideoCleanerTest`'s.
 */
@RunWith(AndroidJUnit4::class)
class VideoCleanerOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext.applicationContext

    @get:Rule
    val folder = TemporaryFolder(app.cacheDir)

    @Test
    fun aVideoOfThePlatformsMuxerKeepsItsSamplesTimesAndTurnAndLosesItsPlace() {
        val input = File(folder.root, "input")
        TestVideos.record(input)
        assertNotNull("the input has a place", metadata(input, MediaMetadataRetriever.METADATA_KEY_LOCATION))
        assertTrue("and the Android version", "com.android.version" in text(input))

        val output = runBlocking { VideoCleaner(AttachmentScratch(File(folder.root, "attachments"))).clean(input) }

        assertNull(metadata(output, MediaMetadataRetriever.METADATA_KEY_LOCATION))
        val text = text(output)
        for (trace in listOf("+47.3", "\u00a9xyz", "com.android", "udta", "meta", "Handle")) assertFalse(trace, trace in text)
        assertEquals("90", metadata(output, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION))
        for (kind in listOf("video/", "audio/")) {
            val before = samples(input, kind)
            assertTrue(kind, before.size > 5)
            assertEquals(kind, before, samples(output, kind))
        }
        assertPlaysToItsEnd(output)
    }

    private fun text(file: File) = String(file.readBytes(), Charsets.ISO_8859_1)

    private fun metadata(file: File, key: Int): String? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            return retriever.extractMetadata(key)
        } finally {
            retriever.release()
        }
    }

    private fun samples(file: File, kind: String): List<TestVideos.Sample> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).single { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(kind) }
            extractor.selectTrack(track)
            val buffer = ByteBuffer.allocate(1 shl 20)
            val samples = mutableListOf<TestVideos.Sample>()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) return samples
                samples += TestVideos.Sample(buffer.array().take(size), extractor.sampleTime, extractor.sampleFlags)
                extractor.advance()
            }
        } finally {
            extractor.release()
        }
    }

    private fun assertPlaysToItsEnd(file: File) {
        val done = CountDownLatch(1)
        var hasFailed = false
        var seen = 0f
        lateinit var engine: ExoEngine
        lateinit var view: TextureView
        // Without a surface the player leaves the picture out.
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario.onActivity { activity -> view = TextureView(activity).also(activity::setContentView) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!view.isAvailable) {
            check(System.nanoTime() < deadline) { "no surface" }
            Thread.sleep(50)
        }
        instrumentation.runOnMainSync {
            engine = ExoEngine(app, Uri.fromFile(file).toString(), OkHttpClient(), 0)
            engine.events = object : PlaybackEngine.Events {
                override fun ended() = done.countDown()
                override fun playingChanged(isPlaying: Boolean) = Unit
                override fun waitingChanged(isWaiting: Boolean) = Unit
                override fun shapeChanged(shape: Float) {
                    seen = shape
                }

                override fun failed() {
                    hasFailed = true
                    done.countDown()
                }
            }
            engine.showOn(view)
            engine.play()
        }
        try {
            assertTrue("it ended", done.await(30, TimeUnit.SECONDS))
            assertFalse("the player can play it", hasFailed)
            assertEquals("upright", TestVideos.HEIGHT.toFloat() / TestVideos.WIDTH, seen, 0.05f)
        } finally {
            instrumentation.runOnMainSync { engine.release() }
            scenario.close()
        }
    }
}
