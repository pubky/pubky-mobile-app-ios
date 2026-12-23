package app.pubky.session

import android.annotation.SuppressLint
import android.security.KeyStoreException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What a file is for. Written in its header, authenticated, and part of its keys' names. */
internal enum class RecordPurpose(val id: Byte, val fileName: String, val keyPrefix: String) {
    SESSION(1, "session", "app.pubky.session."),
    PENDING_FLOW(2, "pending-flow", "app.pubky.pending-flow."),
    PENDING_INVITE(3, "pending-invite", "app.pubky.pending-invite."),
}

/** AES keys by name: the Android Keystore ([AndroidKeystoreKeys]), or a fake in the JVM tests. Any call may throw. */
internal interface KeySource {
    /** Null only when there is certainly no such key. */
    fun load(name: String): SecretKey?

    fun create(name: String): SecretKey
    fun delete(name: String)
    fun deleteAll(prefix: String)

    /** What one error (not its causes) says about the key. */
    fun describe(error: Throwable): KeyError
}

/** [invalidated]: the Keystore refused the key for good. [code]: its public error code, where Android gives one. */
internal data class KeyError(val invalidated: Boolean = false, val code: Int? = null)

internal sealed interface RecordRead {
    data object Absent : RecordRead
    class Found(val plaintext: ByteArray) : RecordRead
    data class Undecryptable(val loss: RecordLoss) : RecordRead
    data class Unavailable(val failure: StoreFailure) : RecordRead
}

/**
 * One record in one file, encrypted with AES-256-GCM under a key from [keys].
 *
 * Layout: `PKR1`, the [purpose]'s byte, the 16-byte ID of the key, the 12-byte IV, then the ciphertext with its 16-byte
 * tag. Everything before the ciphertext is authenticated with it.
 *
 * - A write encrypts under the key the current file names, if that key still works, and otherwise under a new key with a
 *   new name. It never generates over an existing name: Android 9 to 11 delete the old key before they make the new
 *   one, so a failure there would lose a record that was still readable.
 * - The new file is written beside the old one, synced, and renamed over it. Anything that fails before the rename leaves
 *   the old file and its key as they were.
 * - Reading changes nothing, on disk or in the Keystore.
 *
 * One lock orders every operation of every instance in the process. Work runs on [ioDispatcher] and does not suspend once
 * started.
 */
