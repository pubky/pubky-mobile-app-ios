package app.pubky.nexus

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.util.Collections

/**
 * The synthetic fixtures in `src/test/resources/nexus/` (their README lists what each holds) and the identifiers in
 * them. Every pubky, id and hash was generated for these tests; none is a real account, post or file.
 */
object Fixtures {
    const val AUTHOR_A = "5gew1966n75ruspnjftqu36g8hig7wb93ftoy5kmqp314bdwo9gw"
    const val AUTHOR_B = "cf7w976qet3stfe18jq6539gsisonzh1xi5ceq4ppgek5t1pgo76"
    const val AUTHOR_C = "6jrmwematx56c8oknzokx56qdpsp1zitt15n4chozgncbhasewdy"
    const val MODERATOR = "uoyhfpibib9fzje7e8ytds6zneegyyt8dimgfj5ngxzo9qe94jus"
    const val VIEWER = "jnpcbe96u1ota9zzk9hh1u1ie1esjyym1akqkjat5j16f4uki9rg"

    const val HASH_1 = "8871ZKDXXQYF62W49MYTGBKTVF"
    const val HASH_2 = "K8M03SKMSPPEMKZCD1TNHVQ584"
    const val HASH_3 = "SVRW04D1KK45EM4CMHG6SBQ3NE"
    const val HASH_4 = "H8P8GGZJV3DTG2GEDR6YMPZRTV"

    fun id(n: Int): String = "0FX000000000$n"

    fun compositeId(author: String, n: Int): String = "$author:${id(n)}"

    fun legacyPostUri(author: String, n: Int): String = "pubky://$author/pub/pubky.app/posts/${id(n)}"

    fun v1PostUri(author: String, n: Int): String = "pubky://$author/pub/social/v1/posts/${id(n)}"

    fun legacyFileUri(author: String, fileId: String): String = "pubky://$author/pub/pubky.app/files/$fileId"

    fun v1FileUri(author: String, filename: String): String = "pubky://$author/pub/social/v1/files/$filename"

    fun text(name: String): String =
        checkNotNull(Fixtures::class.java.getResource("/nexus/$name")) { "missing fixture $name" }.readText()

    fun bytes(name: String): ByteArray = text(name).encodeToByteArray()

    fun <T> decode(serializer: KSerializer<T>, name: String): T = NexusClient.json.decodeFromString(serializer, text(name))

    /** A synthetic post in Nexus's shape, for tests that need many. */
    fun postJson(
        author: String,
        id: String,
        indexedAt: Long,
        content: String = "post $id",
        attachments: List<String> = emptyList(),
        reposted: String? = null,
    ): String {
        val attachmentList = attachments.joinToString(",") { "\"$it\"" }
        val repostedJson = reposted?.let { "\"$it\"" } ?: "null"
        return """{"details":{"id":"$id","content":"$content","indexed_at":$indexedAt,"author":"$author",""" +
            """"kind":"short","uri":"pubky://$author/pub/social/v1/posts/$id","attachments":[$attachmentList]},""" +
            """"counts":{"tags":0,"unique_tags":0,"replies":0,"reposts":0},"tags":[],""" +
            """"relationships":{"replied":null,"reposted":$repostedJson,"mentioned":[]},"bookmark":null}"""
    }

    /** A synthetic user in Nexus's shape. */
    fun userJson(id: String, name: String): String =
        """{"details":{"id":"$id","name":"$name","bio":"","image":null,"links":null,"status":null,""" +
            """"indexed_at":1789500000000},"counts":{"tagged":0,"tags":0,"unique_tags":0,"posts":0,"replies":0,""" +
            """"collections":0,"following":0,"followers":0,"friends":0},"tags":[],""" +
            """"relationship":{"following":false,"followed_by":false}}"""
}

/**
 * A stand-in for the crate's `v1_media_filename` and `media_type_for_filename`
 * (`rust/pubky-app-specs-ffi/src/social_v1.rs`), which JVM tests cannot load. It follows what the crate's own tests
 * pin: public `/pub/social/v1/files/{hash}.{ext}` only, a 26-character Crockford hash, an extension from the specs'
 * strip set (case-sensitive), and the type of the text after the last dot, `application/octet-stream` otherwise.
 */
