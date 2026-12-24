package app.pubky.profile

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.pubky.home.LoadPhase
import app.pubky.home.PagingEnd
import app.pubky.home.unlessLoading
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUser
import app.pubky.nexus.OffsetPage
import app.pubky.nexus.UserStreamSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What a list of people shows. [generation] moves on every time a first page replaces [users], not when one is appended. */
@Immutable
data class UserListState(
    val users: List<NexusUser> = emptyList(),
    val phase: LoadPhase = LoadPhase.Idle,
    val isLoadingMore: Boolean = false,
    /** There is nobody further to ask for ([PagingEnd]). */
    val reachedEnd: Boolean = false,
    /** How many people Nexus has returned for this list so far, the `skip` of the next page; see Home's `consumed`. */
    val consumed: Int = 0,
    /** A page failed; the retry row (or the next ask) tries again. */
    val pagingError: NexusException? = null,
    val generation: Int = 0,
)

/**
 * A profile's followers, following or friends: the iPhone app's `UserListModel`. Local first, then pages by offset, which
 * counts everything Nexus returned, repeats and malformed entries included, to the end [PagingEnd] finds.
 *
 * As Home's list ([app.pubky.home.HomeTimelineViewModel]) and unlike iOS, a page asked for before a refresh replaced the
 * list is dropped, and nothing that arrives after the account changed is shown, stored or told as a failure. A refresh
 * that fails under a list that is shown says nothing, as on iOS.
 */
class UserListViewModel(
    private val reader: NexusReader,
    private val source: UserStreamSource,
    private val pubky: String,
) : ViewModel() {
    /** Who is reading: their own tags are marked. */
    val viewer: String get() = reader.viewer

    private val mutableState = MutableStateFlow(UserListState())
    val state: StateFlow<UserListState> = mutableState.asStateFlow()

    private var loadJob: Job? = null

    private val end = PagingEnd(NexusPolicy.USERS_PER_PAGE, byOffset = true)

    /** Loads the list the first time it shows, and again while none has been loaded; else does nothing. */
    fun onAppear() {
        if (state.value.phase == LoadPhase.Idle && loadJob?.isActive != true) load(force = false)
    }

    /** Pull to refresh, and the retry of a failed first load. */
    fun refresh(): Job = load(force = true)

    /** Asks for the next page, or returns null when there is nothing to ask (see Home's `loadMore`). */
    fun loadMore(): Job? {
        val current = state.value
        if (current.isLoadingMore || current.reachedEnd || current.phase != LoadPhase.Loaded) return null
        mutableState.update { it.copy(isLoadingMore = true, pagingError = null) }
        return viewModelScope.launch { loadNextPage(current.generation, current.consumed) }
    }

    private fun load(force: Boolean): Job {
        loadJob?.cancel()
        return viewModelScope.launch { performLoad(force) }.also { loadJob = it }
    }

    private suspend fun performLoad(force: Boolean) {
        val before = state.value.phase
        try {
            if (!force) {
                val cached = reader.read { repository, _ -> repository.cachedUsers(source, pubky, reader.viewer) }
                cached.valueOrNull?.let(::replace)
                if (cached is LocalFirstRead.Fresh) return
            }
            mutableState.update { if (it.phase == LoadPhase.Loaded) it else it.copy(phase = LoadPhase.Loading) }
            val page = reader.read { repository, epoch -> repository.fetchUsers(source, pubky, reader.viewer, epoch) }
            currentCoroutineContext().ensureActive()
            replace(page)
        } catch (error: NexusException) {
            currentCoroutineContext().ensureActive()
            if (error is NexusException.Cancelled) {
                // As Home's: nothing failed, and appearing again loads it.
                mutableState.update { if (it.phase == LoadPhase.Loading) it.copy(phase = before.unlessLoading()) else it }
                return
            }
            mutableState.update { if (it.users.isEmpty()) it.copy(phase = LoadPhase.Failed(error)) else it }
        }
    }

    private fun replace(page: OffsetPage<NexusUser>) {
        val isEnd = end.isFirstPageTheEnd(page.returned)
        mutableState.update {
            UserListState(
                users = page.items,
                phase = LoadPhase.Loaded,
                reachedEnd = isEnd,
                consumed = page.returned,
                generation = it.generation + 1,
            )
        }
    }

    private suspend fun loadNextPage(requested: Int, skip: Int) {
        try {
            val page = reader.read { repository, epoch -> repository.fetchMoreUsers(source, pubky, reader.viewer, skip, epoch) }
            if (requested != state.value.generation) return
            val known = state.value.users.mapTo(HashSet()) { it.details.id }
            val new = page.items.filter { it.details.id !in known }
            val isEnd = end.isEnd(page.returned, added = new.size)
            mutableState.update { it.copy(users = it.users + new, reachedEnd = isEnd, consumed = it.consumed + page.returned) }
        } catch (error: NexusException) {
            if (requested != state.value.generation || error is NexusException.Cancelled) return
            mutableState.update { it.copy(pagingError = error) }
        } finally {
            if (requested == state.value.generation) mutableState.update { it.copy(isLoadingMore = false) }
        }
    }

    companion object {
        fun factory(reader: NexusReader, source: UserStreamSource, pubky: String): ViewModelProvider.Factory =
            viewModelFactory { initializer { UserListViewModel(reader, source, pubky) } }
    }
}
