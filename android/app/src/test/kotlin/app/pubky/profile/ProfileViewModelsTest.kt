package app.pubky.profile

import androidx.lifecycle.SavedStateHandle
import app.pubky.home.LoadPhase
import app.pubky.home.queryValue
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.UserStreamSource
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.notFound
import app.pubky.nexus.ok
import app.pubky.nexus.path
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * A profile's state holders (the user and the open tab, a list of people, the tags) against a fake Nexus, the real
 * repository and a real cache: the iPhone app's `UserListModelTests` and `ProfileTagsModelTests`, and what Android adds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileViewModelsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @get:Rule
    val folder = TemporaryFolder()

    private val pubky = Fixtures.AUTHOR_A
    private val userTtl = NexusPolicy.USER_TTL.inWholeMilliseconds
    private var now = 1_800_000_000_000L
    private lateinit var directory: File

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        directory = folder.newFolder("nexus-cache")
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun test(body: suspend TestScope.() -> Unit) = runTest(timeout = 10.seconds) { body() }

    /** Answers from [answer]; a null is a dropped connection. While [gate] is set every request waits for it first. */
    private class FakeProfileNexus(var answer: (NexusHttpRequest) -> NexusHttpResponse?) : NexusTransport {
        val requests = mutableListOf<NexusHttpRequest>()
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
            requests += request
            gate?.await()
            return answer(request) ?: throw IOException("no route to host")
        }

        fun values(name: String): List<String?> = requests.map { it.queryValue(name) }
    }

    private class App(val reader: NexusReader, val cache: NexusCache)

    private fun TestScope.app(nexus: NexusTransport): App {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache = NexusCache(directory, now = { now }, ioDispatcher = dispatcher)
        val client = NexusClient(nexus, dispatcher)
        val repository = NexusRepository(client, NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache)
        return App(NexusReader(Fixtures.VIEWER, repository), cache)
    }

    private fun user(name: String) = ok(Fixtures.userJson(pubky, name))

    private fun people(ids: Iterable<Int>, extra: List<String> = emptyList()) =
        ok((ids.map { Fixtures.userJson("person$it", "Person $it") } + extra).joinToString(",", "[", "]"))

    private fun tags(ids: Iterable<Int>, extra: List<String> = emptyList()) = ok(
        (ids.map { """{"label":"t$it","taggers":["$pubky"],"taggers_count":1,"relationship":false}""" } + extra).joinToString(",", "[", "]"),
    )

    // The user and the open tab

    @Test
    fun aFreshUserIsShownWithoutARequestAndAStaleOneWhileItRefreshes() = test {
        val first = FakeProfileNexus { user("Before") }
        ProfileViewModel(app(first).reader, pubky, SavedStateHandle()).onAppear()
        advanceUntilIdle()
        assertEquals("/v1/user/$pubky", first.requests.single().path)

        now += userTtl / 2
        val fresh = FakeProfileNexus { null }
        val holder = ProfileViewModel(app(fresh).reader, pubky, SavedStateHandle()).also { it.onAppear() }
        advanceUntilIdle()
        assertEquals("Before", holder.state.value.user?.details?.name)
        assertTrue(fresh.requests.isEmpty())

        now += userTtl
        val stale = FakeProfileNexus { user("After") }
        stale.gate = CompletableDeferred()
        val refreshing = ProfileViewModel(app(stale).reader, pubky, SavedStateHandle()).also { it.onAppear() }
        advanceUntilIdle()
        assertEquals("Before", refreshing.state.value.user?.details?.name)
        assertEquals(LoadPhase.Loaded, refreshing.state.value.phase)
        stale.gate?.complete(Unit)
        advanceUntilIdle()
        assertEquals("After", refreshing.state.value.user?.details?.name)
    }

    @Test
    fun anUnknownPubkyIsNotFoundAndARetryAsksAgain() = test {
        val nexus = FakeProfileNexus { notFound }
        val holder = ProfileViewModel(app(nexus).reader, pubky, SavedStateHandle())
        holder.onAppear()
        advanceUntilIdle()
        val phase = holder.state.value.phase
        assertTrue("$phase", phase is LoadPhase.Failed && phase.error is NexusException.NotFound)

        nexus.answer = { user("Indexed now") }
        holder.refresh()
        advanceUntilIdle()
        assertEquals("Indexed now", holder.state.value.user?.details?.name)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
    }

    @Test
    fun anOwnProfileNexusDoesNotKnowIsAskedToBeIndexed() = test {
        val nexus = FakeProfileNexus { notFound }
        val reader = app(nexus).reader
        val own = ProfileViewModel(reader, reader.viewer, SavedStateHandle()).also { it.onAppear() }
        advanceUntilIdle()
        assertEquals(listOf("/v1/user/${reader.viewer}", "/v1/ingest/${reader.viewer}"), nexus.requests.map { it.path })
        assertTrue(own.state.value.phase is LoadPhase.Failed)

        ProfileViewModel(reader, pubky, SavedStateHandle()).onAppear()
        advanceUntilIdle()
        assertEquals("nobody else's", 1, nexus.requests.count { "ingest" in it.path })
    }

    @Test
    fun aFailedRefreshKeepsTheUser() = test {
        val nexus = FakeProfileNexus { user("Here") }
        val holder = ProfileViewModel(app(nexus).reader, pubky, SavedStateHandle())
        holder.onAppear()
        advanceUntilIdle()
        nexus.answer = { null }
        holder.refresh()
        advanceUntilIdle()
        assertEquals("Here", holder.state.value.user?.details?.name)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
    }

    @Test
    fun aColdOfflineLaunchShowsTheStaleUserAndPeopleAndAPullAfterTheReconnectRefreshesThem() = test {
        fun answer(name: String, count: Int): (NexusHttpRequest) -> NexusHttpResponse? =
            { if (it.path == "/v1/user/$pubky") user(name) else people(0 until count) }
        fun open(nexus: FakeProfileNexus): Pair<ProfileViewModel, UserListViewModel> {
            val reader = app(nexus).reader
            val list = UserListViewModel(reader, UserStreamSource.FOLLOWERS, pubky)
            return ProfileViewModel(reader, pubky, SavedStateHandle()).also { it.onAppear() } to list.also { it.onAppear() }
        }
        open(FakeProfileNexus(answer("Before", 3)))
        advanceUntilIdle()

        now += 6 * userTtl
        val nexus = FakeProfileNexus { null }
        val (profile, list) = open(nexus)
        advanceUntilIdle()
        assertEquals("Before" to 3, profile.state.value.user?.details?.name to list.state.value.users.size)
        assertEquals(LoadPhase.Loaded to LoadPhase.Loaded, profile.state.value.phase to list.state.value.phase)

        nexus.answer = answer("After", 4)
        val asked = nexus.requests.size
        profile.onAppear()
        list.onAppear()
        advanceUntilIdle()
        assertEquals("nothing by itself", asked, nexus.requests.size)
        profile.refresh()
        list.refresh()
        advanceUntilIdle()
        assertEquals("After" to 4, profile.state.value.user?.details?.name to list.state.value.users.size)
    }

    @Test
    fun aProfileNeverReadSaysItCannotBeReachedOfflineAndRetryBringsIt() = test {
        val nexus = FakeProfileNexus { null }
        val holder = ProfileViewModel(app(nexus).reader, pubky, SavedStateHandle())
        holder.onAppear()
        advanceUntilIdle()
        val phase = holder.state.value.phase
        assertTrue("$phase", phase is LoadPhase.Failed && phase.error is NexusException.Network)

        nexus.answer = { user("Here") }
        holder.refresh()
        advanceUntilIdle()
        assertEquals("Here", holder.state.value.user?.details?.name)
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
    }

    @Test
    fun theOpenTabIsKeptInSavedState() = test {
        val nexus = FakeProfileNexus { user("Here") }
        val saved = SavedStateHandle()
        val app = app(nexus)
        val holder = ProfileViewModel(app.reader, pubky, saved)
        assertEquals(ProfileTab.OVERVIEW, holder.state.value.tab)
        holder.select(ProfileTab.TAGGED)
        advanceUntilIdle()

        val restored = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        assertEquals("the tab alone, no content", listOf<Any?>("tagged"), saved.keys().map { saved.get<Any?>(it) })
        assertEquals(ProfileTab.TAGGED, ProfileViewModel(app.reader, pubky, restored).state.value.tab)
    }

    @Test
    fun nothingThatLandsAfterAnAccountSwitchIsShownStoredOrTold() = test {
        for (answer in listOf<(NexusHttpRequest) -> NexusHttpResponse?>(
            { if (it.path == "/v1/user/$pubky") user("Late") else if (it.path.endsWith("/tags")) tags(0..2) else people(0..2) },
            { notFound },
            { null },
        )) {
            directory = folder.newFolder()
            val nexus = FakeProfileNexus(answer)
            nexus.gate = CompletableDeferred()
            val app = app(nexus)
            val profile = ProfileViewModel(app.reader, pubky, SavedStateHandle()).also { it.onAppear() }
            val list = UserListViewModel(app.reader, UserStreamSource.FOLLOWERS, pubky).also { it.onAppear() }
            val tagged = ProfileTagsViewModel(app.reader, pubky).also { it.onAppear() }
            advanceUntilIdle()
            assertEquals(3, nexus.requests.size)
            app.cache.activate(Fixtures.AUTHOR_B)
            nexus.gate?.complete(Unit)
            advanceUntilIdle()

            assertNull(profile.state.value.user)
            assertEquals("not loading for good", LoadPhase.Idle, profile.state.value.phase)
            assertTrue(list.state.value.users.isEmpty())
            assertEquals("not loading for good", LoadPhase.Idle, list.state.value.phase)
            assertFalse(tagged.state.value.hasLoaded)
            assertNull(tagged.state.value.pagingError)
            assertTrue("only the owner's marker is on disk", directory.list().orEmpty().none { it != "owner" })
        }
    }

    @Test
    fun aFirstLoadWhoseRequestWasDroppedLoadsWhenItAppearsAgain() = test {
        var dropped = true
        val reader = app(
            FakeProfileNexus { request ->
                if (dropped) throw NexusException.Cancelled()
                if (request.path == "/v1/user/$pubky") user("Here") else if (request.path.endsWith("/tags")) tags(0..2) else people(0..2)
            },
        ).reader
        val profile = ProfileViewModel(reader, pubky, SavedStateHandle())
        val list = UserListViewModel(reader, UserStreamSource.FOLLOWERS, pubky)
        val tagged = ProfileTagsViewModel(reader, pubky)
        fun appear() {
            profile.onAppear()
            list.onAppear()
            tagged.onAppear()
            advanceUntilIdle()
        }
        appear()
        assertEquals(listOf(LoadPhase.Idle, LoadPhase.Idle), listOf(profile.state.value.phase, list.state.value.phase))

        dropped = false
        appear()
        assertEquals("Here", profile.state.value.user?.details?.name)
        assertEquals(3, list.state.value.users.size)
        assertEquals(3, tagged.state.value.tags.size)
    }

    /** The panel of a post's card: the same pages from the post's own list, by offset, a repeated tag once. */
    @Test
    fun thePanelOfAPostAsksForThatPostsTagsAPageAtATime() = test {
        val nexus = FakeProfileNexus { if ("skip_tags=0" in it.url) tags(0..19) else tags(19..21) }
        val panel = ProfileTagsViewModel(app(nexus).reader, pubky, postId = "0035Q4D3H1SF0")
        panel.onAppear()
        advanceUntilIdle()
        assertFalse(panel.state.value.reachedEnd)
        panel.loadMore()
        advanceUntilIdle()
        val address = "https://nexus.pubky.app/v1/post/$pubky/0035Q4D3H1SF0/tags"
        assertEquals(
            listOf(0, 20).map { "$address?skip_tags=$it&limit_tags=20&viewer_id=${Fixtures.VIEWER}" },
            nexus.requests.map { it.url }.filter { "/tags" in it },
        )
        assertEquals(22, panel.state.value.tags.size)
        assertTrue(panel.state.value.reachedEnd)
    }

    // People

    @Test
    fun aListOfPeopleIsCachedAndAsksWithIosQuery() = test {
        val nexus = FakeProfileNexus { people(0..2) }
        val holder = UserListViewModel(app(nexus).reader, UserStreamSource.FRIENDS, pubky)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(
            "https://nexus.pubky.app/v1/stream/users?source=friends&user_id=$pubky&viewer_id=${Fixtures.VIEWER}&limit=10",
            nexus.requests.single().url,
        )
        assertEquals(3, holder.state.value.users.size)
        assertTrue("less than a page", holder.state.value.reachedEnd)
        assertNull(holder.loadMore())

        val again = UserListViewModel(app(nexus).reader, UserStreamSource.FRIENDS, pubky)
        again.onAppear()
        advanceUntilIdle()
        assertEquals(holder.state.value.users, again.state.value.users)
        assertTrue(again.state.value.reachedEnd)
        assertEquals("a fresh list asks nothing", 1, nexus.requests.size)
    }

    @Test
    fun anEmptyListIsLoadedAndAFailureWithNothingCachedFails() = test {
        val nexus = FakeProfileNexus { null }
        val holder = UserListViewModel(app(nexus).reader, UserStreamSource.FOLLOWERS, pubky)
        holder.onAppear()
        advanceUntilIdle()
        val phase = holder.state.value.phase
        assertTrue("$phase", phase is LoadPhase.Failed && phase.error is NexusException.Network)

        nexus.answer = { people(emptyList()) }
        holder.refresh()
        advanceUntilIdle()
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        assertTrue(holder.state.value.users.isEmpty())
    }

    @Test
    fun peoplePageByWhatNexusReturnedAndAFailedPageIsAskedAgain() = test {
        val pages = mapOf(
            // Nine to show and one broken; then ten of which one is repeated; then a short page.
            null to people(0..8, listOf("""{"details":{}}""")),
            "10" to people(8..17),
            "20" to people(18..19),
        )
        var failing = false
        val nexus = FakeProfileNexus { if (failing) null else pages[it.queryValue("skip")] }
        val holder = UserListViewModel(app(nexus).reader, UserStreamSource.FOLLOWERS, pubky)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(9, holder.state.value.users.size)
        assertFalse(holder.state.value.reachedEnd)

        failing = true
        holder.loadMore()
        advanceUntilIdle()
        assertTrue(holder.state.value.pagingError is NexusException.Network)
        assertFalse(holder.state.value.reachedEnd)

        failing = false
        holder.loadMore()
        advanceUntilIdle()
        assertNull(holder.state.value.pagingError)
        assertEquals(18, holder.state.value.users.size)
        assertFalse(holder.state.value.reachedEnd)
        holder.loadMore()
        advanceUntilIdle()
        assertEquals((0..19).map { "person$it" }, holder.state.value.users.map { it.details.id })
        assertTrue(holder.state.value.reachedEnd)
        assertEquals(listOf(null, "10", "10", "20"), nexus.values("skip"))
    }

    @Test
    fun peopleAndTagsGoPastRepeatsAndEndAfterThreePagesOfThemInARow() = test {
        // By offset: the first page, two pages that repeat it, one with something new, then repeats for good.
        fun <T> paged(first: T, new: T): (NexusHttpRequest) -> T =
            { if ((it.queryValue("skip") ?: it.queryValue("skip_tags"))?.toInt() in setOf(30, 60)) new else first }
        val nexus = FakeProfileNexus(paged(people(0..9), people(10..19)))
        val list = UserListViewModel(app(nexus).reader, UserStreamSource.FOLLOWERS, pubky).also { it.onAppear() }
        advanceUntilIdle()
        for (page in 1..6) {
            assertFalse("before page $page", list.state.value.reachedEnd)
            list.loadMore()
            advanceUntilIdle()
            assertEquals("the screen sees each page", 10 + page * 10, list.state.value.consumed)
        }
        // Skip 60 repeats what skip 30 brought.
        assertEquals((0..19).map { "person$it" }, list.state.value.users.map { it.details.id })
        assertTrue(list.state.value.reachedEnd)
        assertNull(list.loadMore())

        nexus.answer = paged(tags(0..19), tags(20..39))
        val tagged = ProfileTagsViewModel(app(nexus).reader, pubky).also { it.onAppear() }
        advanceUntilIdle()
        for (page in 1..5) {
            assertFalse("before page $page", tagged.state.value.reachedEnd)
            tagged.loadMore()
            advanceUntilIdle()
            assertEquals(20 + page * 20, tagged.state.value.consumed)
        }
        assertEquals((0..39).map { "t$it" }, tagged.state.value.tags.map { it.label })
    }

    @Test
    fun aPageAskedForBeforeARefreshIsDropped() = test {
        val nexus = FakeProfileNexus { if (it.queryValue("skip") == null) people(0..9) else people(10..19) }
        val holder = UserListViewModel(app(nexus).reader, UserStreamSource.FOLLOWERS, pubky)
        holder.onAppear()
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        nexus.gate = gate
        holder.loadMore()
        advanceUntilIdle()
        nexus.gate = null
        nexus.answer = { if (it.queryValue("skip") == null) people(30..39) else people(10..19) }
        holder.refresh()
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals((30..39).map { "person$it" }, holder.state.value.users.map { it.details.id })
        assertFalse(holder.state.value.isLoadingMore)
    }

    // Tags

    @Test
    fun tagsPageByOffsetToAShortPageAndAFailedFirstPageIsNotTheEnd() = test {
        var failing = true
        val nexus = FakeProfileNexus {
            when {
                failing -> null
                // A full page with a broken entry; then one label that moved down a page and one new.
                it.queryValue("skip_tags") == "0" -> tags(0..18, listOf("{}"))
                else -> tags(18..19)
            }
        }
        val holder = ProfileTagsViewModel(app(nexus).reader, pubky)
        holder.onAppear()
        advanceUntilIdle()
        assertFalse(holder.state.value.hasLoaded)
        assertTrue(holder.state.value.pagingError is NexusException.Network)
        assertFalse(holder.state.value.reachedEnd)

        failing = false
        holder.loadMore()
        advanceUntilIdle()
        assertTrue(holder.state.value.hasLoaded)
        assertFalse(holder.state.value.reachedEnd)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals("appearing again asks nothing", 2, nexus.requests.size)

        holder.loadMore()
        advanceUntilIdle()
        assertEquals((0..19).map { "t$it" }, holder.state.value.tags.map { it.label })
        assertTrue(holder.state.value.reachedEnd)
        assertNull(holder.loadMore())
        assertEquals(listOf("0", "0", "20"), nexus.values("skip_tags"))
        assertEquals(setOf("20"), nexus.values("limit_tags").toSet())
        assertEquals("/v1/user/$pubky/tags", nexus.requests.first().path)
    }

    @Test
    fun taggersAreLookedUpOnceUnlessTheLookupFailed() = test {
        val nexus = FakeProfileNexus { null }
        val holder = ProfileTagsViewModel(app(nexus).reader, pubky)
        holder.loadTaggers(listOf(pubky))
        advanceUntilIdle()
        assertTrue(holder.state.value.taggers.isEmpty())

        nexus.answer = { request ->
            ok(request.bodyStrings("user_ids").filter { it == pubky }.joinToString(",", "[", "]") { Fixtures.userJson(it, "Tagger") })
        }
        holder.loadTaggers(listOf(pubky, Fixtures.AUTHOR_B))
        advanceUntilIdle()
        assertEquals(mapOf(pubky to "Tagger"), holder.state.value.taggers.mapValues { it.value.name })
        holder.loadTaggers(listOf(pubky, Fixtures.AUTHOR_B))
        advanceUntilIdle()
        assertEquals("one Nexus does not know is not asked for again", 2, nexus.requests.size)
    }
}
