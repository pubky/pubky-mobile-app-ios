package app.pubky.notifications

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import app.pubky.home.LoadPhase
import app.pubky.home.queryValue
import app.pubky.nexus.Fixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS's `NotificationsPagingTests`, and what is read of an answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationsPagingTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun onRig(total: Int, entry: ((NotificationNexus, Int) -> String)? = null, body: suspend TestScope.(NotificationsRig) -> Unit) = runTest {
        val nexus = NotificationNexus(total)
        if (entry != null) nexus.entry = { entry(nexus, it) }
        val rig = NotificationsRig(this, disk.root, nexus)
        try {
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    /** Follows at the places [isFollow] says, mentions elsewhere. */
    private fun follows(isFollow: (Int) -> Boolean): (NotificationNexus, Int) -> String =
        { nexus, index -> if (isFollow(index)) follow(nexus.timestamp(index)) else mention(nexus.timestamp(index)) }

    @Test
    fun onlyTheLastRowPagesAndTheNextPageStartsAtItsTime() = onRig(3 * PER_PAGE) { rig ->
        rig.load()
        assertEquals(PER_PAGE, rig.state.items.size)
        for (item in rig.state.items.dropLast(1)) rig.model.loadMoreIfNeeded(item)
        assertEquals(1, rig.nexus.pages.size)

        val last = rig.state.items.last()
        rig.model.loadMoreIfNeeded(last)
        assertEquals("${last.timestamp}", rig.nexus.pages.last().queryValue("start"))
        assertNull("which is the oldest to answer with", rig.nexus.pages.last().queryValue("end"))
        assertEquals((0 until TWO_PAGES).map(rig.nexus::timestamp), rig.state.items.map { it.timestamp })
        assertFalse(rig.state.reachedEnd)
    }

    @Test
    fun aFilteredListPagesFromItsOwnLastRow() = onRig(3 * PER_PAGE, follows { it % 4 == 0 }) { rig ->
        rig.load()
        rig.model.filter("follow")
        val tail = rig.state.items.last()
        assertEquals("mention", tail.body.type)
        rig.model.loadMoreIfNeeded(tail)
        rig.model.loadMoreIfNeeded(rig.state.visible.first())
        assertEquals("neither a hidden row nor one above the last asks", 1, rig.nexus.pages.size)
        rig.model.loadMoreIfNeeded(rig.state.visible.last())
        assertEquals(2, rig.nexus.pages.size)
        assertEquals(TWO_PAGES, rig.state.items.size)
    }

    @Test
    fun aFilteredRowGoesOnPastPagesThatShowNothingNew() = onRig(4 * PER_PAGE, follows { it < 4 || it == 2 * PER_PAGE + 10 }) { rig ->
        rig.load()
        rig.model.filter("follow")
        assertEquals(4, rig.state.visible.size)
        rig.model.loadMoreIfNeeded(rig.state.visible.last())
        assertEquals(5, rig.state.visible.size)
        assertEquals(3, rig.nexus.pages.size)
        assertFalse(rig.state.reachedEnd)
    }

    @Test
    fun aFilterThatShowsNothingYetPagesOnUntilARowLands() = onRig(4 * PER_PAGE, follows { it == 2 * PER_PAGE + 5 }) { rig ->
        rig.load()
        rig.model.filter("follow")
        rig.model.fillVisibleRows()
        assertEquals(1 to 3, rig.state.visible.size to rig.nexus.pages.size)
        rig.model.fillVisibleRows()
        assertEquals("with a row on screen the rows page", 3, rig.nexus.pages.size)
    }

    @Test
    fun aFilterThatMatchesNothingStopsAtTheEnd() = onRig(3 * PER_PAGE) { rig ->
        rig.load()
        rig.model.filter("repost")
        rig.model.fillVisibleRows()
        assertTrue(rig.state.reachedEnd)
        assertEquals(3 * PER_PAGE, rig.state.items.size)
        assertEquals("each page starts with the last row of the one before, so the fourth is short", 4, rig.nexus.pages.size)
        rig.model.fillVisibleRows()
        assertEquals(4, rig.nexus.pages.size)
    }

    @Test
    fun aFilterStopsOnAFullPageThatBringsNothingNew() = onRig(PER_PAGE) { rig ->
        // Nexus answers with the first page whatever it is asked.
        rig.nexus.page = { _ -> (0 until PER_PAGE).joinToString(",", "[", "]", transform = rig.nexus.entry) }
        rig.load()
        rig.model.filter("repost")
        rig.model.fillVisibleRows()
        assertEquals("from the last row's time, and once from before it", 3, rig.nexus.pages.size)
        assertEquals(PER_PAGE, rig.state.items.size)
        assertTrue(rig.state.isStalled)
        assertFalse("which is not the end", rig.state.reachedEnd)
    }

    @Test
    fun pagingOnEndsWhenAnotherFilterIsChosen() = onRig(5 * PER_PAGE) { rig ->
        rig.load()
        rig.model.filter("repost")
        val gate = CompletableDeferred<Unit>()
        rig.nexus.gate = gate
        rig.scope.launch { rig.model.fillVisibleRows() }
        runCurrent()
        rig.model.filter(null)
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, rig.nexus.pages.size)
        assertEquals(TWO_PAGES, rig.state.items.size)
    }

    @Test
    fun openingTheListLoadsOnePageNotTheHistory() = onRig(5 * PER_PAGE) { rig ->
        rig.load()
        rig.model.fillVisibleRows()
        rig.load()
        assertEquals(1, rig.nexus.pages.size)
    }

    @Test
    fun aShortPageIsTheEnd() = onRig(PER_PAGE + 5) { rig ->
        rig.load()
        assertFalse(rig.state.reachedEnd)
        rig.model.loadMore()
        assertEquals(PER_PAGE + 5, rig.state.items.size)
        assertTrue(rig.state.reachedEnd)
        rig.model.loadMore()
        rig.model.loadMoreIfNeeded(rig.state.items.last())
        assertEquals(2, rig.nexus.pages.size)
    }

    @Test
    fun anEmptyPageAfterAFullOneIsTheEndToo() = onRig(PER_PAGE) { rig ->
        rig.load()
        rig.model.loadMore()
        assertTrue(rig.state.reachedEnd)
        assertEquals(PER_PAGE, rig.state.items.size)
    }

    @Test
    fun oneOfTheSameTimeAsTheLastOfAPageIsNotLost() = onRig(PER_PAGE + 2) { rig ->
        // The last of the first page and the first of the next.
        rig.nexus.timestamps = { index -> NEWEST - (if (index == PER_PAGE) PER_PAGE - 1 else index) * 1_000L }
        rig.nexus.entry = { mention(rig.nexus.timestamp(it), by = if (it == PER_PAGE) Fixtures.AUTHOR_B else ACTOR) }
        rig.load()
        assertEquals(PER_PAGE, rig.state.items.size)
        rig.model.loadMore()
        assertEquals(PER_PAGE + 2, rig.state.items.size)
        assertTrue(rig.state.reachedEnd)
    }

    @Test
    fun aPageFullOfOneTimeDoesNotStopTheList() = onRig(PER_PAGE + 5) { rig ->
        rig.nexus.timestamps = { index -> NEWEST - maxOf(0, index - PER_PAGE + 1) * 1_000L }
        rig.nexus.entry = { """{"timestamp":${rig.nexus.timestamp(it)},"body":{"type":"tag_post","tagged_by":"$ACTOR","tag_label":"tag-$it"}}""" }
        rig.load()
        assertEquals(1, rig.state.items.distinctBy { it.timestamp }.size)
        rig.model.loadMore()
        assertEquals(listOf("$NEWEST", "${NEWEST - 1}"), rig.nexus.pages.drop(1).map { it.queryValue("start") })
        assertEquals(PER_PAGE + 5, rig.state.items.size)
        assertTrue(rig.state.reachedEnd)
    }

    @Test
    fun aFailedPageIsNoEndAndCanBeTriedAgain() = onRig(2 * PER_PAGE + 1) { rig ->
        rig.load()
        rig.nexus.isOffline = true
        rig.model.loadMore()
        assertNotNull(rig.state.pagingError)
        assertFalse(rig.state.reachedEnd || rig.state.isLoadingMore)
        rig.nexus.isOffline = false
        rig.model.loadMore()
        assertNull(rig.state.pagingError)
        assertEquals(TWO_PAGES, rig.state.items.size)
    }

    @Test
    fun aRowThatScrollsAwayMeanwhileNeitherLosesThePageNorEndsTheList() = onRig(3 * PER_PAGE) { rig ->
        rig.load()
        val gate = CompletableDeferred<Unit>()
        rig.nexus.gate = gate
        val row = rig.scope.launch { rig.model.loadMoreIfNeeded(rig.state.items.last()) }
        runCurrent()
        assertTrue(rig.state.isLoadingMore)
        row.cancel()
        gate.complete(Unit)
        runCurrent()
        assertEquals(TWO_PAGES, rig.state.items.size)
        assertFalse(rig.state.reachedEnd || rig.state.isLoadingMore)
    }

    @Test
    fun aFilteredListDoesNotGoOnForARowThatHasScrolledAway() = onRig(5 * PER_PAGE, follows { it < 4 }) { rig ->
        rig.load()
        rig.model.filter("follow")
        val gate = CompletableDeferred<Unit>()
        rig.nexus.gate = gate
        var isShown by mutableStateOf(true)
        rig.scope.launch { whileShown({ isShown }) { rig.model.loadMoreIfNeeded(rig.state.visible.last()) } }
        runCurrent()
        assertTrue(rig.state.isLoadingMore)

        isShown = false
        Snapshot.sendApplyNotifications()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals("the page under way lands", TWO_PAGES, rig.state.items.size)
        assertFalse(rig.state.isLoadingMore)
        assertEquals("and none after it is asked for", 2, rig.nexus.pages.size)

        isShown = true
        whileShown({ isShown }) { rig.model.loadMoreIfNeeded(rig.state.visible.last()) }
        assertTrue("until the row is back", rig.state.reachedEnd)
    }

    @Test
    fun aPageAskedForBeforeARefreshIsDropped() = onRig(3 * PER_PAGE) { rig ->
        rig.load()
        val gate = CompletableDeferred<Unit>()
        rig.nexus.holds = { it.queryValue("start") != null }
        rig.nexus.gate = gate
        rig.scope.launch { rig.model.loadMore() }
        runCurrent()
        rig.nexus.newest = NEWEST + 100_000
        rig.model.refresh()
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals((0 until PER_PAGE).map(rig.nexus::timestamp), rig.state.items.map { it.timestamp })
        rig.nexus.gate = null
        rig.model.loadMore()
        assertEquals(TWO_PAGES, rig.state.items.size)
    }

    @Test
    fun eachPersonIsAskedForOnceAlsoWhenNexusDoesNotKnowThem() = onRig(4 * PER_PAGE) { rig ->
        rig.nexus.knowsPeople = false
        rig.load()
        rig.model.loadMore()
        rig.model.loadMore()
        assertEquals(TWO_PAGES + PER_PAGE - 1, rig.state.items.size)
        assertEquals(listOf(listOf(ACTOR)), rig.nexus.people)
        assertTrue(rig.state.actors.isEmpty())
    }

    @Test
    fun peopleAreAskedForWhenTheFilterShowsThemAndAgainAfterAFailure() {
        val other = Fixtures.AUTHOR_B
        onRig(PER_PAGE, { nexus, index -> if (index % 2 == 0) follow(nexus.timestamp(index), other) else mention(nexus.timestamp(index)) }) { rig ->
            rig.model.filter("follow")
            rig.load()
            assertEquals(listOf(listOf(other)), rig.nexus.people)
            assertEquals("Name ${other.take(4)}", rig.state.actors[other]?.name)

            rig.nexus.isOffline = true
            rig.model.filter(null)
            rig.model.fillVisibleRows()
            assertNull(rig.state.actors[ACTOR])
            rig.nexus.isOffline = false
            rig.model.fillVisibleRows()
            rig.model.fillVisibleRows()
            assertEquals(listOf(listOf(other), listOf(ACTOR), listOf(ACTOR)), rig.nexus.people)
            assertNotNull(rig.state.actors[ACTOR])
        }
    }

    @Test
    fun olderPagesAreNeverNewNorMoveTheMark() = onRig(3 * PER_PAGE) { rig ->
        rig.load()
        rig.markSeen()
        rig.model.loadMore()
        rig.markSeen()
        assertEquals(NEWEST, rig.state.lastSeen)
        assertEquals(0, rig.state.unreadCount)
        assertEquals(1, rig.session.writes.size)
    }

    @Test
    fun aFirstLoadThatFailsCanBeTriedAgainAndAFailedRefreshKeepsTheList() = onRig(2) { rig ->
        rig.nexus.isOffline = true
        rig.load()
        assertTrue(rig.state.phase is LoadPhase.Failed)
        rig.nexus.isOffline = false
        rig.model.refresh()
        runCurrent()
        assertEquals(LoadPhase.Loaded to 2, rig.state.phase to rig.state.items.size)
        rig.nexus.isOffline = true
        rig.model.refresh()
        runCurrent()
        assertEquals(LoadPhase.Loaded to 2, rig.state.phase to rig.state.items.size)
    }

    @Test
    fun theCachedFirstPageShowsWithoutARequest() = onRig(PER_PAGE + 1) { rig ->
        rig.load()
        rig.model.loadMore()
        val again = Notifications(rig.reader, rig.service, rig.store.of(VIEWER), rig.scope)
        again.onAppear()
        runCurrent()
        assertEquals("the first page only", PER_PAGE, again.state.value.items.size)
        assertFalse(again.state.value.reachedEnd)
        assertEquals(2, rig.nexus.pages.size)
    }

    @Test
    fun aMalformedEntryIsLeftOutAndDoesNotMakeAFullPageTheLast() = onRig(2 * PER_PAGE, { nexus, index ->
        when (index) {
            3 -> """{"timestamp":"${nexus.timestamp(index)}","body":{"type":"follow"}}"""
            4 -> """{"timestamp":${nexus.timestamp(index)},"body":{"followed_by":"$ACTOR"}}"""
            5 -> """{"timestamp":${nexus.timestamp(index)},"body":{"type":"sent_a_gift","followed_by":7}}"""
            6 -> """{"timestamp":${nexus.timestamp(index)},"body":{"type":"sent_a_gift","gift":{"size":1}}}"""
            else -> follow(nexus.timestamp(index))
        }
    }) { rig ->
        rig.load()
        assertEquals(PER_PAGE - 3, rig.state.items.size)
        assertEquals("a type nobody knows yet is kept", 1, rig.state.items.count { it.body.type == "sent_a_gift" })
        assertFalse(rig.state.reachedEnd)
        rig.model.loadMore()
        assertEquals(TWO_PAGES - 3, rig.state.items.size)
    }

    @Test
    fun oneThatDiffersOnlyInWhatItIsAboutIsAnotherAndARepeatedOneIsNot() {
        fun tag(label: String) = """{"timestamp":$NEWEST,"body":{"type":"tag_post","tagged_by":"$ACTOR","tag_label":"$label","post_uri":"pubky://$VIEWER/pub/social/v1/posts/P"}}"""
        onRig(3, { _, index -> tag(if (index == 2) "b" else "a") }) { rig ->
            rig.load()
            assertEquals(listOf("a", "b"), rig.state.items.map { it.body.tagLabel })
        }
    }

    @Test
    fun anAnswerThatComesAfterTheLoginIsNotShown() = onRig(3) { rig ->
        val gate = CompletableDeferred<Unit>()
        rig.nexus.gate = gate
        rig.load()
        // As the holder drops it, before anything else has heard of it.
        rig.holder.drop()
        gate.complete(Unit)
        runCurrent()
        assertTrue(rig.state.items.isEmpty())
    }

    @Test
    fun nothingPrintsWhoDidWhatOrTheMark() = onRig(1) { rig ->
        rig.load()
        assertEquals("NotificationsState(<redacted>)", rig.state.toString())
        assertEquals("NexusNotification(<redacted>)", rig.state.items.single().toString())
        assertEquals("NexusNotification.Body(<redacted>)", rig.state.items.single().body.toString())
    }

    private companion object {
        /** What two pages list: the second starts with the last of the first. */
        const val TWO_PAGES = 2 * PER_PAGE - 1
    }
}
