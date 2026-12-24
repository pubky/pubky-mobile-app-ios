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

/** What became of [ProfileWrites.create]. */
sealed interface ProfileCreation {
    /** The profile as it is on the homeserver now. */
    val profile: ProfileValue

    data class Created(override val profile: ProfileValue) : ProfileCreation

    /** Another client was faster. Its [profile] was left alone. */
    data class Existed(override val profile: ProfileValue) : ProfileCreation
}

/** What changes the viewer's `profile.json`. [ProfileWriteService] is the app's. */
interface ProfileWrites {
    val limits: ProfileLimits

    /**
     * Stores the profile as [change] makes it out of the one stored now, and returns it as it was stored. One at a time, in the order
     * they were asked for. Throws [WriteException], or [ProfileGoneException] when there is none.
     */
    suspend fun update(change: (ProfileValue) -> ProfileValue): ProfileValue

    /** Stores the account's first profile, in turn with the updates, unless there is one that did not come from here. Throws [WriteException]. */
    suspend fun create(profile: ProfileValue): ProfileCreation

    /** The profile as it is stored now, null when there is none. Throws [WriteException]. */
    suspend fun stored(): ProfileValue?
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

    /** Runs [block] in turn with the changes: one under way ends first, and those asked for meanwhile wait: iOS `withWriteLock`. */
    suspend fun exclusively(block: suspend () -> Unit) = oneAtATime.withLock { block() }

    /** Every first profile sent whose answer never came, or came as a failure: finding one of them stored is no other client's work. */
    private val sent = mutableSetOf<String>()

    /**
     * Unlike iOS and web, which send the first profile without looking, this looks right before: a pubky can get its profile on another
     * client while the form is open here, and the write would replace all of it. Only one stored between the look and the write is still
     * lost, as with [update]. A file that cannot be read, or not as a profile, is left alone too, and nothing is written.
     */
    override suspend fun create(profile: ProfileValue): ProfileCreation = oneAtATime.withLock {
        val first = built { objects.createProfile(login.owner, profile) }
        val json = holder.write(login) { it.getText(first.url) }
        val next = when (json) {
            null -> first
            first.json if json in sent -> null
            // The answer to an earlier try was lost, and the form has changed since.
            in sent -> built { objects.editProfile(login.owner, json, profile) }
            else -> return@withLock ProfileCreation.Existed(built { StoredProfile.read(json) })
        }
        if (next != null) {
            val isNew = sent.add(next.json)
            try {
                holder.write(login) { it.putText(next.url, next.json) }
            } catch (error: WriteException) {
                // It cannot have landed. An earlier try of the same still may have.
                if (isNew && error.isDefiniteRefusal) sent -= next.json
                throw error
            }
        }
        ProfileCreation.Created(built { StoredProfile.read((next ?: first).json) })
    }

    override suspend fun stored(): ProfileValue? = oneAtATime.withLock {
        val url = built { objects.profileUrl(login.owner) }
        holder.write(login) { it.getText(url) }?.let { json -> built { StoredProfile.read(json) } }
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
