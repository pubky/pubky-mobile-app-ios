package app.pubky.attachments

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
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
 * in it. The picture and the sound are made here. The rules by themselves are `VideoCleanerTest`'s.
 */
@RunWith(AndroidJUnit4::class)
class VideoCleanerOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext.applicationContext

    @get:Rule
    val folder = TemporaryFolder(app.cacheDir)

    private data class Sample(val bytes: List<Byte>, val timeUs: Long, val flags: Int)

    private class Encoded(val format: MediaFormat, val samples: List<Sample>)

    @Test
    fun aVideoOfThePlatformsMuxerKeepsItsSamplesTimesAndTurnAndLosesItsPlace() {
        val input = File(folder.root, "input")
        record(input)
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

    private fun samples(file: File, kind: String): List<Sample> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).single { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(kind) }
            extractor.selectTrack(track)
            val buffer = ByteBuffer.allocate(1 shl 20)
            val samples = mutableListOf<Sample>()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) return samples
                samples += Sample(buffer.array().take(size), extractor.sampleTime, extractor.sampleFlags)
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
            assertEquals("upright", HEIGHT.toFloat() / WIDTH, seen, 0.05f)
        } finally {
            instrumentation.runOnMainSync { engine.release() }
            scenario.close()
        }
    }

    // The input

    private fun record(file: File) {
        val video = encode(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 300_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 15)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            },
            inputs = 20,
            stepUs = 1_000_000L / 15,
        ) { codec, index, number ->
            // Every plane gets one value, which moves on with each picture.
            val image = checkNotNull(codec.getInputImage(index))
            for (plane in image.planes) while (plane.buffer.hasRemaining()) plane.buffer.put((60 + 8 * number).toByte())
            WIDTH * HEIGHT * 3 / 2
        }
        val audio = encode(
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            },
            inputs = 50,
            stepUs = 1_000_000L * PCM_BYTES / 2 / RATE,
        ) { codec, index, number ->
            val buffer = checkNotNull(codec.getInputBuffer(index))
            repeat(PCM_BYTES) { buffer.put((it * (number + 1)).toByte()) }
            PCM_BYTES
        }

        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            muxer.setLocation(47.3769f, 8.5417f)
            muxer.setOrientationHint(90)
            val tracks = listOf(video, audio).map { muxer.addTrack(it.format) to it }
            muxer.start()
            for ((track, encoded) in tracks) {
                for (sample in encoded.samples) {
                    val info = MediaCodec.BufferInfo().apply { set(0, sample.bytes.size, sample.timeUs, sample.flags) }
                    muxer.writeSampleData(track, ByteBuffer.wrap(sample.bytes.toByteArray()), info)
                }
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
    }

    /** [fill] puts one input into the codec's buffer and says how many bytes it has. */
    private fun encode(format: MediaFormat, inputs: Int, stepUs: Long, fill: (codec: MediaCodec, index: Int, number: Int) -> Int): Encoded {
        val codec = MediaCodec.createEncoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val samples = mutableListOf<Sample>()
            val info = MediaCodec.BufferInfo()
            var given = 0
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (true) {
                check(System.nanoTime() < deadline) { "the encoder does not end" }
                if (given <= inputs) {
                    val index = codec.dequeueInputBuffer(WAIT_US)
                    if (index >= 0) {
                        val isEnd = given == inputs
                        val size = if (isEnd) 0 else fill(codec, index, given)
                        codec.queueInputBuffer(index, 0, size, given * stepUs, if (isEnd) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        given += 1
                    }
                }
                val index = codec.dequeueOutputBuffer(info, WAIT_US)
                if (index < 0) continue
                val isConfiguration = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (info.size > 0 && !isConfiguration) {
                    val bytes = ByteArray(info.size)
                    checkNotNull(codec.getOutputBuffer(index)).apply { position(info.offset) }.get(bytes)
                    samples += Sample(bytes.toList(), info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return Encoded(codec.outputFormat, samples)
            }
        } finally {
            codec.release()
        }
    }

    private companion object {
        const val WIDTH = 320
        const val HEIGHT = 240
        const val RATE = 44_100
        const val PCM_BYTES = 2048
        const val WAIT_US = 10_000L
    }
}
