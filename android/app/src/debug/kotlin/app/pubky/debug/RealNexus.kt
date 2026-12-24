package app.pubky.debug

import android.content.Context
import app.pubky.account.AccountFeed
import app.pubky.compose.Composers
import app.pubky.linkpreview.LinkPreviewHttp
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.OkHttpNexusTransport
import app.pubky.feeds.SavedFeeds
import app.pubky.notifications.Notifications
import app.pubky.pictures.PictureHttp
import app.pubky.pictures.PictureSource
import app.pubky.pictures.PictureUrls
import app.pubky.pictures.Pictures
import app.pubky.search.RecentSearchStore
import java.io.File

/**
 * What the real account's feed is read through: the production Nexus and its CDN, one cache, one repository and one store of
 * pictures over their own directories. One per process, whatever becomes of the account, the engine or the activity
 * ([NexusRepository] says why); each login gets a feed over it from [AccountFeed]. Building it asks for nothing.
 */
class RealNexus(context: Context, transport: NexusTransport = OkHttpNexusTransport(OkHttpNexusTransport.defaultClient())) {
    val repository = NexusRepository(
        client = NexusClient(transport),
        endpoints = NexusEndpoints(NexusConfiguration.PRODUCTION),
        v1MediaNames = CrateV1MediaNames,
        cache = NexusCache(File(context.cacheDir, NexusCache.DIRECTORY_NAME)),
        moderationRules = NexusConfiguration.PRODUCTION.moderation,
    )

    private val pictures = Pictures(
        context,
        PictureUrls(NexusConfiguration.PRODUCTION, CrateV1MediaNames),
        PictureSource(PictureHttp.client(), File(context.cacheDir, PICTURE_DIRECTORY_NAME), links = LinkPreviewHttp.source()),
    )

    /** For one account graph, whose [composers] write for it; the one before has ended. */
    fun accountFeed(
        composers: Composers.Factory,
        recentSearches: RecentSearchStore? = null,
        notifications: Notifications.Factory? = null,
        savedFeeds: SavedFeeds.Factory? = null,
    ) = AccountFeed(
        repository,
        NexusConfiguration.PRODUCTION.moderation,
        pictures,
        composers = composers,
        recentSearches = recentSearches,
        notifications = notifications,
        savedFeeds = savedFeeds,
    )

    companion object {
        /** A name only this build has: `check<Variant>SyntheticFeed` looks for it. */
        const val PICTURE_DIRECTORY_NAME = "real-account-pictures"
    }
}
