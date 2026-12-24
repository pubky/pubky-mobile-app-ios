package app.pubky.post

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.pubky.home.LoadPhase
import app.pubky.home.MentionNames
import app.pubky.home.OpenArticle
import app.pubky.home.ScrollAnchor
import app.pubky.home.collectionOf
import app.pubky.home.isArticle
import app.pubky.home.openArticle
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.SocialUri
import app.pubky.nexus.TimelinePage
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.PictureUrls
import app.pubky.posttext.CollectionContent
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One post and its thread: the iPhone app's `PostDetailModel` (`PubkyApp/Model/PostDetailModel.swift`), read only.
 *
 * - The post, its parent and its replies are each local first: fresh cache is shown with no request, stale cache while it
 *   refreshes, a miss as loading. A failure is shown only where there is nothing to show instead; a refresh that fails
 *   leaves what is there, without a word, as on iOS.
 * - [seed] is the post as Home already has it, shown at once while the post itself is read.
 * - A post the viewer has just published ([seedIsLocal]) may be unknown to Nexus: until it is found there, replies that cannot
 *   be loaded are none yet, not an error, as on iOS. Which of the two it is waits for the answer about the post.
 * - An article is read, on [reading], before it shows: a long one would hold the main thread. Until then the post is loading.
 * - The parent (a reply's `replied`) is not on iOS's screen; it is read like the post, under the post's own cache key,
 *   so following it finds it there.
 * - A collection has no replies: the posts it names are loaded in their place, once it is known what they are.
 * - iOS shows the first 50 replies. Here the same first page is followed by more, by Home's paging rules
 *   ([app.pubky.home.HomeTimelineViewModel]): a page asked for before a refresh replaced the replies is dropped, repeats
 *   are left out, and a page runs in this holder's scope. The end is a page with fewer entries than asked for, whatever
 *   became of them, or a full one that brings nothing new.
 *
 * One holder belongs to one account ([reader]) and one post, and lives in the post's navigation entry, so coming back
 * to it asks for nothing. Reads go through [NexusReader], so nothing that arrives after the cache has changed owner is
 * shown or stored, nor told as a failure. Saved state holds the scroll position and its viewer, never posts.
 */
class PostDetailViewModel(
    private val reader: NexusReader,
    private val link: PostLink.Post,
    private val savedState: SavedStateHandle,
    seed: TimelinePost? = null,
    /** Where an article's pictures are; without it none is shown. */
    private val pictureUrls: PictureUrls? = null,
    private val reading: CoroutineDispatcher = Dispatchers.Default,
    /** Whether [seed] is the app's own copy of what the viewer has just published. */
    private var seedIsLocal: Boolean = false,
    /** A post as Nexus gave it, with the text the viewer's own edit gave it since: what an article is read from. */
    private val edited: (TimelinePost) -> TimelinePost = { it },
) : ViewModel() {
    internal val compositeId = "${link.author}:${link.id}"

    /** The seed, while it is an article that is still to be read. */
    private var unreadSeed = seed?.takeIf { it.id == compositeId && isArticle(it.details) }

    private val mutableState = MutableStateFlow(
        if (seed?.id == compositeId && unreadSeed == null) PostDetailState(post = seed, postPhase = LoadPhase.Loaded) else PostDetailState(),
    )
    val state: StateFlow<PostDetailState> = mutableState.asStateFlow()

    val mentionNames = MentionNames(reader, viewModelScope)

    private var loadJob: Job? = null

    /** Something cancelled a request of the last load that was not this holder: a part of the thread may not be there. */
    private var isIncomplete = false

    /** The `indexed_at` the last reply Nexus returned reports: its place in the thread, or later once it was edited. */
    private var lastReported: Long? = null

    /** Where the last page of replies started; null for the first one. */
    private var lastPageStart: Long? = null

    /** As Home's `restoredAnchor`: where a screen rebuilt after process death returns to ([canReturnTo]). */
    var restoredAnchor: ScrollAnchor? = readAnchor()
        private set

    /** Loads the thread the first time the screen shows (iOS `onAppear`), and again when that was cut short; else does nothing. */
    fun onAppear() {
        if (loadJob == null || (isIncomplete && loadJob?.isActive != true)) load(force = false)
    }

    /** Pull to refresh, which is also the retry of a failed load, as on iOS: asks Nexus whatever the cache holds. */
    fun refresh(): Job = load(force = true)

    /** Asks for the replies after the last one, or returns null when there is nothing to ask (see Home's `loadMore`). */
    fun loadMore(): Job? {
        val current = state.value
        val reported = lastReported
        if (current.isLoadingMore || current.reachedEnd || current.repliesPhase != LoadPhase.Loaded || reported == null) return null
        mutableState.update { it.copy(isLoadingMore = true, pagingError = null) }
        return viewModelScope.launch { loadNextPage(current.generation, reported) }
    }

    /** Records the row at the top of the screen; ignored until a restored position has been returned to. */
    fun onScrolled(anchor: ScrollAnchor) {
        if (restoredAnchor != null) return
        savedState[KEY_VIEWER] = reader.viewer
        savedState[KEY_ROW] = anchor.postId
        savedState[KEY_OFFSET] = anchor.offset
    }

    fun consumeRestoredAnchor() {
        restoredAnchor = null
    }

    private fun readAnchor(): ScrollAnchor? {
        if (savedState.get<String>(KEY_VIEWER) != reader.viewer) return null
        val row = savedState.get<String>(KEY_ROW) ?: return null
        return ScrollAnchor(row, savedState.get<Int>(KEY_OFFSET) ?: 0)
    }

    /**
     * Reads the article again when it now has another text than the one that was read: the viewer has edited it, or Nexus's text counts again.
     * The screen asks when the text changes, and every load once it shows what it read, which can be the text from before an edit.
     */
    suspend fun followEdit() {
        while (true) {
            val post = state.value.post ?: return
            val text = edited(post).details.content
            if (!isArticle(post.details) || state.value.article?.source == text) return
            val article = read(post)
            // Only what is still shown, and as it still reads: else once more.
            if (state.value.post !== post || edited(post).details.content != text) continue
            return mutableState.update { it.copy(article = article) }
        }
    }

    // Loading

    private fun load(force: Boolean): Job {
        loadJob?.cancel()
        isIncomplete = false
        return viewModelScope.launch { performLoad(force) }.also { loadJob = it }
    }

    private suspend fun performLoad(force: Boolean) = coroutineScope {
        unreadSeed?.let { seed ->
            // Through the reader, as reading it takes time in which the login can end.
            try {
                val article = reader.read { _, _ -> read(seed) }
                mutableState.update { it.showing(seed, article) }
                followEdit()
            } catch (error: NexusException) {
                currentCoroutineContext().ensureActive()
                if (error is NexusException.Cancelled) {
                    isIncomplete = true
                    return@coroutineScope
                }
            }
            unreadSeed = null
        }
        // Everything cached shows before the first request, so a slow or missing network holds none of it back.
        val postIsFresh = !force && showCachedPost()
        val known = collection
        val itemsAreFresh = known != null && !force && showCachedItems()
        val repliesAreFresh = known == null && !force && showCachedReplies()
        val lookup = if (postIsFresh) null else async { fetchPost() }
        launch {
            // A post already on screen names its parent; only an unknown one has to be fetched first.
            val named = repliedUri
            val parent = named?.let { launch { loadParent(it, force) } }
            if (lookup == null) return@launch
            lookup.join()
            // The refreshed post has the last word on what it answers.
            val renamed = repliedUri
            if (renamed != named) {
                parent?.cancel()
                renamed?.let { loadParent(it, force) }
            }
        }
        // Asked for beside a post that is not known yet, which may turn out to be a collection.
        val replies = if (known == null && !repliesAreFresh) launch { fetchReplies(lookup) } else null
        lookup?.await()
        val named = collection
        if (named != null) {
            replies?.cancel()
            val hasFresh = if (known == null) !force && showCachedItems() else itemsAreFresh && named.items == known.items
            if (!hasFresh) fetchItems(named)
        } else if (known != null && (force || !showCachedReplies())) {
            // It was one, and has been deleted since.
            fetchReplies(postLookup = null)
        }
    }

    /** The collection the post is, as [collectionOf] tells it; null for any other post, and for one that is not known yet. */
    private val collection: CollectionContent? get() = state.value.post?.let { collectionOf(it.details, PostTextCache.shared) }

    /** Shows the cached posts of the collection, or the loading state; true when they need no request. */
    private suspend fun showCachedItems(): Boolean {
        val cached = cached { it.cachedCollectionItems(compositeId, reader.viewer) }
        val page = cached.valueOrNull
        mutableState.update { if (page != null) it.copy(items = page.posts, itemsPhase = LoadPhase.Loaded) else it.copy(itemsPhase = LoadPhase.Loading) }
        return cached is LocalFirstRead.Fresh
    }

    private suspend fun fetchItems(collection: CollectionContent) {
        try {
            val page = reader.read { repository, epoch -> repository.fetchCollectionItems(compositeId, collection.items, reader.viewer, epoch) }
            currentCoroutineContext().ensureActive()
            mutableState.update { it.copy(items = page.posts, itemsPhase = LoadPhase.Loaded) }
        } catch (error: NexusException) {
            currentCoroutineContext().ensureActive()
            if (error is NexusException.Cancelled) {
                isIncomplete = true
                return
            }
            mutableState.update { if (it.items.isEmpty()) it.copy(itemsPhase = LoadPhase.Failed(error)) else it }
        }
    }

    /** Shows the cached post, or the loading state; true when it needs no request. */
    private suspend fun showCachedPost(): Boolean {
        var article: OpenArticle? = null
        val cached = cached { repository -> repository.cachedPost(compositeId, reader.viewer).also { article = it.valueOrNull?.let { post -> read(post) } } }
        val post = cached.valueOrNull
        if (post != null) seedIsLocal = false
        mutableState.update {
            when {
                post != null -> it.showing(post, article)
                it.post == null -> it.copy(postPhase = LoadPhase.Loading)
                else -> it
            }
        }
        if (post != null) followEdit()
        return cached is LocalFirstRead.Fresh
    }

    /** Whether it is known by now if Nexus has the post, or why that could not be told: false when the request was cut short. */
    private suspend fun fetchPost(): Boolean {
        try {
            val (post, article) = reader.read { repository, epoch ->
                repository.fetchPost(link.author, link.id, reader.viewer, epoch).let { it to read(it) }
            }
            currentCoroutineContext().ensureActive()
            seedIsLocal = false
            mutableState.update { it.showing(post, article) }
            followEdit()
        } catch (error: NexusException) {
            currentCoroutineContext().ensureActive()
            if (error is NexusException.Cancelled) {
                isIncomplete = true
                return false
            }
            mutableState.update { if (it.post == null) it.copy(postPhase = LoadPhase.Failed(error)) else it }
        }
        return true
    }

    private val repliedUri: String? get() = state.value.post?.repliedUri

    /** The article [post] holds, if any; any other post is not worth a change of thread. */
    private suspend fun read(post: TimelinePost): OpenArticle? {
        if (!isArticle(post.details)) return null
        val shown = edited(post)
        return withContext(reading) { openArticle(shown, pictureUrls, PostTextCache.shared) }
    }

    /** With [post] in place; a parent that is not the one it names goes with the post that named it. */
    private fun PostDetailState.showing(post: TimelinePost, article: OpenArticle?): PostDetailState = copy(
        post = post,
        article = article,
        postPhase = LoadPhase.Loaded,
        parent = if (post.repliedUri == this.post?.repliedUri) parent else ParentState.None,
    )

    private suspend fun loadParent(uri: String, force: Boolean) {
        val parent = SocialUri.post(uri) ?: return showParent(uri, ParentState.Missing)
        if (!force) {
            val cached = cached { it.cachedPost("${parent.author}:${parent.id}", reader.viewer) }
            cached.valueOrNull?.let { showParent(uri, ParentState.Shown(it.asEmbedded())) }
            if (cached is LocalFirstRead.Fresh) return
        }
        if (state.value.parent == ParentState.None) showParent(uri, ParentState.Loading)
        val loaded = try {
            val post = reader.read { repository, epoch -> repository.fetchPost(parent.author, parent.id, reader.viewer, epoch) }
            ParentState.Shown(post.asEmbedded())
        } catch (_: NexusException.NotFound) {
            ParentState.Missing
        } catch (_: NexusException.Cancelled) {
            currentCoroutineContext().ensureActive()
            isIncomplete = true
            return
        } catch (error: NexusException) {
            ParentState.Failed(error)
        }
        currentCoroutineContext().ensureActive()
        // As for the post: a refresh that fails leaves the parent that is shown.
        if (loaded is ParentState.Shown || state.value.parent !is ParentState.Shown) showParent(uri, loaded)
    }

    /** Shows the parent looked up at [uri], unless the post no longer names it. */
    private fun showParent(uri: String, parent: ParentState) =
        mutableState.update { if (it.post?.repliedUri == uri) it.copy(parent = parent) else it }

    /** Shows the cached replies, or the loading state; true when they need no request. */
    private suspend fun showCachedReplies(): Boolean {
        val cached = cached { it.cachedReplies(compositeId, reader.viewer) }
        val page = cached.valueOrNull
        if (page != null) apply(page) else mutableState.update { it.copy(repliesPhase = LoadPhase.Loading) }
        return cached is LocalFirstRead.Fresh
    }

    /** [postLookup] is the request for the post that is under way, if any. */
    private suspend fun fetchReplies(postLookup: Deferred<Boolean>?) {
        try {
            val page = reader.read { repository, epoch -> repository.fetchReplies(link.author, link.id, reader.viewer, epoch) }
            currentCoroutineContext().ensureActive()
            apply(page)
        } catch (error: NexusException) {
            currentCoroutineContext().ensureActive()
            if (error is NexusException.Cancelled) {
                isIncomplete = true
                return
            }
            // Nexus may be about to say that it has the post, and then this is a failure like any other.
            if (seedIsLocal) {
                val isLookedUp = postLookup?.await() != false
                // Cut short, or the login ended during the wait: nothing is decided, as above.
                if (!isLookedUp || !reader.isOpen) {
                    isIncomplete = true
                    return
                }
            }
            mutableState.update {
                when {
                    it.replies.isNotEmpty() -> it
                    seedIsLocal -> it.copy(repliesPhase = LoadPhase.Loaded, reachedEnd = true)
                    else -> it.copy(repliesPhase = LoadPhase.Failed(error))
                }
            }
        }
    }

    private fun apply(page: TimelinePage) {
        lastReported = page.posts.lastOrNull()?.details?.indexedAt
        lastPageStart = null
        mutableState.update {
            it.copy(
                replies = page.posts,
                repliesPhase = LoadPhase.Loaded,
                isLoadingMore = false,
                // Without a reply there is no time to go on from.
                reachedEnd = page.isShort || page.posts.isEmpty(),
                pagingError = null,
                generation = it.generation + 1,
            )
        }
    }

    /**
     * The page from the last reply's place on, which Nexus is asked for first. A reply [reported] at an earlier time than that is the last
     * one no more, as others were deleted since: then the page starts at its time.
     */
    private suspend fun loadNextPage(requested: Int, reported: Long) {
        try {
            val place = reader.read { repository, _ -> repository.lastPlaceInReplies(link.author, link.id, reader.viewer, lastPageStart) }
            if (requested != state.value.generation) return
            val after = minOf(place ?: reported, reported)
            val later = reader.read { repository, epoch ->
                repository.fetchMoreReplies(link.author, link.id, reader.viewer, after, epoch)
            }
            if (requested != state.value.generation) return
            later.posts.lastOrNull()?.let { lastReported = it.details.indexedAt }
            lastPageStart = after
            mutableState.update { current ->
                val known = current.replies.mapTo(HashSet()) { it.id }
                val new = later.posts.filter { it.id !in known }
                current.copy(replies = current.replies + new, reachedEnd = later.isShort || new.isEmpty())
            }
        } catch (error: NexusException) {
            // A page for replies that were replaced, or a closed reader: nothing failed that is worth showing.
            if (requested != state.value.generation || error is NexusException.Cancelled) return
            mutableState.update { it.copy(pagingError = error) }
        } finally {
            if (requested == state.value.generation) mutableState.update { it.copy(isLoadingMore = false) }
        }
    }

    /** A cache read; a miss once the cache has another owner, whose fetch then fails as cancelled. */
    private suspend fun <T> cached(read: suspend (NexusRepository) -> LocalFirstRead<T>): LocalFirstRead<T> =
        try {
            reader.read { repository, _ -> read(repository) }
        } catch (_: NexusException) {
            LocalFirstRead.Miss
        }

    companion object {
        private const val KEY_VIEWER = "post.viewer"
        private const val KEY_ROW = "post.anchorRow"
        private const val KEY_OFFSET = "post.anchorOffset"

        /** [local] is asked for the viewer's own copy when there is no [seed]. */
        fun factory(
            reader: NexusReader,
            link: PostLink.Post,
            pictureUrls: PictureUrls?,
            seed: () -> TimelinePost?,
            edited: (TimelinePost) -> TimelinePost,
            local: () -> TimelinePost?,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val loaded = seed()
                val own = if (loaded == null) local() else null
                PostDetailViewModel(reader, link, createSavedStateHandle(), loaded ?: own, pictureUrls, seedIsLocal = own != null, edited = edited)
            }
        }
    }
}

internal val TimelinePost.repliedUri: String? get() = post.relationships.replied

private val TimelinePage.isShort: Boolean get() = (returned ?: posts.size) < NexusPolicy.STREAM_MAX_LIMIT

internal fun TimelinePost.asEmbedded() = EmbeddedPost(post, author, attachments)
