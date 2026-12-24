package app.pubky.collections

import androidx.annotation.StringRes
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.viewModelScope
import app.pubky.R
import app.pubky.attachments.PreparedAttachment
import app.pubky.bookmarks.BookmarkNotice
import app.pubky.bookmarks.Bookmarks
import app.pubky.compose.ComposeRules
import app.pubky.compose.OwnPosts
import app.pubky.compose.forget
import app.pubky.home.HomeTimelineState
import app.pubky.home.HomeTimelineViewModel
import app.pubky.home.LoadPhase
import app.pubky.home.link
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.SocialUri.PostRef
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** A collection of the viewer as the "Save post" sheet offers it, and whether it holds the post. */
internal data class SaveRow(val collection: TimelinePost, val name: String, val isSaved: Boolean) {
    override fun toString(): String = "SaveRow(<redacted>)"
}

/**
 * What the viewer does to their collections: the writing half of iOS's `LocalCollectionsModel`, over what [OwnCollections] shows of it.
 *
 * All of a login's writes to collections go one at a time, a deletion too: each reads a collection and stores it whole, so of two at once one
 * would lose what the other put in, and one still on its way would bring a deleted collection back. Nothing shows before the homeserver took it,
 * but for a deletion, which is [app.pubky.compose.DeletedPosts]'.
 *
 * Part of the login's [app.pubky.compose.Composers]. The writes run in [scope], which outlives a screen and a rotation. On the main thread.
 */
