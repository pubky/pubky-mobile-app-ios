package app.pubky.attachments

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.CoroutineContext

/** Why a video of the photo library cannot be uploaded without its metadata: iOS's `VideoRemuxError`. */
class VideoCleaningException(val reason: Reason) : Exception() {
    enum class Reason {
        /** Over [AttachmentTypes.MAX_FILE_BYTES]. */
        TOO_LARGE,

        /** Something else, or a QuickTime movie. */
        NOT_MP4,

        /** It has something [VideoCleaner] does not know, and so cannot show to be clean or cannot keep. */
        UNSUPPORTED,

        /** It contradicts itself, or is not all there. */
        DAMAGED,

        /** It could not be read, or its copy not written. */
        FAILED,
    }
}

internal fun unsupported(): Nothing = throw VideoCleaningException(VideoCleaningException.Reason.UNSUPPORTED)

internal fun damaged(): Nothing = throw VideoCleaningException(VideoCleaningException.Reason.DAMAGED)

/**
 * Makes the MP4 that is uploaded from a video of the photo library: iOS's `VideoRemuxer`, without the platform's muxer, which tags every file with
 * the phone's Android version.
 *
 * It writes a new file and copies no box as it is. What the new file holds is one of these:
 * - constants, for all that names no one: brands, handlers, times of creation (0), language;
 * - numbers with a meaning known here, each read from its field and written to its own: timing, edits, sync samples, rotation, sizes, colour. Those
 *   that contradict the format or each other are refused; that a number is no message in disguise is not shown;
 * - the decoder's configuration ([SampleEntries]): its header is checked, and its parameter sets are told by type and length but not read;
 * - the samples of one video track and at most one audio track, byte for byte. Those of a video have to be units of its codec from end to
 *   end, which finds most tables that lead to other bytes of the file, but not other bytes that look like a unit. Audio has no such structure.
 *
 * So the metadata boxes that phones and apps write are not looked for: they have no way in. What changes how the video is decoded and is not known
 * here is a refusal. What is inside the encoded video itself (SEI messages, and whatever a parameter set holds) stays, as on iOS.
 *
 * The file is another app's: every size, count and offset is checked against it before it is used, no table is longer than [Mp4Movie.MAX_SAMPLES], and the samples
 * go through one small buffer. One video at a time.
 */
class VideoCleaner(private val scratch: AttachmentScratch, private val dispatcher: CoroutineDispatcher = Dispatchers.IO) {
    private val oneAtATime = Mutex()

    /**
     * The clean video, in a read-only file of its own in the scratch. [staged] is never deleted, as on iOS: it is the caller's. After a
     * [VideoCleaningException], a cancellation or a [AttachmentScratch.purge] nothing else is there.
     */
    suspend fun clean(staged: File): File {
        var written: File? = null
        return try {
            oneAtATime.withLock {
                withContext(dispatcher) { clean(staged, scratch.generation, coroutineContext).also { written = it } }
            }
        } catch (error: Throwable) {
            // Also when the caller was cancelled as the result was on its way.
            written?.let(::discard)
            throw error
        }
    }

    private fun clean(staged: File, generation: Int, context: CoroutineContext): File = try {
        val input = RandomAccessFile(staged, "r")
        try {
            if (input.length() > AttachmentTypes.MAX_FILE_BYTES) refuse(VideoCleaningException.Reason.TOO_LARGE)
            val file = Mp4File(input)
            write(CleanMp4(Mp4Movie.read(file)), file, generation, context)
        } finally {
            // Nothing of the input is needed any more, so its end cannot fail a clean file either.
            quietly(input::close)
        }
    } catch (_: CancellationException) {
        // The caller's own, unchanged. One that a stream throws by itself is a failure like any other.
        context.ensureActive()
        refuse(VideoCleaningException.Reason.FAILED)
    } catch (_: IOException) {
        // Its text can hold the path, and so can that of whatever else a stream throws.
        refuse(VideoCleaningException.Reason.FAILED)
    } catch (_: RuntimeException) {
        refuse(VideoCleaningException.Reason.FAILED)
    }

    private fun write(clean: CleanMp4, source: Mp4File, generation: Int, context: CoroutineContext): File {
        if (clean.size > AttachmentTypes.MAX_FILE_BYTES) refuse(VideoCleaningException.Reason.TOO_LARGE)
        val (file, output) = scratch.create(generation, "mp4")
        var isKept = false
        try {
            val data = DataOutputStream(output.buffered(BUFFER_BYTES))
            clean.write(data, source) { context.ensureActive() }
            data.close()
            // False also when a purge took the file away.
            if (!file.setReadOnly()) throw IOException()
            isKept = true
            return file
        } finally {
            if (!isKept) {
                quietly(output::close)
                discard(file)
            }
        }
    }

    private fun discard(file: File) = quietly { scratch.remove(file) }

    /**
     * Whatever [end] throws, what comes after it is done. Not `use`, which would add what closing says, with the path, to a refusal or a cancellation
     * on its way.
     */
    private inline fun quietly(end: () -> Unit) {
        try {
            end()
        } catch (_: Throwable) {
        }
    }

    private fun refuse(reason: VideoCleaningException.Reason): Nothing = throw VideoCleaningException(reason)

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
    }
}
