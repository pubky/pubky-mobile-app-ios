package app.pubky.feeds

import app.pubky.home.FakeNexus
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.session.FakeSession
import kotlinx.coroutines.CoroutineDispatcher
import java.io.File

/** The directory of [pubky]'s saved feeds. */
internal fun feedsOf(pubky: String = Fixtures.VIEWER) = "pubky://$pubky/priv/social/v1/feeds/"

internal const val MINING = "FEED0000000000000000000004"
internal const val BITCOIN = "FEED0000000000000000000008"

/** iOS's `NexusFixtures.customFeedFiles`, by id. */
internal val FEED_FILES = mapOf(
    BITCOIN to """{"feed":{"tags":["bitcoin"],"reach":"following","layout":"columns","sort":"popularity","content":"image"},"name":"Bitcoin","icon":"bitcoin","created_at":1789100000000}""",
    MINING to """{"feed":{"tags":["mining"],"reach":"all","layout":"columns","sort":"recent","content":null},"name":"Mining","icon":"pickaxe","created_at":1789000000000}""",
)

/** A homeserver that has [files] by id, and answers with what is stored or deleted there later too. */
internal fun FakeSession.holdFeeds(files: Map<String, String> = FEED_FILES): FakeSession = apply {
    for ((id, json) in files) stored["${feedsOf(pubky)}$id.json"] = json
    listing = { directory -> stored.keys.filter { it.startsWith(directory) } }
    text = { stored[it] }
}

internal fun feed(id: String, json: String = FEED_FILES.getValue(id)): CustomFeed = checkNotNull(CustomFeed.parse("${feedsOf()}$id.json", json))

/** One viewer's reader over a real cache in [directory]. */
internal class ReaderRig(directory: File, io: CoroutineDispatcher, nexus: NexusTransport = FakeNexus(), viewer: String = Fixtures.VIEWER) {
    var time = 1_800_000_000_000L
    val cache = NexusCache(directory, now = { time }, ioDispatcher = io)
    val reader = NexusReader(
        viewer,
        NexusRepository(NexusClient(nexus, io), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache),
    )
}
