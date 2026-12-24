package app.pubky.feeds

import app.pubky.compose.WriteException
import app.pubky.compose.write
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin

/** The viewer's saved feeds on their homeserver. [SavedFeedsService] is the app's. Failures are [WriteException]s. */
interface SavedFeedsStore {
    /** All of them, the oldest first. */
    suspend fun list(): List<CustomFeed>
}

/**
 * Saved feeds in the signed-in user's private directory, read through the session alone: iOS's `CustomFeedsRepository`. As
 * [app.pubky.social.SocialWriteService] it is made for one [login] and asks nothing once that has ended.
 */
class SavedFeedsService(private val holder: SessionHolder, private val login: SessionLogin) : SavedFeedsStore {
    /** A file that cannot be read now, or is no feed, is left out and hides none of the others, as on iOS. */
    override suspend fun list(): List<CustomFeed> {
        val files = holder.write(login) { it.listAll("pubky://${login.owner}/priv/social/v1/feeds/") }
        val feeds = files.mapNotNull { url -> textOf(url)?.let { CustomFeed.parse(url, it) } }
        // An answer that was out while the login ended.
        if (!holder.isCurrent(login)) throw WriteException.NotSignedIn()
        return feeds.distinctBy { it.id }.sortedBy { it.createdAt }
    }

    private suspend fun textOf(url: String): String? = try {
        holder.write(login) { it.getText(url) }
    } catch (ended: WriteException.NotSignedIn) {
        throw ended
    } catch (_: WriteException) {
        null
    }
}