internal class EncryptedRecordFile(
    private val directory: File,
    private val purpose: RecordPurpose,
    private val keys: KeySource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val file = File(directory, purpose.fileName)

    /** One fixed name, so what a killed process left behind is replaced by the next write. */
    private val temporary = File(directory, "${purpose.fileName}.tmp")

    suspend fun read(): RecordRead = locked {
        val bytes = try {
            Files.readAllBytes(file.toPath())
        } catch (_: NoSuchFileException) {
            return@locked RecordRead.Absent
        } catch (error: IOException) {
            return@locked RecordRead.Unavailable(fileFailure(error))
        }
        val header = Header.parse(bytes, purpose) ?: return@locked RecordRead.Undecryptable(RecordLoss.DAMAGED)
        // Any error, whatever its type: the Keystore also reports failures as unchecked exceptions.
        try {
            val key = keys.load(keyName(header.keyId)) ?: return@locked RecordRead.Undecryptable(RecordLoss.KEY_LOST)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, header.iv))
            cipher.updateAAD(bytes, 0, HEADER_BYTES)
            RecordRead.Found(cipher.doFinal(bytes, HEADER_BYTES, bytes.size - HEADER_BYTES))
        } catch (error: Exception) {
            when (val loss = lossFrom(error, keys::describe)) {
                null -> RecordRead.Unavailable(keystoreFailure(error))
                else -> RecordRead.Undecryptable(loss)
            }
        }
    }

    suspend fun write(plaintext: ByteArray): Unit = locked {
        val existing = existingKeyId()
        val sealed = existing?.let { sealWithExistingKey(it, plaintext) }
        if (sealed != null) {
            replaceFile(sealed)
        } else {
            val keyId = ByteArray(KEY_ID_BYTES).also(random::nextBytes)
            var saved = false
            try {
                replaceFile(keystore { seal(keys.create(keyName(keyId)), keyId, plaintext) })
                saved = true
            } finally {
                if (!saved) bestEffort { keys.delete(keyName(keyId)) }
            }
        }
    }

    /**
     * The file first: once it is gone there is no record, whatever happens next. Its keys follow, best effort, so that a
     * copy of the file cannot be read either; a key that cannot be deleted now goes with the next delete that can.
     */
    suspend fun delete(): Unit = locked {
        try {
            Files.deleteIfExists(file.toPath())
            bestEffort { Files.deleteIfExists(temporary.toPath()) }
            syncDirectory()
        } catch (error: IOException) {
            throw SessionStoreException(fileFailure(error))
        }
        bestEffort { keys.deleteAll(purpose.keyPrefix) }
    }

    private suspend fun <R> locked(block: () -> R): R = lock.withLock { withContext(ioDispatcher) { block() } }

    private fun keyName(keyId: ByteArray): String =
        purpose.keyPrefix + keyId.joinToString("") { "%02x".format(it) }

    /** Null when there is no file, or none that names a key: the write then takes a new key. */
    private fun existingKeyId(): ByteArray? = try {
        Header.parse(Files.readAllBytes(file.toPath()), purpose)?.keyId
    } catch (_: IOException) {
        null
    }

    /** Null when the key is gone for good; throws when it only cannot be used right now. */
    private fun sealWithExistingKey(keyId: ByteArray, plaintext: ByteArray): ByteArray? = try {
        keys.load(keyName(keyId))?.let { seal(it, keyId, plaintext) }
    } catch (error: Exception) {
        if (lossFrom(error, keys::describe) == null) throw SessionStoreException(keystoreFailure(error))
        null
    }

    private fun seal(key: SecretKey, keyId: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // The IV is the Keystore's own choice: its keys refuse one from the caller.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV_BYTES)
        val header = MAGIC + purpose.id + keyId + cipher.iv
        cipher.updateAAD(header)
        return header + cipher.doFinal(plaintext)
    }

    private fun replaceFile(bytes: ByteArray) {
        try {
            Files.createDirectories(directory.toPath())
            FileOutputStream(temporary).use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (error: IOException) {
            bestEffort { Files.deleteIfExists(temporary.toPath()) }
            throw SessionStoreException(fileFailure(error))
        }
        syncDirectory()
    }

    /**
     * Asks for a rename or delete to reach the disk now, so that a power cut is less likely to undo it. Best effort: the
     * change has already happened, and an error here is ignored, so this is no guarantee.
     */
    private fun syncDirectory() = bestEffort {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    private inline fun bestEffort(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            // Nothing the caller could act on: see each use.
        }
    }

    private inline fun <R> keystore(block: () -> R): R = try {
        block()
    } catch (error: Exception) {
        throw SessionStoreException(keystoreFailure(error))
    }

    private fun fileFailure(error: IOException) = StoreFailure(StoreFailure.Source.FILE, error.javaClass.simpleName)

    private fun keystoreFailure(error: Exception) = StoreFailure(
        StoreFailure.Source.KEYSTORE,
        error.javaClass.simpleName,
        error.chain().firstNotNullOfOrNull { keys.describe(it).code },
    )

    private class Header(val keyId: ByteArray, val iv: ByteArray) {
        companion object {
            /** Null when [bytes] is too short, or is not a file of this layout and [purpose]. */
            fun parse(bytes: ByteArray, purpose: RecordPurpose): Header? {
                if (bytes.size < HEADER_BYTES + TAG_BYTES) return null
                val prefix = MAGIC + purpose.id
                if (!bytes.copyOf(prefix.size).contentEquals(prefix)) return null
                val ivStart = prefix.size + KEY_ID_BYTES
                return Header(bytes.copyOfRange(prefix.size, ivStart), bytes.copyOfRange(ivStart, HEADER_BYTES))
            }
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_ID_BYTES = 16
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val HEADER_BYTES = 4 + 1 + KEY_ID_BYTES + IV_BYTES
        val MAGIC = "PKR1".encodeToByteArray()
        val random = SecureRandom()
        val lock = Mutex()
    }
}

/**
 * The [RecordLoss] that [error] or one of its causes proves, or null when it proves none and the operation is worth
 * trying again. Only these prove one: a failed authentication tag, the Keystore's "permanently invalidated", and its public
 * codes for a key that does not exist or is corrupted. Everything else, known or not, is temporary.
 */
@SuppressLint("InlinedApi") // Compile-time constants, compared with a code that is null before API 33.
internal fun lossFrom(error: Throwable, describe: (Throwable) -> KeyError): RecordLoss? {
    for (link in error.chain()) {
        if (link is AEADBadTagException) return RecordLoss.DAMAGED
        val keyError = describe(link)
        if (keyError.invalidated) return RecordLoss.KEY_LOST
        when (keyError.code) {
            KeyStoreException.ERROR_KEY_DOES_NOT_EXIST, KeyStoreException.ERROR_KEY_CORRUPTED -> return RecordLoss.KEY_LOST
        }
    }
    return null
}

/** The error and its causes, bounded in case they form a cycle. */
private fun Throwable.chain(): Sequence<Throwable> = generateSequence(this) { it.cause }.take(8)
