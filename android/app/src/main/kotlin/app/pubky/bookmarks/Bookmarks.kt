package app.pubky.bookmarks

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import app.pubky.R
import app.pubky.compose.OwnPosts
import app.pubky.compose.WriteException
import app.pubky.compose.admits
import app.pubky.compose.forget
import app.pubky.home.COLLECTION
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.TimelinePost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

/** How a press on a bookmark ended, in iOS's words. Two of the same are two notices ([id]). */
data class BookmarkNotice(@param:StringRes val message: Int, val isError: Boolean, val id: String = UUID.randomUUID().toString())

/**
 * What the viewer saved, over what Nexus says: iOS `BookmarkModel`. A press shows at once wherever the post is drawn and is taken back when
 * the homeserver refuses it; accepted, it holds for the rest of the login, against older copies of the post too.
 *
 * Bookmarks are private. Everything here is in memory only, and only what the viewer's own session read or wrote; of it the device
 * keeps the cached first page of a list ([bookmarksFilter]), in the account's cache, which an explicit sign-out wipes.
 *
 * Part of the login's [app.pubky.compose.Composers]. The writes run in [scope], which outlives a screen and a rotation. Once the login has
 * ended ([NexusReader.isOpen]) nothing here is shown any more, and a late answer changes nothing. On the main thread.
 */
