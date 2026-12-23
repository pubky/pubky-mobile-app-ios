package app.pubky.signup

import android.content.Context
import app.pubky.session.AndroidKeystoreKeys
import app.pubky.session.EncryptedRecordFile
import app.pubky.session.RecordPurpose
import app.pubky.session.RecordRead
import app.pubky.session.SessionStoreException
import app.pubky.session.StoreFailure
import app.pubky.session.decodeRecord
import app.pubky.session.encodeRecord
import app.pubky.session.int
import app.pubky.session.long
import app.pubky.session.recordDirectory
import app.pubky.session.string
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The invite code a valid SMS check handed out, waiting for a wallet: iOS `PendingInvite`. It cannot be asked for a second
 * time and makes an account, so it is never logged, and it prints as redacted.
 */
data class PendingInvite(
    val homeserver: String,
    val code: String,
    /** Wall-clock time, in epoch milliseconds. */
    val savedAt: Long,
) {
    /** Whether it is for this homeserver and less than [MAX_AGE_MILLIS] old. */
    fun isUsable(homeserver: String, now: Long): Boolean =
        this.homeserver == homeserver && now - savedAt < MAX_AGE_MILLIS

    override fun toString(): String = "PendingInvite(<redacted>)"

    companion object {
        const val CURRENT_SCHEMA: Int = 1

        /** Seven days. The homeserver never expires a code: this only keeps a forgotten one from coming back months later. */
        const val MAX_AGE_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
    }
}

sealed interface PendingInviteRead {
    /** Nothing saved, or nothing that can ever be read again. */
    data object Absent : PendingInviteRead

    data class Found(val invite: PendingInvite) : PendingInviteRead

    /** The store cannot be read right now. The code may still be there: never remove it for this. */
    data class Unavailable(val failure: StoreFailure) : PendingInviteRead
}

/**
 * Where the one unused invite code is kept, from the valid check until a session starts. It belongs to no account, so a
 * sign-out leaves it. [write] and [remove] throw [SessionStoreException] when nothing was changed.
 */
interface PendingInviteStore {
    suspend fun read(): PendingInviteRead
    suspend fun write(invite: PendingInvite)
    suspend fun remove()
}

/**
 * [PendingInviteStore] in a file of its own, encrypted under an Android Keystore key as the session is. iOS keeps the code
 * in `UserDefaults`, unencrypted.
 */
class EncryptedPendingInviteStore internal constructor(private val file: EncryptedRecordFile) : PendingInviteStore {
    constructor(context: Context) :
        this(EncryptedRecordFile(recordDirectory(context), RecordPurpose.PENDING_INVITE, AndroidKeystoreKeys()))

    override suspend fun read(): PendingInviteRead = when (val found = file.read()) {
        is RecordRead.Found ->
            PendingInviteCoding.decode(found.plaintext)?.let(PendingInviteRead::Found) ?: PendingInviteRead.Absent
        RecordRead.Absent, is RecordRead.Undecryptable -> PendingInviteRead.Absent
        is RecordRead.Unavailable -> PendingInviteRead.Unavailable(found.failure)
    }

    override suspend fun write(invite: PendingInvite) = file.write(PendingInviteCoding.encode(invite))

    override suspend fun remove() = file.delete()
}

internal object PendingInviteCoding {
    fun encode(invite: PendingInvite): ByteArray = encodeRecord(
        buildJsonObject {
            put("schema", PendingInvite.CURRENT_SCHEMA)
            put("homeserver", invite.homeserver)
            put("code", invite.code)
            put("savedAt", invite.savedAt)
        },
    )

    /** Null for a record this build cannot read. */
    fun decode(bytes: ByteArray): PendingInvite? {
        val json = decodeRecord(bytes) ?: return null
        if (json.int("schema") != PendingInvite.CURRENT_SCHEMA) return null
        return PendingInvite(
            homeserver = json.string("homeserver") ?: return null,
            code = json.string("code") ?: return null,
            savedAt = json.long("savedAt") ?: return null,
        )
    }
}
