package app.pubky.testnet

import app.pubky.nexus.NexusTransport
import app.pubky.nexus.OkHttpNexusTransport
import app.pubky.nexus.SocialUri
import app.pubky.rustadapter.PublicReadException
import app.pubky.rustadapter.PublicReads
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.File
import java.util.Base64

/** What the homeserver has, asked past the app: by the crate's public reads, which need no login. */
class TestnetHomeserver(private val reads: PublicReads = PublicReads()) {
    @Serializable
    data class StoredPost(
        val content: String,
        val kind: String,
        val parent: String? = null,
        val embed: String? = null,
        val attachments: List<StoredFile> = emptyList(),
    )

    @Serializable
    data class StoredFile(val uri: String, val name: String? = null)

    @Serializable
    data class StoredTag(val uri: String, val label: String)

    /** A 0.x file's record, which names its blob. */
    @Serializable
    data class StoredRecord(val name: String, val src: String, @SerialName("content_type") val contentType: String, val size: Long)

    @Serializable
    private class StoredProfile(val name: String)

    /** Null when there is none. */
    suspend fun text(url: String): String? = try {
        reads.get(url)
    } catch (_: PublicReadException.NotFound) {
        null
    }

    /** As [text], of a file that is none. */
    suspend fun bytes(url: String): ByteArray? = text(url)?.let {
        if (it.startsWith(BASE64)) Base64.getDecoder().decode(it.removePrefix(BASE64)) else it.encodeToByteArray()
    }

    private suspend fun list(directory: String): List<String> {
        val entries = try {
            reads.list(directory)
        } catch (_: PublicReadException.NotFound) {
            emptyList()
        }
        check(entries.size < PAGE) { "more than one page, which this does not read" }
        return entries
    }

    /** The addresses of the versions of each post of [pubky], oldest first, by the post's id. */
    suspend fun posts(pubky: String): Map<String, List<String>> =
        list("pubky://$pubky/pub/social/v1/posts/").sorted().groupBy { checkNotNull(SocialUri.post(it)).id }

    suspend fun post(version: String): StoredPost = JSON.decodeFromString(checkNotNull(text(version)))

    /** Null when there is none. */
    suspend fun record(url: String): StoredRecord? = text(url)?.let { JSON.decodeFromString(it) }

    suspend fun tags(pubky: String): List<StoredTag> =
        list("pubky://$pubky/pub/social/v1/tags/").map { JSON.decodeFromString(checkNotNull(text(it))) }

    /** Whom [pubky] follows. */
    suspend fun follows(pubky: String): List<String> =
        list("pubky://$pubky/pub/social/v1/follows/").map { it.substringAfterLast('/').removeSuffix(".json") }

    /** The addresses of the files of [pubky]'s posts, whichever post has them. */
    suspend fun files(pubky: String): Set<String> = list("pubky://$pubky/pub/social/v1/files/").toSet()

    suspend fun name(pubky: String): String =
        JSON.decodeFromString<StoredProfile>(checkNotNull(text("pubky://$pubky/pub/social/v1/profile.json"))).name

    private companion object {
        /** The homeserver's default page. */
        const val PAGE = 100

        /** How the crate's public reads give what is no text. */
        const val BASE64 = "base64:"
        val JSON = Json { ignoreUnknownKeys = true }
    }
}

/**
 * Stands in for Nexus, which no test may ask. It learns nothing by itself: only [catchUp] has it read the homeserver, so what it knows
 * is what is stored there, and as of when the test says. It answers in Nexus's JSON, written out here and not by the app's models, inside
 * the app's own HTTP client, before any connection is made. Its index is in [file], as a Nexus outlives the app's process.
 *
 * Of Nexus it has the streams, posts, 0.x files and people Home, a thread, a profile's lists and the onboarding's suggestions ask for; anything else is a 404 or a 400. Its rules
 * are what the app expects of Nexus (docs/architecture.md, "Deleting"): a deleted post stays as a tombstone while a reply, a repost or a tag points at it and goes
 * otherwise, and an edit is stamped anew. An account's network is its own posts here, also once it follows somebody.
 */
class TestnetNexus(private val file: File, private val homeserver: TestnetHomeserver) {
    @Serializable
    private data class Post(
        val author: String,
        val id: String,
        /** The address of the version it has. */
        val version: String,
        val stored: TestnetHomeserver.StoredPost,
        val indexedAt: Long,
        val isDeleted: Boolean = false,
    ) {
        val uri get() = uriOf(author, id)

        fun pointsAt(uri: String) = stored.parent == uri || stored.embed == uri
    }

    @Serializable
    private data class Tag(val tagger: String, val uri: String, val label: String)

    @Serializable
    private data class Follow(val follower: String, val followee: String)

    @Serializable
    private data class Index(
        val posts: List<Post> = emptyList(),
        val tags: List<Tag> = emptyList(),
        val names: Map<String, String> = emptyMap(),
        val follows: List<Follow> = emptyList(),
        /** The 0.x files of the posts, by the address of their record. */
        val files: Map<String, TestnetHomeserver.StoredRecord> = emptyMap(),
    )

