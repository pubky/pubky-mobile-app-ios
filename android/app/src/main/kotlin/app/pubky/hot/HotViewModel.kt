package app.pubky.hot

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.pubky.home.HomeTimelineViewModel
import app.pubky.home.LoadPhase
import app.pubky.home.unlessLoading
import app.pubky.nexus.FeedReach
import app.pubky.nexus.HotFilter
import app.pubky.nexus.HotTimeframe
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusHotTag
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusUser
import app.pubky.nexus.NexusUserDetails
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/** Hot's tabs, in iOS's order (`HotModel.Section`). [rawValue] is what saved state holds, spelled out so that R8's renaming never changes it. */
enum class HotSection(val rawValue: String) {
    TAGS("tags"),
    USERS("users"),
    POSTS("posts"),
}

/** One of Hot's two lists that come whole: hot tags, or active users. */
@Immutable
data class HotList<T>(val items: List<T> = emptyList(), val phase: LoadPhase = LoadPhase.Idle) {
    /** How many, never whose or which. */
    override fun toString(): String = "HotList(${items.size}, $phase)"
}

@Immutable
data class HotState(
    val section: HotSection = HotSection.TAGS,
    /** What the lists show, or will once they have loaded. */
    val filter: HotFilter = HotFilter(),
    val tags: HotList<NexusHotTag> = HotList(),
    val users: HotList<NexusUser> = HotList(),
    /** Who the people on the featured tags' cards are, by pubky, as far as known. */
    val taggers: Map<String, NexusUserDetails> = emptyMap(),
) {
    /** The tags with a card of their own. */
    val featured: List<NexusHotTag> get() = tags.items.take(NexusPolicy.HOT_FEATURED_TAGS)

    /** The rest, for the cloud. */
    val overview: List<NexusHotTag> get() = tags.items.drop(NexusPolicy.HOT_FEATURED_TAGS)

    override fun toString(): String = "HotState($section, $filter, tags=$tags, users=$users)"
}

/**
 * The Hot page: the iPhone app's `HotModel`. Tags, active users and trending [posts], all of one [HotFilter], loaded together
 * the first time Hot shows; each local first, and each with its own states.
 *
 * Another filter empties the lists, and a load that starts ends the one before it for the same list ([load]): what that was
 * still waiting for is neither shown nor stored, nor told as a failure, however late it comes. iOS lets it finish and drops
 * what belongs to another filter. As on iOS a refresh that fails under a list that is shown says nothing, and who the taggers
 * are is asked for once the tags are in, without a word when that fails.
 *
 * One holder belongs to one account ([reader]). Saved state has the tab and the filter, with whose they are; never what was loaded.
 */
