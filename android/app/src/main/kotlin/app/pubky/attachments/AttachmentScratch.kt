package app.pubky.attachments

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/**
 * The directory of the drafts' files, picked and sanitized: iOS's `MediaScratch`. It is in app-private storage that is never backed up
 * and that the system does not clear by itself, so it has to be emptied ([purge]): when the process starts, as a draft's attachments do
 * not outlive it, and at an explicit sign-out. In between a file goes when its attachment is dropped ([remove]).
 *
 * Files get random names. One instance per process, [of]: a [purge] also stops the copies under way, which only the same instance knows of.
 */
class AttachmentScratch internal constructor(
    private val directory: File,
    /** A test's full disk. */
    private val openFile: (File) -> OutputStream = ::FileOutputStream,
) {
    /** Counts the purges: what was begun before one must not leave a file after it. */
    @get:Synchronized
    internal var generation = 0
        private set

    /** A new file, already there and open. Throws [IOException], leaving nothing, also when there was a [purge] since [generation]. */
    @Synchronized
    internal fun create(generation: Int, extension: String? = null): Pair<File, OutputStream> {
        if (generation != this.generation) throw IOException()
        directory.mkdirs()
        val name = UUID.randomUUID().toString().replace("-", "")
        val file = File(directory, if (extension == null) name else "$name.$extension")
        try {
            return file to openFile(file)
        } catch (error: IOException) {
            file.delete()
            throw error
        }
    }

    /** Whether [file] is one of this directory's. */
    fun contains(file: File): Boolean = file.canonicalFile.parentFile == directory.canonicalFile

    /** Deletes a file of this directory, and no other. */
    fun remove(file: File) {
        if (contains(file)) file.delete()
    }

    /** Deletes every file, and lets nothing that is under way add one. */
    @Synchronized
    fun purge() {
        generation += 1
        directory.listFiles()?.forEach { it.delete() }
    }

    companion object {
        /** Under `noBackupFilesDir`. */
        private const val DIRECTORY = "attachments"

        private var instance: AttachmentScratch? = null

        /** The process's one. */
        @Synchronized
        fun of(context: Context): AttachmentScratch =
            instance ?: AttachmentScratch(File(context.noBackupFilesDir, DIRECTORY)).also { instance = it }
    }
}
