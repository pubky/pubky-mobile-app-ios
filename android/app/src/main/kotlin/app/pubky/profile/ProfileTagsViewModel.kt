package app.pubky.profile

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.pubky.home.PagingEnd
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUserDetails
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the Tagged tab, or the tag panel of a post's card, adds to the tags the user view or the post view carries. */
@Immutable
data class ProfileTagsState(
    val tags: List<NexusTag> = emptyList(),
    /** Whether the first page has arrived; until then the view's tags are shown. */
    val hasLoaded: Boolean = false,
    val isLoadingMore: Boolean = false,
    /** There are no further tags to ask for ([PagingEnd]). */
    val reachedEnd: Boolean = false,
    /** How many tags Nexus has returned so far, the next page's offset; see Home's `consumed`. */
    val consumed: Int = 0,
    /** A page failed; the retry row (or the next ask) tries again. */
    val pagingError: NexusException? = null,
    /** The people behind the taggers' pubkys, as far as they are looked up and known. */
    val taggers: Map<String, NexusUserDetails> = emptyMap(),
)

/**
 * The Tagged tab: the iPhone app's `ProfileTagsModel`, a page at a time by offset and not cached, and its `TaggersModel`,
 * who applied them. As on iOS the tab does not refresh. Unlike there, a lookup of taggers that failed is made again the
 * next time they are asked for.
 *
 * With [postId] the tags are those of that post of [pubky] and not of their profile: the panel of its card (iOS `PostTagsPanelModel`).
 */
class ProfileTagsViewModel(private val reader: NexusReader, private val pubky: String, private val postId: String? = null) : ViewModel() {
    private val mutableState = MutableStateFlow(ProfileTagsState())
    val state: StateFlow<ProfileTagsState> = mutableState.asStateFlow()

    private val end = PagingEnd(if (postId == null) NexusPolicy.USER_TAGS_PER_PAGE else NexusPolicy.POST_TAGS_PER_PAGE, byOffset = true)

    /** Taggers looked up, or being looked up. */
    private val requested = HashSet<String>()

    /** The first page, once. */
    fun onAppear() {
        if (!state.value.hasLoaded) loadMore()
    }

    /** The next page, the first while none has arrived; null when there is nothing to ask. */
    fun loadMore(): Job? {
        val current = state.value
        if (current.isLoadingMore || current.reachedEnd) return null
        mutableState.update { it.copy(isLoadingMore = true, pagingError = null) }
        return viewModelScope.launch { loadNextPage(current.consumed) }
    }

    private suspend fun loadNextPage(skip: Int) {
        try {
            val page = reader.read { repository, _ ->
                if (postId == null) repository.fetchUserTags(pubky, reader.viewer, skip) else repository.fetchPostTags(pubky, postId, reader.viewer, skip)
            }
            val known = state.value.tags.mapTo(HashSet()) { it.label }
            val new = page.items.filter { it.label !in known }
            val isEnd = end.isEnd(page.returned, added = new.size)
            mutableState.update {
                it.copy(tags = it.tags + new, hasLoaded = true, reachedEnd = isEnd, consumed = it.consumed + page.returned)
            }
        } catch (error: NexusException) {
            if (error !is NexusException.Cancelled) mutableState.update { it.copy(pagingError = error) }
        } finally {
            mutableState.update { it.copy(isLoadingMore = false) }
        }
    }

    /** Looks up the taggers of [pubkys] not looked up yet, cache first; one Nexus does not know stays its short pubky. */
    fun loadTaggers(pubkys: Collection<String>) {
        for (batch in pubkys.filter(requested::add).chunked(NexusPolicy.USERS_BY_IDS_MAX)) {
            viewModelScope.launch {
                try {
                    val found = reader.read { repository, epoch -> repository.fetchUserDetails(batch, reader.viewer, epoch) }
                    mutableState.update { it.copy(taggers = it.taggers + found) }
                } catch (_: NexusException) {
                    requested -= batch.toSet()
                }
            }
        }
    }

    companion object {
        fun factory(reader: NexusReader, pubky: String, postId: String? = null): ViewModelProvider.Factory =
            viewModelFactory { initializer { ProfileTagsViewModel(reader, pubky, postId) } }
    }
}
