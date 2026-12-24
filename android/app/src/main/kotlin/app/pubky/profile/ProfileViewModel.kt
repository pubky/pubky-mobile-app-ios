package app.pubky.profile

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.pubky.home.LoadPhase
import app.pubky.home.unlessLoading
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUser
import app.pubky.onboarding.ingestViewer
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Whose profile is shown, once known, and which tab is open. */
@Immutable
data class ProfileState(
    val user: NexusUser? = null,
    val phase: LoadPhase = LoadPhase.Idle,
    val tab: ProfileTab = ProfileTab.OVERVIEW,
)

/**
 * One profile's header and open tab: the iPhone app's `UserProfileModel` and the tab of its `ProfileScreenModel`.
 *
 * - The user is local first: a fresh cached one is shown with no request, a stale one while it refreshes, a miss as
 *   loading. A failure is shown only while there is no user to show; a refresh that fails leaves what is there, without a
 *   word, as on iOS.
 * - The tabs' lists have holders of their own, made when a tab is first shown and kept beside this one in the
 *   navigation entry: [app.pubky.home.HomeTimelineViewModel] for posts, [UserListViewModel] and [ProfileTagsViewModel].
 *
 * One holder belongs to one account ([reader]) and one [pubky]. Reads go through [NexusReader], so nothing that arrives
 * after the cache has changed owner is shown or stored, nor told as a failure. Saved state holds the open tab only.
 */
class ProfileViewModel(
    private val reader: NexusReader,
    val pubky: String,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ProfileState(tab = ProfileTab.of(savedState[KEY_TAB])))
    val state: StateFlow<ProfileState> = mutableState.asStateFlow()

    private var loadJob: Job? = null

    /** Loads the profile the first time the screen shows, and again while none has been loaded; else does nothing. */
    fun onAppear() {
        if (state.value.phase == LoadPhase.Idle && loadJob?.isActive != true) load(force = false)
    }

    /** Pull to refresh, and the retry of a failed load: asks Nexus whatever the cache holds. */
    fun refresh(): Job = load(force = true)

    fun select(tab: ProfileTab) {
        savedState[KEY_TAB] = tab.rawValue
        mutableState.update { it.copy(tab = tab) }
    }

    private fun load(force: Boolean): Job {
        loadJob?.cancel()
        return viewModelScope.launch { performLoad(force) }.also { loadJob = it }
    }

    private suspend fun performLoad(force: Boolean) {
        val before = state.value.phase
        try {
            if (!force) {
                val cached = reader.read { repository, _ -> repository.cachedUser(pubky, reader.viewer) }
                cached.valueOrNull?.let(::show)
                if (cached is LocalFirstRead.Fresh) return
            }
            mutableState.update { if (it.user == null) it.copy(phase = LoadPhase.Loading) else it }
            val user = reader.read { repository, epoch -> repository.fetchUser(pubky, reader.viewer, epoch) }
            currentCoroutineContext().ensureActive()
            show(user)
        } catch (error: NexusException) {
            currentCoroutineContext().ensureActive()
            if (error is NexusException.Cancelled) {
                // As Home's: nothing failed, and appearing again loads it.
                mutableState.update { if (it.phase == LoadPhase.Loading) it.copy(phase = before.unlessLoading()) else it }
                return
            }
            mutableState.update { if (it.user == null) it.copy(phase = LoadPhase.Failed(error)) else it }
            // Their own, which was not indexed when it was created: asked for again, for the next load (iOS `loadProfile`).
            if (error is NexusException.NotFound && pubky == reader.viewer) viewModelScope.launch { reader.ingestViewer() }
        }
    }

    private fun show(user: NexusUser) = mutableState.update { it.copy(user = user, phase = LoadPhase.Loaded) }

    companion object {
        private const val KEY_TAB = "profile.tab"

        fun factory(reader: NexusReader, pubky: String): ViewModelProvider.Factory = viewModelFactory {
            initializer { ProfileViewModel(reader, pubky, createSavedStateHandle()) }
        }
    }
}
