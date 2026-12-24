package app.pubky.account

import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.auth.AuthSigner
import app.pubky.navigation.openInBrowser
import app.pubky.migration.MigrationRoute
import app.pubky.posttext.WebUrl
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.signup.Signup
import app.pubky.signup.SignupActions
import app.pubky.signup.SignupScreen
import app.pubky.signup.SignupState
import kotlinx.coroutines.flow.StateFlow

/**
 * The account's screens over [graph], and [shell] once signed in with its preferences known: iOS `RootView`. Whoever builds
 * the graph starts its engine. Only the debug build shows this.
 */
@Composable
fun AccountRoute(graph: AccountGraph, shell: @Composable () -> Unit) = AccountRoute(
    engine = graph.engine,
    signup = graph.signup,
    preferences = graph.preferences.state,
    openPlayPage = graph.wallets::openPlayPage,
    onReturn = graph::onReturn,
    retry = graph::retry,
    shell = shell,
)

/** The same over its parts, which the debug build's scripted account brings one by one. */
@Composable
fun AccountRoute(
    engine: AccountEngine,
    signup: Signup,
    preferences: StateFlow<ViewerPreferencesState>,
    openPlayPage: (AuthSigner) -> Boolean,
    onReturn: () -> Unit,
    retry: () -> Unit,
    shell: @Composable () -> Unit,
) {
    val state by engine.state.collectAsStateWithLifecycle()
    val signingUp by signup.state.collectAsStateWithLifecycle()
    val known by preferences.collectAsStateWithLifecycle()
    val context = LocalContext.current
    ReturnEffect(onReturn)
    AccountRoot(
        state = state,
        preferences = known,
        signingUp = signingUp,
        signup = signup,
        signIn = engine::signIn,
        getWallet = { signer ->
            if (!openPlayPage(signer)) {
                Toast.makeText(context, R.string.post_link_no_browser, Toast.LENGTH_SHORT).show()
            }
        },
        openLink = { WebUrl.parse(it)?.let(context::openInBrowser) },
        act = { action ->
            when (action) {
                StatusAction.CANCEL_SIGN_IN -> engine.cancelSignIn()
                StatusAction.RETRY -> retry()
                StatusAction.SIGN_OUT -> engine.signOut()
            }
        },
        migration = { MigrationRoute(engine) },
        shell = shell,
    )
}

/**
 * One screen for every [state]. Signed in, [shell] waits for the account's [preferences]; without a profile it is the onboarding. Signed out, the sign-up is shown in place of
 * the sign-in screen while [signingUp] is not null.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AccountRoot(
    state: AccountState,
    preferences: ViewerPreferencesState,
    signingUp: SignupState?,
    signup: SignupActions,
    signIn: (AuthSigner) -> Unit,
    getWallet: (AuthSigner) -> Unit,
    openLink: (String) -> Unit,
    act: (StatusAction) -> Unit,
    migration: @Composable () -> Unit,
    shell: @Composable () -> Unit,
) {
    // One call each for the sign-in screen and the status screen, whatever the state behind it, so that a change of state
    // changes the screen instead of replacing it.
    val status = statusOf(state, preferences)
    Box(Modifier.semantics { testTagsAsResourceId = true }) {
        if (status != null) StatusScreen(status, act)
        when (state) {
            is AccountState.SignedOut, AccountState.Starting -> {
                val notice = (state as? AccountState.SignedOut)?.notice
                val isStarting = state == AccountState.Starting
                if (signingUp != null) {
                    SignupScreen(signingUp, signup, notice, isStarting, getWallet, openLink)
                } else {
                    SignInScreen(notice, isStarting, signIn, signup::open, getWallet, openLink)
                }
            }
            is AccountState.Migrating -> migration()
            // Another account never finds what this one's shell had open.
            is AccountState.SignedIn -> if (status == null) key(state.login.owner) { shell() }
            // Its onboarding, which needs no preferences.
            is AccountState.ProfileMissing -> key(state.login.owner) { shell() }
            AccountState.Launching, AccountState.Restoring, is AccountState.WaitingForWallet,
            is AccountState.RestoreFailed, is AccountState.UnusableSession,
            -> Unit
        }
    }
}

/**
 * What the [StatusScreen] says in [state], or null for a state with a screen of its own. Signed in, that is the shell, and
 * only [ViewerPreferencesState.Known] for that very account gives way to it: this is what withholds content.
 */
internal fun statusOf(state: AccountState, preferences: ViewerPreferencesState): StatusCopy? = when (state) {
    AccountState.Launching, AccountState.Restoring -> restoringCopy
    is AccountState.WaitingForWallet -> copyOf(state)
    is AccountState.RestoreFailed -> copyOf(state.reason)
    is AccountState.UnusableSession -> copyOf(state.reason)
    is AccountState.SignedIn -> when (preferences) {
        is ViewerPreferencesState.Known -> if (preferences.pubky == state.login.owner) null else restoringCopy
        ViewerPreferencesState.NotKnown -> restoringCopy
        ViewerPreferencesState.Unavailable -> preferencesUnavailableCopy
    }
    is AccountState.SignedOut, AccountState.Starting, is AccountState.Migrating, is AccountState.ProfileMissing -> null
}

/**
 * Calls [onReturn] when the app is in front again after the user was elsewhere. A rotation is no return, though the
 * lifecycle starts anew: the engine would take it for the user coming back from Ring.
 */
@Composable
internal fun ReturnEffect(onReturn: () -> Unit) {
    val activity = LocalActivity.current
    // Saved, as an activity that was turned in the background is only rebuilt on the way back.
    var left by rememberSaveable { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (activity?.isChangingConfigurations != true) left = true
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (left) {
            left = false
            onReturn()
        }
    }
}