class HotViewModel(
    private val reader: NexusReader,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val mutableState = MutableStateFlow(restored())
    val state: StateFlow<HotState> = mutableState.asStateFlow()

    /** The trending posts, a list like any other: it pages, and saves its own place. */
    val posts = HomeTimelineViewModel(reader, savedState, state.value.filter.postsFilter)

    private var tagsJob: Job? = null
    private var usersJob: Job? = null

    /** Loads everything the first time Hot shows, and again what has not been loaded since; else does nothing. */
    fun onAppear() {
        posts.onAppear()
        if (state.value.tags.phase == LoadPhase.Idle && tagsJob?.isActive != true) loadTags(force = false)
        if (state.value.users.phase == LoadPhase.Idle && usersJob?.isActive != true) loadUsers(force = false)
    }

    fun select(section: HotSection) {
        mutableState.update { it.copy(section = section) }
        save()
    }

    /** Shows the lists of the filter [change] makes of the latest one, whatever the screen has drawn so far; the same filter changes nothing. */
    fun change(change: (HotFilter) -> HotFilter) {
        val filter = change(state.value.filter)
        if (filter == state.value.filter) return
        mutableState.update { it.copy(filter = filter, tags = HotList(), users = HotList()) }
        save()
        posts.apply(filter.postsFilter)
        loadTags(force = false)
        loadUsers(force = false)
    }

    /** Pull to refresh on Tags and Users, and the retry of either: all three lists, as on iOS. */
    fun refresh(): Job {
        val jobs = listOf(loadTags(force = true), loadUsers(force = true), posts.refresh())
        return viewModelScope.launch { jobs.joinAll() }
    }

    private fun loadTags(force: Boolean): Job {
        val filter = state.value.filter
        return load(
            previous = tagsJob,
            force = force,
            cached = { it.cachedHotTags(filter, reader.viewer) },
            fetch = { repository, epoch -> repository.fetchHotTags(filter, reader.viewer, epoch) },
            update = { change -> mutableState.update { it.copy(tags = change(it.tags)) } },
            then = { loadTaggers() },
        ).also { tagsJob = it }
    }

    private fun loadUsers(force: Boolean): Job {
        val filter = state.value.filter
        return load(
            previous = usersJob,
            force = force,
            cached = { it.cachedHotUsers(filter, reader.viewer) },
            fetch = { repository, epoch -> repository.fetchHotUsers(filter, reader.viewer, epoch) },
            update = { change -> mutableState.update { it.copy(users = change(it.users)) } },
        ).also { usersJob = it }
    }

    /** Loads one of the lists in place of [previous], the load of it before this one. */
    private fun <T> load(
        previous: Job?,
        force: Boolean,
        cached: suspend (NexusRepository) -> LocalFirstRead<List<T>>,
        fetch: suspend (NexusRepository, epoch: Long) -> List<T>,
        update: ((HotList<T>) -> HotList<T>) -> Unit,
        then: suspend () -> Unit = {},
    ): Job {
        // Only the newest load may answer. Everything runs on the main thread, so a cancelled one changes nothing from here on.
        previous?.cancel()
        return viewModelScope.launch {
            fun show(items: List<T>) = update { HotList(items, LoadPhase.Loaded) }
            try {
                if (!force) {
                    val local = reader.read { repository, _ -> cached(repository) }
                    local.valueOrNull?.let(::show)
                    if (local is LocalFirstRead.Fresh) {
                        then()
                        return@launch
                    }
                }
                update { if (it.phase == LoadPhase.Loaded) it else it.copy(phase = LoadPhase.Loading) }
                val items = reader.read { repository, epoch -> fetch(repository, epoch) }
                currentCoroutineContext().ensureActive()
                show(items)
                then()
            } catch (error: NexusException) {
                currentCoroutineContext().ensureActive()
                update {
                    when {
                        // The login has ended: nothing failed.
                        error is NexusException.Cancelled -> it.copy(phase = it.phase.unlessLoading())
                        it.items.isEmpty() -> it.copy(phase = LoadPhase.Failed(error))
                        else -> it
                    }
                }
            }
        }
    }

    private suspend fun loadTaggers() {
        val current = state.value
        val unknown = current.featured.flatMap { it.taggersId.take(NexusPolicy.HOT_TAGGERS_PER_TAG) }.filterNot { it in current.taggers }
        if (unknown.isEmpty()) return
        try {
            val found = reader.read { repository, epoch -> repository.fetchUserDetails(unknown, reader.viewer, epoch) }
            mutableState.update { it.copy(taggers = it.taggers + found) }
        } catch (_: NexusException) {
            // The cards show their keys' first letters.
        }
    }

    private fun save() {
        val current = state.value
        savedState[KEY_VIEWER] = reader.viewer
        savedState[KEY_SECTION] = current.section.rawValue
        savedState[KEY_REACH] = current.filter.reach.rawValue
        savedState[KEY_TIMEFRAME] = current.filter.timeframe.wire
    }

    private fun restored(): HotState {
        if (savedState.get<String>(KEY_VIEWER) != reader.viewer) return HotState()
        val initial = HotFilter()
        return HotState(
            section = HotSection.entries.firstOrNull { it.rawValue == savedState[KEY_SECTION] } ?: HotSection.TAGS,
            filter = HotFilter(
                reach = FeedReach.entries.firstOrNull { it.rawValue == savedState[KEY_REACH] } ?: initial.reach,
                timeframe = HotTimeframe.entries.firstOrNull { it.wire == savedState[KEY_TIMEFRAME] } ?: initial.timeframe,
            ),
        )
    }

    override fun onCleared() {
        // It is in no store of its own to be cleared by.
        posts.viewModelScope.cancel()
    }

    companion object {
        private const val KEY_VIEWER = "hot.viewer"
        private const val KEY_SECTION = "hot.section"
        private const val KEY_REACH = "hot.reach"
        private const val KEY_TIMEFRAME = "hot.timeframe"

        fun factory(reader: NexusReader): ViewModelProvider.Factory =
            viewModelFactory { initializer { HotViewModel(reader, createSavedStateHandle()) } }
    }
}
