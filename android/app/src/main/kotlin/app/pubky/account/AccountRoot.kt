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
import app.pubky.home.openInBrowser
import app.pubky.migration.MigrationRoute
import app.pubky.posttext.WebUrl

/**
 * The account's screens over [engine], and [shell] once signed in: iOS `RootView`. Whoever builds the engine starts it.
 *
 * [openPlayPage] is `WalletOpener.openPlayPage`. Only the debug build shows this, over a scripted account.
 */
@Composable
fun AccountRoute(engine: AccountEngine, openPlayPage: (AuthSigner) -> Boolean, shell: @Composable () -> Unit) {
    val state by engine.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    ReturnEffect(engine::onForeground)
    AccountRoot(
        state = state,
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
                StatusAction.RETRY -> engine.retryRestore()
                StatusAction.SIGN_OUT -> engine.signOut()
            }
        },
        migration = { MigrationRoute(engine) },
        shell = shell,
    )
}

/** One screen for every [state]. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AccountRoot(
    state: AccountState,
    signIn: (AuthSigner) -> Unit,
    getWallet: (AuthSigner) -> Unit,
    openLink: (String) -> Unit,
    act: (StatusAction) -> Unit,
    migration: @Composable () -> Unit,
    shell: @Composable () -> Unit,
) {
    // One call each for the sign-in screen and the status screen, whatever the state behind it, so that a change of state
    // changes the screen instead of replacing it.
    val status = statusOf(state)
    Box(Modifier.semantics { testTagsAsResourceId = true }) {
        if (status != null) StatusScreen(status, act)
        when (state) {
            is AccountState.SignedOut, AccountState.Starting -> SignInScreen(
                notice = (state as? AccountState.SignedOut)?.notice,
                isStarting = state == AccountState.Starting,
                signIn = signIn,
                getWallet = getWallet,
                openLink = openLink,
            )
            is AccountState.Migrating -> migration()
            // Another account never finds what this one's shell had open.
            is AccountState.SignedIn -> key(state.login.owner) { shell() }
            AccountState.Launching, AccountState.Restoring, is AccountState.WaitingForWallet,
            is AccountState.RestoreFailed, is AccountState.UnusableSession, is AccountState.ProfileMissing,
            -> Unit
        }
    }
}

/** What the [StatusScreen] says in [state], or null for a state with a screen of its own. */
internal fun statusOf(state: AccountState): StatusCopy? = when (state) {
    AccountState.Launching, AccountState.Restoring -> restoringCopy
    is AccountState.WaitingForWallet -> copyOf(state)
    is AccountState.RestoreFailed -> copyOf(state.reason)
    is AccountState.UnusableSession -> copyOf(state.reason)
    is AccountState.ProfileMissing -> profileMissingCopy
    is AccountState.SignedOut, AccountState.Starting, is AccountState.Migrating, is AccountState.SignedIn -> null
}

/**
 * Calls [onReturn] when the app is in front again after the user was elsewhere. A rotation is no return, though the
 * lifecycle starts anew: the engine would take it for the user coming back from Ring.
 */
@Composable
private fun ReturnEffect(onReturn: () -> Unit) {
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
