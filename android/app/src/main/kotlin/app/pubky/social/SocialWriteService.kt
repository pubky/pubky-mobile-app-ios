package app.pubky.social

import app.pubky.compose.built
import app.pubky.compose.deleteIfThere
import app.pubky.compose.write
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin

/** What the viewer does to other people, besides posting. [SocialWriteService] is the app's. Failures are [app.pubky.compose.WriteException]s. */
interface SocialWrites {
    suspend fun follow(pubky: String)

    suspend fun unfollow(pubky: String)

    /** Puts [label], as it is stored, on [target]. */
    suspend fun tag(target: TagTarget, label: String)

    suspend fun untag(target: TagTarget, label: String)
}

/**
 * Follows and tags to the signed-in user's homeserver: that part of iOS's `SocialWriteService`. As [app.pubky.compose.PostWriteService] it is
 * made for one [login] and sends nothing once that has ended, and only the debug build constructs one.
 */
class SocialWriteService(
    private val holder: SessionHolder,
    private val login: SessionLogin,
    private val objects: SocialObjects,
) : SocialWrites {
    /** One file per person, so sending it again after a lost answer changes nothing but its time. */
    override suspend fun follow(pubky: String) {
        val follow = built { objects.createFollow(login.owner, pubky) }
        holder.write(login) { it.putText(follow.url, follow.json) }
    }

    /** Both files a follow can be in, the 0.x one first. What is already gone counts as deleted, so after a failure the same call goes on. */
    override suspend fun unfollow(pubky: String) {
        for (url in built { objects.followDeletion(login.owner, pubky) }) holder.write(login) { it.deleteIfThere(url) }
    }

    /** One file per target and label, as [follow]'s is. The target is named by its v1 address. */
    override suspend fun tag(target: TagTarget, label: String) {
        val tag = built {
            val url = target.postId?.let { objects.postUrl(target.pubky, it) } ?: objects.profileUrl(target.pubky)
            objects.createTag(login.owner, url, label)
        }
        holder.write(login) { it.putText(tag.url, tag.json) }
    }

    /** Every file the tag can be in, those of the 0.x layout first, as [unfollow] does. */
    override suspend fun untag(target: TagTarget, label: String) {
        for (url in built { objects.tagDeletion(login.owner, target.pubky, target.postId, label) }) holder.write(login) { it.deleteIfThere(url) }
    }
}
