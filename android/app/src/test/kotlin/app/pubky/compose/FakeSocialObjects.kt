package app.pubky.compose

import app.pubky.posttext.ArticleContent
import app.pubky.rustadapter.BookmarkObject
import app.pubky.rustadapter.CollectionValue
import app.pubky.rustadapter.FeedConfigValue
import app.pubky.rustadapter.FeedObject
import app.pubky.rustadapter.FollowObject
import app.pubky.rustadapter.InvalidObjectException
import app.pubky.rustadapter.MuteObject
import app.pubky.rustadapter.PostFile
import app.pubky.rustadapter.PostVersion
import app.pubky.rustadapter.ProfileObject
import app.pubky.rustadapter.ProfileValue
import app.pubky.rustadapter.SocialObjects
import app.pubky.rustadapter.TagObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Arrays

/**
 * Stands in for the crate, which the JVM cannot load. Its addresses are made up on purpose: the service has to use what it is
 * given, and what the crate really gives is `SocialObjectsContractTest`'s and the testnet's. As in the crate, every object
 * built differs from the one before.
 */
internal class FakeSocialObjects : SocialObjects {
    private var built = 100

    override fun validationLimitsJson(): String = """{"postNoteContentMaxLength":2000,"feedTagsMaxCount":5}"""

    override fun postUrl(author: String, id: String): String = "fake://$author/post/$id"

    override fun privatePostUrl(author: String, id: String): String = "fake://$author/hidden/$id"

    override fun createPost(
        author: String,
        content: String,
        kind: String,
        parent: String?,
        embed: String?,
        files: List<PostFile>,
    ): PostVersion {
        val json = buildJsonObject {
            put("content", ComposeRules.trimmed(content))
            put("kind", kind)
            put("parent", parent)
            put("embed", embed)
            put("attachments", buildJsonArray { files.forEach { file -> addJsonObject { put("uri", file.url); put("name", file.name) } } })
        }
        return version(author, id = "${++built}", json)
    }

    override fun editPost(author: String, id: String, headEditId: String, storedJson: String, content: String): PostVersion {
        val fields: Map<String, JsonElement> = Json.parseToJsonElement(storedJson).jsonObject
        // The crate checks every article it stores.
        if (fields["kind"] == JsonPrimitive("article") && ArticleContent.parse(content) == null) throw InvalidObjectException()
        return version(author, id, JsonObject(fields + ("content" to JsonPrimitive(ComposeRules.trimmed(content)))), "$headEditId+${++built}")
    }

    override fun createArticle(author: String, title: String, body: String, cover: String?): PostVersion {
        val json = buildJsonObject {
            put("content", envelope(emptyMap(), title, body, cover))
            put("kind", "article")
            put("parent", JsonNull)
            put("embed", JsonNull)
            put("attachments", buildJsonArray { })
        }
        return version(author, id = "${++built}", json)
    }

    /** As the crate does: the cover it is given is the one there is then, and everything it does not know stays. */
    override fun editArticle(
        author: String,
        id: String,
        headEditId: String,
        storedJson: String,
        title: String,
        body: String,
        cover: String?,
    ): PostVersion {
        val fields: Map<String, JsonElement> = Json.parseToJsonElement(storedJson).jsonObject
        val content = (fields["content"] as JsonPrimitive).content
        if (fields["kind"] != JsonPrimitive("article") || ArticleContent.parse(content) == null) throw InvalidObjectException()
        val edited = envelope(Json.parseToJsonElement(content).jsonObject, title, body, cover)
        return version(author, id, JsonObject(fields + ("content" to JsonPrimitive(edited))), "$headEditId+${++built}")
    }

    private fun envelope(stored: Map<String, JsonElement>, title: String, body: String, cover: String?): String {
        val known = mapOf("title" to JsonPrimitive(ComposeRules.trimmed(title)), "body" to JsonPrimitive(body))
        return JsonObject(known + listOfNotNull(cover?.let { "cover_image" to JsonPrimitive(it) }) + (stored - setOf("title", "body", "cover_image"))).toString()
    }

    private fun version(author: String, id: String, json: JsonObject, editId: String = id) =
        PostVersion(id, editId, postUrl(author, id), "${postUrl(author, id)}/$editId", json.toString())

    // Their members are compared by address, which the made-up ones here are none: see `CollectionObjects`.
    override fun createCollection(author: String, collection: CollectionValue): PostVersion = throw InvalidObjectException()

    override fun editCollection(author: String, id: String, headEditId: String, storedJson: String, collection: CollectionValue): PostVersion =
        throw InvalidObjectException()

    override fun createTag(author: String, target: String, label: String): TagObject =
        TagObject(tagUrl(author, target, label), """{"made":${++built}}""")

    override fun profileUrl(pubky: String): String = "fake://$pubky/profile"

    override fun tagDeletion(author: String, tagged: String, postId: String?, label: String): List<String> {
        val target = if (postId == null) profileUrl(tagged) else postUrl(tagged, postId)
        return listOf(tagUrl(author, "old/$target", label), tagUrl(author, target, label))
    }

    fun tagUrl(author: String, target: String, label: String) = "fake://$author/tag/$label/on/$target"

