package app.pubky.feeds

import app.pubky.feeds.SavedFeedsState.Phase
import app.pubky.nexus.Fixtures
import app.pubky.rustadapter.GrantException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The reading side of iOS's `CustomFeedsRepository` and `CustomFeedsModel`, over a made-up homeserver and the real cache. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedFeedsTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun onRig(body: suspend TestScope.(SavedFeedsRig) -> Unit) = runTest {
        val rig = SavedFeedsRig(this, disk.root)
        try {
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private fun TestScope.appear(rig: SavedFeedsRig) {
        rig.saved.onAppear()
        runCurrent()
    }

    @Test
    fun theyAreListedOnceTheOldestFirstAndKeptInTheCache() = onRig { rig ->
        appear(rig)
        appear(rig)
        assertEquals(listOf("Mining", "Bitcoin"), rig.names)
        assertEquals(Phase.LOADED, rig.state.phase)
        assertEquals(rig.state.feeds, rig.cached())
        assertEquals(listOf(feedsOf(), feedsOf() + "$BITCOIN.json", feedsOf() + "$MINING.json"), rig.session.reads)
    }

    @Test
    fun noDirectoryIsNoFeedsAndNoFailure() = onRig { rig ->
        rig.session.stored.clear()
        appear(rig)
        assertEquals(SavedFeedsState(phase = Phase.LOADED), rig.state)
        assertEquals(emptyList<CustomFeed>(), rig.cached())
    }

    @Test
    fun aFileThatCannotBeReadOrIsNoFeedHidesNoOther() = onRig { rig ->
        rig.session.holdFeeds(mapOf("BROKEN" to "{", "GONE" to "", "OFFLINE" to ""))
        rig.session.text = { url ->
            if (url.endsWith("OFFLINE.json")) throw GrantException.Network()
            rig.session.stored[url].takeIf { !url.endsWith("GONE.json") }
        }
        appear(rig)
        assertEquals(listOf("Mining", "Bitcoin"), rig.names)
    }

    @Test
    fun freshOnesFromTheCacheAskNothingAndStaleOnesShowWhileTheyAreListedAgain() = onRig { first ->
        appear(first)
        val fresh = SavedFeedsRig(this, disk.root)
        appear(fresh)
        assertEquals(listOf("Mining", "Bitcoin"), fresh.names)
        assertEquals(emptyList<String>(), fresh.session.reads)

        val stale = SavedFeedsRig(this, disk.root)
        stale.reading.time += 601_000
        val answer = CompletableDeferred<Unit>()
        stale.session.listing = { answer.await(); listOf("${feedsOf()}$BITCOIN.json") }
        appear(stale)
        assertEquals(listOf("Mining", "Bitcoin"), stale.names)
        assertTrue(stale.state.isSettled)
        answer.complete(Unit)
        runCurrent()
        assertEquals(listOf("Bitcoin"), stale.names)
        assertEquals(stale.state.feeds, stale.cached())
        listOf(fresh, stale).forEach { it.scope.cancel() }
    }

    @Test
    fun aListingThatFailsKeepsWhatIsKnownAndCachesNothing() = onRig { rig ->
        rig.session.listing = { throw GrantException.Network() }
        appear(rig)
        assertEquals(SavedFeedsState(phase = Phase.FAILED), rig.state)
        assertEquals(null, rig.cached())

        val online = SavedFeedsRig(this, disk.root)
        appear(online)
        val offline = SavedFeedsRig(this, disk.root, rig.session)
        offline.reading.time += 601_000
        appear(offline)
        assertEquals(listOf("Mining", "Bitcoin"), offline.names)
        assertEquals(Phase.LOADED, offline.state.phase)
        listOf(online, offline).forEach { it.scope.cancel() }
    }

    /** The engine drops the session, then ends the feed; the answer comes at every moment of that. */
    @Test
    fun anAnswerAfterTheLoginHasEndedIsNeitherShownNorStored() = onRig { first ->
        val ends = listOf<Pair<String, suspend (SavedFeedsRig) -> Unit>>(
            "session dropped" to { it.holder.drop() },
            "reader closed" to { it.reading.reader.close() },
            "cache wiped" to { it.reading.cache.removeAll() },
            "ended" to { it.saved.end() },
        )
        for ((name, end) in ends) for (heldAt in listOf("listing", "file")) {
            val rig = SavedFeedsRig(this, disk.root)
            val answer = CompletableDeferred<Unit>()
            if (heldAt == "listing") {
                rig.session.listing = { answer.await(); listOf("${feedsOf()}$MINING.json") }
            } else {
                rig.session.text = { answer.await(); FEED_FILES.getValue(MINING) }
            }
            appear(rig)
            end(rig)
            answer.complete(Unit)
            runCurrent()
            assertEquals("$name, $heldAt", emptyList<String>(), rig.names)
            rig.reading.cache.activate(Fixtures.VIEWER)
            assertEquals("$name, $heldAt", null, rig.cached())
            rig.scope.cancel()
        }
        assertEquals(emptyList<String>(), first.names)
    }
}
