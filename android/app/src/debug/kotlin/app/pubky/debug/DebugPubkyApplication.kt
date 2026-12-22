package app.pubky.debug

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.pubky.AppContainer
import app.pubky.HomeFeedSource
import app.pubky.PubkyApplication
import app.pubky.moderation.ViewerPolicy
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.V1MediaNames
import app.pubky.pictures.PictureSource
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
 */
class DebugPubkyApplication : PubkyApplication() {
    val syntheticNexus: SyntheticNexus by lazy { SyntheticNexus(origin = syntheticOrigin(cacheDir), withProtected = true) }

    override fun createContainer(): AppContainer = AppContainer(syntheticHomeFeed(cacheDir, syntheticNexus))

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(LaunchExtras())
    }

    private inner class LaunchExtras : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (savedInstanceState != null) return
            val extras = activity.intent?.extras ?: return
            val script = syntheticNexus.script
            if (extras.containsKey(EXTRA_FAIL_FIRST_PAGES)) script.firstPagesToFail.set(extras.getInt(EXTRA_FAIL_FIRST_PAGES))
            if (extras.containsKey(EXTRA_FAIL_FILTERS)) script.filtersToFail.set(extras.getInt(EXTRA_FAIL_FILTERS))
            if (extras.containsKey(EXTRA_FAIL_POSTS)) script.postsToFail.set(extras.getInt(EXTRA_FAIL_POSTS))
            if (extras.containsKey(EXTRA_FAIL_PROFILES)) script.profilesToFail.set(extras.getInt(EXTRA_FAIL_PROFILES))
            if (extras.containsKey(EXTRA_FAIL_REPLIES)) script.repliesToFail.set(extras.getInt(EXTRA_FAIL_REPLIES))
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
