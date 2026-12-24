package app.pubky.home

import androidx.lifecycle.SavedStateHandle
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Home's state holder against a fake Nexus, the real repository and a real cache in a temporary directory, all on one
 * test dispatcher: the iPhone app's `FeedPagingRaceTests` and `PagingErrorTests` for the timeline, and the cache states
 * of `HomeTimelineModel`. Requests are parked with [FakeNexus.hold] to stage what lands when; no test sleeps.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeTimelineViewModelTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @get:Rule
    val folder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private var now = 1_800_000_000_000L
    private lateinit var directory: File

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        directory = folder.newFolder("nexus-cache")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(timeout = 10.seconds) { body() }

    /** A cache as a new process opens it: a new instance over [directory], on the test's dispatcher. */
    private fun TestScope.cache(): NexusCache =
        NexusCache(directory, now = { now }, ioDispatcher = StandardTestDispatcher(testScheduler))

    private fun TestScope.holder(
        nexus: NexusTransport,
        cache: NexusCache = cache(),
        viewer: String = Fixtures.VIEWER,
        filter: FeedFilter = FeedFilter(reach = FeedReach.ALL),
        saved: SavedStateHandle = SavedStateHandle(),
    ): HomeTimelineViewModel {
        val client = NexusClient(nexus, StandardTestDispatcher(testScheduler))
        val repository = NexusRepository(client, NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache)
        return HomeTimelineViewModel(NexusReader(viewer, repository), saved, filter)
    }

    private val HomeTimelineViewModel.ids: List<String> get() = state.value.posts.map { it.id }

    /** A first load that succeeded, leaving the first page cached under [now]. */
    private fun TestScope.loaded(
        nexus: FakeNexus = FakeNexus(),
        cache: NexusCache = cache(),
        saved: SavedStateHandle = SavedStateHandle(),
    ): HomeTimelineViewModel {
        val holder = holder(nexus, cache, saved = saved)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(ids("NEW"), holder.ids)
        return holder
    }

    // The first page: cache and network

    @Test
    fun aFreshCacheIsShownWithoutARequest() = test {
        loaded()
        now += 4.minutes.inWholeMilliseconds
        val relaunched = FakeNexus()
        val holder = holder(relaunched)
        holder.onAppear()
        advanceUntilIdle()

        assertEquals(ids("NEW"), holder.ids)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        assertTrue("a fresh page asks Nexus nothing", relaunched.requests.isEmpty())
    }

    @Test
    fun aStaleCacheIsShownWhileItRefreshes() = test {
        loaded()
        now += 6.minutes.inWholeMilliseconds
        val relaunched = FakeNexus(firstPage = { Answer.Body(page("FRESH", 4_000_000)) })
        relaunched.hold { it.isFirstPage() }
        val holder = holder(relaunched)
        holder.onAppear()
        advanceUntilIdle()

        assertEquals("the stale page shows at once", ids("NEW"), holder.ids)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        assertTrue(holder.state.value.isRefreshing)

        relaunched.releaseHeld()
        advanceUntilIdle()
        assertEquals(ids("FRESH"), holder.ids)
        assertFalse(holder.state.value.isRefreshing)
    }

    @Test
    fun aMissShowsLoadingUntilTheFirstPageLands() = test {
        val nexus = FakeNexus()
        nexus.hold { it.isFirstPage() }
        val holder = holder(nexus)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(LoadPhase.Loading, holder.state.value.phase)
        assertFalse("nothing is shown to refresh under", holder.state.value.isRefreshing)

        nexus.releaseHeld()
        advanceUntilIdle()
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        assertEquals(ids("NEW"), holder.ids)
    }

    @Test
    fun appearingAgainLoadsNothingMore() = test {
        val nexus = FakeNexus()
        val holder = loaded(nexus)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(1, nexus.firstPageRequests.size)
    }

    @Test
    fun aFailedFirstLoadWithNothingCachedShowsTheErrorAndRetryLoads() = test {
        val nexus = FakeNexus(firstPage = { count -> if (count == 1) Answer.Failure else Answer.Body(page("NEW", 3_000_000)) })
        val holder = holder(nexus)
        holder.onAppear()
        advanceUntilIdle()
        val phase = holder.state.value.phase
        assertTrue("failed with a network error: $phase", phase is LoadPhase.Failed && phase.error is NexusException.Network)
        assertTrue(holder.state.value.posts.isEmpty())

        holder.retry()
        advanceUntilIdle()
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        assertEquals(ids("NEW"), holder.ids)
    }

    @Test
    fun aFailedRefreshKeepsThePostsAndReportsTheError() = test {
        val nexus = FakeNexus()
        val holder = loaded(nexus)
        nexus.firstPage = { Answer.Failure }
        holder.refresh()
        advanceUntilIdle()
        assertEquals("the posts stay", ids("NEW"), holder.ids)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        assertTrue(holder.state.value.lastError is NexusException.Network)
        assertFalse(holder.state.value.isRefreshing)

        nexus.firstPage = { Answer.Body(page("FRESH", 4_000_000)) }
        holder.refresh()
        advanceUntilIdle()
        assertEquals(ids("FRESH"), holder.ids)
        assertNull("a refresh that worked clears the error", holder.state.value.lastError)
    }

    @Test
    fun aPullShowsItsRefreshUntilTheAnswerLands() = test {
        val nexus = FakeNexus()
        val holder = loaded(nexus)
        nexus.firstPage = { Answer.Body(page("FRESH", 4_000_000)) }
        nexus.hold { it.isFirstPage() }
        holder.refresh()
        advanceUntilIdle()
        assertTrue(holder.state.value.isRefreshing)
        assertEquals(ids("NEW"), holder.ids)

        nexus.releaseHeld()
        advanceUntilIdle()
        assertFalse(holder.state.value.isRefreshing)
        assertEquals(ids("FRESH"), holder.ids)
    }

    // Paging

    @Test
    fun overlappingPagesKeepEveryRowOnce() = test {
        // The older page starts two posts before the cursor: NEW8 and NEW9 again, then eight new ones.
        val overlap = (8..9).joinToString(",") { Fixtures.postJson(AUTHOR, "NEW$it", 3_000_000L - it, "NEW $it") }
        val older = (0..7).joinToString(",") { Fixtures.postJson(AUTHOR, "OLD$it", 1_000_000L - it, "OLD $it") }
        val nexus = FakeNexus(olderPage = { _, _ -> Answer.Body("[$overlap,$older]") })
        val holder = loaded(nexus)
        holder.loadMore()
        advanceUntilIdle()

        assertEquals(ids("NEW") + ids("OLD", 0..7), holder.ids)
        assertEquals(holder.ids.size, holder.ids.toSet().size)
        assertFalse("a full page is not the end, repeats or not", holder.state.value.reachedEnd)
        assertEquals("the cursor is the last post's time, less one", "2999990", nexus.olderPageRequests.single().queryValue("start"))
    }

    /** Loads [nexus]'s list and pages it to its end, or gives up. */
    private fun TestScope.pagedToTheEnd(nexus: FakeNexus): HomeTimelineViewModel {
        val holder = holder(nexus)
        holder.onAppear()
        advanceUntilIdle()
        repeat(10) {
            holder.loadMore()
            advanceUntilIdle()
        }
        assertTrue(holder.state.value.reachedEnd)
        return holder
    }

    /** P9, the last post of the first page, was edited: by its new time it would stand above the whole page. */
    @Test
    fun anEditedLastPostNeitherRepeatsAPageNorEndsTheList() = test {
        val posts = (0 until 34).map { PlacedPost("P$it", 10_000L - it, reports = if (it == 9) 20_000 else 10_000L - it) }
        val nexus = listOfPlaced(posts)
        val holder = pagedToTheEnd(nexus)

        assertEquals("each post once, in Nexus's order", posts.map { "$AUTHOR:${it.id}" }, holder.ids)
        assertEquals("the smallest time loaded, less one", listOf("9991", "9981", "9971"), nexus.olderPageRequests.map { it.queryValue("start") })
        assertTrue("nothing more to ask Nexus", nexus.keysRequests.isEmpty())
    }

    /** As a list of collections, which every addition edits: no time loaded says where the first two pages end. */
    @Test
    fun aListWhosePostsWereAllEditedGoesOnFromWhereNexusHasThem() = test {
        val posts = (0 until 34).map { PlacedPost("P$it", 10_000L - it, reports = if (it < 25) 20_000L + it else 10_000L - it) }
        val nexus = listOfPlaced(posts)
        val holder = pagedToTheEnd(nexus)

        assertEquals("each post once, in Nexus's order", posts.map { "$AUTHOR:${it.id}" }, holder.ids)
        assertTrue("Nexus is asked where a page ends", nexus.keysRequests.isNotEmpty())
    }

    @Test
    fun whenNexusCannotSayWhereAPageEndsThePageFailedAndCanBeAskedAgain() = test {
        val nexus = listOfPlaced((0 until 15).map { PlacedPost("P$it", 10_000L - it, reports = 20_000L + it) })
        val answer = nexus.lastScore
        nexus.lastScore = { throw IOException("no route to host") }
        val holder = holder(nexus)
        holder.onAppear()
        advanceUntilIdle()
        holder.loadMore()
        advanceUntilIdle()
        assertTrue(holder.state.value.pagingError is NexusException.Network)
        assertFalse(holder.state.value.reachedEnd || holder.state.value.isLoadingMore)

        nexus.lastScore = answer
        holder.loadMore()
        advanceUntilIdle()
        assertEquals(15, holder.ids.size)
        assertTrue(holder.state.value.reachedEnd)
    }

    @Test
    fun aFullPageOfRepeatsEndsAListPagedByTime() = test {
        val nexus = FakeNexus(olderPage = { _, _ -> Answer.Body(page("NEW", 3_000_000)) })
        val holder = loaded(nexus)
        holder.loadMore()
        advanceUntilIdle()

        assertEquals("nothing new to add", ids("NEW"), holder.ids)
        assertTrue("the same cursor would bring the same page", holder.state.value.reachedEnd)
        assertFalse(holder.state.value.isLoadingMore)
        assertNull(holder.loadMore())
        assertEquals(1, nexus.olderPageRequests.size)

        holder.refresh()
        advanceUntilIdle()
        assertFalse("a new list pages again", holder.state.value.reachedEnd)
    }

    @Test
    fun aListPagedByOffsetGoesPastRepeatsAndEndsAfterThreePagesOfThemInARow() = test {
        // Two pages of repeats, one with something new, then repeats for good.
        val nexus = FakeNexus(olderPage = { count, _ -> Answer.Body(if (count == 3) page("OLD", 1_000_000) else page("NEW", 3_000_000)) })
        val holder = holder(nexus, filter = FeedFilter(reach = FeedReach.ALL, sort = FeedSort.POPULARITY))
        holder.onAppear()
        advanceUntilIdle()
        for (page in 1..6) {
            assertFalse("before page $page", holder.state.value.reachedEnd)
            holder.loadMore()
            advanceUntilIdle()
            assertEquals("the screen sees each page", 10 + page * 10, holder.state.value.consumed)
        }
        assertEquals(ids("NEW") + ids("OLD"), holder.ids)
        assertTrue(holder.state.value.reachedEnd)
        assertNull(holder.loadMore())
        assertEquals((1..6).map { "${it * 10}" }, nexus.olderPageRequests.map { it.queryValue("skip") })
    }

    @Test
    fun aFailedPageIsNotTheEndAndTheNextAskRetries() = test {
        val nexus = FakeNexus(olderPage = { count, _ -> if (count == 1) Answer.Failure else Answer.Body(page("OLD", 1_000_000)) })
        val holder = loaded(nexus)
        holder.loadMore()
        advanceUntilIdle()
        assertTrue(holder.state.value.pagingError is NexusException.Network)
        assertNull("a page failing is not a failed refresh", holder.state.value.lastError)
        assertFalse("a failure is not the end of the list", holder.state.value.reachedEnd)
        assertEquals(ids("NEW"), holder.ids)

        holder.loadMore()
        advanceUntilIdle()
        assertEquals(ids("NEW") + ids("OLD"), holder.ids)
        assertNull(holder.state.value.pagingError)
        assertEquals(2, nexus.olderPageRequests.size)
    }

    @Test
    fun aNewListForgetsThePagingErrorOfTheOldOne() = test {
        val nexus = FakeNexus(olderPage = { _, _ -> Answer.Failure })
        val holder = loaded(nexus)
        holder.loadMore()
        advanceUntilIdle()
        assertTrue(holder.state.value.pagingError is NexusException.Network)

        holder.refresh()
        advanceUntilIdle()
        assertNull("no retry row under a list that has not failed to page", holder.state.value.pagingError)
    }

    @Test
    fun aShortPageIsTheEndAndTheEndIsFinal() = test {
        val nexus = FakeNexus(olderPage = { _, _ -> Answer.Body(page("LAST", 500, count = 3)) })
        val holder = loaded(nexus)
        holder.loadMore()
        advanceUntilIdle()
        assertEquals(13, holder.state.value.posts.size)
        assertTrue(holder.state.value.reachedEnd)

        assertNull("nothing is asked past the end", holder.loadMore())
        advanceUntilIdle()
        assertEquals(1, nexus.olderPageRequests.size)
    }

    @Test
    fun askingAgainWhileAPageIsOutMakesNoSecondRequest() = test {
        val nexus = FakeNexus()
        val holder = loaded(nexus)
        nexus.hold { it.isOlderPage() }
        holder.loadMore()
        advanceUntilIdle()
        assertNull("the end coming back into view while the page is out asks nothing", holder.loadMore())
        assertEquals(1, nexus.olderPageRequests.size)

        nexus.releaseHeld()
        advanceUntilIdle()
        assertEquals(ids("NEW") + ids("OLD"), holder.ids)
        assertFalse(holder.state.value.isLoadingMore)
        assertNull(holder.state.value.pagingError)
    }

    @Test
    fun aMalformedAndARepeatedEntryInAFullPageNeitherEndTheListNorMoveItsOffset() = test {
        // Ten entries of which eight can be shown: one Nexus sent broken and one it sent twice.
        fun flawed(prefix: String, base: Long): String {
            val posts = (0..7).map { Fixtures.postJson(AUTHOR, "$prefix$it", base - it, "$prefix $it") }
            return (posts + posts.last() + """{"details":{}}""").joinToString(",", "[", "]")
        }
        val popular = FeedFilter(reach = FeedReach.ALL, sort = FeedSort.POPULARITY)
        for (filter in listOf(FeedFilter(reach = FeedReach.ALL), popular)) {
            val nexus = FakeNexus(
                firstPage = { Answer.Body(flawed("NEW", 3_000_000)) },
                olderPage = { count, _ -> Answer.Body(flawed("OLD$count", 2_000_000L - count * 100)) },
            )
            val first = holder(nexus, filter = filter)
            first.onAppear()
            advanceUntilIdle()
            assertEquals(8, first.state.value.posts.size)
            assertFalse("the first page was full", first.state.value.reachedEnd)

            // What Nexus returned is cached with the page: a relaunch pages on from the same place.
            val holder = holder(nexus, filter = filter)
            holder.onAppear()
            advanceUntilIdle()
            assertEquals("the relaunch showed the cached page", 1, nexus.firstPageRequests.size)
            for (page in 1..2) {
                holder.loadMore()
                advanceUntilIdle()
                assertEquals(8 + 8 * page, holder.state.value.posts.size)
                assertFalse("later page $page was full", holder.state.value.reachedEnd)
            }
            val skips = nexus.olderPageRequests.map { it.queryValue("skip") }
            assertEquals(if (filter == popular) listOf("10", "20") else listOf(null, null), skips)
        }
    }

    @Test
    fun anOffsetFeedAdvancesByWhatNexusReturnedNotByWhatItKept() = test {
        // Popularity pages by offset. The second page repeats four posts of the first (the ranking shifted): six are new.
        val shifted = (6 until 16).joinToString(",", "[", "]") { index ->
            Fixtures.postJson(AUTHOR, if (index < 10) "NEW$index" else "MORE$index", 3_000_000L - index)
        }
        val nexus = FakeNexus(olderPage = { count, _ -> Answer.Body(if (count == 1) shifted else page("OLD", 1_000_000)) })
        val holder = holder(nexus, filter = FeedFilter(reach = FeedReach.ALL, sort = FeedSort.POPULARITY))
        holder.onAppear()
        advanceUntilIdle()

        holder.loadMore()
        advanceUntilIdle()
        assertEquals("the repeats are not listed twice", 16, holder.state.value.posts.size)
        assertFalse(holder.state.value.reachedEnd)
        holder.loadMore()
        advanceUntilIdle()
        assertEquals(
            "the second ask skips the 20 Nexus has returned, not the 16 shown",
            listOf("10", "20"),
            nexus.olderPageRequests.map { it.queryValue("skip") },
        )
    }

    // Races: a page asked for against a list that has been replaced

    @Test
    fun aPageRequestedBeforeARefreshIsDroppedWhenItLandsAfterIt() = test {
        val nexus = FakeNexus()
        val holder = loaded(nexus)
        nexus.firstPage = { Answer.Body(page("FRESH", 4_000_000)) }
        nexus.hold { it.isOlderPage() }
        holder.loadMore()
        advanceUntilIdle()
        assertTrue(holder.state.value.isLoadingMore)

        holder.refresh()
        advanceUntilIdle()
        assertEquals("the refresh replaced the list", ids("FRESH"), holder.ids)
        assertFalse("the page in flight no longer holds up paging of the new list", holder.state.value.isLoadingMore)

        nexus.releaseHeld()
        advanceUntilIdle()
        assertEquals("the older page was for the old list: appended, it would leave a gap", ids("FRESH"), holder.ids)
        assertNull(holder.state.value.pagingError)
        assertFalse(holder.state.value.reachedEnd)
    }

    @Test
    fun theNewListCanPageWhileTheStaleRequestIsStillOut() = test {
        val nexus = FakeNexus()
        val holder = loaded(nexus)
        nexus.firstPage = { Answer.Body(page("FRESH", 4_000_000)) }
        nexus.hold { it.isOlderPage() }
        holder.loadMore()
        advanceUntilIdle()
        holder.refresh()
        advanceUntilIdle()

        holder.loadMore()
        advanceUntilIdle()
        assertEquals("held, like the first: this one belongs to the new list", 2, nexus.heldCount)
        assertTrue(holder.state.value.isLoadingMore)

        nexus.releaseHeld()
        advanceUntilIdle()
        assertEquals("one older page, from the new list's own request", ids("FRESH") + ids("OLD"), holder.ids)
        assertFalse(holder.state.value.isLoadingMore)
    }

    @Test
    fun aStalePageThatFailsAfterARefreshShowsNoError() = test {
        val nexus = FakeNexus(olderPage = { _, _ -> Answer.Failure })
        val holder = loaded(nexus)
        nexus.hold { it.isOlderPage() }
        holder.loadMore()
        advanceUntilIdle()
        holder.refresh()
        advanceUntilIdle()

        nexus.releaseHeld()
        advanceUntilIdle()
        assertNull("nobody is waiting for that page", holder.state.value.pagingError)
    }

    // Another filter

    private val friends = FeedFilter(reach = FeedReach.FRIENDS)

    /** Friends' first page is FRIEND0…9 and its older page FRIENDOLD0…9; every other stream answers as [FakeNexus] does. */
    private fun nexusWithFriends() = FakeNexus().apply {
        stream = { request ->
            when {
                request.queryValue("source") != "friends" -> null
                request.isOlderPage() -> Answer.Body(page("FRIENDOLD", 500_000))
                else -> Answer.Body(page("FRIEND", 2_000_000))
            }
        }
    }

    private fun NexusHttpRequest.isFor(source: String) = queryValue("source") == source

    @Test
    fun anotherFilterEmptiesTheListAndLoadsItsOwn() = test {
        val nexus = nexusWithFriends()
        val holder = loaded(nexus)
        nexus.hold { it.isFor("friends") }
        holder.apply(friends)
        assertTrue("nothing of the old list stays", holder.state.value.posts.isEmpty())
        advanceUntilIdle()
        assertEquals(LoadPhase.Loading, holder.state.value.phase)
        assertEquals(friends, holder.state.value.filter)

        nexus.releaseHeld()
        advanceUntilIdle()
        assertEquals(ids("FRIEND"), holder.ids)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
    }

    @Test
    fun aSecondChangeRightAfterTheFirstKeepsIt() = test {
        val holder = loaded()
        holder.change { it.copy(reach = FeedReach.FOLLOWING) }
        holder.change { it.copy(sort = FeedSort.POPULARITY) }
        assertEquals(FeedFilter(FeedReach.FOLLOWING, FeedSort.POPULARITY), holder.filter)
    }

    @Test
    fun theFilterAlreadyShownChangesNothing() = test {
        val nexus = FakeNexus()
        val holder = loaded(nexus)
        val before = holder.state.value
        holder.apply(FeedFilter(reach = FeedReach.ALL))
        advanceUntilIdle()
        assertEquals(before, holder.state.value)
        assertEquals(1, nexus.firstPageRequests.size)
    }

    /** The transport here finishes a request whose caller has gone, so the old filter's answer really arrives late. */
    @Test
    fun aFirstPageOfThePreviousFilterThatLandsOrFailsLateChangesNothing() = test {
        for (late in listOf(Answer.Body(page("LATE", 4_000_000)), Answer.Failure)) {
            directory = folder.newFolder()
            val nexus = nexusWithFriends()
            nexus.firstPage = { late }
            nexus.hold { it.isFor("all") }
            var finished = 0
            val transport = object : NexusTransport {
                override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse = withContext(NonCancellable) {
                    try {
                        nexus.execute(request)
                    } finally {
                        if (request.isFor("all")) finished += 1
                    }
                }
            }
            val holder = holder(transport)
            holder.onAppear()
            advanceUntilIdle()
            holder.apply(friends)
            advanceUntilIdle()
            assertEquals(ids("FRIEND"), holder.ids)
            val shown = holder.state.value

            nexus.releaseHeld()
            advanceUntilIdle()
            assertEquals("the old answer did arrive", 1, finished)
            assertEquals(shown, holder.state.value)
        }
    }

    @Test
    fun aLaterPageOfThePreviousFilterThatLandsOrFailsWhileTheNewOneLoadsChangesNothing() = test {
        for (late in listOf(Answer.Body(page("OLD", 1_000_000)), Answer.Failure)) {
            directory = folder.newFolder()
            val nexus = FakeNexus(olderPage = { _, _ -> late })
            val holder = loaded(nexus)
            nexus.hold { it.isOlderPage() }
            holder.loadMore()
            advanceUntilIdle()
            holder.apply(friends)
            // The old page goes, and the new filter's request, not made yet, is held.
            nexus.releaseHeld()
            nexus.hold { it.isFor("friends") }
            advanceUntilIdle()
            assertEquals(1, nexus.heldCount)
            assertTrue(holder.state.value.posts.isEmpty())
            assertEquals(LoadPhase.Loading, holder.state.value.phase)
            assertNull(holder.state.value.pagingError)
        }
    }

    /** iOS `aPageRequestedBeforeAFilterRoundTripIsDroppedEvenThoughTheFilterMatchesAgain`. */
    @Test
    fun aLaterPageOfThePreviousFilterIsDroppedEvenWhenItsFilterIsBack() = test {
        val nexus = nexusWithFriends()
        val holder = loaded(nexus)
        nexus.hold { it.isOlderPage() }
        holder.loadMore()
        advanceUntilIdle()

        holder.apply(friends)
        advanceUntilIdle()
        assertFalse("it does not hold up the new list's paging", holder.state.value.isLoadingMore)
        holder.apply(FeedFilter(reach = FeedReach.ALL))
        advanceUntilIdle()
        nexus.releaseHeld()
        advanceUntilIdle()
        assertEquals(ids("NEW"), holder.ids)
        assertFalse(holder.state.value.isLoadingMore)

        holder.loadMore()
        advanceUntilIdle()
        assertEquals("and the list pages on", ids("NEW") + ids("OLD"), holder.ids)
    }

    @Test
    fun aRefreshAndAnotherFilterCanOverlap() = test {
        val nexus = nexusWithFriends()
        val holder = loaded(nexus)
        nexus.hold { it.isFirstPage() }
        val pull = holder.refresh()
        advanceUntilIdle()
        assertTrue(holder.state.value.isRefreshing)

        // The filter changes while the old list refreshes, and the new list is refreshed while it first loads.
        holder.apply(friends)
        advanceUntilIdle()
        assertTrue("the pull's indicator has nothing left to wait for", pull.isCompleted)
        assertFalse(holder.state.value.isRefreshing)
        holder.refresh()
        advanceUntilIdle()
        assertEquals(LoadPhase.Loading, holder.state.value.phase)

        nexus.firstPage = { Answer.Body(page("FRESH", 4_000_000)) }
        nexus.releaseHeld()
        advanceUntilIdle()
        assertEquals(ids("FRIEND"), holder.ids)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        assertFalse(holder.state.value.isRefreshing)
        assertNull(holder.state.value.lastError)
    }

    @Test
    fun aFilterThatFailsToLoadSaysSoAndRetryLoadsIt() = test {
        val nexus = nexusWithFriends()
        val holder = loaded(nexus)
        val answers = nexus.stream
        nexus.stream = { if (it.isFor("friends")) Answer.Failure else null }
        holder.apply(friends)
        advanceUntilIdle()
        assertTrue(holder.state.value.phase is LoadPhase.Failed)
        assertTrue("not under the old filter's posts", holder.state.value.posts.isEmpty())

        nexus.stream = answers
        holder.retry()
        advanceUntilIdle()
        assertEquals(ids("FRIEND"), holder.ids)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
    }

    @Test
    fun anAccountChangeWhileAFilterLoadsShowsAndStoresNothing() = test {
        for (fails in listOf(false, true)) {
            directory = folder.newFolder()
            val cache = cache()
            val nexus = nexusWithFriends()
            val holder = loaded(nexus, cache)
            if (fails) nexus.stream = { Answer.Failure }
            nexus.hold { it.isFor("friends") }
            holder.apply(friends)
            advanceUntilIdle()

            cache.activate(Fixtures.AUTHOR_B)
            nexus.releaseHeld()
            advanceUntilIdle()
            assertTrue(holder.state.value.posts.isEmpty())
            assertEquals("not told as a failure", LoadPhase.Idle, holder.state.value.phase)
            assertNull(cache.read(NexusRepository.Key.timeline(friends, Fixtures.VIEWER), TimelinePage.serializer()))
        }
    }

    @Test
    fun goingBackToAnEarlierFilterShowsItsCachedPageFirst() = test {
        val nexus = nexusWithFriends()
        val holder = loaded(nexus)
        holder.apply(friends)
        advanceUntilIdle()
        holder.apply(FeedFilter(reach = FeedReach.ALL))
        advanceUntilIdle()
        assertEquals(ids("NEW"), holder.ids)
        assertEquals("fresh: no request", 2, nexus.firstPageRequests.size)

        now += 6.minutes.inWholeMilliseconds
        nexus.hold { it.isFirstPage() }
        holder.apply(friends)
        advanceUntilIdle()
        assertEquals("stale: shown while it refreshes", ids("FRIEND"), holder.ids)
        assertTrue(holder.state.value.isRefreshing)
        nexus.releaseHeld()
        advanceUntilIdle()
        assertFalse(holder.state.value.isRefreshing)
    }

    @Test
    fun eachSortPagesItsOwnWayAfterAChange() = test {
        // Full pages of repeats: by time the first ends the list, by offset the third in a row does.
        val nexus = FakeNexus(olderPage = { _, _ -> Answer.Body(page("NEW", 3_000_000)) })
        val holder = loaded(nexus)
        val popular = FeedFilter(reach = FeedReach.ALL, sort = FeedSort.POPULARITY)
        for ((filter, skips) in listOf(popular to listOf("10", "20", "30"), FeedFilter(reach = FeedReach.ALL) to listOf(null))) {
            holder.apply(filter)
            advanceUntilIdle()
            nexus.requests.clear()
            while (holder.loadMore() != null) advanceUntilIdle()
            assertEquals(skips, nexus.olderPageRequests.map { it.queryValue("skip") })
        }
    }

    @Test
    fun theFilterAndThePlaceInItsListComeBackAfterProcessDeathForTheSameViewerOnly() = test {
        val chosen = FeedFilter(FeedReach.FRIENDS, FeedSort.POPULARITY, FeedKind.IMAGES)
        val saved = SavedStateHandle()
        val holder = loaded(nexusWithFriends(), saved = saved)
        holder.onScrolled(ScrollAnchor(ids("NEW")[3], 40))
        holder.apply(chosen)
        advanceUntilIdle()
        assertNull("a place in the old list is no place in this one", holder(FakeNexus(), saved = afterProcessDeath(saved)).restoredAnchor)
        holder.onScrolled(ScrollAnchor(ids("NEW")[4], 0), of = FeedFilter(reach = FeedReach.ALL))
        assertNull("nor is one seen late", holder(FakeNexus(), saved = afterProcessDeath(saved)).restoredAnchor)
        holder.onScrolled(ScrollAnchor(ids("FRIEND")[2], 7))

        val offline = FakeNexus(firstPage = { Answer.Failure })
        val restored = holder(offline, saved = afterProcessDeath(saved))
        assertEquals(chosen, restored.filter)
        assertEquals(ScrollAnchor(ids("FRIEND")[2], 7), restored.restoredAnchor)
        restored.onAppear()
        advanceUntilIdle()
        assertEquals("the chosen filter's cached page", ids("FRIEND"), restored.ids)
        assertTrue(offline.requests.isEmpty())

        val other = holder(FakeNexus(), viewer = Fixtures.AUTHOR_B, saved = afterProcessDeath(saved))
        assertEquals("another account starts from its own default", FeedFilter(reach = FeedReach.ALL), other.filter)
    }

    // Accounts and restarts

    @Test
    fun anotherAccountSeesNothingOfTheFirstOnesFeedOrScrollPosition() = test {
        val cache = cache()
        val saved = SavedStateHandle()
        val firstNexus = FakeNexus()
        val first = loaded(firstNexus, cache = cache, saved = saved)
        first.onScrolled(ScrollAnchor(ids("NEW")[3], 40))

        val nexus = FakeNexus()
        nexus.hold { it.isFirstPage() }
        val second = holder(nexus, cache, viewer = Fixtures.AUTHOR_B, saved = saved)
        assertNull("the scroll position was saved for another account", second.restoredAnchor)
        second.onAppear()
        advanceUntilIdle()
        assertEquals("nothing cached for the first account is shown", LoadPhase.Loading, second.state.value.phase)
        assertTrue(second.state.value.posts.isEmpty())

        // A holder left over from the first account fetches nothing into the second account's cache.
        first.refresh()
        advanceUntilIdle()
        assertEquals(ids("NEW"), first.ids)
        assertNull("nothing failed", first.state.value.lastError)
        assertEquals("only the first load asked Nexus", 1, firstNexus.firstPageRequests.size)
        val key = NexusRepository.Key.timeline(first.filter, Fixtures.VIEWER)
        assertNull(cache.read(key, TimelinePage.serializer()))
    }

    @Test
    fun aRefreshOrPageThatLandsAfterAnAccountSwitchIsNeitherShownNorStored() =
        landsAfterAnAccountSwitch(Answer.Body(page("NEWER", 3_000_000)))

    @Test
    fun aRefreshOrPageThatFailsAfterAnAccountSwitchIsNoError() = landsAfterAnAccountSwitch(Answer.Failure)

    private fun landsAfterAnAccountSwitch(late: Answer) = test {
        val cache = cache()
        val nexus = FakeNexus(
            firstPage = { count -> if (count == 1) Answer.Body(page("NEW", 3_000_000)) else late },
            olderPage = { _, _ -> late },
        )
        val holder = loaded(nexus, cache = cache)
        nexus.hold { it.isFirstPage() || it.isOlderPage() }
        holder.refresh()
        holder.loadMore()
        advanceUntilIdle()
        assertEquals(2, nexus.heldCount)

        // Another account takes the cache while both requests are out.
        cache.activate(Fixtures.AUTHOR_B)
        nexus.releaseHeld()
        advanceUntilIdle()

        assertEquals("neither the refresh nor the page is shown", ids("NEW"), holder.ids)
        assertNull("nothing failed", holder.state.value.lastError)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        assertNull("a dropped page is not a paging failure", holder.state.value.pagingError)
        assertFalse(holder.state.value.isRefreshing)
        assertNull(cache.read(NexusRepository.Key.timeline(holder.filter, Fixtures.VIEWER), TimelinePage.serializer()))
        assertNull("nor stored", cache.read(NexusRepository.Key.user(AUTHOR), NexusUserDetails.serializer()))
    }

    @Test
    fun aFirstLoadDroppedByAnAccountSwitchIsNoErrorAndNotLoadingForGood() = test {
        for (late in listOf(Answer.Body(page("LATE", 3_000_000)), Answer.Failure)) {
            directory = folder.newFolder()
            val cache = cache()
            val nexus = FakeNexus(firstPage = { late })
            nexus.hold { it.isFirstPage() }
            val holder = holder(nexus, cache = cache)
            holder.onAppear()
            advanceUntilIdle()
            assertEquals(LoadPhase.Loading, holder.state.value.phase)

            cache.activate(Fixtures.AUTHOR_B)
            nexus.releaseHeld()
            advanceUntilIdle()
            assertTrue(holder.state.value.posts.isEmpty())
            assertNull(holder.state.value.lastError)
            assertEquals("not failed, and not loading for good", LoadPhase.Idle, holder.state.value.phase)
        }
    }

    @Test
    fun aFirstLoadWhoseRequestWasDroppedLoadsWhenItAppearsAgain() = test {
        val nexus = FakeNexus()
        var dropped = true
        val transport = object : NexusTransport {
            override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
                if (dropped) throw NexusException.Cancelled()
                return nexus.execute(request)
            }
        }
        val holder = holder(transport)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(LoadPhase.Idle, holder.state.value.phase)

        dropped = false
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(ids("NEW"), holder.ids)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
    }

    @Test
    fun aSecondProcessDeathBeforeTheReturnKeepsTheSavedPosition() = test {
        val saved = SavedStateHandle()
        loaded(saved = saved).onScrolled(ScrollAnchor(ids("NEW")[3], 40))
        val anchor = ScrollAnchor(ids("NEW")[3], 40)

        // Killed, then restarted offline with an empty cache: the first load fails, and the screen's report of what it
        // shows then is not where the reader was.
        val offline = afterProcessDeath(saved)
        val emptyCache = NexusCache(folder.newFolder(), now = { now }, ioDispatcher = StandardTestDispatcher(testScheduler))
        val failing = holder(FakeNexus(firstPage = { Answer.Failure }), emptyCache, saved = offline)
        failing.onAppear()
        advanceUntilIdle()
        assertTrue(failing.state.value.phase is LoadPhase.Failed)
        failing.onScrolled(ScrollAnchor(ids("NEW")[0], 0))

        // Killed again, then restarted with the list showing but the screen not yet back at the anchor.
        val loading = afterProcessDeath(offline)
        val shown = holder(FakeNexus(), saved = loading)
        assertEquals(anchor, shown.restoredAnchor)
        shown.onAppear()
        advanceUntilIdle()
        shown.onScrolled(ScrollAnchor(ids("NEW")[0], 0))

        // Killed a third time: the position is still the one saved before the first.
        val third = afterProcessDeath(loading)
        val last = holder(FakeNexus(), saved = third)
        assertEquals(anchor, last.restoredAnchor)

        // Once the screen has returned to it, scrolling is recorded again.
        last.consumeRestoredAnchor()
        last.onScrolled(ScrollAnchor(ids("NEW")[5], 0))
        assertEquals(ScrollAnchor(ids("NEW")[5], 0), holder(FakeNexus(), saved = afterProcessDeath(third)).restoredAnchor)
    }

    /** What survives process death: the saved values, in a new handle. */
    private fun afterProcessDeath(from: SavedStateHandle): SavedStateHandle =
        SavedStateHandle(from.keys().associateWith { from.get<Any?>(it) })

    @Test
    fun aColdOfflineLaunchShowsTheCachedPageAndTheScrollAnchor() = test {
        val saved = SavedStateHandle()
        val first = loaded(saved = saved)
        first.onScrolled(ScrollAnchor(ids("NEW")[3], 40))
        // The saved state is all that crosses process death: a new holder, a new cache instance, no network.
        val restored = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        now += 60.minutes.inWholeMilliseconds
        val offline = FakeNexus(firstPage = { Answer.Failure }, olderPage = { _, _ -> Answer.Failure })
        val holder = holder(offline, saved = restored)
        assertEquals(ScrollAnchor(ids("NEW")[3], 40), holder.restoredAnchor)

        holder.onAppear()
        advanceUntilIdle()
        assertEquals("the stale page shows", ids("NEW"), holder.ids)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        assertTrue("its refresh failed, and says so", holder.state.value.lastError is NexusException.Network)
        assertFalse(holder.state.value.isRefreshing)

        holder.consumeRestoredAnchor()
        assertNull(holder.restoredAnchor)
    }

    /** iOS watches no network either: what was missed is read when the reader pulls, retries or scrolls on, never by itself. */
    @Test
    fun aReconnectAfterAColdOfflineLaunchIsNoticedByAPullOrTheNextPageOnly() = test {
        loaded()
        now += 60.minutes.inWholeMilliseconds
        val nexus = FakeNexus(firstPage = { Answer.Failure }, olderPage = { _, _ -> Answer.Failure })
        val holder = holder(nexus)
        holder.onAppear()
        advanceUntilIdle()
        holder.loadMore()
        advanceUntilIdle()
        assertTrue(holder.state.value.pagingError is NexusException.Network)

        nexus.firstPage = { Answer.Body(page("LATER", 5_000_000)) }
        nexus.olderPage = { _, _ -> Answer.Body(page("OLD", 1_000_000)) }
        val asked = nexus.requests.size
        holder.onAppear()
        advanceUntilIdle()
        assertEquals("coming back to Home asks nothing", asked, nexus.requests.size)

        holder.loadMore()
        advanceUntilIdle()
        assertEquals("the cached page goes on from its own cursor", ids("NEW") + ids("OLD"), holder.ids)

        holder.refresh()
        advanceUntilIdle()
        assertEquals(ids("LATER"), holder.ids)
        assertNull(holder.state.value.lastError)
    }

    // Muted authors

    /** The holder keeps every post, so paging past pages that are all muted goes on from Nexus's cursor, not a shown post's. */
    @Test
    fun pagesThatAreAllMutedArePagedPastToTheFirstPostThatShows() = test {
        val nexus = FakeNexus(
            olderPage = { count, _ ->
                Answer.Body(if (count < 3) page("OLD$count-", 2_000_000L - count * 1_000) else "[${Fixtures.postJson(Fixtures.AUTHOR_B, "SHOWN", 5)}]")
            },
        )
        val holder = loaded(nexus)
        val muted = setOf(AUTHOR)
        assertEquals(VisibleFeed.Body.Paging, VisibleFeed(holder.state.value, muted).body)
        while (VisibleFeed(holder.state.value, muted).endsHidden) {
            holder.loadMore()
            advanceUntilIdle()
        }
        assertEquals(listOf("${Fixtures.AUTHOR_B}:SHOWN"), VisibleFeed(holder.state.value, muted).posts.map { it.id })
        assertEquals(listOf(2_999_990L, 1_998_990L, 1_997_990L), nexus.olderPageRequests.map { it.queryValue("start")?.toLong() })
    }
}
