package app.pubky.notifications

import android.content.Context
import app.pubky.session.AccountFiles
import app.pubky.session.decodeRecord
import app.pubky.session.long
import app.pubky.session.string
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * This device's read mark of each account: iOS's `notifications.lastSeen.<pubky>` in `UserDefaults`. As there, the end of a session removes every
 * account's, a sign-out or a refused grant ([app.pubky.account.AccountGraph]). A file that is damaged, cannot be read or names another
 * account counts as none, and a write that fails is dropped. One instance per process.
 */
class LastReadStore(directory: File, ioDispatcher: CoroutineDispatcher = Dispatchers.IO) {
    /** Under `noBackupFilesDir`, as the session is: left out of cloud backup and device transfer. */
    constructor(context: Context) : this(File(context.noBackupFilesDir, "notifications-last-seen"))

    /** One login's. */
    interface Saved {
        suspend fun read(): Long?

        suspend fun write(mark: Long)
    }

    private val files = AccountFiles(directory, ioDispatcher)
    private val lock = Mutex()
    private var removals = 0

    /** [pubky]'s, for a login that starts now: once they have all been removed, what is left of it writes nothing more. */
    fun of(pubky: String): Saved {
        val login = removals
        return object : Saved {
            override suspend fun read(): Long? = files.read(pubky) { bytes ->
                decodeRecord(bytes)?.takeIf { it.string("pubky") == pubky }?.long("lastSeen")
            }

            override suspend fun write(mark: Long) = lock.withLock {
                if (login == removals) {
                    files.write(pubky) { buildJsonObject { put("pubky", pubky); put("lastSeen", mark) }.toString().encodeToByteArray() }
                }
            }
        }
    }

    suspend fun removeAll() {
        removals += 1
        lock.withLock { files.removeAll() }
    }
}
