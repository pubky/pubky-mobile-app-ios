package app.pubky.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.compose.forget
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.NexusUserLink
import app.pubky.rustadapter.ProfileValue
import java.io.File

/**
 * The viewer's profile as they last saved it in this login, shown everywhere at once while Nexus catches up: iOS `LocalProfileModel`. It
 * applies until the login ends and is never compared with Nexus's, as on iOS; the status and the time of the profile stay Nexus's.
 *
 * Part of the login's [app.pubky.compose.OwnPosts], which the cards and the profile ask. On the main thread.
 */
class SavedProfile(private val reader: NexusReader) {
    /** What the last save did to the picture. */
    sealed interface Picture {
        /** Whatever Nexus shows. */
        data object Unchanged : Picture

        data object Removed : Picture

        /** A new one: the uploaded [file], which is deleted here once it is shown no more. */
        data class Replaced(val file: File) : Picture {
            override fun toString(): String = "Replaced(<redacted>)"
        }
    }

    private class Entry(val profile: ProfileValue, val picture: Picture)

    private var recorded: Entry? by mutableStateOf(null)

    private val entry: Entry? get() = recorded?.takeIf { reader.isOpen }

    val isEmpty: Boolean get() = entry == null

    /**
     * [stored] is the profile as it was written, [picture] what the save did to its picture. One left alone stays the last save's while the
     * profile still names that; one changed on another client since is Nexus's to show. It shows before anything here waits; then the
     * viewer's cached user pages go, in one step, unless they are the next login's by now.
     */
    suspend fun record(stored: ProfileValue, picture: Picture) {
        val before = recorded
        if (!reader.isOpen) {
            (picture as? Picture.Replaced)?.file?.delete()
            return
        }
        val kept = when {
            picture != Picture.Unchanged -> picture
            before != null && before.profile.image == stored.image -> before.picture
            else -> Picture.Unchanged
        }
        recorded = Entry(stored, kept)
        if (before?.picture != kept) before?.picture?.delete()
        reader.forget(listOf(Key.user(reader.viewer), Key.userView(reader.viewer, reader.viewer)))
    }

    /** [details] with what was saved, when they are the viewer's; the same object when nothing applies. */
    fun shown(details: NexusUserDetails): NexusUserDetails {
        if (details.id != reader.viewer) return details
        val saved = entry?.profile ?: return details
        return details.copy(
            name = saved.name,
            bio = saved.bio.orEmpty(),
            image = saved.image,
            links = saved.links.orEmpty().map { NexusUserLink(it.title, it.url) },
        )
    }

    /** What the last save made of the picture of [pubky]; null for anyone but the viewer, and before a save. */
    fun picture(pubky: String): Picture? = if (pubky == reader.viewer) entry?.picture else null

    /** The [names] of mentioned people, with the viewer's own as saved. */
    fun shown(names: Map<String, String>): Map<String, String> = entry?.let { names + (reader.viewer to it.profile.name) } ?: names

    /** The login has ended: nothing is shown any more, and the picture's file goes. */
    fun end() {
        val before = recorded
        recorded = null
        before?.picture?.delete()
    }

    private fun Picture.delete() {
        if (this is Picture.Replaced) file.delete()
    }
}
