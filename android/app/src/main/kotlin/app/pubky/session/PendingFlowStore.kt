package app.pubky.session

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * A sign-in or sign-up the app can pick up after being killed while the wallet has it: iOS `PendingFlowRecord`
 * (`PubkyApp/Session/PendingFlowStore.swift`). To be saved before the wallet opens and deleted as soon as the flow
 * returns.
 *
 * [flowState], [authorizationUrl] and [inviteCodeHash] are secrets or derived from them: never log them. The record
 * prints as redacted and is neither `Parcelable` nor `Serializable`.
 */
data class PendingFlowRecord(
    val attemptId: UUID,
    val isSignUp: Boolean,
    /** Wall-clock start of the attempt, in epoch milliseconds. A resumed attempt keeps its deadline, counted from here. */
    val createdAt: Long,
    val authorizationUrl: String,
    val flowState: String,
    val clientId: String,
    val homeserver: String,
    val relay: String,
    /** SHA-256 of the invite code, for a sign-up. Null for a sign-in. */
    val inviteCodeHash: String?,
) {
    override fun toString(): String = "PendingFlowRecord(<redacted>)"

    companion object {
        const val CURRENT_SCHEMA: Int = 1
    }
}

/** What reading the pending sign-in store found. */
sealed interface PendingFlowRead {
    /** Nothing saved, or a record this build cannot interpret: a flow is only worth resuming if it can be read. */
    data object Absent : PendingFlowRead

    data class Found(val record: PendingFlowRecord) : PendingFlowRead

    /** A record exists but can never be decrypted again. It is still on disk: only a write or a delete removes it. */
    data class Undecryptable(val loss: RecordLoss) : PendingFlowRead

    /** The store cannot be read right now. Try again later; never treat it as "no pending sign-in". */
    data class Unavailable(val failure: StoreFailure) : PendingFlowRead
}

/** Where the one pending sign-in is kept, with [SessionStore]'s rules for errors and cancellation. */
interface PendingFlowStore {
    suspend fun read(): PendingFlowRead
    suspend fun write(record: PendingFlowRecord)
    suspend fun delete()
}

internal object PendingFlowCoding {
    fun encode(record: PendingFlowRecord): ByteArray = encodeRecord(
        buildJsonObject {
            put("schema", PendingFlowRecord.CURRENT_SCHEMA)
            put("attemptID", record.attemptId.toString())
            put("isSignUp", record.isSignUp)
            put("createdAt", record.createdAt)
            put("authorizationURL", record.authorizationUrl)
            put("flowState", record.flowState)
            put("clientID", record.clientId)
            put("homeserver", record.homeserver)
            put("relay", record.relay)
            record.inviteCodeHash?.let { put("inviteCodeHash", it) }
        },
    )

    /** Null for a record this build cannot read. */
    fun decode(bytes: ByteArray): PendingFlowRecord? {
        val json = decodeRecord(bytes) ?: return null
        if (json.int("schema") != PendingFlowRecord.CURRENT_SCHEMA) return null
        val inviteCodeHash = json.string("inviteCodeHash")
        if (inviteCodeHash == null && (json["inviteCodeHash"] ?: JsonNull) != JsonNull) return null
        return PendingFlowRecord(
            attemptId = json.string("attemptID")?.let(::uuidOrNull) ?: return null,
            isSignUp = json.boolean("isSignUp") ?: return null,
            createdAt = json.long("createdAt") ?: return null,
            authorizationUrl = json.string("authorizationURL") ?: return null,
            flowState = json.string("flowState") ?: return null,
            clientId = json.string("clientID") ?: return null,
            homeserver = json.string("homeserver") ?: return null,
            relay = json.string("relay") ?: return null,
            inviteCodeHash = inviteCodeHash,
        )
    }

    private fun uuidOrNull(text: String): UUID? = try {
        UUID.fromString(text)
    } catch (_: IllegalArgumentException) {
        null
    }
}
