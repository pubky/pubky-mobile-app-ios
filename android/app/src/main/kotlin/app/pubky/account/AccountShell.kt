package app.pubky.account

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.Feed
import app.pubky.navigation.PubkyApp
import app.pubky.onboarding.OnboardingScreen
import app.pubky.onboarding.OnboardingSnapshot

/** The account's screens over [graph], and once signed in the shell with its feed. */
@Composable
fun AccountShell(graph: AccountGraph, feed: AccountFeed) {
    // Not lifecycle-aware: a login that ends while the app is behind another leaves nothing to draw on the way back.
    val state = feed.shown()
    val signOut: () -> Unit = remember(graph) { { graph.engine.signOut() } }
    FeedShell(state, signOut) { shell -> AccountRoute(graph, shell) }
}

/** What there is to show, once an onboarding that the process before was at when it was killed is handed back to this one. */
@Composable
internal fun AccountFeed.shown(): AccountFeed.State {
    val left = rememberSaveable(saver = leftOnboardingSaver(this)) { LeftOnboarding(null) }
    val now by state.collectAsState()
    var isHandedOver by remember { mutableStateOf(left.snapshot == null) }
    // Not while composing, which must not see what this makes.
    LaunchedEffect(Unit) {
        left.snapshot?.let(::resume)
        isHandedOver = true
    }
    SideEffect {
        if (isHandedOver && (now.onboarding != null || now.feed != null || !now.isContinued)) left.snapshot = null
    }
    return if (isHandedOver) now else AccountFeed.State()
}

/** Kept until the account's saved session is restored, as the process may be killed again by then. */
private class LeftOnboarding(var snapshot: OnboardingSnapshot?)

/** Reads the onboarding when the system saves the activity's state, not before. */
private fun leftOnboardingSaver(feed: AccountFeed) = Saver<LeftOnboarding, String>(
    save = { (feed.interrupt() ?: it.snapshot)?.encoded() },
    restore = { LeftOnboarding(OnboardingSnapshot.decoded(it)) },
)

/**
 * The shell over the feed of [state], or the onboarding before it, in the place [around] gives it. All it keeps belongs to the feed: state holders, back stacks,
 * scroll positions, an open picture, drawer or question. They survive a rotation and are gone when the feed is, so the next login
 * starts at Home. After a process death, when the account's saved session goes on, what is in the saved state comes back: the stacks,
 * the positions and the drawer, but neither the picture nor the question.
 */
@Composable
internal fun FeedShell(state: AccountFeed.State, signOut: (() -> Unit)? = null, around: @Composable (shell: @Composable () -> Unit) -> Unit) {
    val stores: FeedStores = viewModel { FeedStores() }
    val name = shellName(state)
    around {
        val onboarding = state.onboarding
        if (onboarding != null) key(onboarding) { OnboardingScreen(onboarding, state.behind) }
        val feed = state.feed
        if (feed != null && name != null) {
            key(name) {
                CompositionLocalProvider(LocalViewModelStoreOwner provides stores.of(name)) { PubkyApp(feed, signOut = signOut) }
            }
        }
    }
    // After the shell that used them has left.
    LaunchedEffect(name) { stores.keepOnly(name) }
}

/** What the saved state of the shell is filed under: the feed's own id, or, for one that goes on after a process death, the one before. */
@Composable
private fun shellName(state: AccountFeed.State): String? {
    var saved by rememberSaveable { mutableStateOf<String?>(null) }
    val feed = state.feed
    val name = feed?.let {
        val owner = "${it.reader.viewer} "
        saved.takeIf { name -> state.isContinued && name?.startsWith(owner) == true } ?: (owner + it.id)
    }
    // While a saved session is being restored there is no feed yet, and the name is still wanted.
    SideEffect { if (name != null || !state.isContinued) saved = name }
    return name
}

/** The activity's stores of the shells' state holders, by [shellName]: one, but for the moment one replaces another. */
internal class FeedStores : ViewModel() {
    private class Owner : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    private val owners = mutableMapOf<String, Owner>()

    fun of(name: String): ViewModelStoreOwner = owners.getOrPut(name, ::Owner)

    fun keepOnly(name: String?) {
        val ended = owners.keys - setOfNotNull(name)
        for (key in ended) owners.remove(key)?.viewModelStore?.clear()
    }

    override fun onCleared() = keepOnly(null)
}
