package app.pubky.post

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.home.LoadPhase
import app.pubky.home.ScrollAnchor
import app.pubky.navigation.PubkyApp
import app.pubky.pictures.LocalPictures
import app.pubky.posttext.PostLink
import app.pubky.ui.NARROW_WITH_LARGE_TEXT
import app.pubky.ui.TestTags
import app.pubky.ui.assertTextsAreWhole
import app.pubky.ui.assertTouchable
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import app.pubky.ui.theme.Spacing
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * The longest articles there can be, on the debug build's synthetic Nexus: only what is near the screen is drawn and loaded, and an
 * article is still one card, read in order, that keeps its place.
 */
@RunWith(AndroidJUnit4::class)
class LongArticleJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "long-article-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(newPostsPerRefresh = 0), withLongArticles = true)
    private val container by lazy { AppContainer(syntheticHomeFeed(cacheRoot, nexus)) }
    private val list get() = compose.onNodeWithTag(TestTags.POST_DETAIL_LIST)

    @After
    fun deleteCache() {
        cacheRoot.deleteRecursively()
    }

    @Test
    fun onlyTheBlocksNearTheScreenAreDrawnAndOnlyTheirPicturesAskedFor() {
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        for ((number, last) in listOf(SyntheticNexus.LONG_TEXT to null, SyntheticNexus.LONG_LIST to 9_999, SyntheticNexus.LONG_PICTURES to 1_999)) {
            val post = open(number)
            assertTrue("$number: ${blocks().size}", blocks().size in 1..MOST_BLOCKS)
            val files = nexus.filesOf(post)
            if (files.isNotEmpty()) {
                waitFor { asked(files.first().path) }
                assertTrue(files.count { asked(it.path) } <= MOST_PICTURES)
            }

            if (last != null) scrollTo("article.$last") else scrollTo(ROW_ARTICLE_END)
            assertTrue("$number: ${blocks().size}", blocks().size in 1..MOST_BLOCKS)
            if (files.isNotEmpty()) {
                waitFor { asked(files.last().path) }
                assertTrue("none of those scrolled past", files.count { asked(it.path) } <= 2 * MOST_PICTURES)
            }
            compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
            waitFor { exists(TestTags.SCREEN_HOME) && !exists(TestTags.SCREEN_POST) }
        }
    }

    @Test
    fun anArticleIsOneCardWithoutSeamsReadFromItsAuthorToItsCounts() {
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
        val post = open(SyntheticNexus.LONG_TEXT)
        // Until then the cover holds a spinner, which is an accessibility item of its own.
        waitFor {
            compose.onAllNodes(hasTestTag(TestTags.PICTURE_LOADED) and hasAnyAncestor(hasTestTag(TestTags.ARTICLE_COVER)), useUnmergedTree = true)
                .fetchSemanticsNodes().size == 1
        }
        val read = tagsIn(list.fetchSemanticsNode())
        val start = listOf(TestTags.postCard(post), TestTags.ARTICLE_TITLE, TestTags.ARTICLE_COVER, TestTags.articleBlock(0), TestTags.articleBlock(1))
        assertEquals(start, read.take(start.size))
        val counts = context.resources.getQuantityString(R.plurals.post_a11y_replies, 0, 0)
        val card = compose.onNodeWithTag(TestTags.postCard(post)).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertEquals("the author first, the counts last", listOf(SyntheticNexus.BO.name, true), listOf(card.first(), counts in card.last()))

        // In the card's padding nothing is drawn but its surface: also between two blocks and at the edges of the screen.
        scrollTo("article.20")
        val pixels = list.captureToImage().toPixelMap()
        val x = with(compose.density) { (LIST_PADDING + CARD_PADDING / 2).roundToPx() }
        for (y in 0 until pixels.height) assertEquals("at $y", PubkyColors.Card, pixels[x, y])

        scrollTo(ROW_ARTICLE_END)
        compose.onNodeWithTag(TestTags.ARTICLE_END).assertIsDisplayed()
        val end = compose.onNodeWithTag(TestTags.ARTICLE_END).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertTrue("$end", counts in end.last())
    }

    @Test
    fun aRecreationKeepsThePlaceInTheMiddleOfAnArticleAndAsksForNothing() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container = container) } }
        open(SyntheticNexus.LONG_LIST)
        scrollTo("article.5000")
        val top = block(5_000).getBoundsInRoot().top
        val requests = nexus.requests.size

        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.articleBlock(5_000)) }
        assertEquals(top, block(5_000).getBoundsInRoot().top)
        assertEquals(requests, nexus.requests.size)
    }

    /** Process death as the screen sees it: a new holder over the saved state of the one before. */
    @Test
    fun aHolderRebuiltAfterProcessDeathReturnsToTheBlockBeingRead() {
        val reader = checkNotNull(container.homeReader)
        val (author, id) = SyntheticNexus.compositeId(SyntheticNexus.BO, SyntheticNexus.LONG_LIST).split(':')
        val holder = compose.runOnUiThread {
            val saved = SavedStateHandle()
            PostDetailViewModel(reader, PostLink.Post(author, id), saved).onScrolled(ScrollAnchor("article.5000", 0))
            PostDetailViewModel(reader, PostLink.Post(author, id), saved)
        }
        compose.setContent { PubkyTheme { PostDetailHost(holder, reader.viewer, openPost = {}, openProfile = {}, back = {}) } }

        waitFor { compose.runOnUiThread { holder.restoredAnchor } == null && exists(TestTags.articleBlock(5_000)) }
        compose.waitForIdle()
        // In whole pixels, as it is laid out.
        with(compose.density) {
            assertEquals(LIST_TOP.roundToPx(), (block(5_000).getBoundsInRoot().top - list.getBoundsInRoot().top).roundToPx())
        }
    }

    /** As offline with the article on disk and its replies not. */
    @Test
    fun aPlaceInAnArticleIsReturnedToAndKeptWhenItsRepliesFail() {
        val reader = checkNotNull(container.homeReader)
        val (author, id) = SyntheticNexus.compositeId(SyntheticNexus.BO, SyntheticNexus.LONG_LIST).split(':')
        val saved = SavedStateHandle()
        nexus.script.repliesToFail.set(1)
        val holder = compose.runOnUiThread {
            PostDetailViewModel(reader, PostLink.Post(author, id), saved).onScrolled(ScrollAnchor("article.5000", 0))
            PostDetailViewModel(reader, PostLink.Post(author, id), saved)
        }
        fun recorded() = compose.runOnUiThread { PostDetailViewModel(reader, PostLink.Post(author, id), saved).restoredAnchor?.postId }
        compose.setContent { PubkyTheme { PostDetailHost(holder, reader.viewer, openPost = {}, openProfile = {}, back = {}) } }
        waitFor { compose.runOnUiThread { holder.restoredAnchor } == null && exists(TestTags.articleBlock(5_000)) }
        waitFor { holder.state.value.repliesPhase is LoadPhase.Failed }

        scrollTo("article.6000")
        waitFor { recorded() == "article.6000" }
        val top = block(6_000).getBoundsInRoot().top

        compose.runOnUiThread { holder.refresh() }
        waitFor { holder.state.value.repliesPhase == LoadPhase.Loaded }
        compose.waitForIdle()
        assertEquals(top, block(6_000).getBoundsInRoot().top)
        assertEquals("article.6000", recorded())
    }

    /** Of the article with every kind of block. */
    @Test
    fun everyBlockIsWholeOnANarrowPhoneAtTwiceTheTextSize() {
        val reader = checkNotNull(container.homeReader)
        val article = listOf(SyntheticNexus.ADA, SyntheticNexus.BO, SyntheticNexus.CY).map { SyntheticNexus.compositeId(it, 24) }.single { it in nexus.compositeIds }
        val (author, id) = article.split(':')
        val holder = compose.runOnUiThread { PostDetailViewModel(reader, PostLink.Post(author, id), SavedStateHandle()) }
        compose.setContent {
            DeviceConfigurationOverride(NARROW_WITH_LARGE_TEXT) {
                CompositionLocalProvider(LocalPictures provides container.pictures(context)) {
                    PubkyTheme { PostDetailHost(holder, reader.viewer, openPost = {}, openProfile = {}, back = {}) }
                }
            }
        }
        waitFor { hasKey(TestTags.POST_DETAIL_LIST, ROW_ARTICLE_END) }
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).assertIsDisplayed().assertTouchable()
        scrollTo(ROW_POST)
        for (tag in listOf(TestTags.POST_AUTHOR, TestTags.ARTICLE_TITLE)) assertEquals(tag, 1, compose.assertTextsAreWhole(tag))
        val screen = list.getUnclippedBoundsInRoot()
        var texts = 0
        // More than it has.
        for (block in (0 until 40).filter { hasKey(TestTags.POST_DETAIL_LIST, "article.$it") }) {
            scrollTo("article.$block")
            texts += compose.assertTextsAreWhole(TestTags.articleBlock(block))
            val shown = block(block).getUnclippedBoundsInRoot()
            assertTrue("$block: $shown in $screen", shown.left >= screen.left && shown.right <= screen.right)
        }
        assertTrue("two paragraphs, two headings, four items, a quote and code: $texts", texts >= 10)
        scrollTo(ROW_ARTICLE_END)
        assertTrue(compose.assertTextsAreWhole(TestTags.ARTICLE_END) > 0)
    }

    /** Opens the article [number] from Home; its composite id. */
    private fun open(number: Int): String {
        val post = SyntheticNexus.compositeId(SyntheticNexus.BO, number)
        waitFor { hasKey(TestTags.HOME_LIST, post) }
        compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(post)
        compose.onNode(hasTestTag(TestTags.postCard(post)) and hasAnyAncestor(hasTestTag(TestTags.HOME_LIST))).performClick()
        waitFor { exists(TestTags.articleBlock(0)) && !exists(TestTags.SCREEN_HOME) }
        compose.waitForIdle()
        return post
    }

    private fun scrollTo(row: String) {
        list.performScrollToKey(row)
        compose.waitForIdle()
    }

    private fun block(index: Int) = compose.onNodeWithTag(TestTags.articleBlock(index))

    /** Every block that is composed, on screen or not. */
    private fun blocks() = compose.onAllNodes(
        SemanticsMatcher("a block") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(BLOCK) == true },
        useUnmergedTree = true,
    ).fetchSemanticsNodes()

    /** The tags of the accessibility items under [node], in the order they are read. */
    private fun tagsIn(node: SemanticsNode): List<String> =
        node.children.flatMap { listOfNotNull(it.config.getOrNull(SemanticsProperties.TestTag)) + tagsIn(it) }

    private fun asked(path: String): Boolean = synchronized(nexus.pictures.requests) { nexus.pictures.requests.any { path in it } }

    private fun hasKey(list: String, key: Any): Boolean = compose.onAllNodesWithTag(list).fetchSemanticsNodes()
        .singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key)?.let { it >= 0 } == true

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        val BLOCK = TestTags.articleBlock(0).removeSuffix("0")

        /** A tall screen of the shortest blocks (36 dp a row), and of pictures, with what the list prepares beyond it. */
        const val MOST_BLOCKS = 60
        const val MOST_PICTURES = 12

        // PostDetailScreen's list and the card.
        val LIST_TOP = Spacing.s3
        val LIST_PADDING = Spacing.s4
        val CARD_PADDING = Spacing.s6
    }
}
