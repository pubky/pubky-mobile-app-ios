package app.pubky.debug

import android.content.Context
import app.pubky.account.AccountFeed
import app.pubky.account.RealAccount
import app.pubky.compose.Composers
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusRepository
import app.pubky.pictures.PictureSource
import app.pubky.pictures.PictureUrls
import app.pubky.pictures.Pictures
import java.io.File

/**
 * What the feed of a [ScriptedAccount] without a profile is read through: [nexus], as [RealAccount]'s is over the production one, and with a cache of
 * its own, apart from the synthetic feed's. One per process.
 */
class ScriptedNexus(context: Context, nexus: SyntheticNexus) {
    private val directory = File(context.cacheDir, "account-synthetic")

    val repository = NexusRepository(
        client = NexusClient(nexus),
        endpoints = NexusEndpoints(SyntheticNexus.CONFIGURATION),
        v1MediaNames = CrateV1MediaNames,
        cache = NexusCache(File(directory, "nexus-cache")),
        moderationRules = SyntheticNexus.CONFIGURATION.moderation,
    )

    private val pictures = Pictures(
        context,
        PictureUrls(SyntheticNexus.CONFIGURATION, CrateV1MediaNames),
        PictureSource(nexus.pictures.client, File(directory, "pictures"), nexus.media.client, nexus.links.source),
    )

    /** For one account, whose [composers] write for it; the one before has ended. */
    fun accountFeed(composers: Composers.Factory) = AccountFeed(repository, SyntheticNexus.CONFIGURATION.moderation, pictures, composers = composers)
}
