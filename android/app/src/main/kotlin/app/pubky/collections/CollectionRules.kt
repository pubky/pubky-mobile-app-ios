package app.pubky.collections

import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.compose.ComposeRules
import app.pubky.nexus.SocialUri
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale

/** How a collection asks to be shown. [wire] is what its post says; the web calls the first Cards. */
enum class CollectionLayout(val wire: String) {
    GRID("grid"),
    LIST("list"),
    VISUAL("visual"),
    ;

    companion object {
        /** What is none of the three is Cards, as on web and iOS. */
        fun of(wire: String?): CollectionLayout = entries.firstOrNull { it.wire == wire } ?: GRID
    }
}

/** The specs' limits of a collection, in code points as they count them, from the crate's own list ([from]). */
data class CollectionLimits(
    val name: Int = 100,
    val description: Int = 500,
    val items: Int = 100,
    /** Of a member's address. */
    val uri: Int = 1024,
    /** Of the cover's address. */
    val cover: Int = 300,
) {
    companion object {
        /** A limit the list lacks is today's, as on iOS. */
        fun from(validationLimitsJson: String): CollectionLimits {
            val limits = Json.parseToJsonElement(validationLimitsJson).jsonObject
            fun limit(name: String, today: Int) = limits[name]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: today
            return CollectionLimits(
                name = limit("collectionNameMaxLength", 100),
                description = limit("collectionDescriptionMaxLength", 500),
                items = limit("collectionItemsMaxCount", 100),
                uri = limit("referenceUriMaxLength", 1024),
                cover = limit("imageUrlMaxLength", 300),
            )
        }
    }
}

/** Why the content of a collection is refused, in iOS's words. */
enum class CollectionRefusal(@param:StringRes val message: Int) {
    NAME_REQUIRED(R.string.collection_rule_name_required),
    NAME_TOO_LONG(R.string.collection_rule_name_long),
    DESCRIPTION_TOO_LONG(R.string.collection_rule_description_long),
    TOO_MANY_ITEMS(R.string.collection_rule_items_many),
    ITEM_REQUIRED(R.string.collection_rule_item_required),
    ITEM_TOO_LONG(R.string.collection_rule_item_long),
    ITEM_INVALID(R.string.collection_rule_item_invalid),
    COVER_TOO_LONG(R.string.collection_rule_cover_long),
    COVER_INVALID(R.string.collection_rule_cover_invalid),
}

class CollectionRuleException(val reason: CollectionRefusal) : Exception()

/** What a collection's post says, normalised ([CollectionRules.normalize]). The newest member is the first. */
data class CollectionEnvelope(
    val name: String,
    /** Empty for none. */
    val description: String,
    val items: List<Item>,
    val cover: String?,
    val layout: CollectionLayout,
) {
    /** A member by its address, and what its curator noted of it. */
    data class Item(val uri: String, val note: String? = null) {
        override fun toString(): String = "Item(<redacted>)"
    }

    override fun toString(): String = "CollectionEnvelope(<redacted>)"
}

/**
 * What the content of a collection must be, and how putting a post in or taking it out changes it: iOS's `CollectionRules`, ported from the
 * web. The JSON itself is the crate's to write. Pure: no IO, no state.
 */
class CollectionRules(val limits: CollectionLimits = CollectionLimits()) {
    /**
     * Name and description trimmed; the members trimmed, each post once (the first stays); an empty cover left out. The members are checked
     * first and the name after them, as on the web. Throws [CollectionRuleException].
     */
    fun normalize(envelope: CollectionEnvelope): CollectionEnvelope {
        val name = ComposeRules.trimmed(envelope.name)
        val description = ComposeRules.trimmed(envelope.description)
        val items = normalizedItems(envelope.items)
        val cover = envelope.cover?.let(ComposeRules::trimmed)?.ifEmpty { null }
        if (cover != null) {
            if (length(cover) > limits.cover) refuse(CollectionRefusal.COVER_TOO_LONG)
            if (!hasAllowedScheme(cover)) refuse(CollectionRefusal.COVER_INVALID)
        }
        if (name.isEmpty()) refuse(CollectionRefusal.NAME_REQUIRED)
        if (length(name) > limits.name) refuse(CollectionRefusal.NAME_TOO_LONG)
        if (length(description) > limits.description) refuse(CollectionRefusal.DESCRIPTION_TOO_LONG)
        if (items.size > limits.items) refuse(CollectionRefusal.TOO_MANY_ITEMS)
        return CollectionEnvelope(name, description, items, cover, envelope.layout)
    }