    /** The crate's answers for the labels of these tests: `SocialObjectsContractTest.aLabelIsTrimmedAndFoldedOrRefused`. */
    override fun tagLabel(label: String): String? = ComposeRules.trimmed(label)
        .map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")
        .takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= 20 && it.none { c -> c in ",: \t\n" } }

    override fun createFollow(author: String, followee: String): FollowObject {
        if (followee == NO_PUBKY) throw InvalidObjectException()
        return FollowObject("fake://$author/follow/$followee", """{"made":${++built}}""")
    }

    override fun followDeletion(author: String, followee: String): List<String> {
        if (followee == NO_PUBKY) throw InvalidObjectException()
        return listOf("fake://$author/old/follow/$followee", "fake://$author/follow/$followee")
    }

    override fun createMute(author: String, mutee: String): MuteObject {
        if (mutee == NO_PUBKY) throw InvalidObjectException()
        return MuteObject("fake://$author/mute/$mutee", """{"made":${++built}}""")
    }

    override fun muteDeletion(author: String, mutee: String): List<String> {
        if (mutee == NO_PUBKY) throw InvalidObjectException()
        return listOf("fake://$author/old/mute/$mutee", "fake://$author/mute/$mutee")
    }

    override fun createBookmark(author: String, target: String): BookmarkObject {
        if (NO_PUBKY in target) throw InvalidObjectException()
        return BookmarkObject(bookmarkUrl(author, target), """{"made":${++built}}""")
    }

    override fun bookmarkDeletion(author: String, target: String): List<String> {
        if (NO_PUBKY in target) throw InvalidObjectException()
        return listOf(bookmarkUrl(author, target))
    }

    /** As the crate's: a name holds the address, in hexadecimal here, or starts with "~" and leaves it to the content. */
    override fun bookmarkTarget(filename: String, json: String?): String? {
        if (filename.startsWith("~")) return json?.removePrefix("target=")?.takeIf { it != json }
        return if (HEX.matches(filename)) filename.hexToByteArray().decodeToString() else null
    }

    fun bookmarkUrl(author: String, target: String) = "pubky://$author/priv/social/v1/bookmarks/${target.encodeToByteArray().toHexString()}.json"

    override fun createProfile(author: String, profile: ProfileValue): ProfileObject = editProfile(author, "{}", profile)

    /** At its real address, since the app lists that directory itself. The config alone decides the id, and the tags are sorted by code point. */
    override fun createFeed(author: String, name: String, icon: String, config: FeedConfigValue): FeedObject {
        val labels = config.tags.orEmpty() + config.domainTags.orEmpty()
        val isKnown = config.reach in listOf("all", "following", "followers", "friends", "wot", "me") && config.sort in listOf("recent", "popularity") &&
            config.layout in listOf("columns", "wide", "visual", "list", "cards") &&
            config.content in listOf(null, "note", "article", "image", "video", "link", "file", "collection")
        if (!isKnown || config.tags?.isEmpty() == true || config.domainTags?.isEmpty() == true || labels.any { tagLabel(it) != it }) throw InvalidObjectException()
        val filters = buildJsonObject {
            fun list(labels: List<String>) = buildJsonArray { labels.distinct().sortedWith(BY_CODE_POINT).forEach { add(JsonPrimitive(it)) } }
            put("tags", config.tags?.let(::list) ?: JsonNull)
            config.domainTags?.let { put("domain_tags", list(it)) }
            put("reach", config.reach)
            put("layout", config.layout)
            put("sort", config.sort)
            put("content", config.content)
        }
        val json = buildJsonObject {
            put("feed", filters)
            put("name", ComposeRules.trimmed(name))
            put("icon", icon)
            put("created_at", 1_790_000_000_000 + ++built)
        }
        val id = "MADE" + filters.toString().hashCode().toUInt()
        return FeedObject(id, feedDeletion(author, id).last(), json.toString())
    }

    override fun feedDeletion(author: String, id: String): List<String> =
        listOf("pub", "priv").map { "pubky://$author/$it/social/v1/feeds/$id.json" }

    /** As the crate does: the known members are written, and what else the stored file has stays. */
    override fun editProfile(author: String, storedJson: String, profile: ProfileValue): ProfileObject {
        if (ComposeRules.trimmed(profile.name).isEmpty()) throw InvalidObjectException()
        val stored: Map<String, JsonElement> = Json.parseToJsonElement(storedJson).jsonObject
        val known = buildJsonObject {
            put("name", ComposeRules.trimmed(profile.name))
            put("bio", profile.bio)
            put("image", profile.image)
            val links = profile.links
            put("links", if (links == null) JsonNull else buildJsonArray { links.forEach { add(buildJsonObject { put("title", it.title); put("url", it.url) }) } })
            put("status", profile.status)
        }
        return ProfileObject(profileUrl(author), JsonObject(stored + known).toString())
    }

    override fun editId(url: String, id: String): String? =
        Regex("fake://[^/]+/(?:post|hidden)/\\Q$id\\E/([^/]+)").matchEntire(url)?.groupValues?.get(1)

    override fun postDeletion(author: String, id: String, publicUrls: List<String>, privateUrls: List<String>): List<String> {
        if (publicUrls.any { editId(it, id) == null }) throw InvalidObjectException()
        return listOf("fake://$author/old/$id") + publicUrls.sorted() + privateUrls.sorted()
    }

    companion object {
        /** What the crate would refuse to follow. */
        const val NO_PUBKY = "not-a-pubky"

        private val HEX = Regex("([0-9a-f]{2})+")

        /** As Rust compares strings. [String.compareTo] goes by UTF-16 unit, which puts an emoji before U+FF61. */
        private val BY_CODE_POINT = Comparator<String> { a, b -> Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray()) }
    }
}
