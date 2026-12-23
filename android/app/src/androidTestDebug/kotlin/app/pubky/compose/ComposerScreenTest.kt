package app.pubky.compose

import android.util.Log
import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.TestPictures
import app.pubky.attachments.TestProvider
import app.pubky.debug.SyntheticNexus
import app.pubky.nexus.TimelinePost
import app.pubky.ui.TestTags
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The composer's screen by itself; `ComposerJourneyTest` has the app around it. */
@RunWith(AndroidJUnit4::class)
class ComposerScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var rig: ComposerRig
    private var isOpen by mutableStateOf(true)
    private lateinit var view: View

    @After
    fun cleanUp() = rig.close()

    @Test
    fun leavingAsksOnlyWhenSomethingWouldBeLostAndNotWhilePublishing() {
        show(ComposerRig())
        node(TestTags.COMPOSER_TEXT).assertIsFocused()
        node(TestTags.COMPOSER_POST).assertIsNotEnabled()
        node(TestTags.COMPOSER_TEXT).performTextInput("Hello")
        pressBack()
        // The first one closes the keyboard, where the device shows one.
        if (runCatching { compose.waitUntil(2_000) { exists(TestTags.COMPOSER_KEEP_EDITING) } }.isFailure) pressBack()
        waitFor { exists(TestTags.COMPOSER_KEEP_EDITING) }
        node(TestTags.COMPOSER_KEEP_EDITING).performClick()
        waitFor { !exists(TestTags.COMPOSER_KEEP_EDITING) }
        assertEquals("Hello", rig.text)

        val answer = CompletableDeferred<Unit>()
        rig.writes.gate = answer
        rig.writes.failures = 1
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { rig.model.isPublishing }
        node(TestTags.COMPOSER_CANCEL).assertIsNotEnabled()
        assertEquals(string(R.string.composer_publishing_post), described(TestTags.COMPOSER_POST))
        pressBack()
        compose.waitForIdle()
        assertTrue(isOpen)
        assertFalse(exists(TestTags.COMPOSER_KEEP_EDITING))

        // It failed: the words are those of the one table, the text is there, and Post is ready again.
        answer.complete(Unit)
        waitFor { exists(TestTags.COMPOSER_ERROR) }
        assertEquals(listOf(string(R.string.composer_failed_post)), spoken(TestTags.COMPOSER_ERROR))
        assertEquals("Hello", rig.text)
        node(TestTags.COMPOSER_POST).assertIsEnabled()

        node(TestTags.COMPOSER_CANCEL).performClick()
        waitFor { exists(TestTags.COMPOSER_DISCARD) }
        node(TestTags.COMPOSER_DISCARD).performClick()
        waitFor { !isOpen }
    }

    @Test
    fun anEmptyComposerClosesWithoutAQuestion() {
        show(ComposerRig())
        node(TestTags.COMPOSER_CANCEL).performClick()
        waitFor { !isOpen }
    }

    @Test
    fun tagsAreAddedWithDoneAndRemovedWithATap() {
        show(ComposerRig())
        node(TestTags.COMPOSER_TEXT).performTextInput("Hello #world")
        waitFor { exists(TestTags.composerDerivedTag("world")) }
        node(TestTags.COMPOSER_TAG_FIELD).performScrollTo().performClick()
        node(TestTags.COMPOSER_TAG_FIELD).performTextInput("Art, x")
        node(TestTags.COMPOSER_TAG_FIELD).performImeAction()
        waitFor { exists(TestTags.composerTag("artx")) }
        node(TestTags.COMPOSER_TEXT).assertIsFocused()
        assertEquals("", node(TestTags.COMPOSER_TAG_FIELD).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        node(TestTags.composerTag("artx")).performScrollTo().performClick()
        waitFor { !exists(TestTags.composerTag("artx")) }
        assertTrue(exists(TestTags.composerDerivedTag("world")))
    }

    @Test
    fun everythingIsInReachOnANarrowScreenWithTwiceTheTextSize() {
        show(ComposerRig(), DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(2f))
        node(TestTags.COMPOSER_TEXT).performTextInput("Hello")
        val fixed = listOf(TestTags.COMPOSER_CANCEL, TestTags.COMPOSER_POST, TestTags.COMPOSER_MENTION, TestTags.COMPOSER_COUNTER)
        val bounds = fixed.map { node(it).assertIsDisplayed().getBoundsInRoot() }
        bounds.forEach { assertTrue("$it", it.left >= 0.dp && it.right <= 320.dp && it.bottom <= 480.dp) }
        assertTrue("Cancel and Post lie apart", bounds[0].right <= bounds[1].left)
        assertTrue("so do @ and the counter", bounds[2].right <= bounds[3].left)
        node(TestTags.COMPOSER_TAG_FIELD).performScrollTo().assertIsDisplayed()
        node(TestTags.COMPOSER_TEXT).performScrollTo().assertIsDisplayed()
        // The people suggested leave the rest its half of what the device's keyboard leaves.
        node(TestTags.COMPOSER_TEXT).performTextInput(" @Synthetic")
        waitFor { exists(TestTags.MENTION_SUGGESTIONS) }
        compose.waitForIdle()
        val top = node(TestTags.COMPOSER_CANCEL).getBoundsInRoot().top
        val people = node(TestTags.MENTION_SUGGESTIONS).assertIsDisplayed().getBoundsInRoot()
        assertTrue("$people", people.bottom > people.top)
        assertTrue("$top $people", people.bottom - people.top <= (people.bottom - top) / 2 + 8.dp)
    }

    @Test
    fun attachmentsAreNamedAndInReachOnANarrowScreenWithTwiceTheTextSize() {
        show(ComposerRig(), DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(2f))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val named = TestProvider(app).serve(ByteArray(3)).apply { name = "A song with a long name.mp3" }
        val refused = TestProvider(app).apply { name = "drawing.svg" }
        val isAnswered = CountDownLatch(1)
        val hanging = TestProvider(app).apply { open = { isAnswered.await(20, TimeUnit.SECONDS); null } }
        try {
            compose.runOnUiThread { rig.model.attach(listOf(named, refused).map { it.content() }, PickOrigin.DOCUMENTS) }
            waitFor { exists(TestTags.COMPOSER_ERROR) && !rig.model.attachments.isLoading }
            val fixed = listOf(TestTags.COMPOSER_MENTION, TestTags.COMPOSER_ADD_IMAGE, TestTags.COMPOSER_COUNTER)
            val bounds = fixed.map { node(it).assertIsDisplayed().getBoundsInRoot() }
            bounds.forEach { assertTrue("$it", it.left >= 0.dp && it.right <= 320.dp && it.bottom <= 480.dp) }
            bounds.zipWithNext { left, right -> assertTrue("apart", left.right <= right.left) }
            node(TestTags.COMPOSER_ADD_IMAGE).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            node(TestTags.COMPOSER_ERROR).assertIsDisplayed()

            compose.runOnUiThread { rig.model.attach(listOf(hanging.content()), PickOrigin.PHOTO_LIBRARY) }
            waitFor { exists(TestTags.composerAttachment(1)) }
            assertEquals(rig.target.getString(R.string.composer_a11y_audio, 1, 2, "A song with a long name.mp3"), described(TestTags.composerAttachment(0)))
            assertEquals(rig.target.getString(R.string.composer_a11y_loading_picture, 2, 2), described(TestTags.composerAttachment(1)))
            node(TestTags.COMPOSER_POST).assertIsNotEnabled()
            // Up to the row, then along it: one call scrolls only the nearest of the two.
            node(TestTags.COMPOSER_ATTACHMENTS).performScrollTo()
            val remove = node(TestTags.composerRemoveAttachment(1)).performScrollTo().assertIsDisplayed()
            assertEquals(string(R.string.composer_a11y_remove_attachment), described(TestTags.composerRemoveAttachment(1)))
            remove.performClick()
            waitFor { !exists(TestTags.composerAttachment(1)) }
            node(TestTags.COMPOSER_POST).assertIsEnabled()
        } finally {
            isAnswered.countDown()
        }
    }

    // An article on a narrow screen with twice the text size: a test for each part, so that one run shows all that is wrong.

    @Test
    fun addArticleIsInReachInLargeText() {
        show(ComposerRig(), largeText(480.dp))
        val row = listOf(TestTags.COMPOSER_MENTION, TestTags.COMPOSER_ADD_IMAGE, TestTags.COMPOSER_ADD_ARTICLE, TestTags.COMPOSER_COUNTER)
            .map { node(it).assertIsDisplayed().getBoundsInRoot() }
        row.zipWithNext { left, right -> assertTrue("$left $right", left.right <= right.left) }
        assertTrue("${row.last()}", row.last().right <= 320.dp)
        assertEquals(string(R.string.composer_add_article), described(TestTags.COMPOSER_ADD_ARTICLE))
        assertTakesTouches(node(TestTags.COMPOSER_ADD_ARTICLE))
        node(TestTags.COMPOSER_ADD_ARTICLE).performClick()
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) }
        node(TestTags.COMPOSER_ARTICLE_BODY).assertIsFocused()
    }

    @Test
    fun anArticlesTabsAndButtonsAreInReachInEachPartInLargeText() {
        showArticle(480.dp)
        for (part in listOf("title", "header", "preview", "content")) {
            openPart(part)
            val fixed = listOf(TestTags.COMPOSER_CANCEL, TestTags.COMPOSER_POST).map { node(it).assertIsDisplayed().getBoundsInRoot() }
            assertTrue("$part $fixed", fixed[0].left >= 0.dp && fixed[0].right <= fixed[1].left && fixed[1].right <= 320.dp)
        }
        assertEquals(string(R.string.composer_publish_article), described(TestTags.COMPOSER_POST))
    }

    @Test
    fun anArticlesBodyIsClearOfTheKeyboardInLargeText() {
        showArticle(SMALL_PHONE)
        openPart("title")
        openPart("content")
        node(TestTags.COMPOSER_ARTICLE_BODY).assertIsFocused().performTextInput("a".repeat(100))
        assertClearOfTheKeyboard(TestTags.COMPOSER_ARTICLE_BODY)
        reach(TestTags.COMPOSER_TAG_FIELD)
    }

    @Test
    fun anArticlesTitleIsClearOfTheKeyboardInLargeText() {
        showArticle(SMALL_PHONE)
        openPart("title")
        reach(TestTags.COMPOSER_ARTICLE_TITLE).performTextInput(LONG_TITLE)
        assertClearOfTheKeyboard(TestTags.COMPOSER_ARTICLE_TITLE)
        reach(TestTags.COMPOSER_TAG_FIELD)
    }

    @Test
    fun anArticlesCoverIsInReachInLargeText() {
        showArticle(480.dp)
        openPart("header")
        assertTakesTouches(reach(TestTags.COMPOSER_COVER_ADD))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        compose.runOnUiThread {
            rig.model.attach(listOf(TestProvider(app).serve(TestPictures.jpeg(TestPictures.marked(40, 30))).content()), PickOrigin.PHOTO_LIBRARY)
        }
        waitFor { exists(TestTags.COMPOSER_COVER) && !rig.model.attachments.isLoading }
        assertTakesTouches(reach(TestTags.COMPOSER_COVER_REMOVE))
    }

    @Test
    fun anArticlesPreviewCanBeReadToItsTagsInLargeText() {
        showArticle(480.dp)
        compose.runOnUiThread {
            rig.model.textField.edit { append("a".repeat(100)) }
            checkNotNull(rig.model.article).title.field.edit { append(LONG_TITLE) }
        }
        openPart("preview")
        // The title alone can fill the screen, and what is below it is composed once it is scrolled to.
        waitFor { node(TestTags.COMPOSER_ARTICLE_PREVIEW).fetchSemanticsNode().config[SemanticsProperties.IndexForKey](0) >= 0 }
        reach(TestTags.articleBlock(0)) { node(TestTags.COMPOSER_ARTICLE_PREVIEW).performScrollToKey(0) }
        reach(TestTags.COMPOSER_TAG_FIELD) { node(TestTags.COMPOSER_ARTICLE_PREVIEW).performScrollToKey("tags") }
    }

    @Test
    fun aBodyNearItsLimitSaysSoAloudAndInReachInLargeText() {
        showArticle(SMALL_PHONE)
        compose.runOnUiThread { rig.model.textField.edit { replace(0, length, "a ".repeat(24_960)) } }
        waitFor { exists(TestTags.COMPOSER_ARTICLE_WARNING) }
        assertEquals(listOf(string(R.string.article_limit_near)), spoken(TestTags.COMPOSER_ARTICLE_WARNING))
        reach(TestTags.COMPOSER_ARTICLE_WARNING)
        assertEquals(LiveRegionMode.Polite, node(TestTags.COMPOSER_ARTICLE_WARNING).fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
    }

    private fun largeText(height: Dp) = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, height)) then DeviceConfigurationOverride.FontScale(2f)

    /** An article just started in large text. A test that types has [SMALL_PHONE]: the device's keyboard comes up, at any moment after a field has the focus. */
    private fun showArticle(height: Dp) {
        show(ComposerRig(), largeText(height))
        compose.runOnUiThread { rig.model.startArticle() }
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) }
        compose.waitForIdle()
    }

    private fun openPart(part: String) {
        node(TestTags.composerArticleSection(part)).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        compose.waitForIdle()
    }

    @Test
    fun aModeratedPostStaysCoveredAboveAReply() = assertCovered(TestTags.COMPOSER_PARENT) { ComposeContext.Reply(it) }

    @Test
    fun aModeratedPostStaysCoveredUnderAQuote() = assertCovered(TestTags.COMPOSER_REPOST_PREVIEW) { ComposeContext.Repost(it) }

    private fun assertCovered(preview: String, answering: (TimelinePost) -> ComposeContext) {
        val moderated = SyntheticNexus.compositeId(SyntheticNexus.GIL, SyntheticNexus.MODERATED_MEDIA)
        show(ComposerRig { answering(post(moderated)) })
        val said = described(preview)
        assertTrue(said, string(R.string.post_moderated) in said && SyntheticNexus.HIDDEN_TEXT !in said)
        // The author's picture has been asked for, so the post's would have been by now.
        waitFor { requests().any { "avatar/${SyntheticNexus.GIL.id}" in it } }
        compose.waitForIdle()
        val hidden = rig.nexus.filesOf(moderated).map { it.path }
        assertEquals(3, hidden.size)
        assertEquals(emptyList<String>(), requests().filter { path -> hidden.any { it in path } })
        // A tap on it shows nothing either.
        node(preview).performClick()
        compose.waitForIdle()
        assertEquals(said, described(preview))
    }

    private fun requests(): List<String> = rig.nexus.pictures.requests.let { synchronized(it) { it.toList() } }

    private fun pressBack() = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    private fun show(shown: ComposerRig, size: DeviceConfigurationOverride? = null) {
        rig = shown
        compose.setContent {
            view = LocalView.current
            rig.Around {
                // A window of its own does not take the size of what is around it.
                if (size != null) {
                    DeviceConfigurationOverride(size) { ComposerContent(rig.model, ComposerPickers({}, {}), cancel = {}) }
                } else if (isOpen) {
                    Composer(rig.model, close = { isOpen = false })
                }
            }
        }
        waitFor { exists(TestTags.COMPOSER_TEXT) }
    }

    /** [tag] once it has been scrolled to: again, when the keyboard came up meanwhile and the focused field took its place. */
    private fun reach(tag: String, scroll: () -> Unit = { node(tag).performScrollTo() }): SemanticsNodeInteraction {
        waitFor {
            scroll()
            compose.waitForIdle()
            node(tag).isDisplayed()
        }
        return node(tag)
    }

    /** With the device's keyboard up, where it shows one, a line of [field] is still seen. */
    private fun assertClearOfTheKeyboard(field: String) {
        runCatching { compose.waitUntil(3_000) { keyboardTop() != null } }
        compose.waitForIdle()
        val top = keyboardTop()
        Log.i("ComposerScreenTest", "the keyboard begins at $top px")
        val node = node(field).assertIsDisplayed().fetchSemanticsNode()
        val seen = node.boundsInWindow
        assertTrue("$seen, keyboard at $top", seen.height >= with(node.layoutInfo.density) { 40.dp.toPx() } && (top == null || seen.bottom <= top + 1))
    }

    /** Where the keyboard begins in the window; null while there is none. */
    private fun keyboardTop(): Int? = compose.runOnUiThread {
        val insets = ViewCompat.getRootWindowInsets(view)
        val height = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true && height > 0) view.rootView.height - height else null
    }

    /** In 48 dp, where a button is drawn lower than that. */
    private fun assertTakesTouches(button: SemanticsNodeInteraction) {
        val node = button.fetchSemanticsNode()
        val least = with(node.layoutInfo.density) { 48.dp.toPx() } - 1f
        val area = node.touchBoundsInRoot
        assertTrue("$area, at least $least", area.height >= least && area.width >= least)
    }

    private fun string(id: Int) = rig.target.getString(id)

    private fun node(tag: String): SemanticsNodeInteraction = compose.onNodeWithTag(tag)

    private fun described(tag: String) = node(tag).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].first()

    private fun spoken(tag: String) = node(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        /** The height of a small phone. */
        val SMALL_PHONE = 640.dp
        const val LONG_TITLE = "A title that is wider than the screen"
    }
}
