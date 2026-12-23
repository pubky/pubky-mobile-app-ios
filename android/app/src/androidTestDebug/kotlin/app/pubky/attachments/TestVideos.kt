package app.pubky.attachments

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/** Videos of the platform's own encoders and muxer. The picture and the sound are made here. */
internal object TestVideos {
    const val WIDTH = 320
    const val HEIGHT = 240
    private const val RATE = 44_100
    private const val PCM_BYTES = 2048
    private const val WAIT_US = 10_000L

    /** What the muxer writes the place as begins with this. */
    const val PLACE = "+47.3"

    data class Sample(val bytes: List<Byte>, val timeUs: Long, val flags: Int)

    private class Encoded(val format: MediaFormat, val samples: List<Sample>)

    /** Writes a video of about [seconds] with a sound to [file]: turned, and with a place. */
    fun record(file: File, seconds: Int = 1) {
        val video = encode(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 300_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 15)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            },
            inputs = 5 + 15 * seconds,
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
            inputs = 7 + 43 * seconds,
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
}