class CollectionCuration(
    private val writes: CollectionWrites,
    private val deletePost: suspend (id: String) -> Unit,
    private val reader: NexusReader,
    private val ownPosts: OwnPosts,
    private val bookmarks: Bookmarks,
    private val scope: CoroutineScope,
    /** Null leaves the form without a background. */
    private val covers: CoverPicker? = null,
    /** The form's collection was stored: the notice that says so. */
    private val onCreated: () -> Unit = {},
) {
    private val own = ownPosts.collections

    /** Fair: the writes go in the order they were asked for. */
    private val oneAtATime = Mutex()

    /** What is on its way or waits for its turn: a post in a collection, a new collection, a deletion. */
    private var pending by mutableStateOf(emptySet<String>())

    private var listState by mutableStateOf(HomeTimelineState())

    /** The viewer's collections as Nexus lists them: one list for the sheet, the pills and the Collections destination. */
    val list: HomeTimelineViewModel get() = lazyList.value
    private val lazyList = lazy {
        HomeTimelineViewModel(reader, savedState = null, initialFilter = CollectionsSection.MINE.filter(reader.viewer)).also {
            following = scope.launch(start = CoroutineStart.UNDISPATCHED) { it.state.collect { state -> listState = state } }
        }
    }
    private var following: Job? = null

    val limits: CollectionLimits get() = writes.limits

    // Reading

    /** The viewer's collections with what they did since: none they deleted. */
    val collections: List<TimelinePost> get() = ownPosts.deleted.visible(own.listed(listState.posts))

    /** The composite ids of what they hold: worked out once for all the cards on screen. */
    private val savedIds by derivedStateOf {
        collections.filterNot(ownPosts.deleted::isDeleted).flatMapTo(HashSet()) { own.members(it).orEmpty() }
    }

    /** Whether one of the viewer's collections holds [post]. */
    fun isSaved(post: TimelinePost): Boolean = reader.isOpen && post.id in savedIds

    /** One for each collection of the viewer that can be read. */
    internal fun rows(post: TimelinePost): List<SaveRow> = collections.filterNot(ownPosts.deleted::isDeleted).mapNotNull { collection ->
        own.parsed(collection)?.let { SaveRow(collection, it.name.trim(), own.contains(post, collection)) }
    }

    internal val isLoading: Boolean get() = listState.phase == LoadPhase.Idle || listState.phase == LoadPhase.Loading
    internal val canLoadMore: Boolean get() = listState.phase == LoadPhase.Loaded && !listState.reachedEnd
    internal val isLoadingMore: Boolean get() = listState.isLoadingMore

    fun isPending(item: TimelinePost, collection: TimelinePost): Boolean = memberKey(item, collection) in pending

    val isCreating: Boolean get() = CREATE in pending

    /** Asks for the viewer's collections, once for the login, so that the pills know. */
    fun load() {
        if (reader.isOpen) list.onAppear()
    }

    // The sheet

    /** The name typed in the open sheet. It is the sheet's: another opening begins with none. */
    var newName by mutableStateOf(TextFieldState())
        private set

    /** Whether what is typed is a name, as the specs trim it, and none is on its way. */
    val canCreate: Boolean get() = !isCreating && ComposeRules.trimmed(newName.text.toString()).isNotEmpty()
    private var asked: String? = null
    private var asking: Job? = null

    /** The sheet of [post] is open: also called for a rebuilt activity. Asks for the viewer's collections itself, unless they are there, and says when
     * that fails: once for each opening. */
    fun sheetOpened(post: TimelinePost) {
        if (asked == post.id || !reader.isOpen) return
        asked = post.id
        newName = TextFieldState()
        asking?.cancel()
        asking = scope.launch {
            val phase = list.state.value.phase
            if (phase is LoadPhase.Failed || phase == LoadPhase.Loading) list.retry().join() else list.onAppear()
            list.state.first { it.phase != LoadPhase.Idle && it.phase != LoadPhase.Loading }
            if (list.state.value.phase is LoadPhase.Failed && asked == post.id) tell(post, R.string.collections_load_failed, isError = true)
        }
    }

    fun sheetClosed() {
        asked = null
    }

    // Writing

    /** Puts [item] into [collection], or takes it out: the other of what shows now, whatever is still waiting before it. */
    fun toggle(item: TimelinePost, collection: TimelinePost) {
        val key = memberKey(item, collection)
        if (!reader.isOpen || key in pending) return
        val adds = !own.contains(item, collection)
        // Undispatched: two presses in one frame are one write.
        write(key) {
            try {
                val write = writes.setMembership(item.ref, collection.details.id, adds)
                if (reader.isOpen) {
                    own.recordMembership(item, collection, adds, write)
                    reader.forget(membershipKeys(item.id, collection.id))
                    tell(item, if (adds) R.string.collection_post_added else R.string.collection_post_removed)
                }
            } catch (error: CollectionException) {
                tell(item, error.membershipMessage, isError = true)
            }
        }
    }

    /** Makes a collection called what is typed in the sheet of [item], and holding that. Whether it began. */
    fun createWith(item: TimelinePost): Boolean {
        val field = newName
        val name = field.text.toString()
        if (!canCreate || !reader.isOpen) return false
        write(CREATE) {
            try {
                if (create(name, description = "", CollectionLayout.GRID, listOf(item)) != null) {
                    field.edit { replace(0, length, "") }
                    if (field === newName) tell(item, R.string.collection_created_saved)
                }
            } catch (error: CollectionException) {
                if (field === newName) tell(item, error.createMessage, isError = true)
            }
        }
        return true
    }

    /** The New Collection sheet, while it is open. */
    var form: NewCollectionModel? by mutableStateOf(null)
        private set

    /** Opens it, with the intro for somebody who has no collection: so not while that is not known. */
    fun openForm() {
        if (form != null || isLoading || !reader.isOpen) return
        form = NewCollectionModel(needsIntro = collections.isEmpty(), limits, covers, scope, ::createFrom)
    }

    /** What was typed is gone, and the picked cover. Not while it is being saved, as on iOS. */
    fun closeForm() {
        val open = form?.takeUnless { it.isSaving } ?: return
        form = null
        open.discard()
    }

    /** The collection the form made, whose page opens, until it [hasOpened]. */
    var opening: PostLink.Post? by mutableStateOf(null)
        private set

    fun hasOpened() {
        opening = null
    }

    private fun createFrom(filled: NewCollectionModel) = write(FORM) {
        try {
            // Its file is the published posts' from here on.
            val created = create(filled.name, filled.description, filled.layout, items = emptyList(), filled.cover)
            if (created != null && reader.isOpen) {
                form = null
                opening = created.link
                onCreated()
            }
        } catch (error: CollectionException) {
            filled.failed(error.createMessage)
        } finally {
            if (!reader.isOpen) filled.discard()
        }
    }

    /** The new collection as it is shown from now on, or null when the login has ended. In its turn ([write]). */
    private suspend fun create(
        name: String,
        description: String,
        layout: CollectionLayout,
        items: List<TimelinePost>,
        cover: PreparedAttachment? = null,
    ): TimelinePost? {
        val stored = writes.create(name, description, layout, items.map { it.ref }, cover)
        // The cached profile is what the card shows, and recording drops it.
        val created = ownPosts.published.record(stored.post, writtenTags = emptyList(), author = cachedViewer(), uploads = listOfNotNull(stored.cover)) ?: return null
        own.recordCreated(created, items)
        reader.forget(items.map { Key.post(it.id, reader.viewer) })
        return created
    }

    fun canDelete(collection: TimelinePost): Boolean = ownPosts.deleted.canDelete(collection)

    fun isDeleting(collection: TimelinePost): Boolean = deleteKey(collection) in pending

    /**
     * Deletes [collection], which the user has confirmed: when its turn has come it is gone at once ([leaving]), and back when that is refused.
     * [items] are the posts its page shows. Its cover stays on the homeserver, as on iOS.
     */
    fun delete(collection: TimelinePost, items: List<TimelinePost>) {
        val key = deleteKey(collection)
        if (key in pending || !canDelete(collection)) return
        write(key) {
            // As it is after the writes before this one.
            val members = own.members(collection).orEmpty().toSet()
            val isAccepted = ownPosts.deleted.delete(collection) { id ->
                leaving = collection.link
                deletePost(id)
            }
            if (!isAccepted || !reader.isOpen) return@write
            val held = items.filter { it.id in members }
            own.recordDeleted(collection, held)
            deletion = UUID.randomUUID().toString()
            reader.forget(held.map { Key.post(it.id, reader.viewer) } + Key.collectionItems(collection.id, reader.viewer))
        }
    }

    /** The collection whose deletion has begun, and whose page closes, until it [hasLeft]. */
    var leaving: PostLink.Post? by mutableStateOf(null)
        private set

    fun hasLeft() {
        leaving = null
    }

    /** Names the last deletion the homeserver accepted, until it is told ([dismissDeletion]). */
    var deletion: String? by mutableStateOf(null)
        private set

    fun dismissDeletion(told: String) {
        if (deletion == told) deletion = null
    }

    /** The one way to the homeserver: [write] runs when all before it are done. */
    private fun write(key: String, write: suspend () -> Unit) {
        pending += key
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                oneAtATime.withLock { write() }
            } finally {
                pending -= key
            }
        }
    }

    private fun tell(item: TimelinePost, @StringRes message: Int, isError: Boolean = false) = bookmarks.tell(item, BookmarkNotice(message, isError))

    private suspend fun cachedViewer(): NexusUserDetails? = try {
        reader.read { repository, _ -> repository.cachedUser(reader.viewer, reader.viewer) }.valueOrNull?.details
    } catch (_: NexusException) {
        null
    }

    /** What would show [item] and the collection as they were: both posts, the collection's page, the viewer's collections and their posts. */
    private fun membershipKeys(item: String, collection: String): List<String> = listOf(
        Key.post(item, reader.viewer),
        Key.post(collection, reader.viewer),
        Key.collectionItems(collection, reader.viewer),
        Key.timeline(CollectionsSection.MINE.filter(reader.viewer), reader.viewer),
        Key.timeline(FeedFilter(author = reader.viewer), reader.viewer),
    )

    /** The login has ended. */
    fun end() {
        asking?.cancel()
        following?.cancel()
        if (lazyList.isInitialized()) list.viewModelScope.cancel()
        listState = HomeTimelineState()
        newName = TextFieldState()
        asked = null
        leaving = null
        deletion = null
        // One being saved goes with its write, which has the file in its hands.
        form?.takeUnless { it.isSaving }?.discard()
        form = null
        opening = null
        own.end()
    }

    override fun toString(): String = "CollectionCuration(<redacted>)"

    private companion object {
        const val CREATE = "create"
        const val FORM = "form"

        val TimelinePost.ref get() = PostRef(details.author, details.id)

        fun memberKey(item: TimelinePost, collection: TimelinePost) = "${collection.id}|${item.id}"

        fun deleteKey(collection: TimelinePost) = "delete|${collection.id}"
    }
}

/** The login's; null where nothing can be written, and no collection can be changed there. */
val LocalCollectionCuration = staticCompositionLocalOf<CollectionCuration?> { null }
