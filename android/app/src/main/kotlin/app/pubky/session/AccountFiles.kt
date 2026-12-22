package app.pubky.session

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * One unencrypted file per account in [directory], for what is no credential. A file is replaced whole or not at all; what cannot be
 * read is none, and what cannot be written is dropped.
 *
 * One instance per directory. Its lock is fair and is asked for before anything suspends, so a removal called after a write
 * also runs after it.
 */
internal class AccountFiles(private val directory: File, private val ioDispatcher: CoroutineDispatcher) {
    private val lock = Mutex()

    suspend fun <T> read(pubky: String, decode: (ByteArray) -> T?): T? = locked {
        try {
            decode(Files.readAllBytes(file(pubky).toPath()))
        } catch (_: IOException) {
            null
        }
    }

    suspend fun write(pubky: String, encode: () -> ByteArray): Unit = locked {
        try {
            Files.createDirectories(directory.toPath())
            val temporary = File(directory, "$pubky.tmp")
            FileOutputStream(temporary).use {
                it.write(encode())
                it.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                file(pubky).toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: IOException) {
            // Dropped.
        }
    }

    suspend fun remove(pubky: String): Unit = locked { remove { it.nameWithoutExtension == pubky } }

    suspend fun removeOthers(pubky: String): Unit = locked { remove { it != file(pubky) } }

    suspend fun removeAll(): Unit = locked { remove { true } }

    private fun remove(which: (File) -> Boolean) {
        directory.listFiles()?.filter(which)?.forEach { it.delete() }
    }

    private suspend fun <R> locked(block: () -> R): R = lock.withLock { withContext(ioDispatcher) { block() } }

    /** A pubky is z-base-32, so it is a safe file name. */
    private fun file(pubky: String) = File(directory, "$pubky.json")
}
