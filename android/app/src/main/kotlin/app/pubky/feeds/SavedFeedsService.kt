package app.pubky.feeds

import app.pubky.compose.ComposeLimits
import app.pubky.compose.ComposeRules
import app.pubky.compose.WriteException
import app.pubky.compose.built
import app.pubky.compose.deleteIfThere
import app.pubky.compose.write
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin

/** The viewer's saved feeds on their homeserver. [SavedFeedsService] is the app's. Failures are [WriteException]s. */
interface SavedFeedsStore {
    /** All of them, the oldest first. */
    suspend fun list(): List<CustomFeed>

    /** Whether the login these are the feeds of has not ended. */
    val isCurrent: Boolean

    /** The crate's. */
    val limits: ComposeLimits

    /** [label] as it is stored; null when it is no valid tag. */
    fun storedLabel(label: String): String?

    /**
     * Stores [draft] and gives the feed as it was written. After any failure the same draft can be stored again: it is the same file.
     * With [old], the feed it was before, that file is deleted when the config, and so the address, is another. The new file is there by
     * then, so nobody is told when that fails. [WriteException.Rejected] for what [FeedRules.admits] does not, or the specs refuse.
     */
    suspend fun save(draft: FeedDraft, old: CustomFeed? = null): CustomFeed

    /** Deletes the feed's file, and a published copy of it. What is already gone counts as deleted. */
    suspend fun delete(feed: CustomFeed)
}

/**
 * Saved feeds in the signed-in user's private directory, read and written through the session alone: iOS's `CustomFeedsRepository` and
 * `FeedWriteService`. Their ids, addresses and JSON are the crate's ([objects]). As
 * [app.pubky.social.SocialWriteService] it is made for one [login] and asks nothing once that has ended.
 */
class SavedFeedsService(
    private val holder: SessionHolder,
    private val login: SessionLogin,
    private val objects: SocialObjects,
) : SavedFeedsStore {
    override val isCurrent: Boolean get() = holder.isCurrent(login)
    override val limits = ComposeLimits.from(objects.validationLimitsJson())
    private val rules = FeedRules(limits)

    override fun storedLabel(label: String): String? = objects.tagLabel(label)

    /** A file that cannot be read now, or is no feed, is left out and hides none of the others, as on iOS. */
    override suspend fun list(): List<CustomFeed> {
        val files = holder.write(login) { it.listAll("pubky://${login.owner}/priv/social/v1/feeds/") }
        val feeds = files.mapNotNull { url -> textOf(url)?.let { CustomFeed.parse(url, it) } }
        // An answer that was out while the login ended.
        if (!isCurrent) throw WriteException.NotSignedIn()
        return feeds.distinctBy { it.id }.sortedBy { it.createdAt }
    }

    override suspend fun save(draft: FeedDraft, old: CustomFeed?): CustomFeed {
        if (!rules.admits(draft)) throw WriteException.Rejected()
        val feed = built { objects.createFeed(login.owner, ComposeRules.trimmed(draft.name), rules.iconOf(draft.icon), rules.configOf(draft)) }
        val written = CustomFeed.parse(feed.url, feed.json)?.copy(id = feed.id) ?: throw WriteException.Rejected()
        holder.write(login) { it.putText(feed.url, feed.json) }
        if (old != null && old.id != feed.id) {
            try {
                delete(old)
            } catch (_: WriteException) {
                // It shows as a second feed from the next listing on, and can be deleted there.
            }
        }
        return written
    }

    override suspend fun delete(feed: CustomFeed) {
        for (url in built { objects.feedDeletion(login.owner, feed.id) }) holder.write(login) { it.deleteIfThere(url) }
    }

    private suspend fun textOf(url: String): String? = try {
        holder.write(login) { it.getText(url) }
    } catch (ended: WriteException.NotSignedIn) {
        throw ended
    } catch (_: WriteException) {
        null
    }
}
