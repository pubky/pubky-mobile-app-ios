package app.pubky.compose

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.TimelinePost
import app.pubky.post.ROW_PAGING_ERROR
import app.pubky.post.ROW_POST
import app.pubky.post.ROW_REPLIES
import app.pubky.rustadapter.PostVersion
import app.pubky.session.SessionLogin
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * What the viewer published, edited and deleted, on the screens before the synthetic Nexus knows it. The tests record in the
 * place of the composer and of a card's actions, straight into the feed's [OwnPosts], and nothing is sent.
 */
@RunWith(AndroidJUnit4::class)
class OwnPostsJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "own-posts-journey-${UUID.randomUUID()}")

    /** An hour old, so that what the tests do is newer than all of it. */
    private val origin = System.currentTimeMillis() - 3_600_000
    private val nexus = SyntheticNexus(
        origin = origin,
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = setOf(1)),
        withProtected = true,
    )
    private val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
    private val own by lazy { checkNotNull(container.feed(context)).ownPosts }
    private val scope = MainScope()

    @After
    fun cleanUp() {
        scope.cancel()
        cacheRoot.deleteRecursively()
    }

    @Test
    fun aNewPostIsOnTopOfHomeAndOnlyOnceWhenNexusListsIt() {
        val (first, second) = nexus.compositeIds
        show()
        waitFor { indexOf(TestTags.HOME_LIST, first) == 0 }

        record { published.record(prepared("NEW1", "My first new post."), emptyList(), author = null) }
        record { published.record(prepared("NEW2", "My second new post."), emptyList(), author = null) }
        waitFor { indexOf(TestTags.HOME_LIST, mine("NEW2")) == 0 }
        assertEquals(listOf(1, 2, 3), listOf(mine("NEW1"), first, second).map { indexOf(TestTags.HOME_LIST, it) })
        // It arrived while the top was shown, and is seen there.
        card(mine("NEW2")).assertIsDisplayed()

        // Its own screen, which Nexus knows nothing of, has no error.
        card(mine("NEW2")).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && exists(TestTags.POST_DETAIL_REPLIES_EMPTY) }
        assertTrue("My second new post." in spoken(mine("NEW2")))
        assertFalse(exists(TestTags.POST_DETAIL_REPLIES_ERROR))
        backHome()

        // Nexus has indexed the older one: a refresh brings it, and it takes the place of the copy.
        nexus.index(nexusPost("NEW1", "My first new post.", origin + 5_000))
        refresh(TestTags.HOME_LIST)
        waitFor { compose.runOnUiThread { own.published.post(mine("NEW1")) } == null }
        compose.waitForIdle()
        assertEquals(listOf(0, 1, 2, 3), listOf(mine("NEW2"), mine("NEW1"), first, second).map { indexOf(TestTags.HOME_LIST, it) })
        compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(mine("NEW1"))
        assertEquals(1, compose.onAllNodesWithTag(TestTags.postCard(mine("NEW1"))).fetchSemanticsNodes().size)
        assertNull(compose.runOnUiThread { own.published.onTop(FeedFilter(), emptyList()).firstOrNull { it.id == mine("NEW1") } })
    }

    @Test
    fun aReplyIsInItsThreadAndCountedOnItsParentHereAndInHome() {
        val parent = nexus.compositeIds.first { nexus.replyIds(it).size in 1..5 }
        val replies = nexus.replyIds(parent)
        show()
        scrollTo(parent)
        assertTrue(countsReplies(parent, replies.size))
        card(parent).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && replies.all { indexOf(TestTags.POST_DETAIL_LIST, it) >= 0 } }

        record {
            published.record(prepared("REPLY", "My reply.", parent = parent), emptyList(), author = null, parentReplyCount = replies.size.toLong())
        }
        waitFor { indexOf(TestTags.POST_DETAIL_LIST, mine("REPLY")) == indexOf(TestTags.POST_DETAIL_LIST, replies.last()) + 1 }
        compose.onNodeWithTag(TestTags.POST_DETAIL_LIST).performScrollToKey(mine("REPLY"))
        assertTrue("My reply." in spoken(mine("REPLY")))
        compose.onNodeWithTag(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_REPLIES)
        val heading = compose.onNodeWithTag(TestTags.POST_DETAIL_REPLIES).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        assertEquals(context.getString(R.string.post_detail_replies_count, replies.size + 1), heading)
        compose.onNodeWithTag(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_POST)
        assertTrue(countsReplies(parent, replies.size + 1))

        backHome()
        scrollTo(parent)
        assertTrue(countsReplies(parent, replies.size + 1))
        assertEquals("a reply is not a post of the feed", -1, indexOf(TestTags.HOME_LIST, mine("REPLY")))
    }

    @Test
    fun anEditShowsOnThePostAndInARepostOfIt() {
        val post = indexed("EDITED", "The old words.")
        val quote = quoteOf(post)
        show()
        waitFor { indexOf(TestTags.HOME_LIST, quote) >= 0 }
        for (id in listOf(post.id, quote)) assertTrue("The old words." in spokenAt(id))

        record { edited.record(prepared("EDITED", "The new words."), post) }
        waitFor { "The new words." in spokenAt(quote) }
        for (id in listOf(post.id, quote)) {
            assertTrue("The new words." in spokenAt(id))
            assertFalse("The old words." in spokenAt(id))
        }
    }

    @Test
    fun aDeletedPostGoesAndComesBackWhenItIsRefused() {
        val post = indexed("GONE", "Nothing points at this.")
        show()
        waitFor { indexOf(TestTags.HOME_LIST, post.id) == 0 }

        val refused = CompletableDeferred<Unit>()
        record { deleted.delete(post) { refused.await() } }
        waitFor { indexOf(TestTags.HOME_LIST, post.id) < 0 }
        refused.completeExceptionally(WriteException.TryAgain(500))
        waitFor { indexOf(TestTags.HOME_LIST, post.id) == 0 }
        assertTrue("Nothing points at this." in spokenAt(post.id))

        record { deleted.delete(post) {} }
        waitFor { indexOf(TestTags.HOME_LIST, post.id) < 0 }
    }

    @Test
    fun aDeletedPostWithRepliesIsATombstoneHereAndInARepostUntilItIsRefused() {
        val post = indexed("KEPT", "Someone answered this.", replies = 1)
        val quote = quoteOf(post)
        show()
        waitFor { indexOf(TestTags.HOME_LIST, quote) >= 0 }
        val ids = listOf(post.id, quote)
        for (id in ids) assertTrue("Someone answered this." in spokenAt(id))

        val refused = CompletableDeferred<Unit>()
        record { deleted.delete(post) { refused.await() } }
        val placeholder = context.getString(R.string.post_deleted)
        waitFor { placeholder in spokenAt(post.id) }
        for (id in ids) {
            assertTrue(placeholder in spokenAt(id))
            assertFalse("Someone answered this." in spokenAt(id))
        }

        refused.completeExceptionally(WriteException.TryAgain(500))
        waitFor { "Someone answered this." in spokenAt(post.id) }
        for (id in ids) assertFalse(placeholder in spokenAt(id))
    }

    /** With the whole first page deleted there is no reply to scroll to: the next page is asked for, and its failure and retry show. */
    @Test
    fun aThreadWhoseLoadedRepliesWereAllDeletedGoesOnToTheNextPage() {
        val replies = (1..51).map { number ->
            nexusPost("ANSWER$number", "Answer $number.", origin + number, replied = urlOf(mine("THREAD")))
        }
        replies.forEach(nexus::index)
        val post = indexed("THREAD", "Many answers.", replies = 51)
        show()
        waitFor { indexOf(TestTags.HOME_LIST, post.id) == 0 }
        card(post.id).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && indexOf(TestTags.POST_DETAIL_LIST, mine("ANSWER50")) >= 0 }
        assertEquals("the page ends there", -1, indexOf(TestTags.POST_DETAIL_LIST, mine("ANSWER51")))

        compose.runOnUiThread {
            for (reply in replies.take(50)) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { own.deleted.delete(TimelinePost(reply, attachments = emptyList())) {} }
            }
        }
        waitFor { indexOf(TestTags.POST_DETAIL_LIST, ROW_PAGING_ERROR) >= 0 }
        assertFalse(exists(TestTags.POST_DETAIL_REPLIES_EMPTY))
        assertEquals(-1, indexOf(TestTags.POST_DETAIL_LIST, mine("ANSWER1")))

        compose.onNodeWithTag(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_PAGING_ERROR)
        compose.onNodeWithTag(TestTags.POST_DETAIL_PAGING_RETRY).performClick()
        waitFor { indexOf(TestTags.POST_DETAIL_LIST, mine("ANSWER51")) >= 0 }
        assertEquals(-1, indexOf(TestTags.POST_DETAIL_LIST, ROW_PAGING_ERROR))
    }

    /** A local copy brings the post it quotes with it, and that is judged as anywhere else. */
    @Test
    fun aModeratedPostStaysCoveredInANewQuoteOfIt() {
        val moderated = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.MODERATED)
        show()
        waitFor { indexOf(TestTags.HOME_LIST, nexus.compositeIds.first()) == 0 }
        val original = runBlocking {
            checkNotNull(container.homeReader).read { repository, epoch ->
                val (author, id) = moderated.split(':')
                repository.fetchPost(author, id, SyntheticNexus.VIEWER.id, epoch)
            }
        }
        record {
            published.record(
                prepared("QUOTE", "Look at this.", reposted = moderated),
                emptyList(),
                author = null,
                original = EmbeddedPost(original.post, original.author, original.attachments),
            )
        }
        waitFor { indexOf(TestTags.HOME_LIST, mine("QUOTE")) == 0 }
        val told = spokenAt(mine("QUOTE"))
        assertTrue("Look at this." in told)
        assertTrue(context.getString(R.string.post_moderated) in told)
        assertFalse(told.any { SyntheticNexus.HIDDEN_TEXT in it })
    }

    private fun show() = compose.setContent { PubkyTheme { PubkyApp(container = container) } }

    /** Does what the composer and a card's actions will: on the main thread, in a scope that outlives the screen. */
    private fun record(body: suspend OwnPosts.() -> Unit) {
        compose.runOnUiThread { scope.launch(start = CoroutineStart.UNDISPATCHED) { own.body() } }
    }

    private fun mine(id: String) = "${SyntheticNexus.VIEWER.id}:$id"

    private fun urlOf(compositeId: String): String = compositeId.split(':').let { (author, id) -> "pubky://$author/pub/pubky.app/posts/$id" }

    private fun prepared(id: String, content: String, parent: String? = null, reposted: String? = null): PreparedPost {
        val url = urlOf(mine(id))
        return PreparedPost(
            login = SessionLogin(SyntheticNexus.VIEWER.id, epoch = 0),
            version = PostVersion(id, id, url, "$url/$id.json", "{}"),
            content = content,
            kind = PostKind.NOTE,
            parentUrl = parent?.let(::urlOf),
            repostedUrl = reposted?.let(::urlOf),
            attachments = emptyList(),
            tagLabels = emptyList(),
        )
    }

    /** A post of the viewer's as Nexus gives it, and by [author] someone else's. */
    private fun nexusPost(
        id: String,
        content: String,
        indexedAt: Long,
        replies: Long = 0,
        author: String = SyntheticNexus.VIEWER.id,
        reposted: String? = null,
        replied: String? = null,
    ) = NexusPost(
        details = NexusPostDetails(id = id, content = content, indexedAt = indexedAt, author = author, kind = "short", uri = urlOf("$author:$id")),
        counts = NexusPostCounts(tags = 0, uniqueTags = 0, replies = replies, reposts = 0),
        tags = emptyList(),
        relationships = NexusPostRelationships(replied = replied, reposted = reposted, mentioned = emptyList()),
    )

    /** Puts a post of the viewer's on top of Nexus's feed. */
    private fun indexed(id: String, content: String, replies: Long = 0): TimelinePost {
        val post = nexusPost(id, content, origin + 5_000, replies)
        nexus.index(post)
        return TimelinePost(post, attachments = emptyList())
    }

    /** Someone else quotes [post], right under it in the feed; the quote's id. */
    private fun quoteOf(post: TimelinePost): String {
        val quote = nexusPost("QUOTED", "What they said.", origin + 4_000, author = SyntheticNexus.ADA.id, reposted = post.details.uri)
        nexus.index(quote)
        return quote.details.compositeId
    }

    /** Whether the card of [id] says it has [count] replies, which is a part of its one phrase for the counts. */
    private fun countsReplies(id: String, count: Int): Boolean =
        context.resources.getQuantityString(R.plurals.post_a11y_replies, count, count) in spoken(id).last().split(", ")

    /** Down Home's list, page by page, to the post [id]. */
    private fun scrollTo(id: String) {
        for (listed in nexus.compositeIds) {
            if (listed.startsWith(SyntheticNexus.MO.id)) continue
            if (indexOf(TestTags.HOME_LIST, id) >= 0) break
            waitFor { indexOf(TestTags.HOME_LIST, listed) >= 0 }
            compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(listed)
        }
        compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(id)
        compose.waitForIdle()
    }

    private fun backHome() {
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.SCREEN_HOME) && !exists(TestTags.SCREEN_POST) }
    }

    private fun refresh(list: String) {
        val action = compose.onNodeWithTag(list).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnUiThread { action.action() }
    }

    private fun card(id: String): SemanticsNodeInteraction = compose.onNodeWithTag(TestTags.postCard(id))

    private fun spoken(id: String): List<String> =
        card(id).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    /** What Home's card of [id] says, once it is on screen. */
    private fun spokenAt(id: String): List<String> {
        compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(id)
        return spoken(id)
    }

    /** Which row of [list] is keyed [key]; -1 when none is. */
    private fun indexOf(list: String, key: Any): Int =
        compose.onAllNodesWithTag(list).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key) ?: -1

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
