package app.pubky.nexus

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

/** A cached value with the moment it was stored, in epoch milliseconds (iOS `CacheEntry`). */
data class CacheEntry<T>(val value: T, val storedAt: Long) {
    /**
     * Whether the entry is younger than [ttl] at [now]. An entry stored after [now] (the clock was set back since) is
     * not fresh: its age is unknown, so it is shown and refreshed like a stale one. iOS counts it as fresh until the
     * clock passes it again; see [NexusCache].
     */
    fun isFresh(ttl: Duration, now: Long): Boolean {
        val age = now - storedAt
        return age >= 0 && age < ttl.inWholeMilliseconds
    }
}

/** One value to store under [key], for [NexusCache.writeAll]. */
class CacheWrite<T>(val key: String, val serializer: KSerializer<T>, val value: T)

/**
 * A record the cached pages cannot be shown without: [NexusCache.activate] hands it to [restored], and when it is missing, wipes
 * the cache and starts it at [initial]. The system may delete any file of the cache by itself.
 */
class RequiredRecord<T>(val key: String, val serializer: KSerializer<T>, val initial: T, val restored: (T) -> Unit)

/** Outcome of a local-first read: what to show now and whether a refresh is still needed (iOS `LocalFirstRead`). */
sealed interface LocalFirstRead<out T> {
    /** A fresh hit: no request is made. */
    data class Fresh<T>(val value: T) : LocalFirstRead<T>

    /** A stale hit: show it while the refresh runs. */
    data class Stale<T>(val value: T) : LocalFirstRead<T>

    data object Miss : LocalFirstRead<Nothing>

    /** The cached value, fresh or stale; null on a miss. */
    val valueOrNull: T?
        get() = when (this) {
            is Fresh -> value
            is Stale -> value
            Miss -> null
        }
}

/**
 * The local-first read cache: the iPhone app's `NexusCache` (`PubkyApp/Nexus/NexusCache.swift`), with its file
 * table ([recordFiles]). Entries are JSON files in [directory], which the app puts under
 * `Context.cacheDir` (the system may purge it), fronted by an in-memory layer bounded in bytes, least recently used out
 * first, that [trimMemory] empties. Reads never touch the network; [NexusRepository] decides when a stale entry must be
 * refreshed.
 *
 * - Every entry is one file named by the SHA-256 of its key, holding the value and the moment it was stored. A file
 *   that cannot be read or decoded (truncated, corrupt, another shape) is a miss, never a crash. A write goes to a
 *   temporary file that is then renamed over the entry, so a killed process leaves the old entry or the new one, never
 *   half of one. A failed write is dropped: it never fails the read that caused it.
 * - The cache belongs to one account and one [FORMAT] ([activate]). Until [activate] has succeeded, and after
 *   [removeAll], it reads nothing and keeps nothing. iOS reads and writes before activation too; here nothing can be
 *   read before the owner check has run.
 * - Every wipe, every change of owner and every end of a login ([endReads]) moves the [epoch] on. A write carries the epoch its fetch started in and is
 *   dropped when the epoch has moved since: an answer that arrives after the account changed or the cache was wiped is
 *   never written into the next account's cache. iOS leaves this open (its late write lands in the new account's
 *   cache, under the old viewer's keys).
 * - An entry stored "in the future" (the clock was set back) is stale, not fresh ([CacheEntry.isFresh]).
 *
 * All disk work runs on [ioDispatcher], never the caller's thread, and one [Mutex] orders every operation, as iOS's
 * actor does, so concurrent coroutines see each write whole.
 *
 * There must be exactly one live instance per [directory] in the process: the lock, the owner and the epoch belong to
 * the instance, so two instances on one directory could mix accounts. `AppContainer` creates the one of the
 * synthetic feed, and [app.pubky.account.RealAccount] the one of real accounts.
 */
