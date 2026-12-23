package app.pubky.profile

import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.VIEWER
import app.pubky.nexus.NexusUserDetails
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
import java.io.File

internal const val PROFILE_URL = "fake://$VIEWER/profile"

/** A profile with something in every field, and a member this app does not know. */
internal const val PUBLISHED =
    """{"name":"Satoshi","bio":"A bio","image":"pubky://a/picture","links":[{"title":"WEBSITE","url":"https://example.com/"}],"status":"working","custom_ext":[42]}"""

/** One login's changes of the viewer's profile, over a made-up homeserver that stores them and the real cache. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ProfileRig(test: TestScope, directory: File, published: String? = PUBLISHED) {
    val own = OwnPostsRig(directory, UnconfinedTestDispatcher(test.testScheduler))
    val session = FakeSession(VIEWER).apply {
        text = { stored[it] }
        if (published != null) stored[PROFILE_URL] = published
    }
    val holder = SessionHolder()
    val login: SessionLogin = holder.install(session)
    val service = ProfileWriteService(holder, login, FakeSocialObjects())
    val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(test.testScheduler))
    val profile = OwnProfile(service, own.reader, scope)
    val status = profile.status

    /** What is on the homeserver. */
    val stored: JsonObject get() = json(checkNotNull(session.stored[PROFILE_URL]))

    /** Each profile that was sent, in order. */
    val sent: List<JsonObject> get() = session.writes.filter { it.url == PROFILE_URL }.map { json(checkNotNull(it.text)) }

    fun sent(field: String): List<String?> = sent.map { it.text(field) }

    /** The viewer as Nexus serves them. */
    fun details(status: String?, indexedAt: Long) = NexusUserDetails(
        id = VIEWER, name = "Satoshi", bio = "", links = emptyList(), status = status, image = null, indexedAt = indexedAt,
    )
}

internal fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

internal fun JsonObject.text(field: String): String? = get(field)?.jsonPrimitive?.contentOrNull
