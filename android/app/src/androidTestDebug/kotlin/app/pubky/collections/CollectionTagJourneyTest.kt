package app.pubky.collections

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.home.TagStyle
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.openPost
import app.pubky.post.ROW_POST
import app.pubky.posttext.PostLink
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Tagging a collection from its card, in a list, on its own page and in a repost, and what else a tap on that card does, over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class CollectionTagJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "collection-tag-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))
    private lateinit var navigation: NavHostController

    /** At the size and font scale of [show]. */
    private lateinit var measurer: TextMeasurer
    private lateinit var density: Density

    /** Ada's, tagged "gathered" by the viewer and somebody else. */
    private val collection = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.COLLECTIONS_FROM + 1)

    /** Hers too, with one post, no description and no tags. */
    private val untagged = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.COLLECTIONS_FROM + 2)

    /** Bo's repost of [collection]. */
    private val repost = SyntheticNexus.compositeId(SyntheticNexus.BO, 40)

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun aTagIsRemovedAndAnotherAddedInAListAndBothAreSoOnThePage() {
        show()
        openCollections()
        assertEquals(phrase(GATHERED, 2), chip(collection, GATHERED))
        tap(collection, TestTags.tagChip(GATHERED))
        waitFor { chip(collection, GATHERED) == phrase(GATHERED, 1) }
        waitFor { writes.deleted.isNotEmpty() }
        assertInList()

        add(collection, " Read-Later ", shownAs = "read-later")
        assertInList()
        waitFor { writes.sent.size == 1 }
        val (address, tag) = writes.sent.single()
        assertTrue("/tags/" in address && collection.substringAfter(':') in tag)

        openPage(collection)
        assertEquals(phrase(GATHERED, 1), chip(collection, GATHERED))
        tap(collection, TestTags.tagChip("read-later"))
        waitFor { chip(collection, "read-later") == null }
        tap(collection, TestTags.tagChip(GATHERED))
        waitFor { chip(collection, GATHERED) == phrase(GATHERED, 2) }
        assertFalse(exists(TestTags.WRITE_ERROR))
    }

    @Test
    fun aRefusedTagGoesBackAndSaysSo() {
        show()
        openCollections()
        writes.script = ScriptedWrites.Script.FAIL_TAGS
        tap(collection, TestTags.tagChip(GATHERED))
        waitFor { exists(TestTags.WRITE_ERROR) }
        assertEquals(phrase(GATHERED, 2), chip(collection, GATHERED))
        writes.script = ScriptedWrites.Script.SUCCESS
        tap(collection, TestTags.tagChip(GATHERED))
        waitFor { chip(collection, GATHERED) == phrase(GATHERED, 1) && !exists(TestTags.WRITE_ERROR) }
    }

    @Test
    fun onItsPageTheChipsStayOnOneRowThatScrolls() {
        show(NARROW_AND_LARGE)
        openPage(collection)
        add(collection, "one-more-label")
        val row = node(TestTags.TAG_ROW)
        val gathered = within(collection, TestTags.tagChip(GATHERED))
        val plus = within(collection, TestTags.TAG_ADD)

        gathered.performScrollTo()
        compose.waitForIdle()
        val shown = row.getUnclippedBoundsInRoot()
        assertTrue("$shown", shown.left >= 0.dp && shown.right <= 320.dp)
        assertTrue(gathered.getUnclippedBoundsInRoot().left >= shown.left - 1.dp)
        assertTrue("the last is out of sight", plus.getUnclippedBoundsInRoot().right > shown.right + 1.dp)
        assertTrue("on one row", plus.getUnclippedBoundsInRoot().top < gathered.getUnclippedBoundsInRoot().bottom)

        plus.performScrollTo()
        compose.waitForIdle()
        assertTrue(plus.getUnclippedBoundsInRoot().right <= shown.right + 1.dp)
        assertTrue("the first has gone", gathered.getUnclippedBoundsInRoot().left < shown.left - 1.dp)

        // The row is an item that says its tags. Without that the card itself would be said to scroll.
        assertEquals(listOf(phrase(GATHERED, 2), phrase("one-more-label", 1)), row.fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text })
        assertFalse(SemanticsProperties.HorizontalScrollAxisRange in card(collection).fetchSemanticsNode().config)
    }

    /** The row with the "+" alone is no item: TalkBack would stop at one that says nothing. */
    @Test
    fun onThePageOfAnUntaggedCollectionTheRowIsAnItemOnlyWhileItHasATag() {
        show(NARROW_AND_LARGE)
        openPage(untagged)
        fun assertNoRow() {
            assertTrue("the + is there", within(untagged, TestTags.TAG_ADD).isThere())
            assertFalse(exists(TestTags.TAG_ROW))
            val items = compose.onAllNodes(hasAnyAncestor(hasTestTag(TestTags.postCard(untagged)))).fetchSemanticsNodes().map { it.config }
            for (item in items) assertTrue("$item says nothing", SemanticsProperties.Text in item || SemanticsProperties.ContentDescription in item)
            assertFalse(SemanticsProperties.HorizontalScrollAxisRange in card(untagged).fetchSemanticsNode().config)
        }
        assertNoRow()
        tap(untagged, TestTags.TAG_ADD)
        waitFor { exists(TestTags.TAG_FIELD) }
        assertFalse("nor around the field", exists(TestTags.TAG_ROW))
        node(TestTags.TAG_CANCEL).performScrollTo().performClick()
        waitFor { !exists(TestTags.TAG_FIELD) }

        add(untagged, "first")
        assertEquals(listOf(phrase("first", 1)), node(TestTags.TAG_ROW).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text })
        assertFalse(SemanticsProperties.HorizontalScrollAxisRange in card(untagged).fetchSemanticsNode().config)
        tap(untagged, TestTags.tagChip("first"))
        waitFor { chip(untagged, "first") == null }
        assertNoRow()
    }

    /** What is drawn, where the other tests read what is said: a chip is as wide as its label and count, and at most as the row. */
    @Test
    fun onItsPageEachChipHasRoomForItsLabel() {
        show(NARROW_AND_LARGE)
        openPage(collection)
        val long = "w".repeat(20)
        add(collection, long)
        val row = node(TestTags.TAG_ROW).getUnclippedBoundsInRoot().width
        assertTrue("$row", row > 200.dp && row <= 320.dp)
        val short = compose.runOnIdle { chipWidth(GATHERED, 2) }
        assertTrue("$short is less than the row", short < row)
        assertEquals(short.value, widthOf(GATHERED), 2f)
        assertTrue("longer than the row", compose.runOnIdle { chipWidth(long, 1) } > row)
        assertEquals("cut to the row", row.value, widthOf(long), 2f)
    }

    /** Drawn, in dp. */
    private fun widthOf(label: String): Float =
        within(collection, TestTags.tagChip(label)).performScrollTo().getUnclippedBoundsInRoot().width.value

    /** How wide the chip has to be to show all of [label]: 12 dp on either side and 6 dp between it and the [count]. */
    private fun chipWidth(label: String, count: Int): Dp {
        val texts = measurer.measure(label, TagStyle, maxLines = 1).size.width +
            measurer.measure(count.toString(), TagStyle.copy(fontWeight = FontWeight.Medium), maxLines = 1).size.width
        return with(density) { texts.toDp() } + 30.dp
    }

    @Test
    fun inAListAtTheLargestTextOnTheNarrowestScreenTheChipsWrapInsideTheCard() {
        show(NARROW_AND_LARGE)
        openCollections()
        add(collection, "one-more-label")
        val card = card(collection).getUnclippedBoundsInRoot()
        val tags = listOf(TestTags.tagChip(GATHERED), TestTags.tagChip("one-more-label"), TestTags.TAG_ADD)
        for (tag in tags) {
            val bounds = within(collection, tag).performScrollTo().getUnclippedBoundsInRoot()
            assertTrue("$tag $bounds", bounds.width >= 47.dp && bounds.height >= 47.dp)
            assertTrue("$tag $bounds in $card", bounds.left >= card.left && bounds.right <= card.right)
        }
        val (first, second) = tags.map { within(collection, it).getUnclippedBoundsInRoot() }
        assertTrue("$first, $second", second.top >= first.bottom - 1.dp)
        assertInList()
    }

    /** TalkBack opens the panel with an action of the card and finds its field and chips after it, each an item of its own. */
    @Test
    fun theCardOffersItsTagsAsAnActionInAListAndOnItsPage() {
        show()
        openCollections()
        val owner = context.getString(R.string.post_a11y_open_profile, SyntheticNexus.ADA.name)
        val open = context.getString(R.string.collection_a11y_show_tags)
        val close = context.getString(R.string.collection_a11y_hide_tags)
        assertEquals(listOf(open, owner), labels(collection))
        act(collection, open)
        waitFor { exists(TestTags.profileTagLabel(GATHERED)) }
        assertEquals(listOf(close, owner), labels(collection))
        node(TestTags.TAG_FIELD).performScrollTo()
        node(TestTags.profileTagLabel(GATHERED)).assertIsSelected().performClick()
        waitFor { !isSelected(TestTags.profileTagLabel(GATHERED)) }
        assertInList()
        act(collection, close)
        waitFor { !exists(TestTags.TAG_FIELD) && chip(collection, GATHERED) == phrase(GATHERED, 1) }

        openPage(collection)
        assertEquals(listOf(open, owner), labels(collection))
        assertTrue("Follow stays an item of its own", exists(TestTags.COLLECTION_FOLLOW))
        act(collection, open)
        waitFor { exists(TestTags.profileTagLabel(GATHERED)) }
        assertFalse("in place of the row", exists(TestTags.TAG_ROW))
        node(TestTags.profileTagLabel(GATHERED)).performScrollTo().assertIsNotSelected().performClick()
        waitFor { isSelected(TestTags.profileTagLabel(GATHERED)) }
        assertTrue(exists(TestTags.COLLECTION_FOLLOW))
    }

    /** The repost has tags of its own, so the two actions are called differently. */
    @Test
    fun inARepostTheCollectionIsTaggedAndNotTheRepost() {
        show()
        openPage(repost)
        val post = context.getString(R.string.post_a11y_show_tags)
        val inside = context.getString(R.string.collection_a11y_show_tags)
        assertEquals(1, labels(repost).count { it == post })
        assertEquals(1, labels(repost).count { it == inside })
        tap(repost, TestTags.tagChip(GATHERED))
        waitFor { chip(repost, GATHERED) == phrase(GATHERED, 1) }
        waitFor { writes.deleted.isNotEmpty() }
        assertTrue("the collection did not open", exists(TestTags.postCard(repost)))
        act(repost, inside)
        waitFor { exists(TestTags.profileTagLabel(GATHERED)) }
        node(TestTags.profileTagLabel(GATHERED)).assertIsNotSelected()
        assertEquals(1, labels(repost).count { it == context.getString(R.string.collection_a11y_hide_tags) })
        assertEquals("the repost's own panel is closed", 1, labels(repost).count { it == post })
    }

    @Test
    fun withoutAWayToWriteItsTagsAreLabels() {
        compose.setContent { PubkyTheme { PubkyApp(container.feed(context), rememberNavController().also { navigation = it }, composers = null) } }
        waitFor { exists(TestTags.HOME_LIST) }
        for (id in listOf(collection, repost)) {
            openPage(id)
            for (tag in listOf(TestTags.tagChip(GATHERED), TestTags.TAG_ADD, TestTags.TAG_ROW)) assertFalse(tag, within(id, tag).isThere())
            assertTrue(phrase(GATHERED, 2) in card(id).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text })
            assertFalse(context.getString(R.string.collection_a11y_show_tags) in labels(id))
        }
    }

    @Test
    fun theMiddleOfACardOpensTheCollection() = middleOpens(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 720.dp)))

    @Test
    fun theMiddleOfACardOpensTheCollectionAtTheLargestTextOnTheNarrowestScreen() = middleOpens(NARROW_AND_LARGE)

    @Test
    fun theMiddleOfACardOpensTheCollectionInLandscape() = middleOpens(DeviceConfigurationOverride.ForcedSize(DpSize(800.dp, 480.dp)))

    /** Of one with a description and tags, and of one with neither, whose owner's picture is near its middle. */
    private fun middleOpens(size: DeviceConfigurationOverride) {
        show(size)
        for (id in listOf(collection, untagged)) {
            openCollections(id)
            card(id).performClick()
            waitFor { exists(TestTags.POST_DETAIL_LIST) || exists(TestTags.SCREEN_USER_PROFILE) }
            assertFalse("the owner of $id opened", exists(TestTags.SCREEN_USER_PROFILE))
            goBack()
        }
    }

    /** 48 dp high, and as wide as the picture with the 8 dp on either side of it. */
    @Test
    fun onlyATapOnTheOwnersPictureOrRightBesideItOpensTheOwner() {
        show()
        openCollections()
        val beside = listOf(Offset(18f, 0f) to true, Offset(-18f, 0f) to true, Offset(0f, 22f) to true, Offset(0f, -22f) to true)
        // Within the 48 dp that Compose gives a control by itself.
        val past = listOf(Offset(22f, 0f) to false, Offset(-22f, 0f) to false)
        for ((offset, opensOwner) in beside + past) {
            // In dp, from the middle of the picture.
            within(collection, TestTags.COLLECTION_OWNER).performTouchInput { click(center + offset * density) }
            waitFor { exists(TestTags.POST_DETAIL_LIST) || exists(TestTags.SCREEN_USER_PROFILE) }
            assertEquals("$offset", opensOwner, exists(TestTags.SCREEN_USER_PROFILE))
            goBack()
        }
    }

    private fun goBack() {
        compose.runOnUiThread { navigation.popBackStack() }
        waitFor { exists(TestTags.COLLECTIONS_LIST) && !exists(TestTags.POST_DETAIL_LIST) && !exists(TestTags.SCREEN_USER_PROFILE) }
        compose.waitForIdle()
    }

    private fun show(size: DeviceConfigurationOverride = DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 720.dp))) {
        compose.setContent {
            navigation = rememberNavController()
            DeviceConfigurationOverride(size) {
                measurer = rememberTextMeasurer()
                density = LocalDensity.current
                WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, navigation) } }
            }
        }
        waitFor { exists(TestTags.HOME_LIST) }
    }

    /** The destination with the card of [id] in view. */
    private fun openCollections(id: String = collection) {
        val row = "${TestTags.COLLECTIONS_DISCOVER}:$id"
        if (!exists(TestTags.COLLECTIONS_LIST)) node(TestTags.TAB_COLLECTIONS).performClick()
        waitFor { exists(TestTags.COLLECTIONS_LIST) }
        waitFor { node(TestTags.COLLECTIONS_LIST).fetchSemanticsNode().config[SemanticsProperties.IndexForKey](row) >= 0 }
        node(TestTags.COLLECTIONS_LIST).performScrollToKey(row)
        compose.waitForIdle()
    }

    /** The own screen of the post [id], whose card is there too. */
    private fun openPage(id: String) {
        val (author, post) = id.split(':')
        compose.runOnUiThread { navigation.openPost(PostLink.Post(author, post)) }
        // Those left behind go once the new screen is all there.
        waitFor {
            compose.onAllNodesWithTag(TestTags.POST_DETAIL_LIST).fetchSemanticsNodes().size == 1 && !exists(TestTags.COLLECTIONS_LIST) && !exists(TestTags.HOME_LIST) &&
                compose.onAllNodesWithTag(TestTags.postCard(id)).fetchSemanticsNodes().size == 1
        }
        node(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_POST)
        compose.waitForIdle()
    }

    /** By the "+", which is gone while the field is there. */
    private fun add(id: String, typed: String, shownAs: String = typed) {
        tap(id, TestTags.TAG_ADD)
        waitFor { exists(TestTags.TAG_FIELD) }
        node(TestTags.TAG_FIELD).assertIsFocused().performTextInput(typed)
        node(TestTags.TAG_FIELD).performImeAction()
        waitFor { chip(id, shownAs) == phrase(shownAs, 1) && !exists(TestTags.TAG_FIELD) }
        compose.waitForIdle()
    }

    /** A control of the card [id], which has no semantics but its tag and text: tapped where it is, after bringing it into view. */
    private fun tap(id: String, tag: String) {
        within(id, tag).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun assertInList() {
        compose.waitForIdle()
        assertTrue("the collection did not open", exists(TestTags.COLLECTIONS_LIST) && !exists(TestTags.POST_DETAIL_LIST))
    }

    private fun act(id: String, label: String) {
        val action = card(id).fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == label }
        compose.runOnUiThread { action.action() }
        compose.waitForIdle()
    }

    private fun labels(id: String) = card(id).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

    private fun isSelected(tag: String) = node(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected) == true

    private fun card(id: String) = node(TestTags.postCard(id))

    private fun within(id: String, tag: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true)

    private fun SemanticsNodeInteraction.isThere() = runCatching { fetchSemanticsNode() }.isSuccess

    /** What the chip [label] of the card [id] says; null when there is none. */
    private fun chip(id: String, label: String): String? =
        within(id, TestTags.tagChip(label)).takeIf { it.isThere() }?.fetchSemanticsNode()?.config?.getOrNull(SemanticsProperties.Text)?.single()?.text

    private fun phrase(label: String, count: Int) = context.getString(R.string.post_a11y_tag, label, count)

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        const val GATHERED = "gathered"
        val NARROW_AND_LARGE = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)
    }
}
