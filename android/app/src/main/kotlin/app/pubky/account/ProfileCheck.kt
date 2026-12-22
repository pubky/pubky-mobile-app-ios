package app.pubky.account

import android.content.Context
import app.pubky.rustadapter.PublicReadException
import app.pubky.rustadapter.PublicReads
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Whether an account's homeserver has its `profile.json`: iOS `ProfilePresence`. */
enum class ProfilePresence {
    EXISTS,

    /** The homeserver answered 404. */
    MISSING,

    /** Neither: it could not be read, or the answer was not understood. */
    UNKNOWN,
}

/**
 * Asks whether an account has a social v1 profile: iOS `PubkyAuthService.profilePresence`. A file that is there is a
 * profile, whatever it holds. [get] is [PublicReads.get], or a test's stand-in for it.
 */
class ProfileReader(private val get: suspend (url: String) -> String) {
    constructor(reads: PublicReads) : this(reads::get)

    suspend fun presence(pubky: String): ProfilePresence = try {
        get("pubky://$pubky/pub/social/v1/profile.json")
        ProfilePresence.EXISTS
    } catch (_: PublicReadException.NotFound) {
        ProfilePresence.MISSING
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        ProfilePresence.UNKNOWN
    }
}

/**
 * The accounts whose profile was seen, so that later launches do not ask again: iOS `AccountDefaults.profileExistsKey`. One
 * empty file each. A mark that cannot be read or written counts as none, which costs one read. An explicit sign-out
 * removes them all; a refused session leaves them. One instance per process.
 */
class ProfileMarkStore(
    private val directory: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Under `noBackupFilesDir`, as the session is: left out of cloud backup and device transfer. */
    constructor(context: Context) : this(File(context.noBackupFilesDir, "profile-exists"))

    private val lock = Mutex()

    suspend fun isMarked(pubky: String): Boolean = locked { file(pubky).isFile }

    suspend fun mark(pubky: String): Unit = locked {
        try {
            directory.mkdirs()
            file(pubky).createNewFile()
        } catch (_: IOException) {
            // The next launch asks again.
        }
    }

    /** For an explicit sign-out and nothing else. */
    suspend fun removeAll(): Unit = locked {
        directory.listFiles()?.forEach { it.delete() }
    }

    private suspend fun <R> locked(block: () -> R): R = lock.withLock { withContext(ioDispatcher) { block() } }

    /** A pubky is z-base-32, so it is a safe file name. */
    private fun file(pubky: String) = File(directory, pubky)
}
