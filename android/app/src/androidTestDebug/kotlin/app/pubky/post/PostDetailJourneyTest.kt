package app.pubky.post

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasNoClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.home.LoadPhase
import app.pubky.home.ScrollAnchor
import app.pubky.navigation.PubkyApp
import app.pubky.posttext.PostLink
import app.pubky.ui.NARROW_WITH_LARGE_TEXT
import app.pubky.ui.TestTags
import app.pubky.ui.assertTextsAreWhole
import app.pubky.ui.assertTouchable
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Reading threads on the debug build's synthetic Nexus (no network): R3's journey, a recreation in the middle of a thread, a
 * holder rebuilt after process death, and quick taps. Debug-only, as `HomeFeedJourneyTest`.
 */
@RunWith(AndroidJUnit4::class)
class PostDetailJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val cacheRoot = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "post-journey-${UUID.randomUUID()}")

    // A reply in the feed, the post it answers (with more than a page of replies), and a repost of a deleted post.
    private val reply = SyntheticNexus.compositeId(SyntheticNexus.BO, 2)
    private val parent = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.LONG_THREAD_POST)
    private val repostOfDeleted = SyntheticNexus.compositeId(SyntheticNexus.CY, 11)
    private val deleted = SyntheticNexus.compositeId(SyntheticNexus.BO, 900)

    @After
    fun deleteCache() {
        cacheRoot.deleteRecursively()
    }

    @Test
    fun aReplyLeadsToItsParentAndDownTheThreadAndEveryStepBackReturnsToItsPosition() {
        val nexus = nexus(SyntheticNexus.Script(newPostsPerRefresh = 0, failReplyPages = setOf(1)))
        compose.setContent { PubkyTheme { PubkyApp(container = container(nexus)) } }
        val replies = nexus.replyIds(parent)

        // Up: the reply, then the post it answers.
        val homeTop = show(TestTags.HOME_LIST, reply)
        cardIn(TestTags.HOME_LIST, reply).performClick()
        waitForDetail(reply)
        waitFor { exists(TestTags.POST_DETAIL_PARENT) }
        compose.onNodeWithTag(TestTags.POST_DETAIL_PARENT).performClick()
        waitForDetail(parent)

        // Down: the second page of its replies fails once.
        show(TestTags.POST_DETAIL_LIST, replies[49])
        waitFor { hasKey(TestTags.POST_DETAIL_LIST, ROW_PAGING_ERROR) }
        list(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_PAGING_ERROR)
        compose.onNodeWithTag(TestTags.POST_DETAIL_PAGING_RETRY).performClick()
        waitFor { hasKey(TestTags.POST_DETAIL_LIST, replies.last()) }
        assertEquals("the reply the reader came from is the last one", reply, replies.last())

        // A reply with replies of its own, and back to it.
        val threadTop = show(TestTags.POST_DETAIL_LIST, replies[0])
        cardIn(TestTags.POST_DETAIL_LIST, replies[0]).performClick()
        waitForDetail(replies[0])
        waitFor { nexus.replyIds(replies[0]).all { hasKey(TestTags.POST_DETAIL_LIST, it) } }
        back()
        waitForDetailList()
        assertEquals(threadTop, cardIn(TestTags.POST_DETAIL_LIST, replies[0]).getBoundsInRoot().top)

        back()
        waitForDetail(reply)
        back()
        assertEquals(homeTop, cardIn(TestTags.HOME_LIST, reply).assertIsDisplayed().getBoundsInRoot().top)
    }

    @Test
    fun aDeletedOriginalOpensWithItsThreadAndIsThePlaceholderAboveItsReply() {
        val nexus = nexus()
        compose.setContent { PubkyTheme { PubkyApp(container = container(nexus)) } }
        val top = show(TestTags.HOME_LIST, repostOfDeleted, after = nexus.compositeIds[9])
        compose.onNode(
            hasTestTag(TestTags.POST_REPOST_PREVIEW) and hasAnyAncestor(hasTestTag(TestTags.postCard(repostOfDeleted))),
            useUnmergedTree = true,
        ).performClick()
        waitForDetail(deleted)
        placeholderIn(TestTags.postCard(deleted)).assertIsDisplayed()

        val answer = nexus.replyIds(deleted).single()
        waitFor { hasKey(TestTags.POST_DETAIL_LIST, answer) }
        cardIn(TestTags.POST_DETAIL_LIST, answer).performClick()
        waitForDetail(answer)
        waitFor { exists(TestTags.POST_DETAIL_PARENT) }
        placeholderIn(TestTags.POST_DETAIL_PARENT).assertIsDisplayed()

        back()
        back()
        assertEquals(top, cardIn(TestTags.HOME_LIST, repostOfDeleted).assertIsDisplayed().getBoundsInRoot().top)
    }

    /** Rotation as the app sees it: a new composition from saved state, over the navigation entries that live on. */
    @Test
    fun aRecreationInTheMiddleOfAThreadKeepsThePositionTheBackStackAndAsksForNothing() {
        val restoration = StateRestorationTester(compose)
        val nexus = nexus()
        val container = container(nexus)
        restoration.setContent { PubkyTheme { PubkyApp(container = container) } }
        val replies = nexus.replyIds(parent)
        val homeTop = show(TestTags.HOME_LIST, parent)
        cardIn(TestTags.HOME_LIST, parent).performClick()
        waitForDetail(parent)
        val top = show(TestTags.POST_DETAIL_LIST, replies[20])
        val requests = nexus.requests.size

        restoration.emulateSavedInstanceStateRestore()
        waitForDetailList()
        assertEquals(top, cardIn(TestTags.POST_DETAIL_LIST, replies[20]).assertIsDisplayed().getBoundsInRoot().top)
        assertEquals(requests, nexus.requests.size)

        back()
        assertEquals(homeTop, cardIn(TestTags.HOME_LIST, parent).assertIsDisplayed().getBoundsInRoot().top)
    }

    /** Process death as the screen sees it: a new holder over the saved state of the one before. */
    @Test
    fun aHolderRebuiltAfterProcessDeathReturnsToTheReplyBeingRead() {
        val nexus = nexus()
        val reader = checkNotNull(container(nexus).homeReader)
        val (author, id) = parent.split(':')
        val target = nexus.replyIds(parent)[20]
        val holder = compose.runOnUiThread {
            val saved = SavedStateHandle()
            PostDetailViewModel(reader, PostLink.Post(author, id), saved).onScrolled(ScrollAnchor(target, 0))
            PostDetailViewModel(reader, PostLink.Post(author, id), saved)
        }
        compose.setContent { PubkyTheme { PostDetailHost(holder, reader.viewer, openPost = {}, openProfile = {}, back = {}) } }

        waitFor { compose.runOnUiThread { holder.restoredAnchor } == null }
        compose.waitForIdle()
        cardIn(TestTags.POST_DETAIL_LIST, target).assertIsDisplayed()
        val listTop = list(TestTags.POST_DETAIL_LIST).getBoundsInRoot().top
        val rows = list(TestTags.POST_DETAIL_LIST).fetchSemanticsNode().config
        assertTrue("above it is only what was above it", rows[SemanticsProperties.IndexForKey](target) == 22)
        assertTrue(cardIn(TestTags.POST_DETAIL_LIST, target).getBoundsInRoot().top - listTop < LIST_TOP_LIMIT)
    }

    @Test
    fun aSecondQuickTapOpensNothingMoreAndAFailedDetailComesWithARefresh() {
        val nexus = nexus(SyntheticNexus.Script(newPostsPerRefresh = 0))
        compose.setContent { PubkyTheme { PubkyApp(container = container(nexus)) } }
        show(TestTags.HOME_LIST, parent)
        cardIn(TestTags.HOME_LIST, parent).performTouchInput {
            click()
            advanceEventTime(60)
            click()
        }
        waitForDetail(parent)

        // A reply is not a post Home has, so a failed load leaves nothing to show in its place.
        val answer = nexus.replyIds(parent)[1]
        waitFor { hasKey(TestTags.POST_DETAIL_LIST, answer) }
        list(TestTags.POST_DETAIL_LIST).performScrollToKey(answer)
        nexus.script.postsToFail.set(1)
        nexus.script.repliesToFail.set(1)
        cardIn(TestTags.POST_DETAIL_LIST, answer).performClick()
        waitFor { exists(TestTags.POST_DETAIL_ERROR) && exists(TestTags.POST_DETAIL_REPLIES_ERROR) }
        val refresh = list(TestTags.POST_DETAIL_LIST).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnUiThread { refresh.action() }
        waitForDetail(answer)
        waitFor { exists(TestTags.POST_DETAIL_REPLIES_EMPTY) }

        back()
        waitForDetail(parent, scrolledTo = answer)
        back()
        cardIn(TestTags.HOME_LIST, parent).assertIsDisplayed()
    }

    /** What is the screen's own: its title and Back, what is above and under the post, and what it says when something fails. */
    @Test
    fun theScreenIsWholeAndInReachOnANarrowPhoneAtTwiceTheTextSize() {
        val nexus = nexus(SyntheticNexus.Script(newPostsPerRefresh = 0, failReplyPages = setOf(1, 2, 3)))
        val reader = checkNotNull(container(nexus).homeReader)
        fun holderOf(post: String) = post.split(':').let { (author, id) ->
            compose.runOnUiThread { PostDetailViewModel(reader, PostLink.Post(author, id), SavedStateHandle()) }
        }
        // A reply without replies.
        val answer = nexus.replyIds(parent)[1]
        nexus.script.postsToFail.set(1)
        nexus.script.repliesToFail.set(1)
        var holder by mutableStateOf(holderOf(answer))
        compose.setContent {
            DeviceConfigurationOverride(NARROW_WITH_LARGE_TEXT) {
                PubkyTheme { key(holder) { PostDetailHost(holder, reader.viewer, openPost = {}, openProfile = {}, back = {}) } }
            }
        }
        fun assertWhole(row: String, vararg tags: String) {
            list(TestTags.POST_DETAIL_LIST).performScrollToKey(row)
            compose.waitForIdle()
            for (tag in tags) assertTrue(tag, compose.assertTextsAreWhole(tag) > 0)
        }
        waitFor { exists(TestTags.POST_DETAIL_ERROR) && holder.state.value.repliesPhase is LoadPhase.Failed }
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).assertIsDisplayed().assertTouchable()
        assertWhole(ROW_POST, TestTags.POST_DETAIL_ERROR)
        assertWhole(ROW_STATUS, TestTags.POST_DETAIL_REPLIES_ERROR)

        compose.runOnUiThread { holder.refresh() }
        waitForDetail(answer)
        waitFor { exists(TestTags.POST_DETAIL_PARENT) && hasKey(TestTags.POST_DETAIL_LIST, ROW_STATUS) }
        assertWhole(ROW_POST, TestTags.POST_AUTHOR, TestTags.POST_TEXT)
        assertWhole(ROW_REPLIES, TestTags.POST_DETAIL_REPLIES)
        waitFor { holder.state.value.repliesPhase == LoadPhase.Loaded }
        assertWhole(ROW_STATUS, TestTags.POST_DETAIL_REPLIES_EMPTY)

        // The second page of the replies to this one fails, each time the end of the list asks for it.
        val long = holderOf(parent)
        compose.runOnUiThread { holder = long }
        val last = nexus.replyIds(parent)[49]
        waitFor { hasKey(TestTags.POST_DETAIL_LIST, last) }
        assertWhole(ROW_REPLIES, TestTags.POST_DETAIL_REPLIES)
        show(TestTags.POST_DETAIL_LIST, last)
        waitFor { hasKey(TestTags.POST_DETAIL_LIST, ROW_PAGING_ERROR) }
        assertWhole(ROW_PAGING_ERROR, TestTags.POST_DETAIL_PAGING_ERROR)
        compose.onNodeWithTag(TestTags.POST_DETAIL_PAGING_RETRY).assertIsDisplayed().assertTouchable()
    }

    // Helpers

    private fun nexus(script: SyntheticNexus.Script = SyntheticNexus.Script(newPostsPerRefresh = 0, failReplyPages = emptySet())) =
        SyntheticNexus(latencyMillis = 0, script = script)

    private fun container(nexus: SyntheticNexus) = AppContainer(syntheticHomeFeed(cacheRoot, nexus))

    private fun list(tag: String) = compose.onNodeWithTag(tag)

    private fun cardIn(list: String, id: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(TestTags.postCard(id)) and hasAnyAncestor(hasTestTag(list)))

    private fun placeholderIn(tag: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(TestTags.POST_TOMBSTONE) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun hasKey(list: String, key: Any): Boolean {
        val lists = compose.onAllNodesWithTag(list).fetchSemanticsNodes()
        return lists.size == 1 && lists.single().config[SemanticsProperties.IndexForKey](key) >= 0
    }

    /** Scrolls [list] to the post [id], through the post [after] when that ends the page before; where it then is. */
    private fun show(list: String, id: String, after: String? = null): Dp {
        if (after != null) {
            waitFor { hasKey(list, after) }
            list(list).performScrollToKey(after)
        }
        waitFor { hasKey(list, id) }
        list(list).performScrollToKey(id)
        compose.waitForIdle()
        return cardIn(list, id).getBoundsInRoot().top
    }

    /** Waits until the one detail on screen is [id]'s: its own card, unlike a reply's, opens nothing. */
    private fun waitForDetail(id: String, scrolledTo: String? = null) {
        val shown = scrolledTo?.let { hasTestTag(TestTags.postCard(it)) } ?: (hasTestTag(TestTags.postCard(id)) and hasNoClickAction())
        waitForDetailList()
        waitFor { compose.onAllNodes(shown and hasAnyAncestor(hasTestTag(TestTags.SCREEN_POST))).fetchSemanticsNodes().size == 1 }
        compose.waitForIdle()
    }

    /** Waits until a transition between two details has left one. */
    private fun waitForDetailList() = waitFor { compose.onAllNodesWithTag(TestTags.POST_DETAIL_LIST).fetchSemanticsNodes().size == 1 }

    private fun back() {
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
        compose.waitForIdle()
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        /** More than the list's top padding (12 dp), less than any row. */
        val LIST_TOP_LIMIT = Dp(16f)
    }
}
