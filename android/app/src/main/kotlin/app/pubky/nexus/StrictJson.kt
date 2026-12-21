package app.pubky.nexus

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

// kotlinx.serialization reads `"123"` as a number and `"true"` as a boolean; Swift's JSONDecoder refuses both, so iOS
// drops an element that holds one. These serializers accept only a bare JSON number or boolean. NexusModels.kt applies
// them to every Long, Int and Boolean (`@file:UseSerializers`), nullable and defaulted fields included.
//
// One difference stays: Swift reads an integral `1.0` as an integer; these refuse it, as kotlinx.serialization does.
// Nexus sends plain integers.

/** The bare, unquoted JSON value being decoded, or a [SerializationException]. */
private fun Decoder.bareJsonPrimitive(expected: String): JsonPrimitive {
    val decoder = this as? JsonDecoder ?: throw SerializationException("The Nexus models read JSON only")
    val element = decoder.decodeJsonElement()
    if (element !is JsonPrimitive || element is JsonNull || element.isString) {
        throw SerializationException("Expected a JSON $expected, got $element")
    }
    return element
}

object StrictLongSerializer : KSerializer<Long> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("app.pubky.nexus.StrictLong", PrimitiveKind.LONG)

    override fun serialize(encoder: Encoder, value: Long) = encoder.encodeLong(value)

    override fun deserialize(decoder: Decoder): Long {
        val value = decoder.bareJsonPrimitive("integer")
        return value.content.toLongOrNull() ?: throw SerializationException("Expected a JSON integer, got $value")
    }
}

object StrictIntSerializer : KSerializer<Int> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("app.pubky.nexus.StrictInt", PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: Int) = encoder.encodeInt(value)

    override fun deserialize(decoder: Decoder): Int {
        val value = decoder.bareJsonPrimitive("integer")
        return value.content.toIntOrNull() ?: throw SerializationException("Expected a JSON integer, got $value")
    }
}

object StrictBooleanSerializer : KSerializer<Boolean> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("app.pubky.nexus.StrictBoolean", PrimitiveKind.BOOLEAN)

    override fun serialize(encoder: Encoder, value: Boolean) = encoder.encodeBoolean(value)

    override fun deserialize(decoder: Decoder): Boolean =
        when (val value = decoder.bareJsonPrimitive("boolean").content) {
            "true" -> true
            "false" -> false
            else -> throw SerializationException("Expected a JSON boolean, got $value")
        }
}
