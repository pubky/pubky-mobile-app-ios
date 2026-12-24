package app.pubky.debug

import app.pubky.rustadapter.GrantException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Collections

/**
 * What the [ScriptedAccount] has on its homeserver, by address, in one [file], so that the process after this one finds it. [fails] says which
 * write it refuses, once; every other is taken. Nothing is sent.
 */
class ScriptedHomeserver(private val file: File, private val fails: ScriptedOnboarding, private val ioDispatcher: CoroutineDispatcher) {
    private val lock = Mutex()
    private val files = MapSerializer(String.serializer(), String.serializer())
    private var hasFailed = false

    /** The address of each file asked to be stored, in order, whatever came of it. */
    val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())

    suspend fun read(url: String): String? = locked { stored()[url] }

    suspend fun list(directory: String): List<String> = locked { stored().keys.filter { it.startsWith(directory) } }

    suspend fun write(url: String, text: String) = locked {
        asked += url
        val isRefused = when (fails) {
            ScriptedOnboarding.PROFILE_FAILS -> "/profile" in url
            ScriptedOnboarding.FOLLOW_FAILS -> "/follow" in url
            else -> false
        }
        if (isRefused && !hasFailed) {
            hasFailed = true
            throw GrantException.Network()
        }
        store(stored() + (url to text))
    }

    suspend fun delete(url: String) = locked {
        val before = stored()
        if (url !in before) throw GrantException.NotFound()
        store(before - url)
    }

    suspend fun clear() = locked {
        file.delete()
        Unit
    }

    private fun stored(): Map<String, String> = if (file.isFile) Json.decodeFromString(files, file.readText()) else emptyMap()

    private fun store(all: Map<String, String>) {
        file.parentFile?.mkdirs()
        file.writeText(Json.encodeToString(files, all))
    }

    private suspend fun <T> locked(body: () -> T): T = lock.withLock { withContext(ioDispatcher) { body() } }
}
