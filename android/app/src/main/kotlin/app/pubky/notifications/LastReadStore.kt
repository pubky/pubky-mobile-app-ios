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
 * This device's read mark of each account: iOS's `notifications.lastSeen.<pubky>` in `UserDefaults`. As there, only an explicit sign-out removes
 * them, and then every account's ([app.pubky.account.AccountEngine]). A login that ends any other way, such as by a refused grant, and a start
 * without a session leave them. A file that is damaged, cannot be read or names another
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

    /**
     * [pubky]'s, for a login that starts now. Once that has ended, by [isCurrent], or the marks have all been removed, what is left of it writes
     * nothing more: the mark may be the next login's by then.
     */
    fun of(pubky: String, isCurrent: () -> Boolean = { true }): Saved {
        val login = removals
        return object : Saved {
            override suspend fun read(): Long? = files.read(pubky) { bytes ->
                decodeRecord(bytes)?.takeIf { it.string("pubky") == pubky }?.long("lastSeen")
            }

            override suspend fun write(mark: Long) = lock.withLock {
                if (login == removals && isCurrent()) {
                    files.write(pubky) { buildJsonObject { put("pubky", pubky); put("lastSeen", mark) }.toString().encodeToByteArray() }
                }
            }
        }
    }

    /** For an explicit sign-out and nothing else. */
    suspend fun removeAll() {
        removals += 1
        lock.withLock { files.removeAll() }
    }
}
