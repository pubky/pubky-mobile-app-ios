package app.pubky.search

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import app.pubky.home.LoadPhase
import app.pubky.home.ScrollAnchor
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
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.jsonString
import app.pubky.nexus.notFound
import app.pubky.nexus.ok
import app.pubky.nexus.path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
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
import java.io.IOException
import java.net.URLDecoder
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Search's state holder against a fake Nexus and the real repository: iOS's `HotAndSearchModelTests` and `SearchModelTests`, and what Android adds. */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun test(body: suspend TestScope.() -> Unit) = runTest(timeout = 10.seconds) { body() }

    /**
     * Finds a tag, a person and posts that say what asked for them. A request [holding] matches waits until it is released; it then answers
     * whatever became of who asked, as a server does.
     */
    private class FakeSearchNexus : NexusTransport {
        val requests = mutableListOf<NexusHttpRequest>()
        var fails: (NexusHttpRequest) -> Boolean = { false }
        var isEmpty = false
        var round = ""
        var holding: (NexusHttpRequest) -> Boolean = { false }
        private val held = mutableListOf<Pair<NexusHttpRequest, CompletableDeferred<Unit>>>()
        val heldCount: Int get() = held.count { !it.second.isCompleted }

        fun release(matching: (NexusHttpRequest) -> Boolean = { true }) = held.filter { matching(it.first) }.forEach { it.second.complete(Unit) }

        override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
            requests += request
            val failed = fails(request)
            val answered = round
            if (holding(request)) {
                val gate = CompletableDeferred<Unit>().also { held += request to it }
                withContext(NonCancellable) { gate.await() }
            }
            if (failed) throw IOException("no route to host")
            val tags = request.queryValue("tags")
            return when {
                request.path == "/v1/stream/users/by_ids" ->
                    ok(request.bodyStrings("user_ids").joinToString(",", "[", "]") { Fixtures.userJson(it, "Name of ${it.take(4)}") })
                request.path == "/v1/stream/posts/by_ids" ->
                    ok(request.bodyStrings("post_ids").joinToString(",", "[", "]") { Fixtures.postJson(it.substringBefore(':'), it.substringAfter(':'), 1) })
                request.path == "/v1/tags/hot" -> ok("""[{"label":"hot","taggers_id":[],"tagged_count":1,"taggers_count":1}]""")
                isEmpty -> ok("[]")
                BY_PREFIX in request.path -> ok("[${jsonString("${request.typed}-tag$answered")}]")
                BY_NAME in request.path -> ok("[${jsonString(Fixtures.AUTHOR_B)}]")
                request.path == BY_CONTENT -> ok("""[{"post_key":"${Fixtures.AUTHOR_A}:${request.typed}$answered","score":1.5}]""")
                request.path == BY_TAGS -> ok("""[{"user_id":"${Fixtures.AUTHOR_C}","score":1.5}]""")
                request.path == POSTS && request.queryValue("kind") == "collection" -> ok("[${Fixtures.postJson(Fixtures.AUTHOR_A, "$tags-collection", 1)}]")
                request.path == POSTS -> ok(page(checkNotNull(tags), request.queryValue("start")?.toLong()))
                else -> notFound
            }
        }

        /** Twelve posts, ten to a page. */
        private fun page(tags: String, start: Long?): String =
            (12L downTo 1L).filter { start == null || it <= start }.take(10).joinToString(",", "[", "]") { Fixtures.postJson(Fixtures.AUTHOR_A, "$tags-$it", it) }

        fun urls(path: String): List<String> = requests.filter { it.path.startsWith(path) }.map { it.url.removePrefix("https://nexus.pubky.app") }

        val searched: List<String> get() = requests.filter { it.path == BY_CONTENT }.map { it.typed }
    }

    private fun TestScope.reader(nexus: NexusTransport): NexusReader {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache = NexusCache(folder.newFolder(), ioDispatcher = dispatcher)
        return NexusReader(Fixtures.VIEWER, NexusRepository(NexusClient(nexus, dispatcher), NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache))
    }

    private fun TestScope.search(
        nexus: NexusTransport,
        recent: RecentSearches = RecentSearches(),
        saved: SavedStateHandle = SavedStateHandle(),
        initialTag: String? = null,
    ) = SearchViewModel(reader(nexus), saved, recent, initialTag)

    private fun SearchViewModel.type(text: String) = type(TextFieldValue(text, TextRange(text.length)))

    private val SearchViewModel.found get() = state.value.results?.run { Triple(tags, people.map { it.id }, posts.map { it.details.id }) }
    private val SearchViewModel.tagPostIds get() = state.value.tagPosts?.state?.value?.posts.orEmpty().map { it.details.id }
    private fun found(text: String, round: String = "") = Triple(listOf("$text-tag$round"), listOf(Fixtures.AUTHOR_B), listOf("$text$round"))

    @Test
    fun aSearchGroupsTagsPeopleAndPostsAndIsRemembered() = test {
        val nexus = FakeSearchNexus()
        val holder = search(nexus)
        holder.onAppear()
        holder.type("Bit")
        holder.submit()
        advanceUntilIdle()
        assertEquals("tag prefixes are matched in lower case", Triple(listOf("bit-tag"), listOf(Fixtures.AUTHOR_B), listOf("Bit")), holder.found)
        assertEquals(listOf("Bit"), holder.recent.value)
        assertEquals(listOf("/v1/tags/hot?limit=3"), nexus.urls("/v1/tags/hot"))
        assertEquals(listOf("/v1/search/tags/by_prefix/bit?limit=10"), nexus.urls("/v1/search/tags"))
        assertEquals(listOf("/v1/search/users/by_name/Bit?limit=10"), nexus.urls("/v1/search/users"))
        assertEquals(listOf("/v1/search/posts/by_content?q=Bit&limit=10"), nexus.urls("/v1/search/posts"))

        for (text in listOf("keys", "bit")) {
            holder.type(text)
            holder.submit()
            advanceUntilIdle()
        }
        assertEquals("the same one in another case is replaced, and the newest is first", listOf("bit", "keys"), holder.recent.value)
        holder.type("")
        assertNull(holder.state.value.results)
        assertTrue(holder.isEmpty)
        assertEquals(listOf("hot"), holder.state.value.hotTags)
        assertFalse("$holder ${holder.state.value} ${holder.state.value.results}", "bit" in holder.state.value.toString())
    }

    @Test
    fun tagsAreCollectedAsChipsAndShowPeopleCollectionsAndPostsWithAllOfThem() = test {
        val nexus = FakeSearchNexus()
        val holder = search(nexus)
        holder.type("#Bitcoin")
        holder.submit()
        advanceUntilIdle()
        assertEquals("in lower case without the hash", listOf("bitcoin"), holder.state.value.tags)
        assertEquals("the field is empty again", "", holder.field.text)
        assertEquals(listOf(Fixtures.AUTHOR_C), holder.state.value.tagPeople.map { it.id })
        assertEquals(listOf("bitcoin-collection"), holder.state.value.tagCollections.map { it.details.id })
        assertEquals((12 downTo 3).map { "bitcoin-$it" }, holder.tagPostIds)
        assertEquals(listOf("#bitcoin"), holder.recent.value)
        assertTrue("no text was searched for", nexus.searched.isEmpty())

        nexus.requests.clear()
        holder.type("keys")
        holder.submit()
        advanceUntilIdle()
        assertEquals("with a tag chosen, the search key adds another", listOf("bitcoin", "keys"), holder.state.value.tags)
        assertEquals(listOf("/v1/search/users/by_tags?tags=bitcoin,keys&limit=10"), nexus.urls("/v1/search/users"))
        val stream = "/v1/stream/posts?source=all&viewer_id=${Fixtures.VIEWER}&sorting=timeline"
        assertEquals(setOf("$stream&tags=bitcoin,keys&limit=10", "$stream&kind=collection&tags=bitcoin,keys&limit=10"), nexus.urls(POSTS).toSet())

        nexus.requests.clear()
        holder.addTag("Bitcoin")
        advanceUntilIdle()
        assertEquals(listOf("bitcoin", "keys"), holder.state.value.tags)
        assertTrue("one that is chosen already asks for nothing", nexus.requests.isEmpty())
        holder.removeTag("bitcoin")
        advanceUntilIdle()
        assertEquals(listOf("keys") to "keys-12", holder.state.value.tags to holder.tagPostIds.first())
        holder.removeTag("keys")
        assertTrue(!holder.state.value.isTagMode && holder.state.value.tagPosts == null && holder.isEmpty)
    }

    @Test
    fun thePostsWithATagPageToTheEnd() = test {
        val nexus = FakeSearchNexus()
        val holder = search(nexus)
        holder.addTag("keys")
        advanceUntilIdle()
        val posts = checkNotNull(holder.state.value.tagPosts)
        repeat(3) {
            posts.loadMore()
            advanceUntilIdle()
        }
        assertEquals((12 downTo 1).map { "keys-$it" }, holder.tagPostIds)
        assertTrue("every page has the tag", nexus.urls(POSTS).all { "tags=keys" in it })
        val asked = nexus.requests.size
        posts.loadMore()
        advanceUntilIdle()
        assertEquals("nothing follows the end", asked, nexus.requests.size)
    }

    @Test
    fun nextToAChipTypingSuggestsTagsThatAreNotChosenYet() = test {
        val nexus = FakeSearchNexus()
        val holder = search(nexus)
        holder.addTag("web-tag")
        advanceUntilIdle()
        nexus.requests.clear()
        holder.type("#Dev")
        advanceUntilIdle()
        assertEquals(listOf("dev-tag"), holder.state.value.suggestions)
        holder.type("web")
        advanceUntilIdle()
        assertEquals(emptyList<String>(), holder.state.value.suggestions)
        assertTrue("only tags are looked up", nexus.requests.all { BY_PREFIX in it.path })
        holder.clear()
        assertTrue(holder.isEmpty && holder.state.value.tagPosts == null)
    }

    @Test
    fun recallingASearchSearchesOnceAndTheFieldsReportOfItChangesNothing() = test {
        val nexus = FakeSearchNexus()
        nexus.holding = { it.path == BY_CONTENT }
        val holder = search(nexus)
        holder.recall("bit")
        advanceUntilIdle()
        assertTrue(holder.state.value.isSearching)
        holder.type("bit")
        // A cursor that moves, and a space at the end, are no new search either.
        holder.type(TextFieldValue("bit", TextRange(1)))
        holder.type("bit ")
        assertTrue("neither ended nor started again", holder.state.value.isSearching)
        nexus.release()
        advanceUntilIdle()
        assertEquals(found("bit"), holder.found)
        assertEquals(listOf("bit"), nexus.searched)
        holder.recall("#Keys")
        assertEquals(listOf("keys"), holder.state.value.tags)
    }

    @Test
    fun typingSearchesOnceAfterAPauseAndIsNotRemembered() = test {
        val nexus = FakeSearchNexus()
        val holder = search(nexus)
        for (text in listOf("b", "bi", "bit")) {
            holder.type(text)
            advanceTimeBy(SearchViewModel.DEBOUNCE - 1.milliseconds)
            runCurrent()
        }
        assertTrue("nothing is searched for while typing", nexus.requests.isEmpty())
        advanceTimeBy(1.milliseconds)
        advanceUntilIdle()
        assertEquals(listOf("bit"), nexus.searched)
        // Typing on and deleting back searches again: the letter in between superseded it.
        holder.type("bitc")
        holder.type("bit")
        advanceUntilIdle()
        assertEquals(listOf("bit", "bit"), nexus.searched)
        assertEquals(emptyList<String>(), holder.recent.value)
        holder.onPersonOpened()
        advanceUntilIdle()
        assertEquals("until someone found is opened", listOf("bit"), holder.recent.value)
    }

    @Test
    fun resultsForATextThatChangedDoNotOverwriteTheNewOnes() = test {
        val nexus = FakeSearchNexus()
        nexus.holding = { true }
        val holder = search(nexus)
        holder.type("slow")
        advanceUntilIdle()
        assertEquals("tags, people and posts are out", 3, nexus.heldCount)
        nexus.holding = { false }
        holder.type("new")
        advanceUntilIdle()
        assertEquals("the newest does not wait for the older", found("new"), holder.found)
        nexus.release()
        advanceUntilIdle()
        assertEquals(found("new"), holder.found)
        assertFalse(holder.state.value.isSearching)
    }

    /** The same text twice: the answers come in another order than the requests went out, and say which they are. */
    @Test
    fun ofSeveralSearchesForOneTextTheNewestAnswerStays() = test {
        val nexus = FakeSearchNexus()
        nexus.holding = { true }
        val holder = search(nexus)
        nexus.round = "-older"
        holder.type("bit")
        advanceUntilIdle()
        val older = nexus.requests.toSet()
        nexus.round = "-newer"
        holder.submit()
        advanceUntilIdle()
        assertEquals(6, nexus.heldCount)
        nexus.holding = { false }
        nexus.release { request -> older.none { it === request } }
        advanceUntilIdle()
        assertEquals(found("bit", "-newer"), holder.found)
        nexus.release()
        advanceUntilIdle()
        assertEquals(found("bit", "-newer"), holder.found)
    }

    @Test
    fun aSearchThatWasReplacedOrClearedIsNoFailureAndBringsNothingBack() = test {
        val nexus = FakeSearchNexus()
        nexus.fails = { true }
        nexus.holding = { true }
        val holder = search(nexus)
        holder.type("bit")
        advanceUntilIdle()
        nexus.fails = { false }
        nexus.holding = { false }
        holder.submit()
        advanceUntilIdle()
        nexus.release()
        advanceUntilIdle()
        assertEquals(null to found("bit"), holder.state.value.error to holder.found)

        nexus.holding = { true }
        holder.type("other")
        advanceUntilIdle()
        holder.clear()
        nexus.release()
        advanceUntilIdle()
        assertTrue(holder.isEmpty)
        assertNull(holder.state.value.results)
        assertFalse(holder.state.value.isSearching)
    }

    @Test
    fun resultsForTagsThatChangedDoNotOverwriteTheNewOnes() = test {
        val nexus = FakeSearchNexus()
        nexus.holding = { it.queryValue("tags") == "slow" }
        val holder = search(nexus)
        holder.addTag("slow")
        advanceUntilIdle()
        assertEquals("people, collections and posts are out", 3, nexus.heldCount)
        holder.addTag("new")
        advanceUntilIdle()
        fun assertNewest() {
            assertEquals(listOf("slow,new-collection"), holder.state.value.tagCollections.map { it.details.id })
            assertEquals("slow,new-12", holder.tagPostIds.first())
            assertEquals(LoadPhase.Loaded, holder.state.value.tagPhase)
        }
        assertNewest()
        nexus.release()
        advanceUntilIdle()
        assertNewest()

        holder.removeTag("slow")
        nexus.fails = { true }
        advanceUntilIdle()
        holder.clear()
        advanceUntilIdle()
        assertEquals(LoadPhase.Idle, holder.state.value.tagPhase)
    }

    @Test
    fun onlyASearchThatFailedWholeIsAFailureAndItCanBeTriedAgain() = test {
        val nexus = FakeSearchNexus()
        nexus.fails = { BY_PREFIX in it.path || BY_NAME in it.path }
        val holder = search(nexus)
        holder.type("bit")
        holder.submit()
        advanceUntilIdle()
        assertNull(holder.state.value.error)
        assertEquals(Triple(emptyList<String>(), emptyList<String>(), listOf("bit")), holder.found)

        nexus.fails = { true }
        holder.retry()
        advanceUntilIdle()
        assertTrue("${holder.state.value.error}", holder.state.value.error is NexusException.Network)
        assertFalse(holder.state.value.isSearching)
        nexus.fails = { false }
        holder.retry()
        advanceUntilIdle()
        assertEquals(null to found("bit"), holder.state.value.error to holder.found)

        nexus.isEmpty = true
        holder.type("nothing")
        advanceUntilIdle()
        assertEquals(Triple(emptyList<String>(), emptyList<String>(), emptyList<String>()), holder.found)
        assertNull("nothing found is no failure", holder.state.value.error)
    }

    @Test
    fun withTagsThePartThatFailedIsEmptyAndThePostsCanBeTriedAgain() = test {
        val nexus = FakeSearchNexus()
        nexus.fails = { true }
        val holder = search(nexus)
        holder.addTag("bit")
        advanceUntilIdle()
        assertEquals(LoadPhase.Loaded, holder.state.value.tagPhase)
        assertTrue(holder.state.value.tagPeople.isEmpty() && holder.state.value.tagCollections.isEmpty())
        val posts = checkNotNull(holder.state.value.tagPosts)
        assertTrue(posts.state.value.phase is LoadPhase.Failed)
        nexus.fails = { false }
        posts.retry()
        advanceUntilIdle()
        assertEquals("bit-12", holder.tagPostIds.first())
    }

    /** Nothing typed, or only what says that a tag follows. */
    @Test
    fun anEmptySearchAsksForNothing() = test {
        val nexus = FakeSearchNexus()
        val holder = search(nexus)
        holder.type("   ")
        holder.submit()
        holder.retry()
        holder.addTag("#")
        advanceUntilIdle()
        assertTrue("${nexus.requests.map { it.path }}", nexus.requests.isEmpty())
        holder.type("#")
        advanceUntilIdle()
        assertEquals("the text itself is searched for, as on iOS", listOf(BY_CONTENT), nexus.requests.map { it.path }.filter { "/search/" in it })
        assertEquals(emptyList<String>(), holder.recent.value)
    }

    @Test
    fun theLoginsEndDropsWhatIsStillOutAndAsksForNothingMore() = test {
        for (failing in listOf(false, true)) {
            for (isTag in listOf(false, true)) {
                val nexus = FakeSearchNexus()
                nexus.fails = { failing }
                nexus.holding = { true }
                val reader = reader(nexus)
                val holder = SearchViewModel(reader, SavedStateHandle(), RecentSearches())
                holder.onAppear()
                if (isTag) holder.addTag("bit") else holder.type("bit")
                advanceUntilIdle()
                assertEquals("with the hot tags", 4, nexus.heldCount)
                reader.close()
                reader.repository.activate(Fixtures.AUTHOR_B)
                nexus.holding = { false }
                nexus.release()
                advanceUntilIdle()
                val state = holder.state.value
                assertTrue("$failing $isTag", state.results == null && state.error == null && state.hotTags.isEmpty() && !state.isSearching)
                assertTrue("$failing $isTag", state.tagPhase == LoadPhase.Idle && state.tagPeople.isEmpty() && holder.tagPostIds.isEmpty())
                nexus.requests.clear()
                holder.type("other")
                holder.submit()
                advanceUntilIdle()
                assertTrue("nor is anything asked for", nexus.requests.isEmpty())
            }
        }
    }

    @Test
    fun savedStateHasTheTextTheTagsAndTheRowAndOnlyForTheirViewer() = test {
        val saved = SavedStateHandle()
        val holder = search(FakeSearchNexus(), saved = saved)
        holder.addTag("Bit")
        holder.type("ke")
        advanceUntilIdle()
        holder.onScrolled(ScrollAnchor("post:x", 7))
        fun copy() = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        assertFalse("nothing that was found", saved.keys().any { "-12" in saved.get<Any?>(it).toString() })

        val nexus = FakeSearchNexus()
        val restored = search(nexus, saved = copy())
        assertEquals("ke" to listOf("bit"), restored.field.text to restored.state.value.tags)
        assertEquals(ScrollAnchor("post:x", 7), restored.restoredAnchor)
        restored.onAppear()
        restored.onAppear()
        advanceUntilIdle()
        assertEquals("bit-12" to listOf("ke-tag"), restored.tagPostIds.first() to restored.state.value.suggestions)
        assertEquals("asked for once", 1, nexus.urls(BY_TAGS).size)

        val other = copy().also { it["search.viewer"] = Fixtures.AUTHOR_A }
        assertTrue(search(nexus, saved = other).isEmpty)

        val text = SavedStateHandle()
        search(nexus, saved = text).type("bit")
        val again = search(nexus, saved = SavedStateHandle(text.keys().associateWith { text.get<Any?>(it) }))
        again.onAppear()
        advanceUntilIdle()
        assertEquals(found("bit"), again.found)
    }

    @Test
    fun aTagFromAnotherScreenIsSearchedForAndNotRememberedAndAClearedOneStaysCleared() = test {
        val saved = SavedStateHandle()
        val holder = search(FakeSearchNexus(), saved = saved, initialTag = "Bit")
        assertEquals("before anything is drawn", listOf("bit"), holder.state.value.tags)
        holder.onAppear()
        advanceUntilIdle()
        assertEquals("bit-12", holder.tagPostIds.first())
        assertEquals(emptyList<String>(), holder.recent.value)
        holder.clear()
        val restored = search(FakeSearchNexus(), saved = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }), initialTag = "Bit")
        assertTrue(restored.isEmpty)
    }

    @Test
    fun leavingTheScreenForGoodEndsTheRequestsForItsPostsToo() = test {
        val nexus = FakeSearchNexus()
        nexus.holding = { true }
        val store = ViewModelStore()
        val holder = search(nexus)
        store.put("search", holder)
        holder.addTag("bit")
        advanceUntilIdle()
        store.clear()
        nexus.release()
        advanceUntilIdle()
        assertTrue(holder.tagPostIds.isEmpty() && holder.state.value.tagPeople.isEmpty())
    }

    @Test
    fun hotTagsComeFromTheCacheWhileItIsFreshAndAreAskedForAgainAfterAFailure() = test {
        val nexus = FakeSearchNexus()
        nexus.fails = { true }
        val reader = reader(nexus)
        val holder = SearchViewModel(reader, SavedStateHandle(), RecentSearches())
        holder.onAppear()
        advanceUntilIdle()
        assertTrue(holder.state.value.run { hotTags.isEmpty() && error == null })
        nexus.fails = { false }
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(listOf("hot"), holder.state.value.hotTags)
        nexus.requests.clear()
        val next = SearchViewModel(reader, SavedStateHandle(), RecentSearches())
        next.onAppear()
        advanceUntilIdle()
        assertEquals(listOf("hot"), next.state.value.hotTags)
        assertTrue(nexus.requests.isEmpty())
    }

    @Test
    fun aLabelIsSearchedForAsItIsStored() {
        assertEquals("only ASCII letters change", "bitcoin É", searchLabel("  BitCoin É "))
        assertEquals(10, NexusPolicy.SEARCH_RESULTS_PER_SECTION)
    }

    private companion object {
        const val BY_PREFIX = "/v1/search/tags/by_prefix/"
        const val BY_NAME = "/v1/search/users/by_name/"
        const val BY_TAGS = "/v1/search/users/by_tags"
        const val BY_CONTENT = "/v1/search/posts/by_content"
        const val POSTS = "/v1/stream/posts"

        /** What a search is for. */
        val NexusHttpRequest.typed: String get() = queryValue("q") ?: URLDecoder.decode(path.substringAfterLast('/'), "UTF-8")
    }
}
