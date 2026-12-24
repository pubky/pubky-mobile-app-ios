package app.pubky.post

import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.lifecycle.SavedStateHandle
import app.pubky.home.LoadPhase
import app.pubky.home.PostLinkHandler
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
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
import kotlin.coroutines.CoroutineContext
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
     * Nexus with one post, [POST], its [parent] (or [otherParent], under the id [OTHER_PARENT]) and its replies: answers what
     * is in these fields, 404 for a null post and a dropped connection for a path in [failing].
     */
    private class FakeThread(
        var post: String? = post(POST, "the post"),
        var parent: String? = null,
        var firstReplies: String = replies("R", 1_000, 3),
        var laterReplies: (NexusHttpRequest) -> String = { "[]" },
        /** The `last_post_score` of the page a `posts/keys` request names. */
        var lastScore: (NexusHttpRequest) -> Long? = { null },
    ) : NexusTransport {
        var otherParent: String? = post(OTHER_PARENT, "the other parent")
        val requests = mutableListOf<NexusHttpRequest>()
        val failing = mutableSetOf<Kind>()

        /** Requests something other than the holder cancels. */
        val dropping = mutableSetOf<Kind>()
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
                Kind.PARENT -> if (request.path.endsWith("/$OTHER_PARENT")) otherParent else parent
                Kind.REPLIES -> firstReplies
                Kind.LATER -> laterReplies(request)
                Kind.KEYS -> "{\"post_keys\":[],\"last_post_score\":${lastScore(request)}}"
                Kind.USERS -> request.bodyStrings("user_ids").joinToString(",", "[", "]") { Fixtures.userJson(it, "Author") }
            }
            if (kind in dropping) throw NexusException.Cancelled()
            if (kind in holding) CompletableDeferred<Unit>().also { held += it }.await()
            if (fails) throw IOException("no route to host")
            return if (body == null) notFound else ok(body)
        }

        private fun kindOf(request: NexusHttpRequest): Kind = when {
            request.path == "/v1/stream/posts" -> if (request.queryValue("end") == null) Kind.REPLIES else Kind.LATER
            request.path == "/v1/stream/posts/keys" -> Kind.KEYS
            request.path == "/v1/stream/users/by_ids" -> Kind.USERS
            request.path.endsWith("/$POST") -> Kind.POST
            else -> Kind.PARENT
        }
    }

    private enum class Kind { POST, PARENT, REPLIES, LATER, KEYS, USERS }

    private fun TestScope.cache() = NexusCache(directory, now = { now }, ioDispatcher = StandardTestDispatcher(testScheduler))

    private fun TestScope.holder(
        nexus: FakeThread,
        cache: NexusCache = cache(),
        viewer: String = Fixtures.VIEWER,
        saved: SavedStateHandle = SavedStateHandle(),
        seed: TimelinePost? = null,
        reading: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
        reader: NexusReader = reader(nexus, cache, viewer),
        seedIsLocal: Boolean = false,
        edited: (TimelinePost) -> TimelinePost = { it },
    ): PostDetailViewModel =
        PostDetailViewModel(reader, PostLink.Post(AUTHOR, POST), saved, seed, reading = reading, seedIsLocal = seedIsLocal, edited = edited)

    private fun TestScope.reader(nexus: FakeThread, cache: NexusCache, viewer: String): NexusReader {
        val client = NexusClient(nexus, StandardTestDispatcher(testScheduler))
        return NexusReader(viewer, NexusRepository(client, NexusEndpoints(NexusConfiguration.PRODUCTION), CrateRulesV1MediaNames, cache))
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
    fun aColdOfflineLaunchShowsTheStaleThreadAndAPullAfterTheReconnectRefreshesIt() = test {
        opened(FakeThread(post = post(POST, "old", replied = PARENT), parent = post(PARENT, "old parent")))
        now += 60.minutes.inWholeMilliseconds
        val nexus = FakeThread(
            post = post(POST, "new", replied = PARENT),
            parent = post(PARENT, "new parent"),
            firstReplies = replies("R", 1_000, 4),
        )
        nexus.failing += Kind.entries
        val holder = opened(nexus)
        assertEquals(listOf("old", "old parent", "3"), listOf(holder.content, holder.parentContent, "${holder.replyIds.size}"))
        assertEquals(LoadPhase.Loaded to LoadPhase.Loaded, holder.now.postPhase to holder.now.repliesPhase)

        nexus.failing.clear()
        val asked = nexus.requests.size
        holder.onAppear()
        advanceUntilIdle()
        assertEquals("nothing by itself", asked, nexus.requests.size)
        holder.refresh()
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

    /** iOS `seedIsLocal`: Nexus not knowing the viewer's new post yet is no error, but not knowing any other is. */
    @Test
    fun aPostOfTheViewersOwnThatNexusLacksHasNoRepliesUntilNexusHasIt() = test {
        val seed = checkNotNull(opened(FakeThread()).now.post)
        cache().removeAll()
        fun lacking() = FakeThread(post = null).apply { failing += Kind.REPLIES }
        val other = holder(lacking(), seed = seed).also { it.onAppear() }
        advanceUntilIdle()
        assertTrue(other.now.repliesPhase is LoadPhase.Failed)

        val nexus = lacking()
        val holder = holder(nexus, seed = seed, seedIsLocal = true).also { it.onAppear() }
        advanceUntilIdle()
        assertEquals("the post", holder.content)
        assertEquals(LoadPhase.Loaded to LoadPhase.Loaded, holder.now.postPhase to holder.now.repliesPhase)
        assertEquals(emptyList<String>(), holder.replyIds)

        // Once Nexus has it, replies that fail are an error again.
        nexus.post = post(POST, "the post")
        nexus.hold(Kind.REPLIES)
        holder.refresh()
        advanceUntilIdle()
        nexus.releaseHeld()
        advanceUntilIdle()
        assertTrue(holder.now.repliesPhase is LoadPhase.Failed)
    }

    /** The two are asked for at once, so a reply request can fail before it is known whether Nexus has the post. */
    @Test
    fun whetherMissingRepliesAreAFailureIsDecidedWhenThePostHasBeenLookedUpWhicheverAnswersFirst() = test {
        val seed = checkNotNull(opened(FakeThread()).now.post)
        for (last in listOf(Kind.POST, Kind.REPLIES)) for (isKnown in listOf(true, false)) {
            cache().removeAll()
            val case = "$last answers last, known to Nexus: $isKnown"
            val nexus = FakeThread(post = if (isKnown) post(POST, "the post") else null)
            nexus.failing += Kind.REPLIES
            nexus.hold(last)
            val holder = holder(nexus, seed = seed, seedIsLocal = true).also { it.onAppear() }
            advanceUntilIdle()
            assertEquals("$case: neither waits to be asked", listOf(1, 1), listOf(nexus.count(Kind.POST), nexus.count(Kind.REPLIES)))
            assertEquals("$case: not decided yet", LoadPhase.Loading, holder.now.repliesPhase)

            nexus.releaseHeld()
            advanceUntilIdle()
            val phase = holder.now.repliesPhase
            assertTrue("$case: $phase", if (isKnown) phase is LoadPhase.Failed else phase == LoadPhase.Loaded)
            val rows = rowsOf(holder.now, holder)
            assertEquals("$case: the reason, or none yet", listOf(ROW_POST, ROW_REPLIES, ROW_STATUS), rows)
        }
    }

    @Test
    fun aLoginThatEndsWhileFailedRepliesWaitForThePostChangesNothing() = test {
        val seed = checkNotNull(opened(FakeThread()).now.post)
        cache().removeAll()
        val nexus = FakeThread().apply { failing += Kind.REPLIES }
        nexus.hold(Kind.POST)
        val reader = reader(nexus, cache(), Fixtures.VIEWER)
        val holder = holder(nexus, seed = seed, reader = reader, seedIsLocal = true).also { it.onAppear() }
        advanceUntilIdle()
        val before = holder.now
        assertEquals("the replies have failed and wait", listOf(1, LoadPhase.Loading), listOf(nexus.count(Kind.REPLIES), before.repliesPhase))

        reader.close()
        nexus.releaseHeld()
        advanceUntilIdle()
        assertEquals(before, holder.now)
    }

    /** Then nothing is known of the post, and the thread is loaded again when the screen shows again. */
    @Test
    fun aPostLookupThatIsCutShortWhileTheLoginGoesOnDecidesNothingAboutFailedReplies() = test {
        val seed = checkNotNull(opened(FakeThread()).now.post)
        cache().removeAll()
        val nexus = FakeThread()
        nexus.failing += Kind.REPLIES
        nexus.dropping += Kind.POST
        val holder = holder(nexus, seed = seed, seedIsLocal = true).also { it.onAppear() }
        advanceUntilIdle()
        assertEquals(LoadPhase.Loading, holder.now.repliesPhase)

        nexus.failing.clear()
        nexus.dropping.clear()
        holder.onAppear()
        advanceUntilIdle()
        assertEquals(listOf("R0", "R1", "R2"), holder.replyIds)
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

    // Articles

    /** Runs nothing until [release]: a thread that is busy reading. */
    private class HeldThread(private val io: CoroutineDispatcher) : CoroutineDispatcher() {
        private val held = mutableListOf<() -> Unit>()
        val heldCount get() = held.size

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            held += { io.dispatch(context, block) }
        }

        fun release() = held.toList().also { held.clear() }.forEach { it() }
    }

    @Test
    fun anArticleIsReadOnAnotherThreadAndShownWithItsPostFromHomeTheCacheAndNexus() = test {
        val seed = checkNotNull(opened(FakeThread(post = article("the title"))).now.post)
        val reading = HeldThread(StandardTestDispatcher(testScheduler))
        val nexus = FakeThread(post = article("the new title"))
        now += 6.minutes.inWholeMilliseconds
        val holder = holder(nexus, seed = seed, reading = reading).also { it.onAppear() }
        fun title() = holder.now.article?.content?.title
        // The seed, then the cached post, then Nexus's: each waits for its reading and leaves what is there until then.
        for (before in listOf(null, "the title", "the title")) {
            advanceUntilIdle()
            assertEquals(1, reading.heldCount)
            assertEquals(before, title())
            assertEquals("the post never without its article", before == null, holder.now.post == null)
            reading.release()
        }
        advanceUntilIdle()
        assertEquals("the new title", title())
        assertEquals(0, reading.heldCount)
    }

    @Test
    fun anArticleIsReadAsTheViewerEditedItAlsoWhileItIsOpen() = test {
        var text: String? = null
        val holder = holder(FakeThread(post = article("before")), edited = { post ->
            text?.let { post.copy(post = post.post.copy(details = post.details.copy(content = it))) } ?: post
        })
        suspend fun title(): String? {
            holder.followEdit()
            return holder.now.article?.content?.title
        }
        holder.onAppear()
        advanceUntilIdle()
        assertEquals("before", title())
        text = """{"title":"after","body":"Two."}"""
        assertEquals("after", title())
        assertTrue("the post stays as Nexus gave it", "before" in checkNotNull(holder.content))
        holder.refresh()
        advanceUntilIdle()
        assertEquals("Nexus still has the old one", "after", holder.now.article?.content?.title)
        text = null
        assertEquals("before", title())
    }

    @Test
    fun anEditAcceptedWhileARefreshReadsTheOldArticleIsShownInTheEnd() = test {
        var text: String? = null
        val reading = HeldThread(StandardTestDispatcher(testScheduler))
        val holder = holder(FakeThread(post = article("before")), reading = reading, edited = { post ->
            text?.let { post.copy(post = post.post.copy(details = post.details.copy(content = it))) } ?: post
        })
        holder.onAppear()
        advanceUntilIdle()
        reading.release()
        advanceUntilIdle()
        val first = holder.now.post
        holder.refresh()
        advanceUntilIdle()
        assertEquals("the refresh reads the old text", 1, reading.heldCount)

        text = """{"title":"after","body":"Two."}"""
        // As the screen asks for it, once for the new text.
        launch { holder.followEdit() }
        advanceUntilIdle()
        assertEquals(2, reading.heldCount)
        repeat(3) {
            reading.release()
            advanceUntilIdle()
        }
        assertEquals("Nexus's answer is the same post again, so nothing on the screen changes that would ask once more", first, holder.now.post)
        assertEquals("after", holder.now.article?.content?.title)
    }

    @Test
    fun anArticleFromHomeReadWhileItsLoginEndsIsNotShown() = test {
        val seed = checkNotNull(opened(FakeThread(post = article("the title"))).now.post)
        val reading = HeldThread(StandardTestDispatcher(testScheduler))
        val nexus = FakeThread()
        val reader = reader(nexus, cache(), Fixtures.VIEWER)
        val holder = holder(nexus, seed = seed, reading = reading, reader = reader).also { it.onAppear() }
        advanceUntilIdle()
        assertEquals(1, reading.heldCount)
        reader.close()
        reading.release()
        advanceUntilIdle()
        assertEquals("nothing shown, and nothing said to be loading", PostDetailState(), holder.now)
        val pull = holder.refresh()
        advanceUntilIdle()
        assertTrue("a load ends", pull.isCompleted)
        assertEquals(PostDetailState(), holder.now)
        assertEquals(0, nexus.requests.size)
    }

    /** The rows a list is given, without drawing them. */
    private class Rows : LazyListScope {
        val keys = mutableListOf<Any?>()

        override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) {
            keys += key
        }

        override fun items(count: Int, key: ((index: Int) -> Any)?, contentType: (index: Int) -> Any?, itemContent: @Composable LazyItemScope.(index: Int) -> Unit) {
            repeat(count) { keys += key?.invoke(it) }
        }
    }

    private fun rowsOf(shown: PostDetailState, holder: PostDetailViewModel): List<Any?> =
        Rows().apply { thread(shown, null, PostLinkHandler {}, Fixtures.VIEWER, holder.mentionNames, {}, {}, {}) }.keys

    /** The viewer deleted every loaded reply: what becomes of the next page shows all the same. */
    @Test
    fun aPageWhoseRepliesAreAllHiddenStillShowsTheNextOneFailAndItsRetry() = test {
        val nexus = FakeThread(firstReplies = replies("R", 1_000, 50), laterReplies = { replies("S", 2_000, 1) })
        val holder = opened(nexus)
        fun rows() = rowsOf(holder.now.copy(replies = holder.now.replies.filterNot { it.details.id.startsWith("R") }), holder)
        assertEquals("not empty: there is more to ask for", listOf(ROW_POST, ROW_REPLIES), rows())

        nexus.failing += Kind.LATER
        holder.loadMore()
        advanceUntilIdle()
        assertEquals(listOf(ROW_POST, ROW_REPLIES, ROW_PAGING_ERROR), rows())

        nexus.failing.clear()
        holder.loadMore()
        advanceUntilIdle()
        assertEquals(listOf(ROW_POST, ROW_REPLIES, "$AUTHOR:S0"), rows())
        assertTrue(holder.now.reachedEnd)
        assertEquals("none are left", listOf(ROW_POST, ROW_REPLIES, ROW_STATUS), rowsOf(holder.now.copy(replies = emptyList()), holder))
    }

    /** A full page of entries that cannot be read leaves no place to go on from. */
    @Test
    fun aFirstPageWithNothingReadableIsTheEnd() = test {
        val holder = opened(FakeThread(firstReplies = List(50) { "{}" }.joinToString(",", "[", "]")))
        assertEquals(LoadPhase.Loaded, holder.now.repliesPhase)
        assertNull(holder.loadMore())
        assertEquals(listOf(ROW_POST, ROW_REPLIES, ROW_STATUS), rowsOf(holder.now, holder))
    }

    @Test
    fun everyRowIsFoundWhereTheListHasIt() = test {
        // The second block is a picture that cannot be shown.
        val holder = opened(FakeThread(post = article("the title", body = "One.\\n\\n![](attachment:0)\\n\\nThree.")))
        val shown = holder.now
        val replies = shown.replies.map { it.id }
        val rows = mapOf(
            shown.article to listOf(ROW_POST, "article.0", "article.2", ROW_ARTICLE_END, ROW_REPLIES) + replies,
            // Covered, or no article.
            null to listOf(ROW_POST, ROW_REPLIES) + replies,
        )
        for ((article, expected) in rows) {
            val list = Rows().apply { thread(shown, article, PostLinkHandler {}, Fixtures.VIEWER, holder.mentionNames, {}, {}, {}) }
            assertEquals(expected, list.keys)
            assertEquals(expected.indices.toList(), expected.map { rowIndex(it, article, shown.replies) })
            for (gone in listOf("article.1", "article.3", "article.x", "$AUTHOR:GONE", ROW_STATUS)) assertEquals(gone, -1, rowIndex(gone, article, shown.replies))
        }
        assertEquals(listOf(-1, -1), listOf("article.0", ROW_ARTICLE_END).map { rowIndex(it, null, shown.replies) })
    }

    @Test
    fun aPlaceInTheArticleIsReturnedToWithoutTheRepliesAndOneAmongThemWaits() = test {
        val inArticle = listOf(ROW_POST, "article.0", ROW_ARTICLE_END)
        val underIt = listOf(ROW_REPLIES, "$AUTHOR:R1")
        fun PostDetailState.returns() = (inArticle + underIt).filter { canReturnTo(it) }

        val nexus = FakeThread(post = article("the title")).apply { failing += Kind.REPLIES }
        val holder = opened(nexus)
        assertTrue(holder.now.repliesPhase is LoadPhase.Failed)
        assertEquals(inArticle, holder.now.returns())
        assertEquals("before the cache was asked for replies", emptyList<String>(), holder.now.copy(repliesPhase = LoadPhase.Idle).returns())
        nexus.failing.clear()
        holder.refresh()
        advanceUntilIdle()
        assertEquals(inArticle + underIt, holder.now.returns())
        assertEquals("the parent is above them all", emptyList<String>(), holder.now.copy(parent = ParentState.Loading).returns())

        directory = folder.newFolder()
        val reply = opened(FakeThread(post = post(POST, "the post", replied = PARENT), parent = post(PARENT, "the parent"))).now
        assertEquals(inArticle + underIt, reply.returns())
        assertEquals("named, not asked for yet", emptyList<String>(), reply.copy(parent = ParentState.None).returns())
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

    /** Told once by a refresh and once by a stale cache, with the request for the old parent still out when the post arrives. */
    @Test
    fun aRefreshedPostThatAnswersAnotherPostOrNoneChangesTheParent() = test {
        val before = { FakeThread(post = post(POST, "the post", replied = PARENT), parent = post(PARENT, "the parent")) }
        for ((replied, expected) in listOf(OTHER_PARENT to "the other parent", null to null)) {
            for (fromCache in listOf(false, true)) {
                cache().removeAll()
                var nexus = before()
                var holder = opened(nexus)
                assertEquals("the parent", holder.parentContent)
                if (fromCache) {
                    now += 6.minutes.inWholeMilliseconds
                    nexus = before()
                }
                nexus.post = post(POST, "edited", replied = replied)
                nexus.hold(Kind.PARENT)
                if (fromCache) holder = opened(nexus) else holder.refresh()
                advanceUntilIdle()
                nexus.releaseHeld()
                advanceUntilIdle()

                assertEquals("edited", holder.content)
                if (expected == null) assertEquals(ParentState.None, holder.now.parent) else assertEquals(expected, holder.parentContent)
            }
        }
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

        assertEquals("1049", nexus.requests.last { it.queryValue("end") != null }.queryValue("end"))
        assertEquals((0 until 60).map { "R$it" }, holder.replyIds)
        assertTrue(holder.now.reachedEnd)
        assertNull("the end is final", holder.loadMore())
    }

    @Test
    fun repliesIndexedTogetherAcrossAPageBoundaryAreAllReached() = test {
        // R48 to R52 share a time; the first page ends between them.
        val all = (0 until 55).map { "R$it" to if (it in 48..52) 1_048L else 1_000L + it }
        val holder = opened(paged(all.map { (id, at) -> reply(id, at) to at }))
        holder.loadMore()
        advanceUntilIdle()
        assertEquals(all.map { it.first }, holder.replyIds)
        assertTrue(holder.now.reachedEnd)
    }

    /** R49 and R98, the last replies of their pages, were edited after the whole thread was written: from their new time on there is nothing. */
    @Test
    fun anEditedLastReplySkipsNoneOfTheRepliesAfterIt() = test {
        val nexus = paged((0 until 120).map { reply("R$it", if (it == 49 || it == 98) 9_000 else 1_000L + it) to 1_000L + it })
        val holder = opened(nexus)
        repeat(4) {
            holder.loadMore()
            advanceUntilIdle()
        }
        assertEquals((0 until 120).map { "R$it" }, holder.replyIds)
        assertTrue(holder.now.reachedEnd)
        assertEquals("from the last reply's place on", listOf("1049", "1098"), nexus.requests.filter { it.path == "/v1/stream/posts" }.mapNotNull { it.queryValue("end") })
    }

    @Test
    fun whenNexusCannotSayWhereTheRepliesEndThePageFailedAndCanBeAskedAgain() = test {
        val nexus = paged((0 until 60).map { reply("R$it", 1_000L + it) to 1_000L + it })
        nexus.failing += Kind.KEYS
        val holder = opened(nexus)
        holder.loadMore()
        advanceUntilIdle()
        assertTrue(holder.now.pagingError is NexusException.Network)
        assertFalse(holder.now.isLoadingMore || holder.now.reachedEnd)

        nexus.failing.clear()
        holder.loadMore()
        advanceUntilIdle()
        assertEquals(60, holder.replyIds.size)
    }

    /** More replies in one millisecond than a page holds: there is no cursor past them, so asking again would never stop. */
    @Test
    fun aFullPageThatBringsNothingNewIsTheEnd() = test {
        val holder = opened(paged((0 until 60).map { reply("R$it", 1_000) to 1_000L }))
        assertFalse(holder.now.reachedEnd)
        holder.loadMore()
        advanceUntilIdle()
        assertEquals(50, holder.replyIds.size)
        assertTrue(holder.now.reachedEnd)
        assertNull(holder.loadMore())
    }

    /** 50 entries came back, whatever became of them, on a fetched first page, on the same page from the cache, and on a later one. */
    @Test
    fun aFullPageWithARepeatOrAMalformedEntryIsNotTheEnd() = test {
        for (odd in listOf(reply("R3", 1_003), "{\"details\":null}")) {
            cache().removeAll()
            val entries = (0 until 110).map { (if (it == 10 || it == 60) odd else reply("R$it", 1_000L + it)) to 1_000L + it }
            val expected = (0 until 110).filter { it != 10 && it != 60 }.map { "R$it" }
            val fetched = opened(paged(entries))
            val relaunched = paged(entries)
            val cached = opened(relaunched)
            assertEquals(0, relaunched.count(Kind.REPLIES))
            for (holder in listOf(fetched, cached)) {
                assertEquals(49, holder.replyIds.size)
                repeat(3) {
                    holder.loadMore()
                    advanceUntilIdle()
                }
                assertEquals(expected, holder.replyIds)
                assertTrue(holder.now.reachedEnd)
            }
        }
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
        val before = holder.now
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
        assertEquals("no phase says it failed", before, holder.now)
        val id = "$AUTHOR:$POST"
        assertNull(cache.read(NexusRepository.Key.post(id, Fixtures.VIEWER), TimelinePost.serializer()))
        assertNull(cache.read(NexusRepository.Key.replies(id, Fixtures.VIEWER), TimelinePage.serializer()))
        assertNull(cache.read(NexusRepository.Key.user(AUTHOR), NexusUserDetails.serializer()))
    }

    @Test
    fun aFirstLoadOvertakenByAnotherAccountShowsAndStoresNothing() = test {
        val reply = post(POST, "the post", replied = PARENT)
        val seed = checkNotNull(opened(FakeThread(post = reply)).now.post)
        val cache = cache()
        cache.removeAll()
        val nexus = FakeThread(post = reply, parent = post(PARENT, "the parent"))
        nexus.hold(Kind.POST, Kind.PARENT, Kind.REPLIES)
        val holder = opened(nexus, cache)
        // One that knows its post already waits for the parent too.
        val seeded = holder(nexus, cache, seed = seed).also { it.onAppear() }
        advanceUntilIdle()
        assertEquals(1, nexus.count(Kind.PARENT))
        cache.activate(Fixtures.AUTHOR_B)
        nexus.releaseHeld()
        advanceUntilIdle()

        assertNull(holder.now.post)
        assertTrue(holder.now.replies.isEmpty())
        for (state in listOf(holder.now, seeded.now)) {
            assertFalse("$state", state.postPhase is LoadPhase.Failed || state.repliesPhase is LoadPhase.Failed || state.parent is ParentState.Failed)
        }
        assertNull(cache.read(NexusRepository.Key.post("$AUTHOR:$POST", Fixtures.VIEWER), TimelinePost.serializer()))
    }

    @Test
    fun aThreadWithADroppedRequestLoadsWhenItAppearsAgain() = test {
        for (dropped in listOf(Kind.POST, Kind.PARENT, Kind.REPLIES)) {
            directory = folder.newFolder()
            val nexus = FakeThread(post = post(POST, "the post", replied = PARENT), parent = post(PARENT, "the parent"))
            nexus.dropping += dropped
            val holder = opened(nexus)
            nexus.dropping.clear()
            holder.onAppear()
            advanceUntilIdle()
            assertEquals("$dropped", "the post", holder.content)
            assertEquals("$dropped", "the parent", holder.parentContent)
            assertEquals("$dropped", 3, holder.now.replies.size)

            val asked = nexus.requests.size
            holder.onAppear()
            advanceUntilIdle()
            assertEquals("once it is whole", asked, nexus.requests.size)
        }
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
        const val OTHER_PARENT = "OTHER"

        fun post(id: String, content: String, replied: String? = null): String =
            Fixtures.postJson(AUTHOR, id, 500, content, replied = replied?.let { "pubky://$AUTHOR/pub/pubky.app/posts/$it" })

        /** [POST] as an article; [body] escaped for the JSON inside the JSON. */
        fun article(title: String, body: String = "One."): String =
            post(POST, """{\"title\":\"$title\",\"body\":\"$body\"}""").replace("\"kind\":\"short\"", "\"kind\":\"article\"")

        /** Replies `<prefix>0…` up to [count], oldest first from [base], one millisecond apart, without those before [from]. */
        fun replies(prefix: String, base: Long, count: Int, from: Int = 0): String = (from until count).joinToString(",", "[", "]") {
            reply("$prefix$it", base + it)
        }

        fun reply(id: String, indexedAt: Long): String =
            Fixtures.postJson(AUTHOR, id, indexedAt, replied = "pubky://$AUTHOR/pub/pubky.app/posts/$POST")

        /** Serves [entries] (JSON and place in the thread, oldest first) as Nexus does: 50 at most, from `end` on, that time included. */
        fun paged(entries: List<Pair<String, Long>>): FakeThread {
            fun entriesFrom(end: Long) = entries.filter { it.second >= end }.take(50)
            fun page(end: Long) = entriesFrom(end).joinToString(",", "[", "]") { it.first }
            return FakeThread(
                firstReplies = page(0),
                laterReplies = { page(checkNotNull(it.queryValue("end")).toLong()) },
                lastScore = { entriesFrom(it.queryValue("end")?.toLong() ?: 0).lastOrNull()?.second },
            )
        }
    }
}