class NexusCache(
    private val directory: File,
    memoryLimit: Int = DEFAULT_MEMORY_LIMIT,
    private val now: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private class MemoryEntry(val json: String, val bytes: Int, val storedAt: Long)

    private val memoryLimit = maxOf(1, memoryLimit)
    private val mutex = Mutex()

    // Guarded by [mutex]. Access order: iteration starts at the least recently used entry.
    private val memory = LinkedHashMap<String, MemoryEntry>(16, 0.75f, true)
    private var memoryBytes = 0

    /**
     * The blob of each 0.x file record of the owner's that was read since the process started, by the record's address. In memory only, and not
     * emptied by [trimMemory]: a forgotten record could let a blob go that another post still shows.
     */
    private val blobs = HashMap<String, String>()

    /** Whether the record last stored first ([writeAll]) is newer than its file, or has none: it is stored again until it is saved. */
    private var firstIsUnsaved = false

    /** The account the files belong to, once [activate] has checked them; null before, and after [removeAll]. */
    private var owner: String? = null

    private val epochCounter = AtomicLong(0)

    /**
     * Where the cache's contents stand: moved on by every wipe, change of owner and end of a login. Read it before a fetch and pass it
     * to [write] afterwards.
     */
    fun epoch(): Long = epochCounter.get()

    /**
     * The login that read and wrote so far has ended: whatever it still has out is dropped, as after a change of owner. The
     * contents stay for the same account's next [activate], whose reader gets the new epoch.
     */
    fun endReads() {
        epochCounter.incrementAndGet()
    }

    /** Whether the files are recorded as [pubky]'s, so that its [activate] would keep them. */
    suspend fun isOwnedBy(pubky: String): Boolean = locked { recordedOwner() == ownerRecord(pubky) }

    private fun recordedOwner(): String? = try {
        ownerFile.takeIf { it.isFile }?.readText()
    } catch (_: IOException) {
        null
    }

    /**
     * Ties the cache to [pubky] and [FORMAT]. Files recorded for another account, in another format, or for no known
     * owner (a wipe cut short, or files written before an owner was recorded) are wiped first, so nothing of a previous
     * account can be read under this one, even when its sign-out never finished. Local files only, no network.
     *
     * The wipe deletes the owner record first and writes the new one last, only once every entry file is gone: a wipe
     * interrupted anywhere leaves no owner, and the next activation wipes again. If the files cannot be removed, the
     * cache stays inactive (reads miss, writes are dropped) rather than serve them.
     *
     * Returns the [epoch] as this activation left it, read in the same locked step: a caller that keeps it as its own
     * (as [NexusReader] does) never takes the epoch of another account's activation that ran just after.
     *
     * [required] is read, or started, in the same step ([RequiredRecord]), unless this account's is still unsaved ([writeAll]).
     */
    suspend fun activate(pubky: String, required: RequiredRecord<*>? = null): Long = locked {
        val record = ownerRecord(pubky)
        if (owner != pubky) {
            owner = null
            epochCounter.incrementAndGet()
        }
        if (recordedOwner() == record) {
            removeTemporaryFiles()
            owner = pubky
        } else {
            owner = null
            if (wipe() && writeAtomically(ownerFile, record.encodeToByteArray())) owner = pubky
        }
        // While it is unsaved its caller holds a newer one than the file.
        if (required != null && !firstIsUnsaved) restore(required, pubky)
        epochCounter.get()
    }

    private fun <T> restore(required: RequiredRecord<T>, pubky: String) {
        val saved = readLocked(required.key, required.serializer)
        if (saved == null) {
            owner = null
            if (wipe() && writeAtomically(ownerFile, ownerRecord(pubky).encodeToByteArray())) owner = pubky
            // Its age is never asked for.
            if (owner != null) storeFirst(CacheWrite(required.key, required.serializer, required.initial), storedAt = 0)
        }
        required.restored(saved?.value ?: required.initial)
    }

    /** The entry under [key], from memory or else from its file; null when there is none or it cannot be read. */
    suspend fun <T> read(key: String, serializer: KSerializer<T>): CacheEntry<T>? = locked { readLocked(key, serializer) }

    /** [read] classified by age (iOS `localFirst`): fresh within [ttl] at the injected clock, else stale. */
    suspend fun <T> localFirst(key: String, serializer: KSerializer<T>, ttl: Duration): LocalFirstRead<T> = locked {
        val entry = readLocked(key, serializer) ?: return@locked LocalFirstRead.Miss
        if (entry.isFresh(ttl, now())) LocalFirstRead.Fresh(entry.value) else LocalFirstRead.Stale(entry.value)
    }

    /**
     * Stores [value] under [key], stamped with the clock, when the cache is active and its [epoch] is still [epoch].
     * Returns whether it was kept: false when it was dropped (inactive, epoch moved on, or encoding failed). A failed
     * file write still leaves the entry in memory, as on iOS.
     */
    suspend fun <T> write(key: String, serializer: KSerializer<T>, value: T, epoch: Long): Boolean =
        writeAll(listOf(CacheWrite(key, serializer, value)), epoch)

    /**
     * Stores every write, in order and with one timestamp, or none: when the cache is inactive or its [epoch] has moved
     * on from [epoch], all are dropped and the result is false. One that cannot be encoded is skipped alone.
     *
     * Cancellation: a caller cancelled before the step starts (while it waits for the lock) stores nothing. Once it has
     * started, the step does not suspend, so it stores everything, never a part, even when the caller is cancelled
     * meanwhile and gets a `CancellationException` on return.
     *
     * [first] runs at the start of the step when the epoch still holds, even while the cache keeps nothing, and what it
     * returns, the record the others cannot be shown without ([RequiredRecord]), is stored before [writes]: a process killed in
     * between never leaves them without it. It is told whether the record it returned before is still not saved, and then
     * returns it again. [writes] reach their files only when the record's file is current or gone (the next [activate] wipes
     * then); while an older one can be neither replaced nor deleted, they and the record stay in memory only.
     */
    suspend fun writeAll(
        writes: List<CacheWrite<*>>,
        epoch: Long,
        first: (isUnsaved: Boolean) -> CacheWrite<*>? = { null },
    ): Boolean = locked {
        if (epoch != epochCounter.get()) return@locked false
        val before = first(firstIsUnsaved)
        if (owner == null) return@locked false
        if (before != null) firstIsUnsaved = true
        val storedAt = now()
        directory.mkdirs()
        val toFiles = before == null || storeFirst(before, storedAt)
        var kept = true
        for (write in writes) kept = store(write, storedAt, toFiles) != Stored.NOWHERE && kept
        kept
    }

    /** Stores the record the pages need; true when they may be written to their files beside what its file is now. */
    private fun storeFirst(record: CacheWrite<*>, storedAt: Long): Boolean {
        firstIsUnsaved = store(record, storedAt) != Stored.IN_FILE
        return !firstIsUnsaved || deleteFile(fileFor(record.key))
    }

    /** How far a write got. */
    private enum class Stored { NOWHERE, IN_MEMORY, IN_FILE }

    private fun <T> store(write: CacheWrite<T>, storedAt: Long, toFile: Boolean = true): Stored {
        val element = try {
            json.encodeToJsonElement(write.serializer, write.value)
        } catch (_: SerializationException) {
            return Stored.NOWHERE
        } catch (_: IllegalArgumentException) {
            return Stored.NOWHERE
        }
        remember(write.key, element.toString(), storedAt)
        if (!toFile) return Stored.IN_MEMORY
        val envelope = JsonObject(mapOf(STORED_AT to JsonPrimitive(storedAt), VALUE to element))
        val isWritten = writeAtomically(fileFor(write.key), envelope.toString().encodeToByteArray())
        return if (isWritten) Stored.IN_FILE else Stored.IN_MEMORY
    }

    /** Whether [file] is gone afterwards. */
    private fun deleteFile(file: File): Boolean = try {
        Files.deleteIfExists(file.toPath())
        true
    } catch (_: IOException) {
        false
    }

    /** Drops one entry, from memory and disk. */
    suspend fun remove(key: String) = locked {
        forget(key)
        fileFor(key).delete()
        Unit
    }

    /**
     * Drops the entries under [keys] in one step, or none when the cache has moved on from [epoch]: they would be the next login's.
     * As with [writeAll], a step that has started is finished.
     */
    suspend fun remove(keys: Collection<String>, epoch: Long) = locked {
        if (epoch != epochCounter.get()) return@locked
        for (key in keys) {
            forget(key)
            fileFor(key).delete()
        }
    }

    /**
     * Remembers which blob each of [files] names, of those that are [owner]'s: no other can share a blob that [owner] deletes. Nothing when the
     * cache has moved on from [epoch], as for the three below.
     */
    suspend fun recordFiles(files: Collection<NexusFileDetails>, owner: String?, epoch: Long) {
        val own = files.filter { owner != null && it.src.startsWith("pubky://$owner/") }
        if (own.isEmpty()) return
        locked { if (epoch == epochCounter.get()) own.associateTo(blobs) { it.uri to it.src } }
    }

    /** The blob the file record at [url] names, if it was recorded. */
    suspend fun blobOf(url: String, epoch: Long): String? = locked { if (epoch == epochCounter.get()) blobs[url] else null }

    /** Whether a recorded file that is not one of [outside] names [blob]; true also when that is no longer known. */
    suspend fun isBlobUsed(blob: String, outside: Set<String>, epoch: Long): Boolean = locked {
        epoch != epochCounter.get() || blobs.any { (url, used) -> used == blob && url !in outside }
    }

    /** The file record at [url] was deleted. */
    suspend fun forgetFile(url: String, epoch: Long) = locked {
        if (epoch == epochCounter.get()) blobs -= url
    }

    /**
     * Wipes every entry and the owner record (sign-out). The cache reads nothing and keeps nothing until the next
     * [activate], and writes from fetches that started before are dropped.
     */
    suspend fun removeAll() = locked {
        owner = null
        wipe()
        Unit
    }

    /** Empties the memory layer; every entry is still on disk. For the system's low-memory callbacks. */
    suspend fun trimMemory() = locked { clearMemory() }

    /** Entries and bytes in the memory layer (not the files), for tests and diagnostics. */
    suspend fun memoryFootprint(): Pair<Int, Int> = locked { memory.size to memoryBytes }

    private suspend fun <R> locked(block: () -> R): R = mutex.withLock { withContext(ioDispatcher) { block() } }

    private fun <T> readLocked(key: String, serializer: KSerializer<T>): CacheEntry<T>? {
        if (owner == null) return null
        memory[key]?.let { hit ->
            val value = decodeOrNull { json.decodeFromString(serializer, hit.json) } ?: return null
            return CacheEntry(value, hit.storedAt)
        }
        val file = fileFor(key)
        val text = try {
            if (!file.isFile) return null
            file.readText()
        } catch (_: IOException) {
            return null
        }
        val envelope = decodeOrNull { json.parseToJsonElement(text) } as? JsonObject ?: return null
        val storedAt = (envelope[STORED_AT] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return null
        val element: JsonElement = envelope[VALUE] ?: return null
        val value = decodeOrNull { json.decodeFromJsonElement(serializer, element) } ?: return null
        remember(key, element.toString(), storedAt)
        return CacheEntry(value, storedAt)
    }

    /** Null for anything that is not JSON of the expected shape. */
    private inline fun <R> decodeOrNull(decode: () -> R): R? =
        try {
            decode()
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun remember(key: String, valueJson: String, storedAt: Long) {
        forget(key)
        val bytes = valueJson.encodeToByteArray().size
        // An entry bigger than the whole budget would only push everything else out: the file has it.
        if (bytes > memoryLimit) return
        memory[key] = MemoryEntry(valueJson, bytes, storedAt)
        memoryBytes += bytes
        if (memoryBytes <= memoryLimit) return
        // Down to 90% of the budget, least recently used first, so a full layer is not trimmed on every write.
        val target = memoryLimit / 10 * 9
        val eldest = memory.entries.iterator()
        while (memoryBytes > target && eldest.hasNext()) {
            memoryBytes -= eldest.next().value.bytes
            eldest.remove()
        }
    }

    private fun forget(key: String) {
        memory.remove(key)?.let { memoryBytes -= it.bytes }
    }

    private fun clearMemory() {
        memory.clear()
        memoryBytes = 0
    }

    /**
     * Moves the epoch on, then deletes the owner record and every other file; true when the directory is empty
     * afterwards. The order is what makes an interrupted wipe safe: once the owner record is gone, no entry left behind
     * can be read under any owner.
     */
    private fun wipe(): Boolean {
        epochCounter.incrementAndGet()
        clearMemory()
        blobs.clear()
        firstIsUnsaved = false
        if (ownerFile.exists() && !ownerFile.delete()) return false
        directory.listFiles()?.forEach { it.deleteRecursively() }
        directory.mkdirs()
        return directory.isDirectory && directory.list()?.isEmpty() == true
    }

    /** Leftovers of writes a killed process never renamed into place. */
    private fun removeTemporaryFiles() {
        directory.listFiles { file -> TEMPORARY_MARKER in file.name }?.forEach { it.delete() }
    }

    /** Writes [bytes] to a temporary file beside [target] and renames it over [target]; false when that failed. */
    private fun writeAtomically(target: File, bytes: ByteArray): Boolean {
        val temporary = File(directory, "${target.name}$TEMPORARY_MARKER${UUID.randomUUID()}")
        return try {
            temporary.writeBytes(bytes)
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (_: IOException) {
            temporary.delete()
            false
        } catch (_: SecurityException) {
            temporary.delete()
            false
        } catch (_: UnsupportedOperationException) {
            temporary.delete()
            false
        }
    }

    /** Named so it cannot collide with an entry file (`<sha256>.json`). */
    private val ownerFile: File get() = File(directory, OWNER_FILE)

    private fun fileFor(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
        return File(directory, digest.joinToString("") { "%02x".format(it) } + ".json")
    }

    companion object {
        /** What the in-memory layer may hold, in bytes of encoded JSON (iOS `defaultMemoryLimit`). */
        const val DEFAULT_MEMORY_LIMIT: Int = 16 * 1024 * 1024

        /**
         * The layout of what the files hold. Android counts its own formats, from 1; iOS's numbers do not apply here.
         * Bump it when a cached type gains a field that an edit writes back, a field is renamed or changes meaning, or
         * cached values lack what a fix now reads (iOS bumped for a post's `lock`, synthesised v1 attachments and
         * hydrated repost originals): the next [activate] then wipes the files an older build wrote, once. A field
         * that is only added, optional, and fine to read as absent from older files needs no bump.
         */
        const val FORMAT: Int = 1

        /** The cache's directory under the app's cache directory. */
        const val DIRECTORY_NAME: String = "nexus-cache"

        private const val OWNER_FILE = "owner"
        private const val TEMPORARY_MARKER = ".tmp-"
        private const val STORED_AT = "stored_at"
        private const val VALUE = "value"

        private fun ownerRecord(pubky: String): String = "$pubky\n$FORMAT"

        /** The cached values are read with the rules their Nexus answers were read with. */
        private val json: Json = NexusClient.json
    }
}
