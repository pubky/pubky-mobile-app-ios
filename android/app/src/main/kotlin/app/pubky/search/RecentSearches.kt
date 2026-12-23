package app.pubky.search

import android.content.Context
import app.pubky.nexus.NexusPolicy
import app.pubky.session.AccountFiles
import app.pubky.session.decodeRecord
import app.pubky.session.string
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File

/**
 * What one login searched for, the newest first: a text, or a tag with its `#`. iOS's `SearchModel.recent`, shared by every
 * search of the login. On the main thread.
 */
class RecentSearches internal constructor(private val saved: Saved? = null) {
    /** Where they are kept on the device. */
    internal interface Saved {
        suspend fun read(): List<String>

        suspend fun write(terms: List<String>)
    }

    private val mutableTerms = MutableStateFlow(emptyList<String>())
    val terms: StateFlow<List<String>> = mutableTerms.asStateFlow()

    /** One change after the other, each made to what the one before left. */
    private val lock = Mutex()
    private var isLoaded = saved == null

    suspend fun load() = lock.withLock { loadOnce() }

    /** Puts [term] first, in place of the same one in any case. */
    suspend fun remember(term: String) = change { terms ->
        (listOf(term) + terms.filterNot { it.equals(term, ignoreCase = true) }).take(NexusPolicy.RECENT_SEARCHES)
    }

    suspend fun clear() = change { emptyList() }

    private suspend fun change(change: (List<String>) -> List<String>) = lock.withLock {
        loadOnce()
        mutableTerms.value = change(mutableTerms.value)
        saved?.write(mutableTerms.value)
    }

    private suspend fun loadOnce() {
        if (isLoaded) return
        mutableTerms.value = saved?.read().orEmpty()
        isLoaded = true
    }
}

/**
 * The searches of each account, on this device only: iOS's `recentSearches.<pubky>` in `UserDefaults`. As there, an explicit sign-out removes
 * every account's ([app.pubky.account.AccountGraph]); a login that ends by itself, and another account signing in, leave them. A file that
 * is damaged, cannot be read or names another account counts as none, and a write that fails is dropped. One instance per process.
 */
class RecentSearchStore(directory: File, ioDispatcher: CoroutineDispatcher = Dispatchers.IO) {
    /** Under `noBackupFilesDir`, as the session is: left out of cloud backup and device transfer. */
    constructor(context: Context) : this(File(context.noBackupFilesDir, "recent-searches"))

    private val files = AccountFiles(directory, ioDispatcher)
    private val lock = Mutex()
    private var removals = 0

    /** [pubky]'s, for a login that starts now: once a sign-out has removed them all, what is left of it writes nothing more. */
    fun of(pubky: String): RecentSearches {
        val login = removals
        return RecentSearches(object : RecentSearches.Saved {
            override suspend fun read(): List<String> = files.read(pubky) { decode(it, pubky) }.orEmpty()

            override suspend fun write(terms: List<String>) = lock.withLock {
                if (login == removals) files.write(pubky) { encode(terms, pubky) }
            }
        })
    }

    suspend fun removeAll() {
        removals += 1
        lock.withLock { files.removeAll() }
    }

    private companion object {
        fun encode(terms: List<String>, pubky: String): ByteArray = buildJsonObject {
            put("pubky", pubky)
            putJsonArray("terms") { terms.forEach { add(it) } }
        }.toString().encodeToByteArray()

        fun decode(bytes: ByteArray, pubky: String): List<String>? {
            val json = decodeRecord(bytes) ?: return null
            if (json.string("pubky") != pubky) return null
            val terms = json["terms"] as? JsonArray ?: return null
            return terms.map { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: return null }.take(NexusPolicy.RECENT_SEARCHES)
        }
    }
}
