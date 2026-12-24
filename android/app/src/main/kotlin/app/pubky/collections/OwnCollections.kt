package app.pubky.collections

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.CollectionContent
import app.pubky.posttext.PostTextCache

/**
 * The viewer's collections as they changed them in this login, over what Nexus says: the state of iOS's `LocalCollectionsModel`. Part of
 * [app.pubky.compose.OwnPosts], which shows it on every card, list and page; what writes them is [CollectionCuration].
 *
 * Only what the homeserver accepted is here, and it holds for the rest of the login, against older copies too: nothing Nexus lists ends it.
 * In memory only. Once the login has ended ([NexusReader.isOpen]) nothing is shown or recorded. On the main thread.
 */
class OwnCollections internal constructor(private val reader: NexusReader, private val now: () -> Long) {
    /** In how many collections a post was after the viewer's last change, and when that was. */
    private data class Count(val value: Long, val changedAt: Long)

    /** What each collection says, as last written, by its composite id. */
    private var contents by mutableStateOf(emptyMap<String, String>())

    /** By the post's composite id. */
    private var counts by mutableStateOf(emptyMap<String, Count>())

    /** The posts put into a collection: its page may have none of them from Nexus yet. */
    private var added by mutableStateOf(emptyMap<String, TimelinePost>())

    /** By collection, the ids of what was put in, the last one first: where its page showed them. */
    private var addedOrder by mutableStateOf(emptyMap<String, List<String>>())

    /** Newest first. Not [app.pubky.compose.PublishedPosts]' alone, which forgets one as soon as any list has it, and that need not be the list of collections. */
    private var created by mutableStateOf(emptyList<TimelinePost>())
    private var deleted by mutableStateOf(emptySet<String>())

    /** Whether there is nothing here that changes how a post is shown. */
    internal val isEmpty: Boolean get() = contents.isEmpty()

    /** What the post [collection] says: as the viewer last wrote it, else as its copy does. */
    fun content(collection: TimelinePost): String = contents[collection.id]?.takeIf { reader.isOpen } ?: collection.details.content

    /** The composite ids of the posts in [collection], in its order; null when it is none. */
    internal fun members(collection: TimelinePost): List<String>? = parsed(collection)?.memberIds

    internal fun parsed(collection: TimelinePost): CollectionContent? = PostTextCache.shared.collection(content(collection))

    /** Whether [item] is in [collection], under whichever address. */
    fun contains(item: TimelinePost, collection: TimelinePost): Boolean = members(collection)?.contains(item.id) == true

    /** The viewer's collections, of which Nexus listed [loaded]: those made in this login first, and none that were deleted in it. */
    fun listed(loaded: List<TimelinePost>): List<TimelinePost> {
        if (!reader.isOpen) return emptyList()
        val ids = loaded.mapTo(HashSet()) { it.id }
        return (created.filterNot { it.id in ids } + loaded).filter { it.details.author == reader.viewer && it.id !in deleted }
    }

    /** How many collections hold [item]: the count after the viewer's last change for [COUNT_LIFETIME_MILLIS], then Nexus's again. */
    fun count(item: TimelinePost): Long {
        val held = counts[item.id]?.takeIf { reader.isOpen && now() - it.changedAt < COUNT_LIFETIME_MILLIS }
        return held?.value ?: item.post.counts.collections ?: 0
    }

    /**
     * The posts on the page of [collection], in its order, from what Nexus [loaded] and what the viewer put in. The post [kept], whose save
     * sheet is open, stays where it was when it was just taken out.
     */
    fun items(collection: TimelinePost, loaded: List<TimelinePost>, kept: String?): List<TimelinePost> {
        if (!reader.isOpen) return loaded
        val wanted = members(collection) ?: return loaded
        val known = added + loaded.asReversed().associateBy { it.id }
        val shown = wanted.mapNotNullTo(ArrayList()) { known[it] }
        if (kept == null || kept in wanted) return shown
        val ids = loaded.mapTo(HashSet()) { it.id }
        val before = addedOrder[collection.id].orEmpty().filterNot { it in ids }.mapNotNull { added[it] } + loaded
        val place = before.indexOfFirst { it.id == kept }
        if (place < 0) return shown
        val neighbour = before.take(place).lastOrNull { it.id in wanted }
        shown.add(shown.indexOfFirst { it.id == neighbour?.id } + 1, before[place])
        return shown
    }

    // Recording

    internal fun recordMembership(item: TimelinePost, collection: TimelinePost, isMember: Boolean, write: MembershipWrite) {
        contents += collection.id to write.content
        if (isMember) {
            added += item.id to item
            addedOrder += collection.id to listOf(item.id) + addedOrder[collection.id].orEmpty().filterNot { it == item.id }
        }
        if (write.isChanged) changeCount(item, if (isMember) 1 else -1)
    }

    internal fun recordCreated(collection: TimelinePost, items: List<TimelinePost>) {
        created = listOf(collection) + created.filterNot { it.id == collection.id }
        addedOrder += collection.id to items.map { it.id }
        for (item in items) {
            added += item.id to item
            changeCount(item, 1)
        }
    }

    /** [items] are those of its members whose copy is at hand; the others' counts are Nexus's to change. */
    internal fun recordDeleted(collection: TimelinePost, items: List<TimelinePost>) {
        contents -= collection.id
        created = created.filterNot { it.id == collection.id }
        deleted += collection.id
        for (item in items) changeCount(item, -1)
    }

    /** From the count as it shows now, so whether Nexus has caught up with the change before makes no difference. */
    private fun changeCount(item: TimelinePost, by: Long) {
        counts += item.id to Count(maxOf(0, count(item) + by), now())
    }

    /** The login has ended. */
    internal fun end() {
        contents = emptyMap()
        counts = emptyMap()
        added = emptyMap()
        addedOrder = emptyMap()
        created = emptyList()
        deleted = emptySet()
    }

    override fun toString(): String = "OwnCollections(<redacted>)"

    companion object {
        /** iOS `LocalCollectionsModel.countLifetime`. */
        const val COUNT_LIFETIME_MILLIS: Long = 5 * 60 * 1_000L
    }
}

/** The composite ids of what it names, each once. */
internal val CollectionContent.memberIds: List<String> get() = NexusRepository.compositeIds(items)
