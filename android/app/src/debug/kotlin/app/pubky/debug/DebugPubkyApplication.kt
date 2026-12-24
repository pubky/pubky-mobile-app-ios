package app.pubky.debug

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.pubky.AppContainer
import app.pubky.MainActivity
import app.pubky.PubkyApplication
import app.pubky.account.AccountGraph
import app.pubky.account.AccountShell
import app.pubky.account.FeedShell
import app.pubky.account.shown
import app.pubky.attachments.AttachmentScratch
import app.pubky.compose.ComposerDraftStore
import app.pubky.navigation.PubkyApp
import app.pubky.notifications.LastReadStore
import app.pubky.preferences.PreferencesPolicy
import app.pubky.preferences.ViewerPreferences
import app.pubky.rustadapter.RustMediaFiles
import app.pubky.rustadapter.RustSocialObjects
import app.pubky.search.RecentSearchStore
import app.pubky.signup.OkHttpHomegateTransport
import app.pubky.support.SupportService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * The debug build's application (named by `src/debug/AndroidManifest.xml` in place of [PubkyApplication]): the same
 * app, with Home reading [SyntheticNexus] as its made-up viewer. The minified and release builds never contain it.
 *
 * Launch extras, read when an activity starts fresh (not when it is recreated), set what the synthetic Nexus does:
 * `--ei pubky.synthetic.failFirstPages N` makes the next N first-page requests fail, which shows the first-load error
 * on an empty cache and the failed refresh on a cached one; `pubky.synthetic.failPosts` and `pubky.synthetic.failReplies` do
 * the same for the requests for a single post and for a post's first replies, and `pubky.synthetic.failProfiles` for a
 * profile. `pubky.synthetic.failFilters` makes the next N changes to another filter than the default fail, and
 * `pubky.synthetic.failHot` the next N requests for hot tags or active people, and `pubky.synthetic.failNotifications` those for the newest
 * notifications. `pubky.synthetic.failSearch` makes the next N
 * requests of a search fail: a text makes three. `pubky.synthetic.failSupport` has the made-up support desk refuse the next N messages. See android/README.md, "Synthetic feed".
 * `--es pubky.synthetic.write <script>` says what becomes of a post that is published ([ScriptedWrites]).
 * A launch with any of these and without `pubky.account` shows the synthetic feed, also when the real account is remembered.
 *
 * `--es pubky.account <script>` shows the account's screens over a [ScriptedAccount] instead, with the feed once signed in. One without a profile
 * has a feed of its own, which it can write from, after its onboarding.
 * `--es pubky.account real` opens the real account, which later launches remember ([AccountLaunches]). What is posted, edited or deleted there
 * is so on its homeserver.
 */
class DebugPubkyApplication : PubkyApplication() {
    val syntheticNexus: SyntheticNexus by lazy { SyntheticNexus(origin = syntheticOrigin(cacheDir), withProtected = true, withLongArticles = true, withLinks = true) }

    /** Where the composer over the synthetic feed publishes to: a map in this process. */
    val scriptedWrites: ScriptedWrites by lazy { ScriptedWrites() }

    /** The made-up viewer's, of the container above. */
    private var syntheticPreferences: ViewerPreferences? = null

    override fun createContainer(): AppContainer {
        val drafts = ComposerDraftStore(File(noBackupFilesDir, ScriptedWrites.DRAFTS_DIRECTORY_NAME))
        // Never cancelled: its composer lives as long as the process.
        val scope = MainScope()
        val preferences = scriptedWrites.preferences(File(noBackupFilesDir, ScriptedWrites.PREFERENCES_DIRECTORY_NAME), scope).also { syntheticPreferences = it }
        val recentSearches = RecentSearchStore(File(noBackupFilesDir, "recent-searches-synthetic"))
        // The homeserver begins anew with each process, and so does what was read, or the badge would show once only.
        val marks = File(noBackupFilesDir, ScriptedWrites.LAST_READ_DIRECTORY_NAME).also { it.deleteRecursively() }
        val notifications = scriptedWrites.notifications(LastReadStore(marks), scope, syntheticNexus.notifications.readUntil)
        return AppContainer(
            syntheticHomeFeed(
                cacheDir,
                syntheticNexus,
                policy = PreferencesPolicy(preferences.state, scope, before = SyntheticViewerPolicy),
                login = scriptedWrites.login,
                composers = scriptedWrites.composers(drafts, scope, AttachmentScratch.of(this)),
                recentSearches = recentSearches,
                preferences = preferences,
                notifications = notifications,
                savedFeeds = scriptedWrites.savedFeeds(scope),
            ),
        )
    }