    @Volatile
    private var index: Index = if (file.exists()) Json.decodeFromString(file.readText()) else Index()

    /** The app's own transport and client, which gets every answer here. */
    val transport: NexusTransport =
        OkHttpNexusTransport(OkHttpNexusTransport.defaultClient().newBuilder().addInterceptor(Interceptor { answer(it.request()) }).build())

    /** Everybody it has read. */
    val people: Set<String> get() = index.names.keys

    /** Has everything [pubky]'s homeserver has by now, and nothing it does not. */
    suspend fun catchUp(pubky: String) {
        val stored = homeserver.posts(pubky)
        val known = index.posts.associateByTo(LinkedHashMap()) { it.uri }
        var now = maxOf(System.currentTimeMillis(), known.values.maxOfOrNull { it.indexedAt + 1 } ?: 0)
        for ((id, versions) in stored.toSortedMap()) {
            val uri = uriOf(pubky, id)
            val newest = versions.last()
            if (known[uri]?.version != newest) known[uri] = Post(pubky, id, newest, homeserver.post(newest), indexedAt = now++)
        }
        val tags = index.tags.filter { it.tagger != pubky } + homeserver.tags(pubky).map { Tag(pubky, it.uri, it.label) }
        // The newest first: what pointed at an older one may be gone too.
        for (post in known.values.filter { it.author == pubky && !it.isDeleted && it.id !in stored }.sortedByDescending { it.id }) {
            val isLinked = known.values.any { it.pointsAt(post.uri) } || tags.any { it.uri == post.uri }
            if (isLinked) {
                known[post.uri] = post.copy(stored = post.stored.copy(content = "", attachments = emptyList()), isDeleted = true)
            } else {
                known -= post.uri
            }
        }
        val follows = index.follows.filter { it.follower != pubky } + homeserver.follows(pubky).map { Follow(pubky, it) }
        val files = known.values.flatMap { it.stored.attachments }.map { it.uri }.filter { "/pub/pubky.app/files/" in it }.distinct()
            .mapNotNull { uri -> homeserver.record(uri)?.let { uri to it } }.toMap()
        index = Index(known.values.toList(), tags, index.names + (pubky to homeserver.name(pubky)), follows, files)
        file.writeText(Json.encodeToString(Index.serializer(), index))
    }

    /** The composite ids of the posts of [pubky] that it lacks, or has in an older version, in the order they were made. */
    suspend fun lacks(pubky: String): List<String> {
        val known = index.posts.associate { it.uri to it.version }
        return homeserver.posts(pubky).toSortedMap().filter { (id, versions) -> known[uriOf(pubky, id)] != versions.last() }.map { "$pubky:${it.key}" }
    }

    // Answers

    private fun answer(request: Request): Response {
        val (status, body) = answerTo(request, index)
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("")
            .body(body.toString().toResponseBody("application/json".toMediaType()))
            .build()
    }

    private fun answerTo(request: Request, index: Index): Pair<Int, JsonElement> {
        val url = request.url
        val path = url.pathSegments
        val route = path.joinToString("/")
        val found: JsonElement? = when {
            route == "v1/stream/posts" -> return stream(url, index)?.let { 200 to it } ?: (400 to JsonNull)
            route == "v1/stream/posts/by_ids" ->
                request.strings("post_ids").mapNotNull { id -> index.posts.firstOrNull { "${it.author}:${it.id}" == id } }.let { posts -> JsonArray(posts.map { index.view(it) }) }
            route == "v1/stream/users/by_ids" ->
                JsonArray(request.strings("user_ids").filter { it in index.names }.map { index.user(it, request.string("viewer_id")) })
            route == "v1/stream/users" -> return people(url, index)?.let { 200 to it } ?: (400 to JsonNull)
            route == "v0/files/by_ids" -> JsonArray(request.strings("uris").mapNotNull { uri -> index.files[uri]?.let { file(uri, it) } })
            route.startsWith("v1/post/") && path.size == 4 -> index.posts.firstOrNull { it.author == path[2] && it.id == path[3] }?.let { index.view(it) }
            route.startsWith("v1/user/") && path.size == 3 -> path[2].takeIf { it in index.names }?.let { index.user(it, url.queryParameter("viewer_id")) }
            else -> null
        }
        return if (found == null) 404 to JsonNull else 200 to found
    }

    /** Whom somebody follows, or as the most active people everybody it has; null for another list of people. */
    private fun people(url: HttpUrl, index: Index): JsonArray? {
        if (url.queryParameter("skip") != null) return null
        val listed = when (url.queryParameter("source")) {
            "following" -> index.follows.filter { it.follower == url.queryParameter("user_id") }.map { it.followee }
            "influencers" -> index.names.keys
            else -> return null
        }
        return JsonArray(listed.filter { it in index.names }.map { index.user(it, url.queryParameter("viewer_id")) })
    }

