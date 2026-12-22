package app.pubky.posttext

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What an article's `content` holds, `{"title": …, "body": …}` (iOS `ArticleContent`, web `parseArticleContent`). The body is
 * markdown ([ArticleMarkdown]), whose images name the post's attachments: `![alt](attachment:n)`.
 */
class ArticleContent(
    val title: String,
    val body: String,
    /** The address of the cover a v1 article names; null when it names none. */
    val coverImage: String? = null,
    /** Whether the envelope says anything about a cover, `null` and an empty one included: then the first attachment never is it. */
    val hasCoverImageField: Boolean = coverImage != null,
) {
    /** Whether the body shows the first attachment itself, which then is not the cover of a 0.x article. */
    val referencesSlotZero: Boolean by lazy { 0 in attachmentReferences(body) }

    /** The first paragraph, without images, on one line. */
    val excerpt: String by lazy { firstParagraph(body) }

    companion object {
        /** Null, so the content is shown as any post's text, without a string title and body. */
        fun parse(content: String): ArticleContent? {
            val envelope = envelope(content) ?: return null
            return ArticleContent(
                title = envelope["title"].string() ?: return null,
                body = envelope["body"].string() ?: return null,
                coverImage = envelope["cover_image"].string()?.trim()?.takeIf { it.isNotEmpty() },
                hasCoverImageField = "cover_image" in envelope,
            )
        }

        /** The attachments the images of [body] name, as the reader sees them: not in code, and with entities decoded. */
        fun attachmentReferences(body: String): Set<Int> {
            // `&` may be an entity that spells the scheme.
            if ("![" !in body || ("attachment:" !in body && '&' !in body)) return emptySet()
            return ArticleMarkdown.images(body).mapNotNullTo(mutableSetOf(), ::attachmentSlot)
        }

        /** `n` of `attachment:n` in its one accepted spelling, without a sign or a leading zero; else null. */
        fun attachmentSlot(address: String): Int? {
            val digits = address.removePrefix("attachment:")
            if (digits == address || digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
            return if (digits != "0" && digits.startsWith('0')) null else digits.toIntOrNull()
        }

        private fun firstParagraph(body: String): String {
            for (block in body.splitToSequence("\n\n")) {
                val text = withoutImages(block).trim()
                if (text.isEmpty() || text.startsWith("#") || text.startsWith("---")) continue
                return text.replace('\n', ' ')
            }
            return ""
        }

        /** Without every `![…](…)`. Written out, not a pattern, which would search the rest of the text again for each `![`. */
        private fun withoutImages(text: String): String {
            val kept = StringBuilder(text.length)
            var copied = 0
            var close = -1
            var start = text.indexOf("![")
            while (start >= 0) {
                if (close < start + 2) close = text.indexOf(']', start + 2)
                if (close < 0) break
                val end = if (text.getOrNull(close + 1) == '(') text.indexOf(')', close + 2) else -1
                if (end < 0 && text.getOrNull(close + 1) == '(') break
                if (end >= 0) {
                    kept.append(text, copied, start)
                    copied = end + 1
                }
                start = text.indexOf("![", maxOf(copied, start + 2))
            }
            return kept.append(text, copied, text.length).toString()
        }
    }
}

/**
 * What a collection's `content` holds (iOS `CollectionContent`, web `parseCollectionContent`). Only the name is required.
 */
class CollectionContent(
    val name: String,
    val description: String?,
    /** The addresses of the posts in it, in either layout's spelling. */
    val items: List<String>,
    /** As written: a web address or a homeserver file's; what may be shown of it is `PostCovers`' question. */
    val coverImage: String?,
) {
    companion object {
        /** Items are addresses (0.x) or objects with one under `uri` (v1); anything else among them is skipped. */
        fun parse(content: String): CollectionContent? {
            val envelope = envelope(content) ?: return null
            return CollectionContent(
                name = envelope["name"].string() ?: return null,
                description = envelope["description"].string(),
                items = (envelope["items"] as? List<*>).orEmpty().mapNotNull { item ->
                    (item as? JsonElement).string() ?: ((item as? JsonObject)?.get("uri")).string()
                },
                coverImage = envelope["cover_image"].string(),
            )
        }
    }
}

private fun envelope(content: String): JsonObject? = try {
    Json.parseToJsonElement(content) as? JsonObject
} catch (_: SerializationException) {
    null
}

private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