    /** The account a launch asked for with [AccountScript.EXTRA], until a launch without it. Main thread only. */
    var scriptedAccount: ScriptedAccount? = null
        private set

    @Composable
    override fun Content(intent: Intent) {
        val real = realAccount.takeIf { showsRealAccount }
        val scripted = scriptedAccount.takeIf { intent.hasExtra(AccountScript.EXTRA) }
        when {
            real != null -> AccountShell(real, checkNotNull(real.feed))
            scripted?.feed != null -> {
                val feed = checkNotNull(scripted.feed)
                FeedShell(feed.shown(), signOut = remember(scripted) { { scripted.engine.signOut() } }) { shell -> scripted.Route(shell) }
            }
            scripted != null -> scripted.Route { PubkyApp(container.feed(LocalContext.current), composers = null) }
            else -> PubkyApp(container)
        }
    }

    private val scriptedNexus = lazy { ScriptedNexus(this, syntheticNexus) }

    /** Also for a test that shows the account's feed itself. Main thread only. */
    fun play(script: AccountScript, fresh: Boolean) {
        val account = ScriptedAccount.on(this, script)
        scriptedAccount = account
        if (script.profile == ScriptedProfile.MISSING) {
            account.feed = scriptedNexus.value.accountFeed(account.composers(RustSocialObjects, RustMediaFiles, AttachmentScratch.of(this)))
            if (fresh) {
                syntheticNexus.script.hotToFail.set(if (script.onboarding == ScriptedOnboarding.INTERESTS_FAIL) 1 else 0)
                syntheticNexus.script.suggestionsToFail.set(if (script.onboarding == ScriptedOnboarding.SUGGESTIONS_FAIL) 1 else 0)
            }
        }
        account.start(fresh)
    }

    // The real account

    private val launches by lazy { AccountLaunches(this) }

    /** Built when a launch first shows it and kept for the process, also while a later launch shows something else. */
    var realAccount: AccountGraph? = null
        private set
    private var realScope: CoroutineScope? = null
    private var showsRealAccount = false

    /** Built with the first real account and kept for the process, also when a test drops the account. */
    private val realNexus = lazy { RealNexus(this) }

    private fun showRealAccount(signsOut: Boolean) {
        showsRealAccount = true
        val scope = realScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { realScope = it }
        val account = realAccount ?: AccountGraph.on(this, scope, container.authCallbacks, container.publicReads).also {
            realAccount = it
            // The one place where a build writes to a real homeserver, and to Pubky's support desk.
            val composers = it.composers(RustSocialObjects, support = SupportService(OkHttpHomegateTransport()))
            it.feed = realNexus.value.accountFeed(composers, it.recentSearches, it.notifications(), it.savedFeeds(RustSocialObjects))
            it.engine.start()
        }
        if (signsOut) scope.launch { account.engine.signOutOnceSettled() }
    }

    /**
     * For tests, which share one process: a later real account is built anew. With [forgets] the next launch shows the feed;
     * without, all is as after a process death.
     */
    fun dropRealAccount(forgets: Boolean = true) {
        if (forgets) launches.forget()
        showsRealAccount = false
        realScope?.cancel()
        realAccount?.feed?.end()
        realScope = null
        realAccount = null
        container.authCallbacks.startAnew()
    }

    /** Also for tests, which leave the next one an app without an account. */
    fun dropScriptedAccount() {
        scriptedAccount?.close()
        scriptedAccount = null
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (realNexus.isInitialized()) container.trimMemory(realNexus.value.repository.cache, level)
        if (scriptedNexus.isInitialized()) container.trimMemory(scriptedNexus.value.repository.cache, level)
    }

    override fun onCreate() {
        super.onCreate()
        // Before anything can be picked: a draft's attachments do not outlive the process. Few files, so on this thread.
        AttachmentScratch.of(this).purge()
        registerActivityLifecycleCallbacks(LaunchExtras())
    }

