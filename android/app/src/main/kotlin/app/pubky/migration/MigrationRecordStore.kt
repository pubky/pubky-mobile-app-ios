package app.pubky.migration

import android.content.Context
import app.pubky.rustadapter.MigrationReport
import app.pubky.session.boolean
import app.pubky.session.decodeRecord
import app.pubky.session.long
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What this device knows about one account's migration: iOS `SocialMigrationRecord`. It holds no secret, and only saves
 * work: the flag on the homeserver decides, and a record that is lost costs a check or a question asked again.
 */
data class MigrationRecord(
    /** The revision the account was seen migrated to. */
    val migratedRev: Long? = null,
    /** The user agreed to an update that has not finished: it goes on without asking. */
    val confirmedRun: Boolean = false,
    val lastDone: Long? = null,
    val lastTotal: Long? = null,
    val droppedProfileImage: Long = 0,
    val droppedProfileLinks: Long = 0,
    /** Something of the profile was dropped and the user has not dealt with it. Nothing reads it yet. */
    val pendingProfileNotice: Boolean = false,
) {
    /** The account needs no check. */
    fun isTrusted(currentRevision: Long): Boolean = migratedRev != null && migratedRev >= currentRevision

    /** An agreed update that got somewhere. */
    val isResumable: Boolean get() = confirmedRun && lastDone != null && lastTotal != null && lastTotal > 0

    /** After a run that ended, however it did. iOS `saveProgress`. */
    fun afterRun(report: MigrationReport, confirmed: Boolean) = copy(
        confirmedRun = confirmedRun || confirmed,
        lastDone = report.done,
        lastTotal = report.total,
        droppedProfileImage = maxOf(droppedProfileImage, report.droppedProfileImage),
        droppedProfileLinks = maxOf(droppedProfileLinks, report.droppedProfileLinks),
    )

    /** iOS `markMigrated`. A revision never goes back, and only drops leave a notice. */
    fun migrated(revision: Long, droppedImage: Long = 0, droppedLinks: Long = 0): MigrationRecord {
        val image = maxOf(droppedProfileImage, droppedImage)
        val links = maxOf(droppedProfileLinks, droppedLinks)
        return MigrationRecord(
            migratedRev = maxOf(migratedRev ?: 0, revision),
            droppedProfileImage = image,
            droppedProfileLinks = links,
            pendingProfileNotice = pendingProfileNotice || image > 0 || links > 0,
        )
    }
}

/**
 * One [MigrationRecord] per account, each in a file of its own: iOS `SocialMigrationRecordStore`. As there, a record that
 * cannot be read is an empty one, and a write that fails is dropped. An explicit sign-out removes them all
 * ([removeAll]); a refused session leaves them.
 *
 * One instance per process: its lock keeps [removeAll] after a change that has begun, so none comes back.
 */
class MigrationRecordStore(
    private val directory: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Under `noBackupFilesDir`, as the session is: left out of cloud backup and device transfer. */
    constructor(context: Context) : this(File(context.noBackupFilesDir, "migration"))

    private val lock = Mutex()

    suspend fun read(pubky: String): MigrationRecord = locked { load(pubky) }

    suspend fun update(pubky: String, change: (MigrationRecord) -> MigrationRecord): Unit = locked {
        try {
            save(pubky, change(load(pubky)))
        } catch (_: IOException) {
            // The flag on the homeserver still decides.
        }
    }

    /** For an explicit sign-out and nothing else. */
    suspend fun removeAll(): Unit = locked {
        directory.listFiles()?.forEach { it.delete() }
    }

    private suspend fun <R> locked(block: () -> R): R = lock.withLock { withContext(ioDispatcher) { block() } }

    /** A pubky is z-base-32, so it is a safe file name. */
    private fun file(pubky: String) = File(directory, "$pubky.json")

    private fun load(pubky: String): MigrationRecord = try {
        MigrationRecordCoding.decode(Files.readAllBytes(file(pubky).toPath()))
    } catch (_: IOException) {
        null
    } ?: MigrationRecord()

    private fun save(pubky: String, record: MigrationRecord) {
        Files.createDirectories(directory.toPath())
        val temporary = File(directory, "$pubky.tmp")
        FileOutputStream(temporary).use {
            it.write(MigrationRecordCoding.encode(record))
            it.fd.sync()
        }
        Files.move(
            temporary.toPath(),
            file(pubky).toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }
}

/** iOS's fields. */
internal object MigrationRecordCoding {
    fun encode(record: MigrationRecord): ByteArray = buildJsonObject {
        record.migratedRev?.let { put("migratedRev", it) }
        put("confirmedRun", record.confirmedRun)
        record.lastDone?.let { put("lastDone", it) }
        record.lastTotal?.let { put("lastTotal", it) }
        put("droppedProfileImage", record.droppedProfileImage)
        put("droppedProfileLinks", record.droppedProfileLinks)
        put("pendingProfileNotice", record.pendingProfileNotice)
    }.toString().encodeToByteArray()

    /** Null unless every field is what it should be, as iOS's decoder has it. */
    fun decode(bytes: ByteArray): MigrationRecord? {
        val json = decodeRecord(bytes) ?: return null
        val optional = listOf("migratedRev", "lastDone", "lastTotal")
        if (optional.any { (json[it] ?: JsonNull) != JsonNull && json.count(it) == null }) return null
        // A UInt32 on iOS. A larger one is damage, and trusting it would skip the gate.
        val migratedRev = json.count("migratedRev")
        if (migratedRev != null && migratedRev > UInt.MAX_VALUE.toLong()) return null
        return MigrationRecord(
            migratedRev = migratedRev,
            confirmedRun = json.boolean("confirmedRun") ?: return null,
            lastDone = json.count("lastDone"),
            lastTotal = json.count("lastTotal"),
            droppedProfileImage = json.count("droppedProfileImage") ?: return null,
            droppedProfileLinks = json.count("droppedProfileLinks") ?: return null,
            pendingProfileNotice = json.boolean("pendingProfileNotice") ?: return null,
        )
    }

    private fun JsonObject.count(key: String): Long? = long(key)?.takeIf { it >= 0 }
}
