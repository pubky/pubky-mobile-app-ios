package app.pubky.session

import android.content.Context
import java.io.File

/** The session, encrypted on disk under an Android Keystore key. Creates nothing until the first [write]. */
class EncryptedSessionStore internal constructor(private val file: EncryptedRecordFile) : SessionStore {
    constructor(context: Context) : this(recordFile(context, RecordPurpose.SESSION))

    override suspend fun read(): SessionRead = when (val found = file.read()) {
        RecordRead.Absent -> SessionRead.Absent
        is RecordRead.Found -> SessionRecordCoding.decode(found.plaintext)
        is RecordRead.Undecryptable -> SessionRead.Undecryptable(found.loss)
        is RecordRead.Unavailable -> SessionRead.Unavailable(found.failure)
    }

    override suspend fun write(session: StoredSession) = file.write(SessionRecordCoding.encode(session))

    override suspend fun delete() = file.delete()
}

/** The pending sign-in, in a file and under a key of its own. Creates nothing until the first [write]. */
class EncryptedPendingFlowStore internal constructor(private val file: EncryptedRecordFile) : PendingFlowStore {
    constructor(context: Context) : this(recordFile(context, RecordPurpose.PENDING_FLOW))

    override suspend fun read(): PendingFlowRead = when (val found = file.read()) {
        RecordRead.Absent -> PendingFlowRead.Absent
        is RecordRead.Found ->
            PendingFlowCoding.decode(found.plaintext)?.let(PendingFlowRead::Found) ?: PendingFlowRead.Absent
        is RecordRead.Undecryptable -> PendingFlowRead.Undecryptable(found.loss)
        is RecordRead.Unavailable -> PendingFlowRead.Unavailable(found.failure)
    }

    override suspend fun write(record: PendingFlowRecord) = file.write(PendingFlowCoding.encode(record))

    override suspend fun delete() = file.delete()
}

/** Under `noBackupFilesDir`, which Android leaves out of cloud backup and device transfer. */
internal fun recordDirectory(context: Context): File = File(context.noBackupFilesDir, "session")

private fun recordFile(context: Context, purpose: RecordPurpose) =
    EncryptedRecordFile(recordDirectory(context), purpose, AndroidKeystoreKeys())
