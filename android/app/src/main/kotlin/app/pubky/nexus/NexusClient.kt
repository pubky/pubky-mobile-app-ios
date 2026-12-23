package app.pubky.nexus

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlin.coroutines.cancellation.CancellationException

/**
 * Typed HTTP access to Nexus: the iPhone app's `NexusClient` (`PubkyApp/Nexus/NexusClient.swift`). Nexus is a public,
 * unauthenticated API; the only per-user input is the optional `viewer_id` the endpoint builders carry.
 *
 * Every failure is a [NexusException], except the caller's own cancellation, which stays a `CancellationException`
 * and aborts the request. Decoding runs on [decodeDispatcher], off the caller's thread.
 */
class NexusClient(
    private val transport: NexusTransport,
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    suspend fun <T> get(deserializer: KSerializer<T>, url: String): T =
        send(NexusHttpRequest(GET, url, mapOf(ACCEPT to JSON_TYPE), body = null), deserializer)

    suspend fun <B, T> post(deserializer: KSerializer<T>, url: String, bodySerializer: KSerializer<B>, body: B): T {
        val encoded = try {
            json.encodeToString(bodySerializer, body).encodeToByteArray()
        } catch (e: SerializationException) {
            throw NexusException.Encoding(e)
        } catch (e: IllegalArgumentException) {
            throw NexusException.Encoding(e)
        }
        val headers = mapOf(ACCEPT to JSON_TYPE, CONTENT_TYPE to JSON_TYPE)
        return send(NexusHttpRequest(POST, url, headers, encoded), deserializer)
    }

    /** GET a JSON array, skipping elements that fail to decode (iOS `getLossy`). */
    suspend fun <T> getLossy(element: KSerializer<T>, url: String): List<T> = get(LossyListSerializer(element), url)

    /** As [getLossy], but an element that fails to decode is a null in its place, so the size is the answer's. */
    suspend fun <T : Any> getLossyEntries(element: KSerializer<T>, url: String): List<T?> {
        val entries = get(ListSerializer(JsonElement.serializer()), url)
        return withContext(decodeDispatcher) { entries.map { json.decodeOrNull(element, it) } }
    }

    /** POST for a JSON array, skipping elements that fail to decode (iOS `postLossy`). */
    suspend fun <B, T> postLossy(element: KSerializer<T>, url: String, bodySerializer: KSerializer<B>, body: B): List<T> =
        post(LossyListSerializer(element), url, bodySerializer, body)

    /** A PUT without a body, for which no answer matters: not a failure either (iOS `ingest(at:)`). */
    suspend fun put(url: String) {
        try {
            transport.execute(NexusHttpRequest(PUT, url, emptyMap(), ByteArray(0)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Nobody waits for it.
        }
    }

    private suspend fun <T> send(request: NexusHttpRequest, deserializer: KSerializer<T>): T {
        val response = try {
            transport.execute(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NexusException) {
            throw e
        } catch (e: Exception) {
            // iOS: every transport error but cancellation is `.network`.
            throw NexusException.Network(e)
        }
        when (response.status) {
            in 200..299 -> Unit
            404 -> throw NexusException.NotFound()
            else -> throw NexusException.BadStatus(response.status)
        }
        return withContext(decodeDispatcher) {
            try {
                json.decodeFromString(deserializer, response.body.decodeToString())
            } catch (_: SerializationException) {
                throw undecodable(deserializer)
            } catch (_: IllegalArgumentException) {
                throw undecodable(deserializer)
            }
        }
    }

    /** Names the model only: the serializer's own message quotes the answer, which is what people wrote. */
    private fun undecodable(deserializer: KSerializer<*>) = NexusException.Decoding(deserializer.descriptor.serialName)

    companion object {
        private const val GET = "GET"
        private const val POST = "POST"
        private const val PUT = "PUT"
        private const val ACCEPT = "Accept"
        private const val CONTENT_TYPE = "Content-Type"
        private const val JSON_TYPE = "application/json"

        /**
         * Read like Swift's `JSONDecoder` reads the iPhone app's models: unknown keys are ignored, a missing or null
         * optional is null, a null where a default exists takes the default (iOS `decodeIfPresent(…) ?? default`).
         * Numbers and booleans must be bare JSON values (StrictJson.kt); unlike Swift, an integral `1.0` is not read as
         * an integer. Writes leave out null fields, as Swift's synthesised `Encodable` does.
         */
        val json: Json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            explicitNulls = false
        }
    }
}

/**
 * Decodes a JSON array element by element, dropping the ones that fail instead of failing the whole answer: the
 * iPhone app's `LossyArray`. One malformed post, user or file must not blank a page. Anything but an array still
 * fails. Encodes as a plain list.
 */
class LossyListSerializer<T>(private val element: KSerializer<T>) : KSerializer<List<T>> {
    private val plain = ListSerializer(element)

    override val descriptor: SerialDescriptor = plain.descriptor

    override fun serialize(encoder: Encoder, value: List<T>) =
        plain.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<T> {
        val input = decoder as? JsonDecoder
            ?: throw SerializationException("LossyListSerializer reads JSON only")
        val array = input.decodeJsonElement() as? JsonArray
            ?: throw SerializationException("Expected a JSON array")
        return array.mapNotNull { input.json.decodeOrNull(element, it) }
    }
}

private fun <T> Json.decodeOrNull(element: KSerializer<T>, value: JsonElement): T? =
    try {
        decodeFromJsonElement(element, value)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