class Bookmarks(
    private val store: BookmarkStore,
    private val reader: NexusReader,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** The viewer's last choice for a post, which was [post] then. [savedAt] is when they last saved it; an unsaved one keeps that, and so its place in a list. */
    private data class Entry(val post: TimelinePost, val isSaved: Boolean, val savedAt: Long?) {
        override fun toString(): String = "Entry(<redacted>)"
    }

    /**
     * What the viewer's recent presses change in the count of their bookmarks: [delta] on [base], the count that was cached when the first of
     * them began, or null when none was. One for all presses, until [OwnPosts.LIFETIME_MILLIS] after the last.
     */
    private data class CountHold(val base: Long?, val delta: Long, val changedAt: Long)

    /** By composite id, for the login. */
    private var entries by mutableStateOf(emptyMap<String, Entry>())

    /** Composite ids of what the homeserver lists; null until it was read. */
    private var listed by mutableStateOf<Set<String>?>(null)
    private var hold by mutableStateOf<CountHold?>(null)
    private var pending by mutableStateOf(emptySet<String>())

    /** Which hold there is, so that the end of a write that belongs to an earlier one leaves it alone. */
    private var holds = 0
    private var syncing: Job? = null

    private var opened by mutableStateOf<TimelinePost?>(null)
    private var told by mutableStateOf<BookmarkNotice?>(null)
    private var followTold by mutableStateOf<BookmarkNotice?>(null)

    // Reading

    /** Reads what is saved, once for the login, so that the cards know: Nexus does not. A failure is not told and is tried again with the next call. */
    fun sync() {
        if (listed != null || syncing?.isActive == true || !reader.isOpen) return
        syncing = scope.launch {
            try {
                addresses()
            } catch (_: NexusException) {
                // As on iOS, cards then go by the post's own copy.
            }
        }
    }

    /**
     * The addresses of what is saved, read anew, for a list of them ([NexusRepository.fetchBookmarked]). Once the login has ended nobody gets
     * them, however late the homeserver answers: whoever asks for posts by them would tell Nexus after the sign-out.
     */
    suspend fun addresses(): List<String> {
        val addresses = try {
            store.saved()
        } catch (_: WriteException) {
            throw if (reader.isOpen) NexusException.Network() else NexusException.Cancelled()
        }
        if (!reader.isOpen) throw NexusException.Cancelled()
        // A choice made in this login wins over the list, which may have been read before it was written. One still on its way is settled by
        // its answer ([toggle]).
        val (saved, removed) = entries.filterKeys { it !in pending }.entries.partition { it.value.isSaved }
        listed = NexusRepository.compositeIds(addresses).toSet() - removed.map { it.key }.toSet() + saved.map { it.key }
        return addresses
    }

    fun isSaved(post: TimelinePost): Boolean {
        if (!reader.isOpen) return false
        return entries[post.id]?.isSaved ?: listed?.contains(post.id) ?: (post.post.bookmark != null)
    }

    fun isPending(post: TimelinePost): Boolean = post.id in pending

    // Lists

    /**
     * Which of [loaded] a list of bookmarks leaves out: what the viewer removed, unless its sheet is open, and in the list of everything a
     * collection. A post they never touched stays, whatever its copy says.
     */
    fun hidden(filter: FeedFilter, loaded: List<TimelinePost>): Set<String> {
        if (!filter.bookmarks) return emptySet()
        return loaded.filter { !filter.lists(it) || (entries[it.id]?.isSaved == false && it.id != opened?.id) }.mapTo(HashSet()) { it.id }
    }

    /**
     * What goes above [loaded] in a list of bookmarks, the latest first: what the viewer saved in the last quarter of an hour, and the post
     * whose sheet is open, whatever became of it.
     */
    fun onTop(filter: FeedFilter, loaded: List<TimelinePost>): List<TimelinePost> {
        if (!filter.bookmarks || entries.isEmpty() || !reader.isOpen) return emptyList()
        val ids = loaded.mapTo(HashSet()) { it.id }
        val at = now()
        return entries.values
            .filter { it.savedAt != null && it.post.id !in ids && filter.lists(it.post) }
            .filter { it.post.id == opened?.id || (it.isSaved && !OwnPosts.isExpired(checkNotNull(it.savedAt), at)) }
            .sortedByDescending { it.savedAt }
            .map { it.post }
    }

    private fun FeedFilter.lists(post: TimelinePost): Boolean =
        if (kind == FeedKind.ALL) post.details.kind != COLLECTION else kind.admits(post.details.kind)

    /**
     * How many posts the viewer has saved: as many as their homeserver lists, with the presses still on their way. Until that was read it is
     * what Nexus [reported], and while presses are recent the count from before them with those. Null while none is known.
     *
     * iOS, too, counts what the homeserver lists once it has read that, but for the time of a hold with a base shows the cached count of Nexus
     * from before it with the presses. Nexus keeps no count of private bookmarks any more and says 0.
     */
    fun count(reported: Long?): Long? {
        if (!reader.isOpen) return null
        listed?.let { known ->
            val waiting = pending.sumOf { id -> (if (entries[id]?.isSaved == true) 1L else 0L) - (if (id in known) 1L else 0L) }
            return known.size + waiting
        }
        val held = hold?.takeUnless { OwnPosts.isExpired(it.changedAt, now()) }
        return held?.base?.takeIf { reported != null }?.let { maxOf(0, it + held.delta) } ?: reported
    }

    // The sheet

    /** The post whose "Save post" sheet is open. While it is, a list the post would leave keeps it. */
    val sheet: TimelinePost? get() = opened?.takeIf { reader.isOpen }

    /** How the last press in the open sheet ended, until [dismissNotice]. */
    val notice: BookmarkNotice? get() = told?.takeIf { reader.isOpen }

    fun openSheet(post: TimelinePost) {
        if (!reader.isOpen) return
        told = null
        opened = post
    }

    /** An answer that is still out is then not told, as on iOS; a refused one is still taken back. */
    fun closeSheet() {
        opened = null
        told = null
    }

    /** Says how a press on another row of the sheet of [post] ended, if that is still open. */
    internal fun tell(post: TimelinePost, notice: BookmarkNotice) {
        if (opened?.id == post.id) told = notice
    }

    /** [shown] goes, unless a newer one has taken its place. */
    fun dismissNotice(shown: BookmarkNotice) {
        if (told == shown) told = null
    }

    /** How the last [follow] ended, wherever the viewer is by now, until [dismissFollowNotice]. */
    val followNotice: BookmarkNotice? get() = followTold?.takeIf { reader.isOpen }

    fun dismissFollowNotice(shown: BookmarkNotice) {
        if (followTold == shown) followTold = null
    }

    // Writing

    /** Follows the collection [post], or ends that: it is a bookmark, told in other words and by the app ([followNotice]), as no sheet is open. */
    fun follow(post: TimelinePost) = toggle(post, follows = true)

    /** Saves [post], or removes it: the other of what [isSaved] says. Nothing while its last write is on its way. */
    fun toggle(post: TimelinePost) = toggle(post, follows = false)

    private fun toggle(post: TimelinePost, follows: Boolean) {
        val id = post.id
        if (!reader.isOpen || id in pending) return
        val previous = entries[id]
        val adds = !isSaved(post)
        val at = now()
        entries += id to Entry(post, adds, savedAt = if (adds) at else previous?.savedAt)
        pending += id
        told = null
        // Undispatched: two presses in one frame are one write.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var isAccepted = false
            val counted = if (post.details.kind == COLLECTION) null else countIn(if (adds) 1 else -1, at)
            try {
                if (counted?.isNew == true) readBase(counted.hold)
                if (adds) store.save(post.details.author, post.details.id) else store.remove(post.details.author, post.details.id)
                isAccepted = true
            } catch (_: WriteException) {
                // Told below.
            } finally {
                pending -= id
                // Once the login has ended nothing comes back ([end]).
                if (!isAccepted && reader.isOpen) {
                    entries = if (previous == null) entries - id else entries + (id to previous)
                    // A list that was read meanwhile left this post as it found it, and may be from before the earlier choice.
                    if (previous != null) list(id, previous.isSaved)
                    if (counted?.hold == holds) hold = hold?.let { it.copy(delta = it.delta - counted.change) }
                }
            }
            if (isAccepted) list(id, adds)
            if (follows) followTold = notice(adds, isAccepted, R.string.collection_followed, R.string.collection_unfollowed)
            else tell(post, notice(adds, isAccepted))
            if (isAccepted) reader.forget(bookmarkKeys(id, reader.viewer))
        }
    }

    private fun list(id: String, isSaved: Boolean) {
        listed = listed?.let { if (isSaved) it + id else it - id }
    }

    private fun notice(adds: Boolean, isAccepted: Boolean, @StringRes added: Int = R.string.bookmark_added, @StringRes removed: Int = R.string.bookmark_removed) = BookmarkNotice(
        message = when {
            isAccepted -> if (adds) added else removed
            else -> if (adds) R.string.bookmark_add_failed else R.string.bookmark_remove_failed
        },
        isError = !isAccepted,
    )

    private class Counted(val hold: Int, val change: Long, val isNew: Boolean)

    /** Adds [change] to the hold, or starts one when there is none any more. */
    private fun countIn(change: Long, at: Long): Counted {
        val held = hold?.takeUnless { OwnPosts.isExpired(it.changedAt, at) }
        if (held == null) holds += 1
        hold = held?.copy(delta = held.delta + change, changedAt = at) ?: CountHold(base = null, delta = change, changedAt = at)
        return Counted(holds, change, isNew = held == null)
    }

    /** The count the hold [of] starts from: the cached profile's, read before a write of the hold drops that. */
    private suspend fun readBase(of: Int) {
        val base = try {
            reader.read { repository, _ -> repository.cachedUser(reader.viewer, reader.viewer) }.valueOrNull?.counts?.bookmarks
        } catch (_: NexusException) {
            null
        }
        if (of == holds) hold = hold?.let { if (it.base == null) it.copy(base = base) else it }
    }

    /** The login has ended: nothing of what was saved is left here. */
    fun end() {
        syncing?.cancel()
        entries = emptyMap()
        listed = null
        hold = null
        followTold = null
        closeSheet()
    }

    override fun toString(): String = "Bookmarks(<redacted>)"

    companion object {
        /** The Bookmarks list, or with [FeedKind.COLLECTIONS] the collections the viewer follows. */
        fun bookmarksFilter(kind: FeedKind = FeedKind.ALL) = FeedFilter(reach = FeedReach.ALL, kind = kind, bookmarks = true)
    }
}

/** The login's [Bookmarks]; null where nothing can be written, and nothing can be saved there. */
val LocalBookmarks = staticCompositionLocalOf<Bookmarks?> { null }

/** The cache keys of what shows whether [viewer] saved the post [compositeId]: the post, their profile's count and both lists. */
internal fun bookmarkKeys(compositeId: String, viewer: String): List<String> =
    listOf(Key.post(compositeId, viewer), Key.userView(viewer, viewer)) +
        listOf(FeedKind.ALL, FeedKind.COLLECTIONS).map { Key.timeline(Bookmarks.bookmarksFilter(it), viewer) }
