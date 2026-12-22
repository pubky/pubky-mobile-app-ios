package app.pubky.post

import androidx.lifecycle.SavedStateHandle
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
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePage
import app.pubky.nexus.TimelinePost
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.notFound
import app.pubky.nexus.ok
import app.pubky.nexus.path
import app.pubky.posttext.PostLink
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
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A post's state holder against a fake thread, the real repository and a real cache in a temporary directory, all on one
 * test dispatcher, as `HomeTimelineViewModelTest` does for Home.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PostDetailViewModelTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @get:Rule
    val folder = TemporaryFolder()

    private var now = 1_800_000_000_000L
    private lateinit var directory: File

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        directory = folder.newFolder("nexus-cache")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(timeout = 10.seconds) { body() }

    /**
     * Nexus with one post, [POST], its [parent] and its replies: answers what is in these fields, 404 for a null post and a
     * dropped connection for a path in [failing].
     */
    private class FakeThread(
        var post: String? = post(POST, "the post"),
        var parent: String? = null,
        var firstReplies: String = replies("R", 1_000, 3),
        var laterReplies: (NexusHttpRequest) -> String = { "[]" },
    ) : NexusTransport {
        val requests = mutableListOf<NexusHttpRequest>()
        val failing = mutableSetOf<Kind>()
        private val holding = mutableSetOf<Kind>()
        private val held = mutableListOf<CompletableDeferred<Unit>>()

        fun hold(vararg kinds: Kind) {
            holding += kinds
        }

        fun releaseHeld() {
            holding.clear()
            held.forEach { it.complete(Unit) }
        }

        fun count(kind: Kind) = requests.count { kindOf(it) == kind }

        override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
            requests += request
            val kind = kindOf(request)
            // Decided when the request is made, not when a held one is let go.
            val fails = kind in failing
            val body = when (kind) {
                Kind.POST -> post
                Kind.PARENT -> parent
                Kind.REPLIES -> firstReplies
                Kind.LATER -> laterReplies(request)
                Kind.USERS -> request.bodyStrings("user_ids").joinToString(",", "[", "]") { Fixtures.userJson(it, "Author") }
            }
            if (kind in holding) CompletableDeferred<Unit>().also { held += it }.await()
            if (fails) throw IOException("no route to host")
            return if (body == null) notFound else ok(body)
        }

        private fun kindOf(request: NexusHttpRequest): Kind = when {
            request.path == "/v1/stream/posts" -> if (request.queryValue("end") == null) Kind.REPLIES else Kind.LATER
            request.path == "/v1/stream/users/by_ids" -> Kind.USERS
            request.path.endsWith("/$POST") -> Kind.POST
            else -> Kind.PARENT
        }
    }

    private enum class Kind { POST, PARENT, REPLIES, LATER, USERS }

    private fun TestScope.cache() = NexusCache(directory, now = { now }, ioDispatcher = StandardTestDispatcher(testScheduler))

    private fun TestScope.holder(
        nexus: FakeThread,
        cache: NexusCache = cache(),
        viewer: String = Fixtures.VIEWER,
        saved: SavedStateHandle = SavedStateHandle(),
        seed: TimelinePost? = null,
    ): PostDetailViewModel {
        val client = NexusClient(nexus, StandardTestDispatcher(testScheduler))
        val repository = NexusRepository(client, NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache)
        return PostDetailViewModel(NexusReader(viewer, repository), PostLink.Post(AUTHOR, POST), saved, seed)
    }

    /** The holder after its first load has settled. */
    private fun TestScope.opened(nexus: FakeThread, cache: NexusCache = cache()): PostDetailViewModel =
        holder(nexus, cache).also {
            it.onAppear()
            advanceUntilIdle()
        }

    private val PostDetailViewModel.now get() = state.value
    private val PostDetailViewModel.content get() = now.post?.details?.content
    private val PostDetailViewModel.replyIds get() = now.replies.map { it.details.id }
    private val PostDetailViewModel.parentContent get() = (now.parent as ParentState.Shown).post.post.details.content

    // Cache first

    @Test
    fun aFreshThreadIsShownWithoutARequest() = test {
        val reply = { FakeThread(post = post(POST, "the post", replied = PARENT), parent = post(PARENT, "the parent")) }
        opened(reply())
        now += 4.minutes.inWholeMilliseconds
        val relaunched = reply()
        val holder = opened(relaunched)

        assertEquals("the post", holder.content)
        assertEquals("the parent", holder.parentContent)
        assertEquals(listOf("R0", "R1", "R2"), holder.replyIds)
        assertTrue(relaunched.requests.isEmpty())
    }

    @Test
    fun aStaleThreadIsShownWholeWhileItRefreshes() = test {
        opened(FakeThread(post = post(POST, "old", replied = PARENT), parent = post(PARENT, "old parent")))
        now += 6.minutes.inWholeMilliseconds
        val nexus = FakeThread(
            post = post(POST, "new", replied = PARENT),
            parent = post(PARENT, "new parent"),
            firstReplies = replies("R", 1_000, 4),
        )
        nexus.hold(Kind.POST, Kind.PARENT, Kind.REPLIES)
        val holder = opened(nexus)
        assertEquals(listOf("old", "old parent", "3"), listOf(holder.content, holder.parentContent, "${holder.replyIds.size}"))

        nexus.releaseHeld()
        advanceUntilIdle()
        assertEquals(listOf("new", "new parent", "4"), listOf(holder.content, holder.parentContent, "${holder.replyIds.size}"))
    }

    @Test
    fun aSeedIsShownAtOnceAndKeptWhenThePostCannotBeRead() = test {
        val seed = checkNotNull(opened(FakeThread()).now.post)
        cache().removeAll()
        val nexus = FakeThread().apply { failing += Kind.POST }
        val holder = holder(nexus, seed = seed)
        assertEquals(LoadPhase.Loaded, holder.now.postPhase)
        holder.onAppear()
        advanceUntilIdle()

        assertEquals(1, nexus.count(Kind.POST))
        assertEquals("the post", holder.content)
        assertEquals(LoadPhase.Loaded, holder.now.postPhase)
        assertNull("another post is no seed", holder(nexus, seed = seed.copy(post = seed.post.copy(details = seed.details.copy(id = "OTHER")))).now.post)
    }

    @Test
    fun comingBackAsksForNothing() = test {
        val nexus = FakeThread()
        val holder = opened(nexus)
        val asked = nexus.requests.size
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(asked, nexus.requests.size)
    }

    // Failures

    @Test
    fun aFailedFirstLoadSaysWhyAndARefreshBringsTheThread() = test {
        val nexus = FakeThread(post = post(POST, "the post", replied = PARENT), parent = post(PARENT, "the parent"))
        nexus.failing += listOf(Kind.POST, Kind.REPLIES)
        val holder = opened(nexus)
        assertTrue((holder.now.postPhase as LoadPhase.Failed).error is NexusException.Network)
        assertTrue((holder.now.repliesPhase as LoadPhase.Failed).error is NexusException.Network)

        nexus.failing.clear()
        holder.refresh()
        advanceUntilIdle()
        assertEquals("the post", holder.content)
        assertEquals("the parent", holder.parentContent)
        assertEquals(3, holder.replyIds.size)
    }

    @Test
    fun aRefreshThatFailsLeavesTheThreadAsItIs() = test {
        val nexus = FakeThread(post = post(POST, "the post", replied = PARENT), parent = post(PARENT, "the parent"))
        val holder = opened(nexus)
        val before = holder.now
        nexus.failing += listOf(Kind.POST, Kind.PARENT, Kind.REPLIES)
        holder.refresh()
        advanceUntilIdle()
        assertEquals(before, holder.now)
    }

    @Test
    fun aMissingPostIsNotFound() = test {
        val holder = opened(FakeThread(post = null, firstReplies = "[]"))
        assertTrue((holder.now.postPhase as LoadPhase.Failed).error is NexusException.NotFound)
        assertNull(holder.now.post)
    }

    @Test
    fun aDeletedPostKeepsItsThread() = test {
        val holder = opened(FakeThread(post = post(POST, "[DELETED]")))
        assertTrue(checkNotNull(holder.now.post).isTombstone)
        assertEquals(3, holder.replyIds.size)
    }

    // The parent

    @Test
    fun aDeletedAMissingAndAFailedParentAreToldApart() = test {
        val reply = post(POST, "the post", replied = PARENT)
        val deleted = opened(FakeThread(post = reply, parent = post(PARENT, "[DELETED]")))
        assertTrue((deleted.now.parent as ParentState.Shown).post.isTombstone)

        cache().removeAll()
        assertEquals(ParentState.Missing, opened(FakeThread(post = reply, parent = null)).now.parent)

        cache().removeAll()
        val failing = FakeThread(post = reply, parent = post(PARENT, "the parent")).apply { failing += Kind.PARENT }
        val holder = opened(failing)
        assertTrue((holder.now.parent as ParentState.Failed).error is NexusException.Network)
        failing.failing.clear()
        holder.refresh()
        advanceUntilIdle()
        assertEquals("the parent", holder.parentContent)
    }

    // Paging

    @Test
    fun laterRepliesFollowTheLastOneOnceEachUntilAShortPage() = test {
        val nexus = FakeThread(
            firstReplies = replies("R", 1_000, 50),
            // Starts with a repeat of the last reply.
            laterReplies = { replies("R", 1_000, 60, from = 49) },
        )
        val holder = opened(nexus)
        assertFalse(holder.now.reachedEnd)
        holder.loadMore()
        assertNull("one page at a time", holder.loadMore())
        advanceUntilIdle()

        assertEquals("1050", nexus.requests.last { it.queryValue("end") != null }.queryValue("end"))
        assertEquals((0 until 60).map { "R$it" }, holder.replyIds)
        assertTrue(holder.now.reachedEnd)
        assertNull("the end is final", holder.loadMore())
    }

    @Test
    fun aFailedPageIsNotTheEndAndCanBeAskedAgain() = test {
        val nexus = FakeThread(firstReplies = replies("R", 1_000, 50), laterReplies = { replies("S", 2_000, 1) })
        val holder = opened(nexus)
        nexus.failing += Kind.LATER
        holder.loadMore()
        advanceUntilIdle()
        assertTrue(holder.now.pagingError is NexusException.Network)
        assertFalse(holder.now.isLoadingMore || holder.now.reachedEnd)

        nexus.failing.clear()
        holder.loadMore()
        assertNull(holder.now.pagingError)
        advanceUntilIdle()
        assertEquals(51, holder.replyIds.size)
    }

    @Test
    fun aPageAskedForBeforeARefreshIsDroppedAndItsFailureShowsNothing() = test {
        for (fails in listOf(false, true)) {
            cache().removeAll()
            val nexus = FakeThread(firstReplies = replies("R", 1_000, 50), laterReplies = { replies("S", 2_000, 1) })
            val holder = opened(nexus)
            if (fails) nexus.failing += Kind.LATER
            nexus.hold(Kind.LATER)
            holder.loadMore()
            advanceUntilIdle()
            nexus.firstReplies = replies("T", 3_000, 50)
            holder.refresh()
            advanceUntilIdle()
            assertEquals("T0", holder.replyIds.first())
            assertFalse("the new replies can page", holder.now.isLoadingMore)

            nexus.releaseHeld()
            advanceUntilIdle()
            assertEquals((0 until 50).map { "T$it" }, holder.replyIds)
            assertNull(holder.now.pagingError)
        }
    }

    // Accounts and saved state

    @Test
    fun whatLandsAfterAnAccountSwitchIsNeitherShownNorStored() = test {
        val cache = cache()
        val nexus = FakeThread(firstReplies = replies("R", 1_000, 50), laterReplies = { replies("S", 2_000, 1) })
        val holder = opened(nexus, cache)
        nexus.post = post(POST, "late")
        nexus.firstReplies = replies("LATE", 5_000, 3)
        nexus.hold(Kind.POST, Kind.REPLIES, Kind.LATER)
        holder.refresh()
        holder.loadMore()
        advanceUntilIdle()

        cache.activate(Fixtures.AUTHOR_B)
        nexus.releaseHeld()
        advanceUntilIdle()

        assertEquals("the post", holder.content)
        assertEquals((0 until 50).map { "R$it" }, holder.replyIds)
        assertNull(holder.now.pagingError)
        val id = "$AUTHOR:$POST"
        assertNull(cache.read(NexusRepository.Key.post(id, Fixtures.VIEWER), TimelinePost.serializer()))
        assertNull(cache.read(NexusRepository.Key.replies(id, Fixtures.VIEWER), TimelinePage.serializer()))
        assertNull(cache.read(NexusRepository.Key.user(AUTHOR), NexusUserDetails.serializer()))
    }

    @Test
    fun aFirstLoadOvertakenByAnotherAccountShowsAndStoresNothing() = test {
        val cache = cache()
        val nexus = FakeThread()
        nexus.hold(Kind.POST, Kind.REPLIES)
        val holder = opened(nexus, cache)
        cache.activate(Fixtures.AUTHOR_B)
        nexus.releaseHeld()
        advanceUntilIdle()

        assertNull(holder.now.post)
        assertTrue(holder.now.replies.isEmpty())
        assertNull(cache.read(NexusRepository.Key.post("$AUTHOR:$POST", Fixtures.VIEWER), TimelinePost.serializer()))
    }

    @Test
    fun theSavedPositionBelongsToItsViewerAndIsKeptUntilItHasBeenUsed() = test {
        val saved = SavedStateHandle()
        val position = ScrollAnchor("$AUTHOR:R2", 7)
        holder(FakeThread(), saved = saved).onScrolled(position)

        val rebuilt = holder(FakeThread(), saved = saved)
        assertEquals(position, rebuilt.restoredAnchor)
        rebuilt.onScrolled(ScrollAnchor(ROW_POST, 0))
        assertEquals("the top shown before the return is not recorded", position, holder(FakeThread(), saved = saved).restoredAnchor)
        rebuilt.consumeRestoredAnchor()
        rebuilt.onScrolled(ScrollAnchor(ROW_POST, 0))
        assertEquals(ScrollAnchor(ROW_POST, 0), holder(FakeThread(), saved = saved).restoredAnchor)
        assertNull(holder(FakeThread(), viewer = Fixtures.AUTHOR_B, saved = saved).restoredAnchor)
    }

    private companion object {
        const val AUTHOR = Fixtures.AUTHOR_A
        const val POST = "POST"
        const val PARENT = "PARENT"

        fun post(id: String, content: String, replied: String? = null): String =
            Fixtures.postJson(AUTHOR, id, 500, content, replied = replied?.let { "pubky://$AUTHOR/pub/pubky.app/posts/$it" })

        /** Replies `<prefix>0…` up to [count], oldest first from [base], one millisecond apart, without those before [from]. */
        fun replies(prefix: String, base: Long, count: Int, from: Int = 0): String = (from until count).joinToString(",", "[", "]") {
            Fixtures.postJson(AUTHOR, "$prefix$it", base + it, replied = "pubky://$AUTHOR/pub/pubky.app/posts/$POST")
        }
    }
}
