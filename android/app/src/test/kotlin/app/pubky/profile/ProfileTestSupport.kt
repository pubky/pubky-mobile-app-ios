package app.pubky.profile

import androidx.compose.ui.graphics.ImageBitmap
import app.pubky.attachments.DeclaredFile
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PreparedAttachment
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.VIEWER
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusUser
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.NexusUserLink
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal const val PROFILE_URL = "fake://$VIEWER/profile"

/** A profile with something in every field, and a member this app does not know. */
internal const val PUBLISHED =
    """{"name":"Satoshi","bio":"A bio","image":"pubky://a/picture","links":[{"title":"WEBSITE","url":"https://example.com/"}],"status":"working","custom_ext":[42]}"""

/** One login's changes of the viewer's profile, over a made-up homeserver that stores them and the real cache. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ProfileRig(test: TestScope, directory: File, published: String? = PUBLISHED) {
    /** What Nexus answers for the viewer's profile, and how often it was asked. */
    var served: suspend () -> NexusHttpResponse = { throw IOException("no route to host") }
    var fetches = 0
    val own = OwnPostsRig(directory, UnconfinedTestDispatcher(test.testScheduler)) {
        fetches += 1
        served()
    }
    val avatars = FakeAvatarTools()
    val session = FakeSession(VIEWER).apply {
        text = { stored[it] }
        if (published != null) stored[PROFILE_URL] = published
    }
    val holder = SessionHolder()
    val login: SessionLogin = holder.install(session)
    val service = ProfileWriteService(holder, login, FakeSocialObjects())
    val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(test.testScheduler))
    var savedForms = 0
    val profile = OwnProfile(service, own.reader, own.posts.profile, scope, avatars) { savedForms += 1 }
    val status = profile.status

    /** What is on the homeserver. */
    val stored: JsonObject get() = json(checkNotNull(session.stored[PROFILE_URL]))

    /** Each profile that was sent, in order. */
    val sent: List<JsonObject> get() = session.writes.filter { it.url == PROFILE_URL }.map { json(checkNotNull(it.text)) }

    fun sent(field: String): List<String?> = sent.map { it.text(field) }

    /** What Nexus had indexed of [PUBLISHED], or of another [name] and [links]. */
    fun indexed(name: String = "Satoshi", links: List<NexusUserLink>? = listOf(NexusUserLink("WEBSITE", "https://example.com/")), image: String? = "pubky://a/picture"): NexusUser {
        val user = NexusClient.json.decodeFromString(NexusUser.serializer(), Fixtures.userJson(VIEWER, name))
        return user.copy(details = user.details.copy(bio = "A bio", image = image, links = links, status = "vacationing"))
    }

    fun answer(user: NexusUser) = NexusHttpResponse(200, NexusClient.json.encodeToString(NexusUser.serializer(), user).encodeToByteArray())

    suspend fun cache(user: NexusUser) = own.reader.read { _, epoch ->
        own.cache.write(NexusRepository.Key.userView(VIEWER, VIEWER), NexusUser.serializer(), user, epoch)
    }

    /** A form filled in with [user] from the cache. */
    suspend fun form(user: NexusUser = indexed()): EditProfileModel {
        cache(user)
        return profile.edit().also { it.load() }
    }

    /** The viewer as Nexus serves them. */
    fun details(status: String?, indexedAt: Long) = NexusUserDetails(
        id = VIEWER, name = "Satoshi", bio = "", links = emptyList(), status = status, image = null, indexedAt = indexedAt,
    )
}

/** Opens, cuts and uploads nothing: files with no picture in them, in the test's hands. */
internal class FakeAvatarTools : AvatarTools {
    class Source : AvatarSource {
        override val width = 400
        override val height = 300
        override val image: ImageBitmap get() = error("nothing draws it")
        var isReleased = false

        override fun release() {
            isReleased = true
        }
    }

    var opens: suspend (PickedContent) -> AvatarPick = { AvatarPick.Opened(Source()) }
    var uploads: suspend (PreparedAttachment) -> String = { "pubky://a/new${uploaded.size}" }
    val uploaded = mutableListOf<PreparedAttachment>()
    var cutting: suspend () -> Unit = {}
    val cut = mutableListOf<PreparedAttachment>()
    val removed = mutableListOf<PreparedAttachment>()

    override suspend fun open(content: PickedContent) = opens(content)

    override suspend fun cut(source: AvatarSource, area: CropArea): PreparedAttachment? {
        cutting()
        return PreparedAttachment(File("avatar${cut.size}"), "avatar${cut.size}", "image/jpeg", 3).also(cut::add)
    }

    override suspend fun upload(picture: PreparedAttachment): String {
        uploaded += picture
        return uploads(picture)
    }

    override fun remove(picture: PreparedAttachment) {
        removed += picture
    }
}

/** Never read: [FakeAvatarTools] opens it. */
internal class FakePick : PickedContent {
    override fun declared(): DeclaredFile? = null

    override fun open(): InputStream = throw IOException()

    override fun cancel() = Unit
}

/** A photo whose provider gives the start of it and then nothing, not even when it is cancelled, until the test ends ([close]). */
internal class StalledPick : PickedContent, AutoCloseable {
    private val stalled = CountDownLatch(1)
    private val ended = CountDownLatch(1)

    @Volatile
    var isCancelled = false
        private set

    override fun declared(): DeclaredFile? = null

    override fun open(): InputStream = object : InputStream() {
        private var isStarted = false

        override fun read() = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (isStarted) {
                stalled.countDown()
                ended.await()
                return -1
            }
            isStarted = true
            return START.copyInto(buffer, offset).let { START.size }
        }
    }

    override fun cancel() {
        isCancelled = true
    }

    /** Waits until the provider hangs, with the start of the photo written to [directory]. */
    fun awaitStall(directory: File) {
        assertTrue("the provider was asked", stalled.await(10, TimeUnit.SECONDS))
        assertEquals(listOf(START.size.toLong()), directory.listFiles().orEmpty().map { it.length() })
    }

    override fun close() = ended.countDown()

    private companion object {
        val START = byteArrayOf(-1, -40, -1, -31) + ByteArray(100)
    }
}

internal fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

internal fun JsonObject.text(field: String): String? = get(field)?.jsonPrimitive?.contentOrNull
