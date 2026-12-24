package app.pubky.collections

import app.pubky.attachments.AttachmentIntake
import app.pubky.attachments.AttachmentPublisher
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentUploadService
import app.pubky.attachments.OriginalPicture
import app.pubky.attachments.PreparationException
import app.pubky.attachments.PreparedAttachment
import app.pubky.bookmarks.BookmarkService
import app.pubky.bookmarks.Bookmarks
import app.pubky.compose.FRIEND
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.PostWriteService
import app.pubky.compose.VIEWER
import app.pubky.compose.nexusPost
import app.pubky.compose.uri
import app.pubky.home.Answer
import app.pubky.home.FakeNexus
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusPost
import app.pubky.nexus.TimelinePost
import app.pubky.rustadapter.CollectionValue
import app.pubky.rustadapter.InvalidObjectException
import app.pubky.rustadapter.MediaFileDescriptor
import app.pubky.rustadapter.MediaFiles
import app.pubky.rustadapter.PostVersion
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * [FakeSocialObjects] with v1's own addresses for posts, by which a collection names its members, and the crate's two calls for collections:
 * as there, an edit writes what it is given and leaves everything else of the stored post, its content and its members as it was, and a stored
 * member that is only an address, as 0.x had them, is refused. What the crate
 * really gives is `SocialObjectsContractTest`'s.
 */
internal class CollectionObjects(private val fake: FakeSocialObjects = FakeSocialObjects()) : SocialObjects by fake {
    private var built = 500

    override fun postUrl(author: String, id: String): String = "pubky://$author/pub/social/v1/posts/$id"

    override fun privatePostUrl(author: String, id: String): String = "pubky://$author/priv/social/v1/posts/$id"

    override fun profileUrl(pubky: String): String = "pubky://$pubky/pub/social/v1/profile.json"

    override fun editId(url: String, id: String): String? = url.substringAfterLast("/posts/$id/", "").removeSuffix(".json").ifEmpty { null }

    override fun createCollection(author: String, collection: CollectionValue): PostVersion {
        val post = buildJsonObject {
            put("content", content(emptyMap(), collection))
            put("kind", "collection")
            put("parent", JsonNull)
        }
        val id = "N${++built}"
        return version(author, id, id, post)
    }

    override fun editCollection(author: String, id: String, headEditId: String, storedJson: String, collection: CollectionValue): PostVersion {
        val post: Map<String, JsonElement> = Json.parseToJsonElement(storedJson).jsonObject
        if (post["kind"] != JsonPrimitive("collection")) throw InvalidObjectException()
        val stored = Json.parseToJsonElement((post["content"] as JsonPrimitive).content).jsonObject
        return version(author, id, "$headEditId+${++built}", JsonObject(post + ("content" to JsonPrimitive(content(stored, collection)))))
    }

    override fun postDeletion(author: String, id: String, publicUrls: List<String>, privateUrls: List<String>): List<String> = publicUrls.sorted() + privateUrls.sorted()

    private fun content(stored: Map<String, JsonElement>, collection: CollectionValue): String {
        val before = stored["items"]?.jsonArray.orEmpty().associate { item -> (item as? JsonObject ?: throw InvalidObjectException()).let { it["uri"] to it } }
        val items = collection.items.map { item ->
            val uri = JsonPrimitive(item.uri)
            JsonObject(before[uri].orEmpty() - "note" + ("uri" to uri) + listOfNotNull(item.note?.let { "note" to JsonPrimitive(it) }))
        }
        val known = buildJsonObject {
            put("name", collection.name)
            collection.description?.let { put("description", it) }
            put("items", JsonArray(items))
            collection.cover?.let { put("cover_image", it) }
            put("layout", collection.layout)
        }
        return JsonObject(stored - setOf("name", "description", "items", "cover_image", "layout") + known).toString()
    }

    private fun version(author: String, id: String, editId: String, json: JsonObject) =
        PostVersion(id, editId, postUrl(author, id), "${postUrl(author, id)}/$editId.json", json.toString())
}

/** The content of a collection of these members, by composite id. */
internal fun collectionContent(name: String = "Reading list", items: List<String> = emptyList()): String = buildJsonObject {
    put("name", name)
    put("items", buildJsonArray { items.forEach { add(buildJsonObject { put("uri", uri(it)) }) } })
    put("layout", "grid")
}.toString()

/** A collection of the viewer's as a list from Nexus has it. */
internal fun viewersCollection(id: String, content: String = collectionContent()): TimelinePost = collectionOf(VIEWER, id, content)

internal fun collectionOf(author: String, id: String, content: String = collectionContent()): TimelinePost =
    nexusPost(id, author, kind = "collection").let { it.copy(post = it.post.copy(details = it.post.details.copy(content = content))) }

/** A post of someone else's, which Nexus says [collections] collections hold. */
internal fun member(id: String, collections: Long? = null): TimelinePost =
    nexusPost(id, author = FRIEND).let { it.copy(post = it.post.copy(counts = it.post.counts.copy(collections = collections))) }

