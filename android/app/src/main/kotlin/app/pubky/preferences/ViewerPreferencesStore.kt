package app.pubky.preferences

import android.content.Context
import app.pubky.session.boolean
import app.pubky.session.decodeRecord
import app.pubky.session.long
import app.pubky.session.string
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** What is known of one account's preferences. A half is null until it has been read once. */
data class SavedPreferences(val settings: ViewerSettings? = null, val mutes: Set<String>? = null)

/**
 * This device's copy of each account's [SavedPreferences], one file per account: iOS `UserDefaultsPreferencesStore`. It holds
 * no credential, so it is not encrypted. A copy that is damaged, cannot be read or names another account counts as none,
 * and a write that fails is dropped.
 *
 * One instance per process. Its lock is fair and is asked for before anything suspends, so a removal called after a write
 * also runs after it.
 */
class ViewerPreferencesStore(
    private val directory: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Under `noBackupFilesDir`, as the session is: left out of cloud backup and device transfer. */
    constructor(context: Context) : this(File(context.noBackupFilesDir, "viewer-preferences"))

    private val lock = Mutex()

    suspend fun read(pubky: String): SavedPreferences? = locked {
        try {
            ViewerPreferencesCoding.decode(Files.readAllBytes(file(pubky).toPath()), pubky)
        } catch (_: IOException) {
            null
        }
    }

    suspend fun write(pubky: String, preferences: SavedPreferences): Unit = locked {
        try {
            Files.createDirectories(directory.toPath())
            val temporary = File(directory, "$pubky.tmp")
            FileOutputStream(temporary).use {
                it.write(ViewerPreferencesCoding.encode(preferences, pubky))
                it.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                file(pubky).toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: IOException) {
            // The homeserver has it all: the next read brings it back.
        }
    }

    /** Removes every account's copy but [pubky]'s. */
    suspend fun removeOthers(pubky: String): Unit = locked { remove { it != file(pubky) } }

    /** For an explicit sign-out and nothing else. */
    suspend fun removeAll(): Unit = locked { remove { true } }

    private fun remove(which: (File) -> Boolean) {
        directory.listFiles()?.filter(which)?.forEach { it.delete() }
    }

    private suspend fun <R> locked(block: () -> R): R = lock.withLock { withContext(ioDispatcher) { block() } }

    /** A pubky is z-base-32, so it is a safe file name. */
    private fun file(pubky: String) = File(directory, "$pubky.json")
}

internal object ViewerPreferencesCoding {
    fun encode(preferences: SavedPreferences, pubky: String): ByteArray = buildJsonObject {
        put("pubky", pubky)
        preferences.settings?.let {
            putJsonObject("settings") {
                put("blursModerated", it.blursModerated)
                put("updatedAt", it.updatedAt)
                put("version", it.version)
                put("confirmsLinks", it.confirmsLinks)
            }
        }
        preferences.mutes?.let { mutes -> putJsonArray("mutes") { mutes.forEach { add(it) } } }
    }.toString().encodeToByteArray()

    /**
     * Null unless it is [pubky]'s and every field is what [encode] writes. This is the app's own file, so unlike a settings
     * document nothing in it is made up for: a guess could show whom the viewer muted.
     */
    fun decode(bytes: ByteArray, pubky: String): SavedPreferences? {
        val json = decodeRecord(bytes) ?: return null
        if (json.string("pubky") != pubky) return null
        val settings = json["settings"]?.takeIf { it != JsonNull }?.let {
            settings(it as? JsonObject ?: return null) ?: return null
        }
        val mutes = json["mutes"]?.takeIf { it != JsonNull }?.let { element ->
            (element as? JsonArray ?: return null).mapTo(mutableSetOf()) {
                (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: return null
            }
        }
        return SavedPreferences(settings, mutes)
    }

    private fun settings(json: JsonObject): ViewerSettings? = ViewerSettings(
        blursModerated = json.boolean("blursModerated") ?: return null,
        updatedAt = json.long("updatedAt") ?: return null,
        version = json.long("version") ?: return null,
        // Not in the copies of builds that did not read it yet: on, until the homeserver has answered.
        confirmsLinks = if ("confirmsLinks" in json) json.boolean("confirmsLinks") ?: return null else true,
    )
}
