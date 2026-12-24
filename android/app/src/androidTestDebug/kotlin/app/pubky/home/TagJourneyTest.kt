package app.pubky.home

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.then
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
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.openPost
import app.pubky.navigation.openProfile
import app.pubky.post.ROW_ARTICLE_END
import app.pubky.post.ROW_POST
import app.pubky.posttext.PostLink
import app.pubky.profile.ProfileTab
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.Job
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

/** Tagging posts and profiles from cards, a post's screen and a profile, over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class TagJourneyTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "tag-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))
    private lateinit var navigation: NavHostController
    private lateinit var view: View

    /** Ada's first post, tagged "synthetic" by the viewer and two others. */
    private val first = SyntheticNexus.compositeId(SyntheticNexus.ADA, 1)
    private val manyTags = SyntheticNexus.compositeId(SyntheticNexus.CY, SyntheticNexus.MANY_TAGS_POST)

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun aTagOnACardIsRemovedAddedAgainAndTheSameOnThePostsScreen() {
        show()
        node(TestTags.HOME_LIST).performScrollToKey(first)
        assertEquals(phrase("synthetic", 3), chip(first, "synthetic"))
        tap(first, TestTags.tagChip("synthetic"))
        waitFor { chip(first, "synthetic") == phrase("synthetic", 2) }
        waitFor { writes.deleted.size == 3 }
        assertTrue("the card did not open", exists(TestTags.HOME_LIST))

        // A label of the viewer's own, by the "+".
        tap(first, TestTags.TAG_ADD)
        waitFor { exists(TestTags.TAG_FIELD) }
        node(TestTags.TAG_FIELD).assertIsFocused().performTextInput(" New-Tag ")
        node(TestTags.TAG_FIELD).performImeAction()
        waitFor { chip(first, "new-tag") == phrase("new-tag", 1) && !exists(TestTags.TAG_FIELD) }
        assertEquals("the pill counts what Nexus says", 1, spoken(first).count { context.resources.getQuantityString(R.plurals.post_a11y_tags, 3, 3) in it })

        openCard(first)
        assertEquals(phrase("synthetic", 2), chip(first, "synthetic"))
        waitFor { writes.sent.size == 1 }
        tap(first, TestTags.tagChip("new-tag"))
        waitFor { chip(first, "new-tag") == null }
        tap(first, TestTags.tagChip("synthetic"))
        waitFor { chip(first, "synthetic") == phrase("synthetic", 3) }
        assertFalse(exists(TestTags.WRITE_ERROR))
    }

    @Test
    fun aRefusedTagIsTakenBackSaysSoAndSucceedsWhenRepeated() {
        show()
        writes.script = ScriptedWrites.Script.FAIL_TAGS
        tap(first, TestTags.tagChip("pubky"))
        waitFor { exists(TestTags.WRITE_ERROR) }
        assertEquals(phrase("pubky", 2), chip(first, "pubky"))
        writes.script = ScriptedWrites.Script.SUCCESS
        tap(first, TestTags.tagChip("pubky"))
        waitFor { chip(first, "pubky") == phrase("pubky", 1) && !exists(TestTags.WRITE_ERROR) }

        // What the specs refuse is not sent, and said so.
        waitFor { writes.deleted.size == 4 }
        tap(first, TestTags.TAG_ADD)
        waitFor { exists(TestTags.TAG_FIELD) }
        node(TestTags.TAG_FIELD).performTextInput("two words")
        node(TestTags.TAG_FIELD).performImeAction()
        waitFor { exists(TestTags.WRITE_ERROR) }
        assertTrue(writes.sent.isEmpty())
    }

    @Test
    fun thePillOpensAPanelOfAllTagsWhichPagesAndAdds() {
        show()
        // Too far down the feed for its first page.
        openCard(manyTags)
        tap(manyTags, TestTags.POST_TAGS)
        waitFor { exists(TestTags.profileTagLabel("theme-01")) }
        node(TestTags.TAG_FIELD).assertIsNotFocused()
        assertFalse("in place of the chips", isDrawn(manyTags, TestTags.tagChip("theme-01")))
        node(TestTags.profileTagLabel("theme-01")).assertIsSelected()
        val list = node(TestTags.TAG_LIST.list).performScrollTo()
        assertTrue(list.getUnclippedBoundsInRoot().height <= 321.dp)
        list.performScrollToKey("theme-05")
        waitFor { indexOf("theme-20") >= 0 }
        list.performScrollToKey("theme-20")
        waitFor { indexOf("theme-23") >= 0 }
        list.performScrollToKey("theme-23")
        node(TestTags.profileTagLabel("theme-23")).assertIsNotSelected().performClick()
        waitFor { node(TestTags.profileTagLabel("theme-23")).fetchSemanticsNode().config[SemanticsProperties.Selected] }

        node(TestTags.TAG_FIELD).performTextInput("added")
        node(TestTags.TAG_FIELD).performImeAction()
        waitFor { indexOf("added") == 23 }
        assertTrue("the panel stays, with its field", exists(TestTags.TAG_FIELD))
        node(TestTags.TAG_FIELD).assertIsNotFocused()

        tap(manyTags, TestTags.POST_TAGS)
        waitFor { !exists(TestTags.TAG_LIST.list) && chip(manyTags, "added") == phrase("added", 1) }
    }

    @Test
    fun aProfileIsTaggedFromItsOverviewAndItsTaggedTab() {
        val bo = SyntheticNexus.BO
        show()
        compose.runOnUiThread { navigation.openProfile(PostLink.Profile(bo.id)) }
        waitFor { exists(TestTags.PROFILE_NAME) }
        node(TestTags.PROFILE_OVERVIEW).performScrollToKey("tagged")
        node(TestTags.tagChip("sample")).performScrollTo()
        chipOfProfile("sample").assertIsNotSelected().performClick()
        waitFor { chipOfProfile("sample").fetchSemanticsNode().config[SemanticsProperties.Selected] }
        node(TestTags.TAG_ADD).performClick()
        waitFor { exists(TestTags.TAG_FIELD) }
        node(TestTags.TAG_FIELD).performTextInput("kind")
        node(TestTags.TAG_FIELD).performImeAction()
        waitFor { exists(TestTags.tagChip("kind")) }

        node(TestTags.profileTab(ProfileTab.TAGGED.rawValue)).performScrollTo().performClick()
        waitFor { exists(TestTags.profileTagLabel("kind")) }
        node(TestTags.profileTagLabel("sample")).assertIsSelected()
        node(TestTags.profileTagLabel("kind")).assertIsSelected().performClick()
        waitFor { !exists(TestTags.profileTagLabel("kind")) }
        assertFalse(exists(TestTags.WRITE_ERROR))
    }

    /** Rotation as the app sees it: a new composition. The write belongs to the login; the panel and what was typed are kept. */
    @Test
    fun aRotationWhileTheWriteIsOutLeavesItOnItsWay() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, rememberNavController().also { navigation = it }) } } }
        waitFor { exists(TestTags.HOME_LIST) }
        tap(first, TestTags.POST_TAGS)
        waitFor { exists(TestTags.profileTagLabel("synthetic")) }
        val held = Job()
        writes.held = held
        node(TestTags.profileTagLabel("synthetic")).performClick()
        node(TestTags.profileTagLabel("synthetic")).assertIsNotSelected()
        node(TestTags.TAG_FIELD).performTextInput("half")
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.profileTagLabel("synthetic")) }
        node(TestTags.profileTagLabel("synthetic")).assertIsNotSelected().performClick()
        assertEquals("half", node(TestTags.TAG_FIELD).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        held.complete()
        waitFor { writes.deleted.size == 3 }
        compose.waitForIdle()
        node(TestTags.profileTagLabel("synthetic")).assertIsNotSelected()
        assertTrue("the press in between was no write", writes.sent.isEmpty())
    }

    /** TalkBack opens the panel with one action of the card, and finds its controls after it, each an item of its own. */
    @Test
    fun aCardOffersItsTagsAsOneActionAndTheControlsOfItsPanelAreItemsOfTheirOwn() {
        show(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 720.dp)) then DeviceConfigurationOverride.FontScale(2f))
        node(TestTags.HOME_LIST).performScrollToKey(first)
        val action = actions(first).single { it.label == context.getString(R.string.post_a11y_show_tags) }
        compose.runOnUiThread { action.action() }
        waitFor { exists(TestTags.profileTagLabel("synthetic")) }
        assertEquals(1, actions(first).count { it.label == context.getString(R.string.post_a11y_hide_tags) })
        assertTrue("${actions(first).size}", actions(first).size < 32)
        // Below the panel, so that all of it is in view.
        within(TestTags.postCard(first), TestTags.POST_TAGS).performScrollTo()
        val chip = node(TestTags.profileTagLabel("synthetic"))
        assertEquals(context.getString(R.string.tag_a11y_remove), chip.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        for (control in listOf(chip, node(TestTags.TAG_FIELD))) {
            val bounds = control.getUnclippedBoundsInRoot()
            assertTrue("$bounds", bounds.width >= 48.dp && bounds.height >= 48.dp)
            val described = compose.runOnUiThread { view.accessibilityNodeProvider.createAccessibilityNodeInfo(control.fetchSemanticsNode().id) }
            assertTrue(checkNotNull(described).isClickable)
        }
        val card = node(TestTags.postCard(first)).fetchSemanticsNode().config
        assertFalse("the card itself does not scroll", SemanticsProperties.VerticalScrollAxisRange in card)
    }

    @Test
    fun theFieldClosesWithItsCancelAndWhenItIsLeftEmpty() {
        show()
        tap(first, TestTags.TAG_ADD)
        waitFor { exists(TestTags.TAG_CANCEL) }
        node(TestTags.TAG_FIELD).performTextInput("x".repeat(25))
        assertEquals("x".repeat(20), node(TestTags.TAG_FIELD).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        node(TestTags.TAG_CANCEL).performClick()
        waitFor { !exists(TestTags.TAG_FIELD) }
        tap(first, TestTags.TAG_ADD)
        waitFor { exists(TestTags.TAG_FIELD) }
        node(TestTags.TAG_FIELD).performImeAction()
        waitFor { !exists(TestTags.TAG_FIELD) }
        compose.waitForIdle()
        assertTrue(writes.sent.isEmpty() && !exists(TestTags.WRITE_ERROR))
    }

    /** Cut inside the emoji, its first half would be left: a valid label, and not the one typed. */
    @Test
    fun anEmojiAtTheLimitStaysWholeAndTheLabelIsRefusedAsTooLong() = refusesWhole("x".repeat(19) + "\uD83D\uDC4D\uD83C\uDFFD")

    /** Of a letter that has no accented form of its own. */
    @Test
    fun aCombiningAccentAtTheLimitStaysOnItsLetterAndTheLabelIsRefusedAsTooLong() = refusesWhole("x".repeat(20) + "\u0301")

    /** [label] is 20 characters of 21 code points, and the specs' limit is 20 of these. What is typed after it is cut off. */
    private fun refusesWhole(label: String) {
        show()
        tap(first, TestTags.TAG_ADD)
        waitFor { exists(TestTags.TAG_FIELD) }
        node(TestTags.TAG_FIELD).performTextInput(label + "y")
        assertEquals(label, node(TestTags.TAG_FIELD).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        node(TestTags.TAG_FIELD).performImeAction()
        waitFor { exists(TestTags.WRITE_ERROR) }
        compose.waitForIdle()
        assertTrue(writes.sent.isEmpty())
    }

    /** The tags of an article's screen are after its body. */
    @Test
    fun anArticlesScreenHasTheSameTags() {
        val article = SyntheticNexus.compositeId(SyntheticNexus.ADA, 24)
        show()
        openPost(article)
        waitFor { exists(TestTags.POST_DETAIL_LIST) && exists(TestTags.ARTICLE_TITLE) }
        node(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_ARTICLE_END)
        within(TestTags.ARTICLE_END, TestTags.TAG_ADD).performClick()
        waitFor { exists(TestTags.TAG_FIELD) }
        node(TestTags.TAG_FIELD).performTextInput("read")
        node(TestTags.TAG_FIELD).performImeAction()
        waitFor { within(TestTags.ARTICLE_END, TestTags.tagChip("read")).isThere() }
    }

    @Test
    fun withoutAWayToWriteTagsAreLabels() {
        compose.setContent { PubkyTheme { PubkyApp(container.feed(context), rememberNavController().also { navigation = it }, composers = null) } }
        waitFor { exists(TestTags.HOME_LIST) }
        node(TestTags.HOME_LIST).performScrollToKey(first)
        for (tag in listOf(TestTags.tagChip("synthetic"), TestTags.TAG_ADD, TestTags.POST_TAGS)) assertFalse(tag, isDrawn(first, tag))
        assertTrue(phrase("synthetic", 3) in spoken(first))
    }

    private fun show(size: DeviceConfigurationOverride? = null) {
        compose.setContent {
            navigation = rememberNavController()
            view = LocalView.current
            if (size == null) {
                WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, navigation) } }
            } else {
                DeviceConfigurationOverride(size) { WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, navigation) } } }
            }
        }
        waitFor { exists(TestTags.HOME_LIST) }
    }

    private fun openPost(id: String) {
        val (author, post) = id.split(':')
        compose.runOnUiThread { navigation.openPost(PostLink.Post(author, post)) }
    }

    /** The screen of the post [id], a card there too. */
    private fun openCard(id: String) {
        openPost(id)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && exists(TestTags.postCard(id)) }
    }

    /** A control of the card [id], which has no semantics but its tag and text: tapped where it is, after bringing it into view. */
    private fun tap(id: String, tag: String) {
        if (exists(TestTags.HOME_LIST)) node(TestTags.HOME_LIST).performScrollToKey(id) else node(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_POST)
        within(TestTags.postCard(id), tag).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun within(ancestor: String, tag: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(ancestor)), useUnmergedTree = true)

    private fun SemanticsNodeInteraction.isThere() = runCatching { fetchSemanticsNode() }.isSuccess

    private fun isDrawn(id: String, tag: String) = within(TestTags.postCard(id), tag).isThere()

    /** What the chip [label] of the card [id] says; null when there is none. */
    private fun chip(id: String, label: String): String? = within(TestTags.postCard(id), TestTags.tagChip(label)).takeIf { it.isThere() }
        ?.fetchSemanticsNode()?.config?.getOrNull(SemanticsProperties.Text)?.single()?.text

    private fun chipOfProfile(label: String) = node(TestTags.tagChip(label))

    private fun phrase(label: String, count: Int) = context.getString(R.string.post_a11y_tag, label, count)

    private fun spoken(id: String) = node(TestTags.postCard(id)).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }

    private fun actions(id: String) = node(TestTags.postCard(id)).fetchSemanticsNode().config[SemanticsActions.CustomActions]

    /** Where in the panel the row of [label] is; -1 when it is not. */
    private fun indexOf(label: String) = node(TestTags.TAG_LIST.list).fetchSemanticsNode().config[SemanticsProperties.IndexForKey](label)

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