    private inner class LaunchExtras : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (activity !is MainActivity) return
            openAccount(activity.intent, savedInstanceState)
            if (savedInstanceState != null) return
            val extras = activity.intent?.extras ?: return
            val script = syntheticNexus.script
            if (extras.containsKey(EXTRA_FAIL_FIRST_PAGES)) script.firstPagesToFail.set(extras.getInt(EXTRA_FAIL_FIRST_PAGES))
            if (extras.containsKey(EXTRA_FAIL_FILTERS)) script.filtersToFail.set(extras.getInt(EXTRA_FAIL_FILTERS))
            if (extras.containsKey(EXTRA_FAIL_POSTS)) script.postsToFail.set(extras.getInt(EXTRA_FAIL_POSTS))
            if (extras.containsKey(EXTRA_FAIL_PROFILES)) script.profilesToFail.set(extras.getInt(EXTRA_FAIL_PROFILES))
            if (extras.containsKey(EXTRA_FAIL_REPLIES)) script.repliesToFail.set(extras.getInt(EXTRA_FAIL_REPLIES))
            if (extras.containsKey(EXTRA_FAIL_HOT)) script.hotToFail.set(extras.getInt(EXTRA_FAIL_HOT))
            if (extras.containsKey(EXTRA_FAIL_NOTIFICATIONS)) script.notificationsToFail.set(extras.getInt(EXTRA_FAIL_NOTIFICATIONS))
            if (extras.containsKey(EXTRA_FAIL_SEARCH)) script.searchesToFail.set(extras.getInt(EXTRA_FAIL_SEARCH))
            if (extras.containsKey(EXTRA_FAIL_SUPPORT)) scriptedWrites.support.toRefuse.set(extras.getInt(EXTRA_FAIL_SUPPORT))
            extras.getString(ScriptedWrites.EXTRA)?.let(::choose)
        }

        private fun choose(write: String) {
            val scripts = ScriptedWrites.Script.entries
            val chosen = scripts.firstOrNull { it.value == write }
            if (chosen != null) scriptedWrites.script = chosen else Log.w("DebugWrites", "Unknown ${ScriptedWrites.EXTRA}. It is one of: ${scripts.joinToString { it.value }}")
        }

        /** A rebuilt activity finds the account it had, unless the process was killed in between: then its records are left. */
        private fun openAccount(intent: Intent?, savedInstanceState: Bundle?) {
            val fresh = savedInstanceState == null
            if (fresh) dropScriptedAccount()
            showsRealAccount = false
            val fromAdb = intent?.component?.className == AccountLaunches.ADB_ACTIVITY
            when (val launch = launches.choose(intent?.getStringExtra(AccountScript.EXTRA), fromAdb, intent?.extras?.keySet().orEmpty())) {
                is AccountLaunch.Real -> {
                    // Opened from Recents it still has the intent of its first launch, whose sign-out is done.
                    val isRepeat = !fresh || (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
                    showRealAccount(signsOut = launch.signsOut && !isRepeat)
                }
                is AccountLaunch.Script -> if (scriptedAccount == null) play(launch.script, fresh)
                is AccountLaunch.Feed -> if (launch.unknown != null) {
                    val names = listOf(AccountLaunches.REAL, AccountLaunches.FEED) +
                        AccountScript.entries.map { it.value }
                    Log.w("DebugAccount", "Unknown ${AccountScript.EXTRA}, showing the synthetic feed. It is one of: ${names.joinToString()}")
                }
            }
        }

        /** Read at the start and at every return, as a real account's are. */
        override fun onActivityStarted(activity: Activity) {
            if (activity !is MainActivity || showsRealAccount) return
            // Builds them, the first time.
            container
            syntheticPreferences?.load(scriptedWrites.login)
        }

        override fun onActivityResumed(activity: Activity) = Unit

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) = Unit

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    companion object {
        const val EXTRA_FAIL_FIRST_PAGES = "pubky.synthetic.failFirstPages"
        const val EXTRA_FAIL_FILTERS = "pubky.synthetic.failFilters"
        const val EXTRA_FAIL_HOT = "pubky.synthetic.failHot"
        const val EXTRA_FAIL_NOTIFICATIONS = "pubky.synthetic.failNotifications"
        const val EXTRA_FAIL_POSTS = "pubky.synthetic.failPosts"
        const val EXTRA_FAIL_PROFILES = "pubky.synthetic.failProfiles"
        const val EXTRA_FAIL_REPLIES = "pubky.synthetic.failReplies"
        const val EXTRA_FAIL_SEARCH = "pubky.synthetic.failSearch"
        const val EXTRA_FAIL_SUPPORT = "pubky.synthetic.failSupport"
    }
}
