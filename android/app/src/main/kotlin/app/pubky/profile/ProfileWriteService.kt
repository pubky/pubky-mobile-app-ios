package app.pubky.profile

import app.pubky.compose.WriteException
import app.pubky.compose.built
import app.pubky.compose.write
import app.pubky.rustadapter.ProfileLinkValue
import app.pubky.rustadapter.ProfileValue
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** There is no `profile.json` to change: the profile was deleted, and is not made again. */
class ProfileGoneException : Exception()

/** The specs' limits on a profile, from the crate's own list ([from]), so that a specs bump is followed. */
data class ProfileLimits(
    /** Of a status, in UTF-16 units while it is typed, as on web and iOS. */
    val statusLength: Int = 50,
    val nameMinLength: Int = 3,
    val nameMaxLength: Int = 50,
    val bioMaxLength: Int = 160,
    val linksMaxCount: Int = 5,
    val linkTitleMaxLength: Int = 100,
    val linkUrlMaxLength: Int = 300,
) {
    companion object {
        /** A limit the list lacks is today's, as on iOS. */
        fun from(validationLimitsJson: String): ProfileLimits {
            val limits = Json.parseToJsonElement(validationLimitsJson).jsonObject
            fun limit(name: String, today: Int) = limits[name]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: today
            return ProfileLimits(
                statusLength = limit("userStatusMaxLength", 50),
                nameMinLength = limit("userNameMinLength", 3),
                nameMaxLength = limit("userNameMaxLength", 50),
                bioMaxLength = limit("userBioMaxLength", 160),
                linksMaxCount = limit("userLinksMaxCount", 5),
                linkTitleMaxLength = limit("userLinkTitleMaxLength", 100),
                linkUrlMaxLength = limit("userLinkUrlMaxLength", 300),
            )
        }
    }
}

/** What changes the viewer's `profile.json`. [ProfileWriteService] is the app's. */
interface ProfileWrites {
    val limits: ProfileLimits

    /**
     * Stores the profile as [change] makes it out of the one stored now, and returns it as it was stored. One at a time, in the order
     * they were asked for. Throws [WriteException], or [ProfileGoneException] when there is none.
     */
    suspend fun update(change: (ProfileValue) -> ProfileValue): ProfileValue
}

/**
 * Changes the signed-in user's profile on their homeserver: iOS's `publishedProfile` and `profileObject` with
 * `LocalProfileModel.withWriteLock` around them.
 *
 * All of a profile is one file, and a write replaces it. So each change is made to the file as it is on the homeserver, read right
 * before, and what [update]'s caller leaves alone goes back as it was read, together with every member this app does not know. What
 * another client changed meanwhile is kept that way; only a change between the read and the write is lost, which no client can rule out.
 * A file that cannot be read as a profile is left alone.
 *
 * As [app.pubky.compose.PostWriteService] it is made for one [login] and does nothing once that has ended, the write after a read
 * included. The lock is the login's: a login that ended never holds up the next one.
 */
class ProfileWriteService(
    private val holder: SessionHolder,
    private val login: SessionLogin,
    private val objects: SocialObjects,
) : ProfileWrites {
    override val limits = ProfileLimits.from(objects.validationLimitsJson())

    /** Fair: whoever asks first is first. */
    private val oneAtATime = Mutex()

    override suspend fun update(change: (ProfileValue) -> ProfileValue): ProfileValue = oneAtATime.withLock {
        val url = built { objects.profileUrl(login.owner) }
        val json = holder.write(login) { it.getText(url) } ?: throw ProfileGoneException()
        val changed = built {
            val profile = change(StoredProfile.read(json))
            // Some clients store an empty address for no picture, which the specs refuse.
            objects.editProfile(login.owner, json, profile.copy(image = profile.image?.ifEmpty { null }))
        }
        holder.write(login) { it.putText(changed.url, changed.json) }
        built { StoredProfile.read(changed.json) }
    }
}

/** What the app reads of `profile.json`: a name, and what else there is. */
@Serializable
private data class StoredProfile(
    val name: String,
    val bio: String? = null,
    val image: String? = null,
    val links: List<Link>? = null,
    val status: String? = null,
) {
    override fun toString(): String = "StoredProfile(<redacted>)"

    @Serializable
    data class Link(val title: String, val url: String) {
        override fun toString(): String = "Link(<redacted>)"
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        fun read(json: String): ProfileValue = JSON.decodeFromString(serializer(), json).run {
            ProfileValue(name, bio, image, links?.map { ProfileLinkValue(it.title, it.url) }, status)
        }
    }
}
