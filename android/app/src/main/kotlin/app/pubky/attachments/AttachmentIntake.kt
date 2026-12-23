package app.pubky.attachments

import app.pubky.attachments.AttachmentRefusal.EMPTY
import app.pubky.attachments.AttachmentRefusal.FILE_LOAD_FAILED
import app.pubky.attachments.AttachmentRefusal.FILE_TOO_LARGE
import app.pubky.attachments.AttachmentRefusal.PHOTO_LOAD_FAILED
import app.pubky.attachments.AttachmentRefusal.PICTURE_TOO_LARGE
import app.pubky.attachments.AttachmentRefusal.UNSUPPORTED_TYPE
import app.pubky.attachments.AttachmentTypes.Category
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Which picker an item came from. A video of the photo library has none yet: it would be uploaded with its place in it. */
enum class PickOrigin { PHOTO_LIBRARY, DOCUMENTS }

/**
 * What a pick becomes in the draft, or why it is refused: iOS's `AttachmentPick.document` and `AttachmentIntake`. The checks are web's
 * in its order: could it be loaded, its type, its size.
 *
 * - The item is copied once into the [scratch] and read from there ever after, so what was checked is what is uploaded. The copy stops at
 *   the first byte over the limit, whatever the provider declared.
 * - A photo goes by its bytes and its name is never asked for.
 * - A document goes by its name first, and is refused at once when the name or the declared size rules it out. A picture under any allowed
 *   name is treated as a photo, so that it is sanitized; an SVG or an animated WebP, which cannot be, is refused.
 *
 * A caller that is cancelled gets its cancellation at once, even while the provider hangs, and no file is left. Of a refused pick none is
 * left either. After a [AttachmentScratch.purge] a pick that was under way, at whatever point, is a failed load.
 *
 * Calls to providers run on [providerDispatcher], [PROVIDER_CALLS] at a time in the whole process, and one that never returns keeps its place.
 * They hold up later picks, which can be cancelled as they wait, but no other work of the app.
 */
