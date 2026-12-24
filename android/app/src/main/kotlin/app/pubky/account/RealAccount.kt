package app.pubky.account

import android.content.Context
import app.pubky.AppContainer
import app.pubky.compose.Composers
import app.pubky.feeds.SavedFeeds
import app.pubky.linkpreview.LinkPreviewHttp
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.OkHttpNexusTransport
import app.pubky.notifications.Notifications
import app.pubky.pictures.PictureHttp
import app.pubky.pictures.PictureSource
import app.pubky.pictures.PictureUrls
import app.pubky.pictures.Pictures
import app.pubky.rustadapter.RustSocialObjects
import app.pubky.search.RecentSearchStore
import app.pubky.signup.OkHttpHomegateTransport
import app.pubky.support.SupportService
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * The account a user signs in to, against Pubky's own services: [start] joins an [AccountGraph] to the feed it shows once signed in.
 *
 * What that feed is read through is here and outlives every graph: production's Nexus and CDN, one [cache] and one store of pictures, each
 * over a directory of its own. So there is one of this per process ([app.pubky.PubkyApplication] keeps it), as there must never be two
 * caches over the same files. Building it asks for nothing.
 */
class RealAccount(private val context: Context, transport: NexusTransport = OkHttpNexusTransport(OkHttpNexusTransport.defaultClient())) {
    private val production = NexusConfiguration.PRODUCTION

    /** For the system's calls for memory. */
    val cache = NexusCache(File(context.cacheDir, NexusCache.DIRECTORY_NAME))

    private val repository =
        NexusRepository(NexusClient(transport), NexusEndpoints(production), CrateV1MediaNames, cache, moderationRules = production.moderation)

    private val pictures = run {
        val files = File(context.cacheDir, PICTURE_DIRECTORY_NAME)
        Pictures(context, PictureUrls(production, CrateV1MediaNames), PictureSource(PictureHttp.client(), files, links = LinkPreviewHttp.source()))
    }

    /**
     * Builds the account's graph, which lives as long as [scope], and starts its engine. Its composers write to the user's homeserver, and
     * its forms to Pubky's support desk: nothing else in the app does. It is for the process, so whoever calls this keeps what it returns,
     * and ends that before calling again. On the main thread.
     */
    fun start(container: AppContainer, scope: CoroutineScope): AccountGraph {
        val graph = AccountGraph.on(context, scope, container.authCallbacks, container.publicReads)
        val support = SupportService(OkHttpHomegateTransport())
        graph.feed = feed(
            graph.composers(RustSocialObjects, support = support), graph.recentSearches, graph.notifications(), graph.savedFeeds(RustSocialObjects),
        )
        graph.engine.start()
        return graph
    }

    /** The feed of one graph, whose [composers] write for it. The graph before has ended. */
    fun feed(
        composers: Composers.Factory,
        recentSearches: RecentSearchStore? = null,
        notifications: Notifications.Factory? = null,
        savedFeeds: SavedFeeds.Factory? = null,
    ) = AccountFeed(
        repository, production.moderation, pictures,
        composers = composers, recentSearches = recentSearches, notifications = notifications, savedFeeds = savedFeeds,
    )

    private companion object {
        /** No other code has this name: `check<Variant>SyntheticFeed` (app/build.gradle.kts) knows the real account by it. */
        const val PICTURE_DIRECTORY_NAME = "real-account-pictures"
    }
}