object CrateRulesV1MediaNames : V1MediaNames {
    private val types = linkedMapOf(
        "jpg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp",
        "svg" to "image/svg+xml", "csv" to "text/csv", "mp4" to "video/mp4", "mpeg" to "video/mpeg",
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "pdf" to "application/pdf", "json" to "application/json",
        "xml" to "application/xml", "zip" to "application/zip", "js" to "application/javascript",
        "css" to "text/css", "html" to "text/html", "txt" to "text/plain",
    )
    private val extensions = types.keys + "bin"
    private val owner = Regex("[ybndrfg8ejkmcpqxot1uwisza345h769]{52}")
    private val hash = Regex("[0-9A-HJKMNP-TV-Z]{26}")

    override fun filename(uri: String): String? {
        val parts = SocialUri.parse(uri) ?: return null
        if (!uri.startsWith("pubky://") || !owner.matches(parts.authority)) return null
        val name = parts.path.removePrefix("/pub/social/v1/files/").takeIf { it != parts.path } ?: return null
        val dot = name.indexOf('.')
        if (dot < 0 || '/' in name) return null
        return name.takeIf { hash.matches(name.substring(0, dot)) && name.substring(dot + 1) in extensions }
    }

    override fun mediaType(filename: String): String =
        types[filename.substringAfterLast('.')] ?: "application/octet-stream"
}

/** A [NexusTransport] that records every request and answers from [responder]. */
class RecordingTransport(private val responder: (NexusHttpRequest) -> NexusHttpResponse) : NexusTransport {
    val requests: MutableList<NexusHttpRequest> = Collections.synchronizedList(mutableListOf())

    override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
        requests += request
        return responder(request)
    }

    fun requestsTo(path: String): List<NexusHttpRequest> = requests.filter { it.path == path }
}

val NexusHttpRequest.path: String get() = URI(url).rawPath

val NexusHttpRequest.query: String? get() = URI(url).rawQuery

fun NexusHttpRequest.bodyJson(): JsonElement = NexusClient.json.parseToJsonElement(checkNotNull(body).decodeToString())

/** The strings of the JSON array under [key] in a request body. */
fun NexusHttpRequest.bodyStrings(key: String): List<String> =
    bodyJson().jsonObject.getValue(key).jsonArray.map { it.jsonPrimitive.content }

fun ok(body: String): NexusHttpResponse = NexusHttpResponse(200, body.encodeToByteArray())

fun ok(body: ByteArray): NexusHttpResponse = NexusHttpResponse(200, body)

val notFound: NexusHttpResponse = NexusHttpResponse(404, ByteArray(0))

/**
 * A fake Nexus over the fixtures: the stream answers [streamFixture], and each `by_ids` endpoint answers the fixture
 * elements the request asked for, plus every malformed element in it (they stand for records Nexus sends broken).
 */
class FixtureNexus(private val streamFixture: String = "mixed-feed.json") : (NexusHttpRequest) -> NexusHttpResponse {
    override fun invoke(request: NexusHttpRequest): NexusHttpResponse =
        when (request.path) {
            "/v1/stream/posts" -> ok(Fixtures.bytes(streamFixture))
            "/v1/stream/posts/by_ids" -> ok(select("posts-by-ids.json", request.bodyStrings("post_ids"), NexusPost.serializer()) { it.details.compositeId })
            "/v1/stream/users/by_ids" -> ok(select("users-by-ids.json", request.bodyStrings("user_ids"), NexusUser.serializer()) { it.details.id })
            "/v0/files/by_ids" -> ok(select("files-by-ids.json", request.bodyStrings("uris"), NexusFileDetails.serializer()) { it.uri })
            else -> notFound
        }

    private fun <T> select(fixture: String, ids: List<String>, serializer: KSerializer<T>, key: (T) -> String): String {
        val elements = NexusClient.json.parseToJsonElement(Fixtures.text(fixture)).jsonArray.filter { element ->
            val decoded = runCatching { NexusClient.json.decodeFromJsonElement(serializer, element) }.getOrNull()
            decoded == null || key(decoded) in ids
        }
        return JsonArray(elements).toString()
    }
}

/** A JSON string literal, for building bodies. */
fun jsonString(value: String): String = JsonPrimitive(value).toString()