/** How a JPEG begins. */
internal val JPEG = byteArrayOf(-1, 0xD8.toByte(), -1, 0xE0.toByte())

/** One login's [CollectionCuration] over the service, a homeserver that lists what it stores, and the real cache in [directory]. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CollectionsRig(directory: File, test: TestScope, val nexus: FakeNexus) {
    val own = OwnPostsRig(directory, UnconfinedTestDispatcher(test.testScheduler), nexus)
    val objects = CollectionObjects()
    val session = FakeSession(VIEWER).apply {
        listing = { prefix -> stored.keys.filter { it.startsWith(prefix) } }
        text = { stored[it] }
    }
    val holder = SessionHolder()
    val login: SessionLogin = holder.install(session)
    val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(test.testScheduler))
    val bookmarks = Bookmarks(BookmarkService(holder, login, objects), own.reader, scope) { own.time }

    /** Where the covers are, picked and sanitized. */
    val covers = File(directory, "covers")
    private val scratch = AttachmentScratch(covers)
    var preparationFailure: PreparationException.Reason? = null

    /** Holds up the sanitizing, also of a pick nobody waits for any more. */
    var preparing: suspend () -> Unit = {}
    private val posts = PostWriteService(holder, login, objects)

    /** As v1 names a file: by what is in it. */
    private val files = object : MediaFiles {
        override suspend fun describe(author: String, filePath: String, mimeType: String): MediaFileDescriptor {
            val id = File(filePath).readText().filter(Char::isLetterOrDigit)
            return MediaFileDescriptor(id, "/$id", "pubky://$author/pub/social/v1/files/$id.jpg", 1, "hash")
        }
    }
    private val publisher = AttachmentPublisher(posts, AttachmentUploadService(holder, login, files), ::sanitized)
    val service = CollectionWriteService(holder, login, objects, publisher::uploadAlone)

    /** Stands in for the device's look at a GIF. */
    var isBroken: (ByteArray) -> Boolean = { false }
    private val picker = UnconfinedTestDispatcher(test.testScheduler).let { CoverPicker(AttachmentIntake(scratch, it, it)::accept, ::sanitized, scratch) { file -> isBroken(file.readBytes()) } }
    var createdNotices = 0
    val curation = CollectionCuration(service, posts::delete, own.reader, own.posts, bookmarks, scope, picker) { createdNotices += 1 }

    /** Stands in for the device's decoder: "clean" and what the original said after its first bytes. */
    private suspend fun sanitized(original: OriginalPicture): PreparedAttachment {
        withContext(NonCancellable) { preparing() }
        preparationFailure?.let { throw PreparationException(it) }
        val (file, output) = scratch.create(scratch.generation, "jpg")
        output.use { it.write("clean${original.file.readBytes().drop(JPEG.size).toByteArray().decodeToString()}".encodeToByteArray()) }
        scratch.remove(original.file)
        return PreparedAttachment(file, file.name, "image/jpeg", file.length())
    }
    val overlay get() = own.posts.collections

    /** Nexus lists these as the viewer's collections. */
    fun lists(vararg collections: TimelinePost) {
        nexus.firstPage = { Answer.Body(collections.joinToString(",", "[", "]") { NexusClient.json.encodeToString(NexusPost.serializer(), it.post) }) }
    }

    /** The homeserver has the collection [id] saying [content], as [editId], and with these fields beside it. */
    fun serve(id: String, content: String = collectionContent(), editId: String = id, extra: Map<String, JsonElement> = emptyMap()) {
        val post = JsonObject(mapOf("content" to JsonPrimitive(content), "kind" to JsonPrimitive("collection")) + extra)
        session.stored["${urlOf(id)}/$editId.json"] = post.toString()
    }

    fun urlOf(id: String) = objects.postUrl(VIEWER, id)

    /** The post the last write put, and what the collection then says. */
    val put: JsonObject get() = Json.parseToJsonElement(checkNotNull(session.writes.last().text)).jsonObject
    val putContent: JsonObject get() = Json.parseToJsonElement((put["content"] as JsonPrimitive).content).jsonObject
    val putItems: List<String> get() = checkNotNull(putContent["items"]).jsonArray.map { (it.jsonObject["uri"] as JsonPrimitive).content }

    /** What is on the device of all covers that were picked. */
    val coverFiles: List<String> get() = covers.listFiles().orEmpty().map { it.readText() }

    /** What the last press came to, in the sheet that has to be open for that. */
    val told get() = bookmarks.notice?.message
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun collectionsTest(directory: File, body: suspend TestScope.(CollectionsRig) -> Unit) = runTest {
    Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
    val rig = CollectionsRig(directory, this, FakeNexus(firstPage = { Answer.Body("[]") }))
    try {
        body(rig)
    } finally {
        rig.curation.end()
        rig.scope.cancel()
        Dispatchers.resetMain()
    }
}
