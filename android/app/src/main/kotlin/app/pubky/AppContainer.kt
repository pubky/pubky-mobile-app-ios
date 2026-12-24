package app.pubky

import android.content.ComponentCallbacks2
import android.content.Context
import app.pubky.auth.AuthCallbackInbox
import app.pubky.compose.Composers
import app.pubky.feeds.SavedFeeds
import app.pubky.home.HomeUiState
import app.pubky.moderation.Protections
import app.pubky.moderation.ViewerPolicy
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.V1MediaNames
import app.pubky.notifications.Notifications
import app.pubky.pictures.PictureSource
import app.pubky.pictures.PictureUrls
import app.pubky.pictures.Pictures
import app.pubky.preferences.ViewerPreferences
import app.pubky.rustadapter.PublicReads
import app.pubky.search.RecentSearchStore
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Where Home's posts come from, in a build that has a feed. Only the debug and benchmark builds supply one: the synthetic
 * Nexus (`src/synthetic/`), with a made-up viewer and a cache directory of its own. The minified and release builds have none and
 * Home shows the app's name. A signed-in account's feed is not made from this but per login ([app.pubky.account.AccountFeed]).
 */
class HomeFeedSource(
    /** The account the feed is read as. */
    val viewer: String,
    val transport: NexusTransport,
    val configuration: NexusConfiguration,
    val v1MediaNames: V1MediaNames,
    /** The cache's directory: one [NexusCache] is built over it, here, for the life of the process. */
    val cacheDirectory: File,
    /** Where the pictures of its people and posts come from, at [configuration]'s CDN. */
    val pictures: PictureSource,
    /** The viewer's blur setting and mutes. */
    val policy: ViewerPolicy,
    /** The login of [viewer] that [composers] write in. */
    val login: SessionLogin = SessionLogin(viewer, epoch = 0),
    /** Null for a feed that is only read. */
    val composers: Composers.Factory? = null,
    /** Null remembers searches for the life of the process. */
    val recentSearches: RecentSearchStore? = null,
    /** What [policy] answers from, for the viewer to change; null where that is fixed. */
    val preferences: ViewerPreferences? = null,
    /** Null shows no notifications. */
    val notifications: Notifications.Factory? = null,
    /** Null shows no saved feeds. */
    val savedFeeds: SavedFeeds.Factory? = null,
)

/**
 * The composition root: the one place that builds the app's object graph and hands each screen what it needs.
 * Screens never construct their own dependencies. The session and data layers are added here as they arrive; tests
 * build their own container in place of this one.
 */
class AppContainer(private val homeFeedSource: HomeFeedSource? = null) {
    /** Low-memory trims run here, off the caller's thread; they only empty the cache's memory layer. */
    private val maintenance = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The shared Rust crate's public reads, once [PubkyApplication] has initialised the crate. Only the minified smoke test
     * calls them so far.
     */
    val publicReads: PublicReads by lazy { PublicReads() }

    /** Callback links from Ring, waiting for the sign-in that will read them. */
    val authCallbacks = AuthCallbackInbox()

    private val nexusCacheHolder = lazy { homeFeedSource?.let { NexusCache(it.cacheDirectory) } }

    /**
     * The one [NexusCache] over the feed's directory, built on first use and kept for the process: the cache's lock,
     * owner and epoch belong to the instance, so there is never a second one over the same files. Null without a feed.
     */
    val nexusCache: NexusCache? by nexusCacheHolder

    /** Home's reads, as the feed's viewer; null in a build without a feed. */
    val homeReader: NexusReader? by lazy {
        val source = homeFeedSource ?: return@lazy null
        val repository = NexusRepository(
            client = NexusClient(source.transport),
            endpoints = NexusEndpoints(source.configuration),
            v1MediaNames = source.v1MediaNames,
            cache = checkNotNull(nexusCache),
            moderationRules = source.configuration.moderation,
        )
        NexusReader(source.viewer, repository)
    }

    /** What the feed blurs and hides, and what its viewer chose to see in this process; null without a feed. */
    val protections: Protections? by lazy {
        val source = homeFeedSource ?: return@lazy null
        Protections(source.configuration.moderation, source.policy, homeReader?.repository?.moderatedUsers)
    }

    private var builtPictures: Pictures? = null

    /** The feed's pictures, built on first use and kept for the process, as [nexusCache] is; null without a feed. */
    @Synchronized
    fun pictures(context: Context): Pictures? {
        val source = homeFeedSource ?: return null
        return builtPictures ?: Pictures(context, PictureUrls(source.configuration, source.v1MediaNames), source.pictures).also { builtPictures = it }
    }

    private var builtFeed: Feed? = null

    /** What the shell shows; null in a build without a feed. */
    @Synchronized
    fun feed(context: Context): Feed? = builtFeed ?: homeFeedSource?.let { source ->
        Feed(
            checkNotNull(homeReader),
            checkNotNull(protections),
            pictures(context),
            source.login,
            source.composers,
            source.recentSearches,
            source.preferences,
            source.notifications,
            source.savedFeeds,
        ).also { builtFeed = it }
    }

    fun homeUiState(): HomeUiState = HomeUiState(titleRes = R.string.app_name)

    /**
     * The system asked the app to use less memory ([ComponentCallbacks2.onTrimMemory]): the cache's memory layer is
     * emptied when [level] calls for it. Its files still answer, so nothing shown is lost. A cache that was never built
     * is not built for this. Decoded pictures go too, without this: Coil listens for itself.
     */
    fun onTrimMemory(level: Int) {
        if (nexusCacheHolder.isInitialized()) nexusCache?.let { trimMemory(it, level) }
    }

    /** The same for a cache built elsewhere. */
    fun trimMemory(cache: NexusCache, level: Int) {
        if (trimsNexusMemory(level)) maintenance.launch { cache.trimMemory() }
    }

    companion object {
        /** [ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW], deprecated in API 35 (no longer sent) but sent before it. */
        private const val TRIM_MEMORY_RUNNING_LOW = 10

        /** [ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL], likewise. */
        private const val TRIM_MEMORY_RUNNING_CRITICAL = 15

        /**
         * Whether a trim level asks for memory the app can rebuild: the process is in the background and a candidate for
         * being killed (`TRIM_MEMORY_BACKGROUND` and above), or, before API 35, the device runs low while the app is in
         * the foreground. Not `TRIM_MEMORY_UI_HIDDEN`, which only means the screen went away; the iPhone app empties the
         * same layer on its memory warning.
         */
        fun trimsNexusMemory(level: Int): Boolean =
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == TRIM_MEMORY_RUNNING_LOW ||
                level == TRIM_MEMORY_RUNNING_CRITICAL
    }
}
