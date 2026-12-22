package app.pubky.debug

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.Composable
import app.pubky.AppContainer
import app.pubky.HomeFeedSource
import app.pubky.MainActivity
import app.pubky.PubkyApplication
import app.pubky.account.AccountGraph
import app.pubky.account.AccountShell
import app.pubky.moderation.ViewerPolicy
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.V1MediaNames
import app.pubky.pictures.PictureSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
 * profile. `pubky.synthetic.failFilters` makes the next N changes to another filter than the default fail. See android/README.md, "Synthetic feed".
 *
 * `--es pubky.account <script>` shows the account's screens over a [ScriptedAccount] instead, with the feed once signed in.
 * `--es pubky.account real` opens the real account, which later launches remember ([AccountLaunches]).
 */
class DebugPubkyApplication : PubkyApplication() {
    val syntheticNexus: SyntheticNexus by lazy { SyntheticNexus(origin = syntheticOrigin(cacheDir), withProtected = true, withLongArticles = true) }

    override fun createContainer(): AppContainer = AppContainer(syntheticHomeFeed(cacheDir, syntheticNexus))

    /** The account a launch asked for with [AccountScript.EXTRA], until a launch without it. Main thread only. */
    var scriptedAccount: ScriptedAccount? = null
        private set

    @Composable
    override fun Content(intent: Intent) {
        val real = realAccount.takeIf { showsRealAccount }
        val scripted = scriptedAccount.takeIf { intent.hasExtra(AccountScript.EXTRA) }
        when {
            real != null -> AccountShell(real, checkNotNull(real.feed))
            scripted != null -> scripted.Route { PubkyApp(container) }
            else -> PubkyApp(container)
        }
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
            it.feed = realNexus.value.accountFeed()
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
    }

    override fun onCreate() {
        super.onCreate()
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
        }

        /** A rebuilt activity finds the account it had, unless the process was killed in between: then its records are left. */
        private fun openAccount(intent: Intent?, savedInstanceState: Bundle?) {
            val fresh = savedInstanceState == null
            if (fresh) dropScriptedAccount()
            showsRealAccount = false
            val fromAdb = intent?.component?.className == AccountLaunches.ADB_ACTIVITY
            when (val launch = launches.choose(intent?.getStringExtra(AccountScript.EXTRA), fromAdb)) {
                is AccountLaunch.Real -> {
                    // Opened from Recents it still has the intent of its first launch, whose sign-out is done.
                    val isRepeat = !fresh || (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
                    showRealAccount(signsOut = launch.signsOut && !isRepeat)
                }
                is AccountLaunch.Script -> if (scriptedAccount == null) {
                    scriptedAccount = ScriptedAccount.on(this@DebugPubkyApplication, launch.script).also { it.start(fresh) }
                }
                is AccountLaunch.Feed -> if (launch.unknown != null) {
                    val names = listOf(AccountLaunches.REAL, AccountLaunches.FEED) +
                        AccountScript.entries.map { it.value }
                    Log.w("DebugAccount", "Unknown ${AccountScript.EXTRA}, showing the synthetic feed. It is one of: ${names.joinToString()}")
                }
            }
        }

        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityResumed(activity: Activity) = Unit

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) = Unit

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    companion object {
        const val EXTRA_FAIL_FIRST_PAGES = "pubky.synthetic.failFirstPages"
        const val EXTRA_FAIL_FILTERS = "pubky.synthetic.failFilters"
        const val EXTRA_FAIL_POSTS = "pubky.synthetic.failPosts"
        const val EXTRA_FAIL_PROFILES = "pubky.synthetic.failProfiles"
        const val EXTRA_FAIL_REPLIES = "pubky.synthetic.failReplies"
    }
}

/**
 * Home's feed in the debug build: [nexus] as [SyntheticNexus.VIEWER], cached in its own directory under [cacheRoot],
 * never the directory real accounts will use ([app.pubky.nexus.NexusCache.DIRECTORY_NAME]).
 */
fun syntheticHomeFeed(
    cacheRoot: File,
    nexus: SyntheticNexus,
    /** The crate's rules, as for real posts; the JVM tests, which cannot load the crate, bring a stand-in. */
    v1MediaNames: V1MediaNames = CrateV1MediaNames,
    policy: ViewerPolicy = SyntheticViewerPolicy,
): HomeFeedSource = HomeFeedSource(
    viewer = SyntheticNexus.VIEWER.id,
    transport = nexus,
    configuration = SyntheticNexus.CONFIGURATION,
    v1MediaNames = v1MediaNames,
    cacheDirectory = File(cacheRoot, SyntheticNexus.CACHE_DIRECTORY_NAME),
    pictures = PictureSource(nexus.pictures.client, File(cacheRoot, SyntheticNexus.PICTURE_DIRECTORY_NAME)),
    policy = policy,
)

/**
 * The synthetic feed's origin ([SyntheticNexus]'s `origin`): the one recorded beside its cache under [cacheRoot] while
 * that cache exists, else [now], recorded. A cached page and the source a later process builds then agree on every
 * timestamp, across midnight and restarts, so paging on from a cached page's cursor finds its place. When the system
 * purges the cache directory, the feed starts again from the current time.
 */
fun syntheticOrigin(cacheRoot: File, now: Long = System.currentTimeMillis()): Long {
    val record = File(cacheRoot, ORIGIN_FILE_NAME)
    val cache = File(cacheRoot, SyntheticNexus.CACHE_DIRECTORY_NAME)
    if (cache.isDirectory) record.takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()?.let { return it }
    cacheRoot.mkdirs()
    record.writeText(now.toString())
    return now
}

/** Beside the cache directory, not in it: activating the cache removes every file it does not know. */
private const val ORIGIN_FILE_NAME = "nexus-cache-synthetic.origin"
