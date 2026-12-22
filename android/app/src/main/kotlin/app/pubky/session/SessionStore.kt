package app.pubky.session

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The one saved session, `{ schema, strategy, pubky, sessionSecret }`: iOS `StoredSession`
 * (`PubkyApp/Session/SessionStore.swift`). [schema] and [strategy] let a later build recognise a record it does not
 * understand and offer sign-out instead of overwriting it.
 *
 * [sessionSecret] is a credential: never log it. The record prints as redacted and is neither `Parcelable` nor
 * `Serializable`, so it cannot be put in saved instance state by accident.
 */
data class StoredSession(
    val schema: Int,
    val strategy: String,
    val pubky: String,
    val sessionSecret: String,
) {
    /** A grant record in this build's schema. */
    constructor(pubky: String, sessionSecret: String) : this(CURRENT_SCHEMA, GRANT_STRATEGY, pubky, sessionSecret)

    val isGrant: Boolean get() = schema == CURRENT_SCHEMA && strategy == GRANT_STRATEGY

    override fun toString(): String = "StoredSession(<redacted>)"

    companion object {
        const val CURRENT_SCHEMA: Int = 1
        const val GRANT_STRATEGY: String = "grant"
    }
}

/** What reading the session store found. Only [Absent] means "signed out". */
sealed interface SessionRead {
    data object Absent : SessionRead

    data class Supported(val session: StoredSession) : SessionRead

    /**
     * A record exists and was decrypted, but this build cannot interpret it: only signing out (delete) can be offered. A
     * cookie record is one of these, because no Android build ever wrote one.
     */
    data class Unsupported(val schema: Int?, val strategy: String?) : SessionRead

    /** A record exists but can never be decrypted again. It is still on disk: only a write or a delete removes it. */
    data class Undecryptable(val loss: RecordLoss) : SessionRead

    /** The store cannot be read right now. Try again later; never treat it as "signed out". */
    data class Unavailable(val failure: StoreFailure) : SessionRead
}

/** Why a record can never be decrypted again. */
enum class RecordLoss {
    /** Its key is gone from the Android Keystore, or the Keystore says it can no longer be used. */
    KEY_LOST,

    /** The file is damaged, was swapped for another, or has a layout this build does not know. */
    DAMAGED,
}

/**
 * What failed, without anything that could hold a secret: the error's class name and, on Android 13 and later, the
 * Keystore's public error code. Never the error itself or its message.
 */
data class StoreFailure(val source: Source, val errorType: String, val keystoreCode: Int? = null) {
    enum class Source { KEYSTORE, FILE, ENCODING }
}

/** A write or delete that did not happen. The record saved before is untouched. */
class SessionStoreException(val failure: StoreFailure) : Exception("The record was not changed: $failure")

/**
 * Where the session is kept. Every operation that has started runs to its end even if the caller is cancelled
 * meanwhile, so a cancelled [write] may still have saved: read again to know.
 */
interface SessionStore {
    suspend fun read(): SessionRead

    /** Replaces whatever is saved, readable or not. Throws [SessionStoreException] when nothing was changed. */
    suspend fun write(session: StoredSession)

    /** Succeeds when there is nothing to delete. Throws [SessionStoreException] when the record is still there. */
    suspend fun delete()
}

/** The session's JSON, the same text iOS writes (keys in alphabetical order). */
internal object SessionRecordCoding {
    fun encode(session: StoredSession): ByteArray = encodeRecord(
        buildJsonObject {
            put("pubky", session.pubky)
            put("schema", session.schema)
            put("sessionSecret", session.sessionSecret)
            put("strategy", session.strategy)
        },
    )

    /** [SessionRead.Supported], or [SessionRead.Unsupported] for anything else: never an error, never "absent". */
    fun decode(bytes: ByteArray): SessionRead {
        val record = decodeRecord(bytes) ?: return SessionRead.Unsupported(null, null)
        val schema = record.int("schema")
        val strategy = record.string("strategy")
        val pubky = record.string("pubky")
        val secret = record.string("sessionSecret")
        if (schema != null && strategy != null && pubky != null && secret != null) {
            val session = StoredSession(schema, strategy, pubky, secret)
            if (session.isGrant) return SessionRead.Supported(session)
        }
        return SessionRead.Unsupported(schema, strategy)
    }
}

/**
 * Throws [SessionStoreException] for text that is not valid Unicode, which UTF-8 would otherwise silently change. The
 * original error is dropped: it can quote its input.
 */
internal fun encodeRecord(record: JsonObject): ByteArray = try {
    record.toString().encodeToByteArray(throwOnInvalidSequence = true)
} catch (error: CharacterCodingException) {
    throw SessionStoreException(StoreFailure(StoreFailure.Source.ENCODING, error.javaClass.simpleName))
}

/**
 * Requires valid UTF-8 and a JSON object accepted by kotlinx.serialization. Also rejects invalid unquoted primitive values in
 * the parsed tree. Null for anything else: the parser's errors quote their input, so none leaves here.
 */
internal fun decodeRecord(bytes: ByteArray): JsonObject? = try {
    (Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject)?.takeIf(::isStrictJson)
} catch (_: CharacterCodingException) {
    null
} catch (_: SerializationException) {
    null
}

private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?")

/** kotlinx.serialization takes any unquoted word for a value, anywhere in the document. Not recursive: nesting has no limit. */
private fun isStrictJson(root: JsonElement): Boolean {
    val left = ArrayDeque(listOf(root))
    while (left.isNotEmpty()) {
        when (val element = left.removeLast()) {
            is JsonObject -> left.addAll(element.values)
            is JsonArray -> left.addAll(element)
            is JsonPrimitive -> {
                val isValue = element.isString || element.content in setOf("null", "true", "false") ||
                    JSON_NUMBER.matches(element.content)
                if (!isValue) return false
            }
        }
    }
    return true
}

// Strict about JSON types, as iOS's decoder is: "1" is not a number and 1 is not a string.
private fun JsonObject.primitive(key: String, quoted: Boolean): JsonPrimitive? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString == quoted }

internal fun JsonObject.string(key: String): String? = primitive(key, quoted = true)?.content
internal fun JsonObject.int(key: String): Int? = primitive(key, quoted = false)?.intOrNull
internal fun JsonObject.long(key: String): Long? = primitive(key, quoted = false)?.longOrNull
internal fun JsonObject.boolean(key: String): Boolean? = primitive(key, quoted = false)?.booleanOrNull
