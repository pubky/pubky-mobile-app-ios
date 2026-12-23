package app.pubky.debug

import android.content.Context
import app.pubky.account.AccountEngine
import app.pubky.account.AccountState
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException

/** What a launch of the debug build shows, by the value of its extra [AccountScript.EXTRA]. */
internal sealed interface AccountLaunch {
    /** The synthetic feed, with no account. [unknown] is the extra's value when it names nothing. */
    data class Feed(val unknown: String? = null) : AccountLaunch

    data class Script(val script: AccountScript) : AccountLaunch

    /** The real account, which is signed out first when [signsOut]. */
    data class Real(val signsOut: Boolean = false) : AccountLaunch
}

/**
 * Decides what a launch shows, and remembers in [marker] that the real account is in use.
 *
 * Ring's callback can start the app after its process was killed, and that intent has no extra. So once a launch asked for
 * the real account, every launch without the extra opens it too, the launcher icon's included, until one asks for
 * anything else. An extra for the synthetic feed ([SYNTHETIC_PREFIX]) asks for that feed: who scripts its writes must not write for real.
 */
internal class AccountLaunches(private val marker: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "debug-real-account"))

    /**
     * [asked] is the extra's value, or null without one. Any app can send any, so the one that deletes the account's records
     * is a name like any unknown one unless the launch is [fromAdb] ([ADB_ACTIVITY]). [extras] are the names of all the launch has; what is
     * [asked] goes before them.
     */
    fun choose(asked: String?, fromAdb: Boolean = false, extras: Set<String> = emptySet()): AccountLaunch {
        val launch = when (asked ?: FEED.takeIf { extras.any { it.startsWith(SYNTHETIC_PREFIX) } }) {
            null -> return if (marker.exists()) AccountLaunch.Real() else AccountLaunch.Feed()
            REAL -> AccountLaunch.Real()
            FEED -> AccountLaunch.Feed()
            REAL_SIGN_OUT if fromAdb -> AccountLaunch.Real(signsOut = true)
            else -> asked?.let(AccountScript::named)?.let(AccountLaunch::Script) ?: AccountLaunch.Feed(unknown = asked)
        }
        if (launch is AccountLaunch.Real) remember() else forget()
        return launch
    }

    fun forget() {
        marker.delete()
    }

    private fun remember() {
        try {
            marker.parentFile?.mkdirs()
            marker.createNewFile()
        } catch (_: IOException) {
            // This launch still shows it; a later one without the extra shows the feed.
        }
    }

    companion object {
        const val REAL = "real"
        const val REAL_SIGN_OUT = "realSignOut"
        const val FEED = "feed"

        /** How every extra that sets what the synthetic feed does begins. */
        const val SYNTHETIC_PREFIX = "pubky.synthetic."

        /** The activity's other name (`src/debug/AndroidManifest.xml`), which only the adb shell may start. */
        const val ADB_ACTIVITY = "app.pubky.debug.AdbActivity"
    }
}

/**
 * Signs out of whatever the launch finds, once it has found it: the engine takes no sign-out while it restores. Where
 * there is no session, or only a sign-in that waits for its wallet, it does nothing.
 */
internal suspend fun AccountEngine.signOutOnceSettled() {
    when (state.first { it != AccountState.Launching && it != AccountState.Restoring }) {
        is AccountState.SignedIn, is AccountState.RestoreFailed, is AccountState.UnusableSession,
        is AccountState.ProfileMissing,
        -> signOut()
        is AccountState.Migrating -> signOutFromMigration()
        AccountState.Launching, AccountState.Restoring, AccountState.Starting, is AccountState.SignedOut,
        is AccountState.WaitingForWallet,
        -> Unit
    }
}
