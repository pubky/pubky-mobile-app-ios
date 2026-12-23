package app.pubky.preferences

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.moderation.ViewerPolicy
import app.pubky.preferences.ViewerPreferencesState.Known
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * [ViewerPreferences]' state as the policy a feed asks while composing, for as long as [scope], the main thread's, lives.
 *
 * While nothing is known it blurs, but it cannot name whom the viewer muted: it is no permission to show a feed. That is
 * [Known] alone, which the account's screens wait for ([app.pubky.account.AccountRoot]).
 */
class PreferencesPolicy(
    preferences: StateFlow<ViewerPreferencesState>,
    scope: CoroutineScope,
    /** Answers while nothing is known; only a feed that shows before that needs it, the synthetic one. */
    private val before: ViewerPolicy? = null,
) : ViewerPolicy {
    private var known by mutableStateOf(preferences.value as? Known)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { preferences.collect { known = it as? Known } }
    }

    override val blursModerated: Boolean get() = known?.blursModerated ?: before?.blursModerated ?: true

    override val confirmsLinks: Boolean get() = known?.confirmsLinks ?: before?.confirmsLinks ?: true

    override val mutedAuthors: Set<String> get() = known?.mutedAuthors ?: before?.mutedAuthors.orEmpty()
}
