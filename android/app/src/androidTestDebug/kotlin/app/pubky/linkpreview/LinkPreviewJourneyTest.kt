package app.pubky.linkpreview

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.compose.ComposeContext
import app.pubky.compose.ComposerContent
import app.pubky.compose.ComposerPickers
import app.pubky.compose.ComposerRig
import app.pubky.debug.SyntheticLinks
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.home.INERT_LINKS
import app.pubky.home.assertShownWhole
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.LocalPictures
import app.pubky.pictures.PictureRequest
import app.pubky.posttext.WebUrl
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/**
 * The cards of web links in Home and in the composer, on the debug build's synthetic feed (iOS `LinkPreviewUITests`). Every activity the app tries
 * to start is caught by the test's monitor and never launched, so nothing leaves the app.
 */
@RunWith(AndroidJUnit4::class)
class LinkPreviewJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val cacheRoot = File(context.cacheDir, "link-previews-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 0),
        withLinks = true,
    )
    private var rig: ComposerRig? = null
    private val started: MutableList<Intent> = Collections.synchronizedList(mutableListOf())
    private val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
            started += intent
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }

    private val page = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.LINK_TO_PAGE)
    private val picture = SyntheticNexus.compositeId(SyntheticNexus.BO, SyntheticNexus.LINK_TO_PICTURE)
    private val unknown = SyntheticNexus.compositeId(SyntheticNexus.CY, SyntheticNexus.LINK_TO_NOTHING)
    private val pageSaid = context.getString(R.string.link_preview_a11y_page, "${SyntheticLinks.PAGE_TITLE}, news.example.com")

    @Before
    fun catchIntents() = instrumentation.addMonitor(monitor)

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(monitor)
        rig?.close()
        cacheRoot.deleteRecursively()
    }

    @Test
    fun aPageAPictureAndAnUnknownLinkHaveTheirCardsAndATapAsksBeforeLeaving() {
        show()
        showPost(page)
        waitFor { pageSaid in spoken(page) && hasPicture(page) }
        assertEquals(1, pictureRequests(SyntheticLinks.PAGE_PICTURE))
        showPost(picture)
        waitFor { context.getString(R.string.link_preview_a11y_image, "pictures.example.com") in spoken(picture) }
        waitFor { hasPicture(picture) }
        assertEquals(1, pictureRequests(SyntheticLinks.PICTURE))
        showPost(unknown)
        waitFor { context.getString(R.string.link_preview_a11y_link, "unknown.example.com") in spoken(unknown) }
        // The post's card stays one item, whose one action for the link is its text's.
        val open = context.getString(R.string.post_a11y_open_link, "unknown.example.com")
        assertEquals(1, card(unknown).fetchSemanticsNode().config[SemanticsActions.CustomActions].count { it.label == open })

        // Back at the first: as it was, and nothing is asked again.
        for ((id, address) in listOf(page to SyntheticLinks.PAGE, picture to SyntheticLinks.PICTURE, unknown to SyntheticLinks.UNKNOWN)) {
            showPost(id)
            previewOf(id).performClick()
            waitFor { exists(TestTags.LEAVE_ADDRESS) }
            compose.onNodeWithTag(TestTags.LEAVE_ADDRESS).assertTextEquals(address)
            assertFalse("the post does not open", exists(TestTags.SCREEN_POST))
            compose.onNodeWithTag(TestTags.LEAVE_CANCEL).performClick()
            waitFor { !exists(TestTags.LEAVE_ADDRESS) }
            assertEquals("the page is asked of the proxy, once", 1, asked(address))
        }
        assertTrue(exists(TestTags.SCREEN_HOME))
        assertEquals("nothing opens before the reader says so", emptyList<Intent>(), started.toList())
    }

    @Test
    fun theCardsStayInsideANarrowScreenAtTwiceTheFontSize() {
        show(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f))
        showPost(page)
        waitFor { pageSaid in spoken(page) }
        assertShownWhole(textsOf(page).first().layout())
        showPost(picture)
        waitFor { pictureRequests(SyntheticLinks.PICTURE) == 1 }
        showPost(unknown)
        waitFor { context.getString(R.string.link_preview_a11y_link, "unknown.example.com") in spoken(unknown) }
        for (id in listOf(page, picture, unknown)) {
            showPost(id)
            val post = card(id).fetchSemanticsNode()
            val preview = previewOf(id).fetchSemanticsNode()
            val left = preview.positionInRoot.x
            assertTrue("$left", left >= post.positionInRoot.x && left + preview.size.width <= post.positionInRoot.x + post.size.width)
            for (text in textsOf(id)) {
                val top = text.positionInRoot.y - preview.positionInRoot.y
                assertTrue("$top", top >= 0 && top + text.size.height <= preview.size.height)
                assertTrue(text.positionInRoot.x + text.size.width <= left + preview.size.width)
            }
        }
        showPost(unknown)
        previewOf(unknown).performClick()
        waitFor { exists(TestTags.LEAVE_ADDRESS) }
        assertFalse(exists(TestTags.SCREEN_POST))
    }

    /** What a list needs so as not to move: a card that comes back has its final size at once. */
    @Test
    fun whatIsRememberedIsThereInTheFirstFrame() {
        val pictures = AppContainer(syntheticHomeFeed(cacheRoot, nexus)).pictures(context)
        val previews = checkNotNull(checkNotNull(pictures).linkPreviews)
        val links = listOf(SyntheticLinks.PAGE, SyntheticLinks.PICTURE, SyntheticLinks.UNKNOWN).map { checkNotNull(WebUrl.parse(it)) }
        val requests = listOf(SyntheticLinks.PAGE_PICTURE, SyntheticLinks.PICTURE)
            .map { PictureRequest.of(it, 384f, context.resources.displayMetrics.density, isOfLink = true) }
        runBlocking {
            for (link in links) previews.load(link)
            for (request in requests) assertNotNull(pictures.load(request))
        }
        val sizes = links.associateWith { mutableListOf<IntSize>() }
        compose.setContent {
            CompositionLocalProvider(LocalPictures provides pictures) {
                PubkyTheme {
                    Column {
                        for (link in links) Box(Modifier.onSizeChanged { sizes.getValue(link) += it }) { LinkPreviewCard(link, INERT_LINKS) }
                    }
                }
            }
        }
        compose.waitForIdle()
        for (link in links) assertEquals("$sizes", 1, sizes.getValue(link).size)

        // A sign-out leaves none of it, and what comes next is asked for anew.
        runBlocking { pictures.removeAll() }
        for (link in links) assertNull(previews.cached(link))
        assertNull(pictures.shape(SyntheticLinks.PICTURE, isOfLink = true))
        pictures.open()
        // The very requests loaded before: another size would be another entry in memory.
        for (request in requests) assertNull(pictures.cached(request))
        assertNotNull(runBlocking { pictures.load(requests.last()) })
        assertEquals("neither from memory nor from the disk", 2, pictureRequests(SyntheticLinks.PICTURE))
        assertNull("no other picture may come from there", runBlocking { pictures.load(PictureRequest(SyntheticLinks.PICTURE, 256)) })
    }

    @Test
    fun theComposerShowsASmallCardForThePostAnswered() = assertSmallCard(TestTags.COMPOSER_PARENT) { ComposeContext.Reply(it) }

    @Test
    fun theComposerShowsASmallCardForThePostQuoted() = assertSmallCard(TestTags.COMPOSER_REPOST_PREVIEW) { ComposeContext.Repost(it) }

    @Test
    fun aVideoInThePostAnsweredHasAPlayTriangle() {
        val video = SyntheticNexus.compositeId(SyntheticNexus.OUTSIDER, OUTSIDE_VIDEO)
        compose(ComposerRig { ComposeContext.Reply(post(video)) })
        waitFor { inside(TestTags.COMPOSER_PARENT, TestTags.COMPOSER_PARENT_VIDEO).size == 1 }
    }

    private fun assertSmallCard(preview: String, answering: (TimelinePost) -> ComposeContext) {
        val shown = ComposerRig { answering(post(page)) }
        compose(shown)
        waitFor { inside(preview, TestTags.POST_LINK_PREVIEW).size == 1 && synchronized(shown.nexus.links.pictureRequests) { shown.nexus.links.pictureRequests.size } == 1 }
        val card = inside(preview, TestTags.POST_LINK_PREVIEW).single()
        val tallest = with(card.layoutInfo.density) { 120.dp.roundToPx() }
        assertTrue("${card.size}, with its picture beside the words", card.size.height <= tallest)
        val said = compose.onNodeWithTag(preview).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].first()
        assertTrue(said, context.getString(R.string.link_preview_a11y_link, "news.example.com") in said)
        compose.onNodeWithTag(preview).performClick()
        compose.waitForIdle()
        assertFalse("it is there to look at", exists(TestTags.LEAVE_ADDRESS))
        assertEquals(emptyList<Intent>(), started.toList())
    }

    private fun compose(shown: ComposerRig) {
        rig = shown
        compose.setContent { WithoutDeviceKeyboard { shown.Around { ComposerContent(shown.model, ComposerPickers({}, {}), cancel = {}) } } }
        waitFor { exists(TestTags.COMPOSER_TEXT) }
    }

    private fun show(size: DeviceConfigurationOverride? = null) {
        val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
        compose.setContent {
            if (size == null) {
                PubkyTheme { PubkyApp(container = container) }
            } else {
                DeviceConfigurationOverride(size) { PubkyTheme { PubkyApp(container = container) } }
            }
        }
    }

    /** Scrolls to the post [id], showing the last post listed until its page has come. */
    private fun showPost(id: String) {
        waitFor { indexOf(id) >= 0 || indexOf(FIRST_PAGE_END) >= 0 }
        if (indexOf(id) < 0) {
            list().performScrollToKey(FIRST_PAGE_END)
            waitFor { indexOf(id) >= 0 }
        }
        list().performScrollToKey(id)
        compose.waitForIdle()
    }

    private fun list() = compose.onNodeWithTag(TestTags.HOME_LIST)

    private fun card(id: String) = compose.onNodeWithTag(TestTags.postCard(id))

    private fun spoken(id: String): List<String> = card(id).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }

    private fun previewOf(id: String) =
        compose.onNode(hasTestTag(TestTags.POST_LINK_PREVIEW) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true)

    /** Whether the card of the link in the post [id] draws its picture, which has then been decoded. */
    private fun hasPicture(id: String): Boolean = compose.onAllNodes(
        hasTestTag(TestTags.PICTURE_LOADED) and hasAnyAncestor(hasTestTag(TestTags.POST_LINK_PREVIEW)) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))),
        useUnmergedTree = true,
    ).fetchSemanticsNodes().size == 1

    /** The texts of the card of the link in the post [id], from the top. */
    private fun textsOf(id: String): List<SemanticsNode> = compose.onAllNodes(
        SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag(TestTags.POST_LINK_PREVIEW)) and
            hasAnyAncestor(hasTestTag(TestTags.postCard(id))),
        useUnmergedTree = true,
    ).fetchSemanticsNodes()

    private fun SemanticsNode.layout(): TextLayoutResult =
        mutableListOf<TextLayoutResult>().also { compose.runOnUiThread { config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) } }.single()

    private fun inside(outer: String, tag: String): List<SemanticsNode> =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(outer)), useUnmergedTree = true).fetchSemanticsNodes()

    private fun asked(address: String): Int = synchronized(nexus.links.requests) { nexus.links.requests.count { it == address } }

    private fun pictureRequests(address: String): Int = synchronized(nexus.links.pictureRequests) { nexus.links.pictureRequests.count { it == address } }

    private fun indexOf(key: Any): Int =
        compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.IndexForKey)?.invoke(key) ?: -1

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        val FIRST_PAGE_END = SyntheticNexus.compositeId(SyntheticNexus.ADA, 10)

        /** The second of the posts from outside the network: a video. */
        const val OUTSIDE_VIDEO = 702
    }
}
