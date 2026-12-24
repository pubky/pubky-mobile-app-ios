package app.pubky.bookmarks

import app.pubky.compose.WriteException
import app.pubky.compose.built
import app.pubky.compose.deleteIfThere
import app.pubky.compose.write
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin

/** What the viewer saved, on their homeserver. [BookmarkService] is the app's. Failures are [WriteException]s. */
interface BookmarkStore {
    /** Saves the post [id] of [author]. */
    suspend fun save(author: String, id: String)

    suspend fun remove(author: String, id: String)

    /** The addresses of everything saved, in no order that means anything. */
    suspend fun saved(): List<String>
}

/**
 * Bookmarks in the signed-in user's private directory: that part of iOS's `SocialWriteService+Bookmarks`. As
 * [app.pubky.social.SocialWriteService] it is made for one [login] and sends nothing once that has ended.
 */
class BookmarkService(
    private val holder: SessionHolder,
    private val login: SessionLogin,
    private val objects: SocialObjects,
) : BookmarkStore {
    /** One file per post, so sending it again after a lost answer changes nothing but its time. */
    override suspend fun save(author: String, id: String) {
        val bookmark = built { objects.createBookmark(login.owner, objects.postUrl(author, id)) }
        holder.write(login) { it.putText(bookmark.url, bookmark.json) }
    }

    /** What is already gone counts as deleted. */
    override suspend fun remove(author: String, id: String) {
        val urls = built { objects.bookmarkDeletion(login.owner, objects.postUrl(author, id)) }
        for (url in urls) holder.write(login) { it.deleteIfThere(url) }
    }

    /**
     * The name of nearly every file says what it saves, so the listing alone is enough; only one named after a hash is read. A file that
     * names nothing, or cannot be read now, is left out and hides none of the others. iOS reads the other files too.
     */
    override suspend fun saved(): List<String> {
        val files = holder.write(login) { it.listAll("pubky://${login.owner}/priv/social/v1/bookmarks/") }
        return files.mapNotNull { url ->
            val name = url.substringAfterLast('/')
            val stem = name.removeSuffix(".json")
            when {
                stem == name -> null
                stem.startsWith("~") -> contentOf(url)?.let { objects.bookmarkTarget(stem, it) }
                else -> objects.bookmarkTarget(stem)
            }
        }
    }

    private suspend fun contentOf(url: String): String? = try {
        holder.write(login) { it.getText(url) }
    } catch (ended: WriteException.NotSignedIn) {
        throw ended
    } catch (_: WriteException) {
        null
    }
}