class AttachmentIntake(
    private val scratch: AttachmentScratch,
    /** For this app's own files. Never the providers' one: a deletion must not wait for them. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val providerDispatcher: CoroutineDispatcher = PROVIDERS,
) {
    suspend fun accept(content: PickedContent, origin: PickOrigin): IntakeResult {
        // Before the provider is asked anything: a purge while it thinks is one of this pick too.
        val generation = scratch.generation
        val result = when (origin) {
            PickOrigin.PHOTO_LIBRARY -> photo(content, generation)
            PickOrigin.DOCUMENTS -> document(content, generation)
        }
        // A provider can also hold up the end, once the copy is whole. The purge has deleted it.
        if (scratch.generation != generation) {
            return IntakeResult.Refused(if (origin == PickOrigin.PHOTO_LIBRARY) PHOTO_LOAD_FAILED else FILE_LOAD_FAILED)
        }
        return result
    }

    private suspend fun photo(content: PickedContent, generation: Int): IntakeResult {
        val copy = stage(content, PicturePreparer.MAX_RAW_BYTES, generation) ?: return IntakeResult.Refused(PHOTO_LOAD_FAILED)
        return if (PictureType.of(copy.header) == null) refuse(copy, UNSUPPORTED_TYPE) else picture(copy)
    }

    private suspend fun document(content: PickedContent, generation: Int): IntakeResult {
        val declared = abandonable(content) { content.declared() } ?: return IntakeResult.Refused(FILE_LOAD_FAILED)
        // Only ever a label, but a label that is no path either.
        val name = declared.name.orEmpty().substringAfterLast('/')
        val category = AttachmentTypes.category(name) ?: return IntakeResult.Refused(UNSUPPORTED_TYPE)
        val (limit, tooLarge) = when (category) {
            Category.Picture -> PicturePreparer.MAX_RAW_BYTES to PICTURE_TOO_LARGE
            is Category.File -> AttachmentTypes.MAX_FILE_BYTES to FILE_TOO_LARGE
        }
        if (declared.size != null && declared.size > limit) return IntakeResult.Refused(tooLarge)

        val copy = stage(content, limit, generation) ?: return IntakeResult.Refused(FILE_LOAD_FAILED)
        return when {
            PictureType.of(copy.header) != null -> picture(copy)
            AttachmentTypes.isUnsanitizablePicture(copy.header) -> refuse(copy, UNSUPPORTED_TYPE)
            // Named like a picture, but none.
            category !is Category.File -> refuse(copy, UNSUPPORTED_TYPE)
            copy.byteCount == 0L -> refuse(copy, EMPTY)
            copy.isCutOff -> refuse(copy, FILE_TOO_LARGE)
            else -> IntakeResult.Taken(PreparedAttachment(copy.file, name, category.mimeType, copy.byteCount))
        }
    }

    private suspend fun picture(copy: StagedCopy): IntakeResult =
        if (copy.isCutOff || copy.byteCount > PicturePreparer.MAX_RAW_BYTES) {
            refuse(copy, PICTURE_TOO_LARGE)
        } else {
            IntakeResult.Taken(OriginalPicture(copy.file))
        }

    private suspend fun refuse(copy: StagedCopy, reason: AttachmentRefusal): IntakeResult {
        withContext(NonCancellable + ioDispatcher) { scratch.remove(copy.file) }
        return IntakeResult.Refused(reason)
    }

    /** Null when it could not be loaded, for whatever reason. */
    private suspend fun stage(content: PickedContent, limit: Long, generation: Int): StagedCopy? {
        val copying = Copying(limit, generation)
        return abandonable(content, copying::abandon) { copying.run(content) }
    }

    /**
     * [call], which may never return, on a thread of [providerDispatcher]: when the caller is cancelled that thread is left behind, to end whenever the
     * provider lets it, and [onAbandon] sees to it that it leaves nothing. A failure of [call] is null.
     */
    private suspend fun <T> abandonable(content: PickedContent, onAbandon: () -> Unit = {}, call: () -> T?): T? {
        val work = CoroutineScope(providerDispatcher).async {
            try {
                call()
            } catch (_: Exception) {
                // What it says can hold an address, a name or a path.
                null
            }
        }
        try {
            return work.await()
        } catch (cancelled: CancellationException) {
            work.cancel()
            content.cancel()
            onAbandon()
            throw cancelled
        }
    }

    /** One copy, and the end of it from either side. */
    private inner class Copying(private val limit: Long, private val generation: Int) {
        private var file: File? = null
        private var isAbandoned = false

        fun run(content: PickedContent): StagedCopy {
            try {
                return content.open().use { input ->
                    val header = ByteArray(AttachmentTypes.HEADER_BYTES)
                    val buffer = ByteArray(BUFFER_BYTES)
                    var total = 0L
                    var isCutOff = false
                    create().use { output ->
                        while (true) {
                            // One byte over the limit is enough to know.
                            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - total + 1).toInt())
                            if (count < 0) break
                            isCutOff = total + count > limit
                            if (isCutOff) break
                            if (total < header.size) buffer.copyInto(header, total.toInt(), 0, minOf(count, header.size - total.toInt()))
                            output.write(buffer, 0, count)
                            total += count
                        }
                    }
                    finished(StagedCopy(checkNotNull(file), total, isCutOff, header.copyOf(minOf(total, header.size.toLong()).toInt())))
                }
            } catch (error: Exception) {
                abandon()
                throw error
            }
        }

        @Synchronized
        private fun create(): OutputStream {
            if (isAbandoned) throw IOException()
            val (file, output) = scratch.create(generation)
            this.file = file
            return output
        }

        private fun finished(copy: StagedCopy): StagedCopy {
            // False also when a purge took the file away.
            if (!copy.file.setReadOnly()) throw IOException()
            return copy
        }

        @Synchronized
        fun abandon() {
            isAbandoned = true
            file?.let(scratch::remove)
        }
    }

    private class StagedCopy(
        val file: File,
        val byteCount: Long,
        /** There was more than the limit: [file] holds the start only. */
        val isCutOff: Boolean,
        val header: ByteArray,
    )

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
        const val PROVIDER_CALLS = 4

        /** Threads beside the 64 of [Dispatchers.IO], not some of them: that is how a limited view of it works. One view for every intake. */
        val PROVIDERS = Dispatchers.IO.limitedParallelism(PROVIDER_CALLS)
    }
}