    /**
     * What [content] says, as strictly as the web reads it before it changes a collection; null when it is none, or one [normalize] refuses.
     * Cards are drawn from the more lenient [app.pubky.posttext.CollectionContent].
     */
    fun parse(content: String): CollectionEnvelope? {
        val envelope = try {
            Json.parseToJsonElement(content) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: return null
        val name = envelope["name"].string() ?: return null
        val description = if ("description" in envelope) envelope["description"].string() ?: return null else ""
        val items = when (val stored = envelope["items"]) {
            null -> emptyList()
            is JsonArray -> stored.map { item(it) ?: return null }
            else -> return null
        }
        val cover = when (val stored = envelope["cover_image"]) {
            null, JsonNull -> null
            else -> stored.string() ?: return null
        }
        return try {
            normalize(CollectionEnvelope(name, description, items, cover, CollectionLayout.of(envelope["layout"].string())))
        } catch (_: CollectionRuleException) {
            null
        }
    }

    /** An address (0.x) or an object with one and maybe a note (v1). */
    private fun item(stored: JsonElement): CollectionEnvelope.Item? {
        stored.string()?.let { return CollectionEnvelope.Item(it) }
        val fields = stored as? JsonObject ?: return null
        val note = when (val note = fields["note"]) {
            null, JsonNull -> null
            else -> note.string() ?: return null
        }
        return CollectionEnvelope.Item(fields["uri"].string() ?: return null, note)
    }

    /** [envelope] with [uri] as its first member; the same one when that post is in it under any spelling. Throws as [normalize]. */
    fun adding(uri: String, envelope: CollectionEnvelope): CollectionEnvelope {
        val added = ComposeRules.trimmed(uri)
        if (envelope.items.any { isSame(it.uri, added) }) return envelope
        return normalize(envelope.copy(items = listOf(CollectionEnvelope.Item(added)) + envelope.items))
    }

    /** [envelope] without any spelling of [uri]; the same one when it has none. Throws as [normalize]. */
    fun removing(uri: String, envelope: CollectionEnvelope): CollectionEnvelope {
        val removed = ComposeRules.trimmed(uri)
        val left = envelope.items.filterNot { isSame(it.uri, removed) }
        return if (left.size == envelope.items.size) envelope else normalize(envelope.copy(items = left))
    }

    private fun normalizedItems(items: List<CollectionEnvelope.Item>): List<CollectionEnvelope.Item> {
        val uris = HashSet<String>()
        val posts = HashSet<String>()
        return items.mapNotNull { item ->
            val uri = ComposeRules.trimmed(item.uri)
            if (uri.isEmpty()) refuse(CollectionRefusal.ITEM_REQUIRED)
            val post = postId(uri)
            if (uri in uris || (post != null && post in posts)) return@mapNotNull null
            if (length(uri) > limits.uri) refuse(CollectionRefusal.ITEM_TOO_LONG)
            if (!hasAllowedScheme(uri)) refuse(CollectionRefusal.ITEM_INVALID)
            uris += uri
            if (post != null) posts += post
            CollectionEnvelope.Item(uri, item.note?.let(ComposeRules::trimmed)?.ifEmpty { null })
        }
    }

    /** Both layouts have an address for one post; what is no post's address is compared as it is. */
    private fun isSame(one: String, other: String): Boolean = one == other || postId(one).let { it != null && it == postId(other) }

    private fun postId(uri: String): String? = SocialUri.compositeId(uri, SocialUri.Domain.POSTS)

    private fun hasAllowedScheme(uri: String): Boolean = SCHEME.find(uri)?.groupValues?.get(1)?.lowercase(Locale.ROOT) in SCHEMES

    private fun length(text: String): Int = text.codePointCount(0, text.length)

    private fun refuse(reason: CollectionRefusal): Nothing = throw CollectionRuleException(reason)

    private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
        val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
        val SCHEMES = setOf("pubky", "http", "https")
    }
}
