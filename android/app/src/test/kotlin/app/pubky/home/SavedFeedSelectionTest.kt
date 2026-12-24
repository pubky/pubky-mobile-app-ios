package app.pubky.home

import androidx.lifecycle.SavedStateHandle
import app.pubky.feeds.CustomFeed
import app.pubky.feeds.BITCOIN
import app.pubky.feeds.MINING
import app.pubky.feeds.ReaderRig
import app.pubky.feeds.SavedFeedsState
import app.pubky.feeds.SavedFeedsState.Phase
import app.pubky.feeds.feed
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.Fixtures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Home's list under its tabs: iOS's `HomeDrawerFilterTests` and `SelectedFeedTests`, and what comes back after process death. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedFeedSelectionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val mining = feed(MINING)
    private val bitcoin = feed(BITCOIN)
    private val both = SavedFeedsState(listOf(mining, bitcoin), Phase.LOADED)
    private val drawer = FeedFilter(FeedReach.FRIENDS, FeedSort.POPULARITY, FeedKind.IMAGES)

    @Before
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun test(body: suspend TestScope.() -> Unit) = runTest { body() }

    /** Each tag has posts of its own, and everything else [FakeNexus]'s. */
    private fun nexus() = FakeNexus().apply {
        stream = { request ->
            val tag = request.queryValue("tags")?.uppercase()
            when {
                tag == null -> null
                request.isOlderPage() -> Answer.Body(page("${tag}OLD", 500_000))
                else -> Answer.Body(page(tag, 2_000_000))
            }
        }
    }

    private fun TestScope.holder(
        nexus: FakeNexus = nexus(),
        filter: FeedFilter = FeedFilter(),
        saved: SavedStateHandle = SavedStateHandle(),
        viewer: String = Fixtures.VIEWER,
        directory: File = folder.root,
    ) = HomeTimelineViewModel(ReaderRig(directory, StandardTestDispatcher(testScheduler), nexus, viewer).reader, saved, filter)

    private fun afterProcessDeath(from: SavedStateHandle) = SavedStateHandle(from.keys().associateWith { from.get<Any?>(it) })

    private val HomeTimelineViewModel.ids get() = state.value.posts.map { it.id }
    private val HomeTimelineViewModel.feedId get() = state.value.feedId

    @Test
    fun aSavedFeedIsShownWithoutTouchingTheDrawersFilterWhichItsTabGoesBackTo() = test {
        val holder = holder()
        holder.apply(drawer)
        holder.select(mining)
        assertEquals(mining.filter, holder.filter)
        assertEquals(drawer, holder.state.value.drawerFilter)
        assertEquals(MINING, holder.feedId)
        advanceUntilIdle()
        assertEquals(ids("MINING"), holder.ids)

        holder.select(null)
        assertEquals(drawer, holder.filter)
        assertNull(holder.feedId)
        advanceUntilIdle()
        assertEquals(ids("NEW"), holder.ids)
    }

    @Test
    fun aFeedThatListsWhatIsShownMovesOnlyTheChoice() = test {
        val nexus = nexus()
        val holder = holder(nexus, filter = mining.filter)
        holder.onAppear()
        advanceUntilIdle()
        val before = holder.state.value
        val requests = nexus.requests.size
        holder.select(mining)
        advanceUntilIdle()
        assertEquals(before.copy(feedId = MINING), holder.state.value)
        holder.select(null)
        advanceUntilIdle()
        assertEquals(before, holder.state.value)
        assertEquals(requests, nexus.requests.size)
    }

    /** It changes the drawer's own filter, not the feed's. */
    @Test
    fun aChoiceInTheDrawerLeavesTheFeedAndOneItHasAlreadyDoesNot() = test {
        val holder = holder()
        holder.apply(drawer)
        holder.select(mining)
        holder.change { it.copy(reach = FeedReach.FRIENDS) }
        assertEquals("as on iOS", MINING, holder.feedId)
        holder.change { it.copy(reach = FeedReach.ME) }
        assertNull(holder.feedId)
        assertEquals(drawer.copy(reach = FeedReach.ME), holder.filter)
        assertEquals(holder.filter, holder.state.value.drawerFilter)
    }

    /** Whatever is out for a tab is dropped with it, its first page or a later one. */
    @Test
    fun twoFeedsPostsNeverMixWhileTheTabsAreSwitched() = test {
        for (heldPage in listOf("first", "later")) {
            val nexus = nexus()
            val holder = holder(nexus, directory = folder.newFolder())
            if (heldPage == "later") {
                holder.select(mining)
                advanceUntilIdle()
            }
            nexus.hold { it.queryValue("tags") == "mining" }
            if (heldPage == "later") holder.loadMore() else holder.select(mining)
            advanceUntilIdle()
            assertEquals(heldPage, 1, nexus.heldCount)
            holder.select(bitcoin)
            advanceUntilIdle()
            assertEquals(heldPage, ids("BITCOIN"), holder.ids)
            nexus.releaseHeld()
            advanceUntilIdle()
            assertEquals(heldPage, ids("BITCOIN"), holder.ids)
            holder.select(mining)
            advanceUntilIdle()
            assertEquals(heldPage, ids("MINING"), holder.ids)
        }
    }

    @Test
    fun aFeedThatIsNoLongerThereGivesWayToTheDrawersList() = test {
        val holder = holder()
        holder.select(mining)
        holder.follow(both)
        assertEquals(MINING, holder.feedId)
        holder.follow(SavedFeedsState(listOf(bitcoin), Phase.LOADED))
        assertNull(holder.feedId)
        assertEquals(FeedFilter(), holder.filter)
    }

    // Process death

    /** A holder that was on Mining, scrolled, over the drawer's [drawer], as the next process finds it. */
    @Test
    fun aNewFeedIsChosenAnEditedOneStaysChosenAndADeletedOneGivesWay() = test {
        val holder = holder()
        holder.apply(drawer)
        holder.select(mining)
        // The state of a write: the change of the list and what was written, at once.
        fun wrote(feed: CustomFeed, oldId: String?, vararg others: CustomFeed) =
            holder.follow(SavedFeedsState(others.toList() + feed, Phase.LOADED, SavedFeedsState.Written(feed, oldId)))

        val moved = mining.copy(id = "MOVED", config = mining.config.copy(tags = listOf("hashrate")))
        wrote(moved, MINING, bitcoin)
        assertEquals("MOVED" to moved.filter, holder.feedId to holder.filter)
        wrote(bitcoin.copy(id = "OTHER"), BITCOIN, moved)
        assertEquals("another feed's edit does not move it", "MOVED", holder.feedId)
        advanceUntilIdle()
        val listed = holder.state.value
        wrote(moved.copy(name = "Renamed"), "MOVED")
        assertEquals("another name keeps the list", listed, holder.state.value)

        wrote(bitcoin, null, moved)
        assertEquals(BITCOIN to bitcoin.filter, holder.feedId to holder.filter)
        holder.follow(SavedFeedsState(listOf(moved), Phase.LOADED))
        assertNull("deleted", holder.feedId)
        assertEquals(drawer, holder.filter)
        assertEquals(drawer, holder.state.value.drawerFilter)
    }

    private suspend fun TestScope.savedOnMining(): SavedStateHandle {
        val saved = SavedStateHandle()
        val holder = holder(saved = saved)
        holder.apply(drawer)
        holder.select(mining)
        advanceUntilIdle()
        holder.onScrolled(ScrollAnchor(ids("MINING")[3], 40))
        return afterProcessDeath(saved)
    }

    @Test
    fun theChosenFeedItsPlaceAndTheDrawersFilterComeBackOnceTheFeedsAreKnown() = test {
        val saved = savedOnMining()
        assertFalse("private, so the id alone is saved", saved.keys().any { "mining" in "${saved.get<Any?>(it)}".lowercase() && it != "home.anchorPost" })
        val nexus = nexus()
        val holder = holder(nexus, saved = saved)
        holder.onAppear()
        holder.follow(SavedFeedsState())
        holder.follow(SavedFeedsState(phase = Phase.LOADING))
        advanceUntilIdle()
        assertTrue("the drawer's list is not loaded for nothing", nexus.requests.isEmpty())
        assertEquals(LoadPhase.Idle, holder.state.value.phase)
        assertEquals(MINING to drawer, holder.feedId to holder.state.value.drawerFilter)

        holder.follow(both)
        advanceUntilIdle()
        assertEquals(ids("MINING"), holder.ids)
        assertTrue("from the cache", nexus.requests.isEmpty())
        assertEquals(ScrollAnchor(ids("MINING")[3], 40), holder.restoredAnchor)
        assertEquals(MINING to drawer, holder.feedId to holder.state.value.drawerFilter)
    }

    @Test
    fun aFeedThatIsGoneOrCannotBeListedAfterProcessDeathLeavesTheDrawersListFromItsTop() = test {
        for (known in listOf(SavedFeedsState(listOf(bitcoin), Phase.LOADED), SavedFeedsState(phase = Phase.FAILED))) {
            val saved = savedOnMining()
            val holder = holder(saved = saved)
            holder.onAppear()
            holder.follow(known)
            advanceUntilIdle()
            assertEquals(ids("NEW"), holder.ids)
            assertEquals(drawer, holder.filter)
            assertNull(holder.feedId)
            assertNull(holder.restoredAnchor)
            assertNull("nor does the process after it look for the feed", holder(saved = afterProcessDeath(saved)).feedId)
        }
    }

    @Test
    fun whoDoesNotWaitForTheFeedGetsTheListTheyChose() = test {
        val holder = holder(saved = savedOnMining())
        holder.onAppear()
        holder.select(null)
        advanceUntilIdle()
        assertEquals(ids("NEW"), holder.ids)
        holder.follow(both)
        assertNull(holder.feedId)
    }

    @Test
    fun anotherAccountFindsNeitherTheFeedNorThePlace() = test {
        val saved = savedOnMining()
        val holder = holder(saved = saved, viewer = Fixtures.AUTHOR_B)
        assertNull(holder.feedId)
        // Its first choice, of what is shown already, saves nothing of the other's under its name.
        holder.select(null)
        assertNull(holder(saved = afterProcessDeath(saved), viewer = Fixtures.AUTHOR_B).restoredAnchor)
    }
}
