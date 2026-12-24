package app.pubky.debug

import app.pubky.HomeFeedSource
import app.pubky.compose.Composers
import app.pubky.feeds.SavedFeeds
import app.pubky.moderation.ViewerPolicy
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.V1MediaNames
import app.pubky.notifications.Notifications
import app.pubky.pictures.PictureSource
import app.pubky.preferences.ViewerPreferences
import app.pubky.search.RecentSearchStore
import app.pubky.session.SessionLogin
import java.io.File

/**
 * Home's feed in the debug and benchmark builds: [nexus] as [SyntheticNexus.VIEWER], cached in its own directory under [cacheRoot],
 * never the directory real accounts will use ([app.pubky.nexus.NexusCache.DIRECTORY_NAME]).
 */
fun syntheticHomeFeed(
    cacheRoot: File,
    nexus: SyntheticNexus,
    /** The crate's rules, as for real posts; the JVM tests, which cannot load the crate, bring a stand-in. */
    v1MediaNames: V1MediaNames = CrateV1MediaNames,
    policy: ViewerPolicy = SyntheticViewerPolicy,
    /** The debug build's, which can write; the benchmark's feed is only read. */
    login: SessionLogin = SessionLogin(SyntheticNexus.VIEWER.id, epoch = 0),
    composers: Composers.Factory? = null,
    recentSearches: RecentSearchStore? = null,
    preferences: ViewerPreferences? = null,
    /** The debug build's alone. */
    notifications: Notifications.Factory? = null,
    /** The debug build's alone. */
    savedFeeds: SavedFeeds.Factory? = null,
): HomeFeedSource = HomeFeedSource(
    viewer = SyntheticNexus.VIEWER.id,
    transport = nexus,
    configuration = SyntheticNexus.CONFIGURATION,
    v1MediaNames = v1MediaNames,
    cacheDirectory = File(cacheRoot, SyntheticNexus.CACHE_DIRECTORY_NAME),
    pictures = PictureSource(nexus.pictures.client, File(cacheRoot, SyntheticNexus.PICTURE_DIRECTORY_NAME), nexus.media.client, nexus.links.source),
    policy = policy,
    login = login,
    composers = composers,
    recentSearches = recentSearches,
    preferences = preferences,
    notifications = notifications,
    savedFeeds = savedFeeds,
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