    private fun file(uri: String, record: TestnetHomeserver.StoredRecord): JsonObject = buildJsonObject {
        val owner = uri.removePrefix("pubky://").substringBefore('/')
        val id = uri.substringAfterLast('/')
        put("id", id)
        put("name", record.name)
        put("src", record.src)
        put("content_type", record.contentType)
        put("size", record.size)
        put("created_at", 1)
        put("indexed_at", 1)
        put("owner_id", owner)
        put("uri", uri)
        putJsonObject("urls") { put("main", "$owner/$id/main") }
    }

    /** Null for a stream it does not have. */
    private fun stream(url: HttpUrl, index: Index): JsonArray? {
        val author = url.queryParameter("author_id")
        val belongs: (Post) -> Boolean = when (url.queryParameter("source")) {
            "post_replies" -> uriOf(author.orEmpty(), url.queryParameter("post_id").orEmpty()).let { parent -> { it.stored.parent == parent } }
            "author_replies" -> { post -> post.author == author && post.stored.parent != null }
            "author" -> { post -> post.author == author && post.stored.parent == null }
            "wot" -> { post -> post.author == url.queryParameter("observer_id") && post.stored.parent == null }
            else -> return null
        }
        if (url.queryParameter("sorting") != "timeline" || url.queryParameter("skip") != null || url.queryParameter("tags") != null) return null
        val kind = url.queryParameter("kind")
        val start = url.queryParameter("start")?.toLong() ?: Long.MAX_VALUE
        val end = url.queryParameter("end")?.toLong() ?: 0
        val newestFirst = index.posts
            .filter { belongs(it) && (kind == null || it.stored.kind == kind) && it.indexedAt in end..start }
            .sortedByDescending { it.indexedAt }
        val ordered = if (url.queryParameter("order") == "ascending") newestFirst.asReversed() else newestFirst
        return JsonArray(ordered.take(checkNotNull(url.queryParameter("limit")).toInt()).map { index.view(it) })
    }

    /** Who applied each tag of the post or profile at [uri]. */
    private fun Index.taggers(uri: String): Map<String, List<String>> = tags.filter { it.uri == uri }.groupBy({ it.label }, { it.tagger })

    private fun views(taggersOf: Map<String, List<String>>) = JsonArray(
        taggersOf.map { (label, taggers) ->
            buildJsonObject {
                put("label", label)
                putJsonArray("taggers") { taggers.forEach { add(JsonPrimitive(it)) } }
                put("taggers_count", taggers.size)
            }
        },
    )

    private fun Index.view(post: Post): JsonObject = buildJsonObject {
        val own = taggers(post.uri)
        putJsonObject("details") {
            put("id", post.id)
            put("content", post.stored.content)
            put("indexed_at", post.indexedAt)
            put("author", post.author)
            put("kind", post.stored.kind)
            put("uri", post.uri)
            putJsonArray("attachments") { post.stored.attachments.forEach { add(JsonPrimitive(it.uri)) } }
            if (post.isDeleted) put("deleted", true)
        }
        putJsonObject("counts") {
            put("tags", own.values.sumOf { it.size })
            put("unique_tags", own.size)
            put("replies", posts.count { it.stored.parent == post.uri })
            put("reposts", posts.count { it.stored.embed == post.uri })
        }
        put("tags", views(own))
        putJsonObject("relationships") {
            put("replied", post.stored.parent)
            put("reposted", post.stored.embed)
            putJsonArray("mentioned") {}
        }
        put("bookmark", JsonNull)
    }

    private fun Index.user(pubky: String, viewer: String?): JsonObject = buildJsonObject {
        val applied = taggers("pubky://$pubky/pub/social/v1/profile.json")
        putJsonObject("details") {
            put("id", pubky)
            put("name", names[pubky])
            put("bio", JsonNull)
            put("image", JsonNull)
            put("links", JsonNull)
            put("status", JsonNull)
            put("indexed_at", 1)
        }
        putJsonObject("counts") {
            val (replies, own) = posts.filter { it.author == pubky }.partition { it.stored.parent != null }
            put("posts", own.size)
            put("replies", replies.size)
            put("tagged", applied.values.sumOf { it.size })
            put("unique_tags", applied.size)
            put("tags", tags.count { it.tagger == pubky })
            put("following", follows.count { it.follower == pubky })
            put("followers", follows.count { it.followee == pubky })
            put("friends", follows.count { it.follower == pubky && Follow(it.followee, pubky) in follows })
            put("collections", 0)
        }
        put("tags", views(applied))
        putJsonObject("relationship") {
            put("following", follows.any { it.follower == viewer && it.followee == pubky })
            put("followed_by", follows.any { it.follower == pubky && it.followee == viewer })
        }
    }

    private fun Request.sent(): JsonObject =
        Json.parseToJsonElement(Buffer().also { checkNotNull(body).writeTo(it) }.readUtf8()).jsonObject

    private fun Request.string(field: String): String? = sent()[field]?.jsonPrimitive?.contentOrNull

    private fun Request.strings(field: String): List<String> = sent().getValue(field).jsonArray.map { it.jsonPrimitive.content }

    private companion object {
        fun uriOf(author: String, id: String) = "pubky://$author/pub/social/v1/posts/$id"
    }
}
