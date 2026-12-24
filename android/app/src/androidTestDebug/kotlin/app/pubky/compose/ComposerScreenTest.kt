package app.pubky.compose

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.TestPictures
import app.pubky.attachments.TestProvider
import app.pubky.debug.SyntheticNexus
import app.pubky.nexus.TimelinePost
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.tapInPlace
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The composer's screen by itself; `ComposerJourneyTest` has the app around it. */
@RunWith(AndroidJUnit4::class)
class ComposerScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var rig: ComposerRig
    private var isOpen by mutableStateOf(true)
    private lateinit var view: View

    /** How much of a forced size a keyboard covers. */
    private var keyboard by mutableStateOf(0.dp)

    @After
    fun cleanUp() = rig.close()

    @Test
    fun leavingAsksOnlyWhenSomethingWouldBeLostAndNotWhilePublishing() {
        show(ComposerRig())
        node(TestTags.COMPOSER_TEXT).assertIsFocused()
        node(TestTags.COMPOSER_POST).assertIsNotEnabled()
        assertSaidOnce(R.string.composer_publish_post)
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
        compose.tapInPlace(TestTags.COMPOSER_TAG_FIELD, scrollTo = true)
        node(TestTags.COMPOSER_TAG_FIELD).performTextInput("Art, x")
        node(TestTags.COMPOSER_TAG_FIELD).performImeAction()
        waitFor { exists(TestTags.composerTag("artx")) }
        node(TestTags.COMPOSER_TEXT).assertIsFocused()
        assertEquals("", node(TestTags.COMPOSER_TAG_FIELD).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        compose.tapInPlace(TestTags.composerTag("artx"), scrollTo = true)
        waitFor { !exists(TestTags.composerTag("artx")) }
        assertTrue(exists(TestTags.composerDerivedTag("world")))
    }

    /** They look 32 dp high, and Compose would by itself take a tap between two rows for the nearer tag. */
    @Test
    fun anAddedTagIsLargeEnoughToTouchAndATapBetweenTwoRowsRemovesNothing() {
        rig = ComposerRig()
        compose.setContent {
            rig.Around {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp))) {
                    WithoutDeviceKeyboard { ComposerContent(rig.model, ComposerPickers({}, {}), cancel = {}) }
                }
            }
        }
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        // Neither leaves room for the other beside it.
        val labels = listOf("a-long-first-label", "a-long-other-label")
        compose.runOnUiThread {
            for (label in labels) {
                rig.model.tagDraft = label
                rig.model.addTag()
            }
        }
        waitFor { labels.all { exists(TestTags.composerTag(it)) } }
        val (upper, lower) = labels.map { TestTags.composerTag(it) }
        node(lower).performScrollTo()
        compose.waitForIdle()
        for (tag in listOf(upper, lower)) node(tag).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        val gap = node(lower).fetchSemanticsNode().boundsInRoot.top - node(upper).fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("$gap px between the rows", gap >= 2f)
        node(upper).performTouchInput { click(Offset(centerX, height + gap / 2)) }
        compose.waitForIdle()
        assertEquals(labels, compose.runOnIdle { rig.model.explicitTags })
        // Above what is drawn of it.
        node(lower).performTouchInput { click(Offset(centerX, 2.dp.toPx())) }
        waitFor { !exists(lower) }
        assertEquals(labels.take(1), compose.runOnIdle { rig.model.explicitTags })
    }

    @Test
    fun everythingIsInReachOnANarrowScreenWithTwiceTheTextSize() {
        show(ComposerRig(), largeText(480.dp), hasOwnInsets = true)
        node(TestTags.COMPOSER_TEXT).performTextInput("Hello")
        val fixed = listOf(TestTags.COMPOSER_CANCEL, TestTags.COMPOSER_POST, TestTags.COMPOSER_MENTION, TestTags.COMPOSER_COUNTER)
        val bounds = fixed.map { node(it).assertIsDisplayed().getBoundsInRoot() }
        bounds.forEach { assertTrue("$it", it.left >= 0.dp && it.right <= 320.dp && it.bottom <= 480.dp) }
        assertTrue("Cancel and Post lie apart", bounds[0].right <= bounds[1].left)
        assertTrue("so do @ and the counter", bounds[2].right <= bounds[3].left)
        assertTitleIsWhole(R.string.composer_title_post)
        node(TestTags.COMPOSER_TAG_FIELD).performScrollTo().assertIsDisplayed()
        val frame = node(TestTags.COMPOSER_TAG_FIELD).fetchSemanticsNode().size.height
        val letters = textLayout(node(TestTags.COMPOSER_TAG_FIELD)).size.height
        assertTrue("$letters px of letters in $frame", frame - letters >= with(compose.density) { 8.dp.roundToPx() })
        node(TestTags.COMPOSER_TEXT).performScrollTo().assertIsDisplayed()
        // The people suggested leave the rest its half.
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
        show(ComposerRig(), largeText(480.dp), hasOwnInsets = true)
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
        show(ComposerRig(), largeText(480.dp), hasOwnInsets = true)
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
        showArticle()
        for (part in listOf("title", "header", "preview", "content")) {
            openPart(part)
            val fixed = listOf(TestTags.COMPOSER_CANCEL, TestTags.COMPOSER_POST).map { node(it).assertIsDisplayed().getBoundsInRoot() }
            assertTrue("$part $fixed", fixed[0].left >= 0.dp && fixed[0].right <= fixed[1].left && fixed[1].right <= 320.dp)
        }
        assertSaidOnce(R.string.composer_publish_article)
    }

    @Test
    fun anArticlesTitleIsWholeOnANarrowScreen() {
        show(ComposerRig(), DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(1f), hasOwnInsets = true)
        assertTitleIsWhole(R.string.composer_title_post)
        compose.runOnUiThread { rig.model.startArticle() }
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) }
        assertTitleIsWhole(R.string.composer_title_article)
    }

    /** What a phone on its side has over its keyboard: the line being typed is seen, with people suggested too, and the toolbar can be scrolled to. */
    @Test
    fun aPostKeepsItsCaretsLineOverTheKeyboardOnALowScreen() {
        val low = DeviceConfigurationOverride.ForcedSize(DpSize(400.dp, STATUS_BAR + KEYBOARD + 122.dp))
        show(ComposerRig(), low then DeviceConfigurationOverride.FontScale(1f), hasOwnInsets = true)
        val text = TestTags.COMPOSER_TEXT
        node(text).performTextInput("a ".repeat(200))
        keyboard = KEYBOARD
        waitFor { isCaretInSight(text) }
        node(text).performTextInput("@Synthetic")
        waitFor { exists(TestTags.MENTION_SUGGESTIONS) }
        waitFor { isCaretInSight(text) }
        val people = node(TestTags.MENTION_SUGGESTIONS).assertIsDisplayed().getBoundsInRoot()
        assertTrue("$people", people.bottom - people.top >= 24.dp)
        reach(TestTags.COMPOSER_MENTION)
        keyboard = 0.dp
        compose.waitForIdle()
        node(text).assertIsFocused()
        node(TestTags.COMPOSER_CANCEL).assertIsDisplayed()

        // The menu takes the focus, which closes the keyboard and so changes the layout under it.
        keyboard = KEYBOARD
        waitFor { exists(TestTags.MENTION_SUGGESTIONS) && isCaretInSight(text) }
        reach(TestTags.COMPOSER_ADD_IMAGE).performClick()
        node(TestTags.COMPOSER_PICK_FILES).assertIsDisplayed()
        keyboard = 0.dp
        compose.waitForIdle()
        node(TestTags.COMPOSER_PICK_FILES).assertIsDisplayed()
    }

    /** From what is left over the keyboard of a usual phone to that of a small one, so also just above and just below where the layout changes. */
    @Test
    fun aPostInLargeTextKeepsItsCaretsLineWithPeopleSuggestedOnEitherSideOfTheLowLayout() {
        val heights = 360 downTo 200 step 8
        show(ComposerRig(), largeText(STATUS_BAR + heights.first.dp), hasOwnInsets = true)
        val text = TestTags.COMPOSER_TEXT
        node(text).performTextInput("a ".repeat(100) + "@Synthetic")
        waitFor { exists(TestTags.MENTION_SUGGESTIONS) }
        // Only the low layout has the toolbar beside the people, in the scrolling column.
        val isLow = heights.map { height ->
            keyboard = (heights.first - height).dp
            compose.waitForIdle()
            assertTrue("$height: ${caretLine(text)}", isCaretInSight(text))
            assertPeopleInSight()
            exists(TestTags.COMPOSER_MENTION)
        }
        assertEquals("$isLow changes once", listOf(false, true), isLow.zipWithNext().filter { it.first != it.second }.flatMap { it.toList() })

        // Several lines of a message leave the people their part.
        keyboard = 0.dp
        refuseAnAttachment()
        node(TestTags.COMPOSER_ERROR).assertIsDisplayed()
        assertPeopleInSight()
    }

    @Test
    fun aMessageLeavesRoomForThePeopleSuggestedOnALowScreen() {
        val low = DeviceConfigurationOverride.ForcedSize(DpSize(400.dp, STATUS_BAR + KEYBOARD + 122.dp))
        show(ComposerRig(), low then DeviceConfigurationOverride.FontScale(1f), hasOwnInsets = true)
        val text = TestTags.COMPOSER_TEXT
        keyboard = KEYBOARD
        refuseAnAttachment()
        node(TestTags.COMPOSER_ERROR).assertIsDisplayed()
        node(text).performTextInput("a ".repeat(200) + "@Synthetic")
        waitFor { exists(TestTags.MENTION_SUGGESTIONS) && isCaretInSight(text) }
        compose.waitForIdle()
        assertTrue("${caretLine(text)}", isCaretInSight(text))
        assertPeopleInSight()
        reach(TestTags.COMPOSER_ERROR)

        // One that comes while people are suggested is shown, for TalkBack too, which says only what is in sight.
        // A keyboard of another height leads back to the caret's line.
        keyboard = KEYBOARD - 2.dp
        waitFor { isCaretInSight(text) && !node(TestTags.COMPOSER_ERROR).isDisplayed() }
        refuseAnAttachment(isEmpty = true)
        waitFor { node(TestTags.COMPOSER_ERROR).isDisplayed() }
        assertEquals(LiveRegionMode.Polite, node(TestTags.COMPOSER_ERROR).fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
        assertPeopleInSight()
    }

    private fun assertPeopleInSight() {
        val people = node(TestTags.MENTION_SUGGESTIONS).assertIsDisplayed().getBoundsInRoot()
        assertTrue("$people", people.bottom - people.top >= 24.dp)
    }

    /** For its type, or as [isEmpty]. */
    private fun refuseAnAttachment(isEmpty: Boolean = false) {
        val file = TestProvider(InstrumentationRegistry.getInstrumentation().targetContext)
        if (isEmpty) file.serve(ByteArray(0)).name = "song.mp3" else file.name = "drawing.svg"
        val reason = if (isEmpty) AttachmentRefusal.EMPTY else AttachmentRefusal.UNSUPPORTED_TYPE
        compose.runOnUiThread { rig.model.attach(listOf(file.content()), PickOrigin.DOCUMENTS) }
        waitFor { rig.model.attachments.refused.singleOrNull()?.reason == reason }
        compose.waitForIdle()
    }

    private fun assertTitleIsWhole(title: Int) {
        val shown = compose.onNodeWithText(string(title)).assertIsDisplayed()
        assertFalse(string(title), textLayout(shown).hasVisualOverflow)
    }

    /** TalkBack reads a description and the label both, so one that repeats the label is said twice. */
    private fun assertSaidOnce(label: Int) {
        val config = node(TestTags.COMPOSER_POST).fetchSemanticsNode().config
        assertEquals(listOf(string(label)), config[SemanticsProperties.Text].map { it.text } + config.getOrNull(SemanticsProperties.ContentDescription).orEmpty())
    }

    @Test
    fun anArticlesBodyKeepsItsCaretsLineOverTheKeyboardOnALowScreen() {
        showArticle()
        setTitle("A title")
        node(TestTags.COMPOSER_ARTICLE_BODY).performTextInput("a ".repeat(100))
        node(TestTags.COMPOSER_ARTICLE_BODY).performTextInputSelection(TextRange(100))
        assertCaretStaysInSight(TestTags.COMPOSER_ARTICLE_BODY, TextRange(100))
        reach(TestTags.COMPOSER_TAG_FIELD)
    }

    @Test
    fun aCaretAtTheTopStaysInSightWhenTheKeyboardCloses() {
        showArticle()
        val body = TestTags.COMPOSER_ARTICLE_BODY
        node(body).performTextInput("a ".repeat(500))
        node(body).performTextInputSelection(TextRange(500))
        keyboard = KEYBOARD
        waitFor { isCaretInSight(body) }
        compose.waitForIdle()

        // The title line and the tabs leave the column over it, so the same offset would show what is under its line.
        scrollToCaret(body)
        assertTrue("${caretLine(body)}", isCaretInSight(body))
        keyboard = 0.dp
        compose.waitForIdle()
        assertTrue("${caretLine(body)}", isCaretInSight(body))
        node(body).assertIsFocused()

        // Another height of the same layout leaves the place that was scrolled to.
        scrollToCaret(body, past = 200.dp)
        assertFalse("${caretLine(body)}", isCaretInSight(body))
        val top = caretLine(body).first.top
        keyboard = 30.dp
        compose.waitForIdle()
        assertEquals(top, caretLine(body).first.top, 1f)
    }

    /** Scrolls the part until the caret's line is the first one seen, or [past] it. */
    private fun scrollToCaret(field: String, past: Dp = 0.dp) {
        val (line, room) = caretLine(field)
        val by = line.top - room.top + with(compose.density) { past.toPx() }
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag(field)), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, by) }
        compose.waitForIdle()
        assertEquals(room.top - (by - (line.top - room.top)), caretLine(field).first.top, 2f)
    }

    private fun isCaretInSight(field: String): Boolean {
        val (line, room) = caretLine(field)
        return line.top >= room.top - 1 && line.bottom <= room.bottom + 1
    }

    @Test
    fun anArticlesTitleStaysOverTheKeyboardOnALowScreen() {
        showArticle()
        compose.runOnUiThread { rig.model.textField.edit { append("A body") } }
        openPart("title")
        node(TestTags.COMPOSER_ARTICLE_TITLE).performTextInput(LONG_TITLE)
        assertCaretStaysInSight(TestTags.COMPOSER_ARTICLE_TITLE, TextRange(LONG_TITLE.length))
        reach(TestTags.COMPOSER_TAG_FIELD)
    }

    /** The keyboard opens over a [field] that has the focus, a publish fails, and the keyboard closes. */
    private fun assertCaretStaysInSight(field: String, caret: TextRange) {
        val text = node(field).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        fun check(state: String, isKeyboardOpen: Boolean) {
            var seen = ""
            val isInSight = runCatching {
                waitFor {
                    val (line, room) = caretLine(field)
                    val screen = node(TestTags.SCREEN_COMPOSER).fetchSemanticsNode().boundsInRoot
                    val floor = screen.bottom - if (isKeyboardOpen) with(compose.density) { KEYBOARD.toPx() } else 0f
                    seen = "line $line, seen of the field $room, keyboard at $floor"
                    line.top >= room.top - 1 && line.bottom <= room.bottom + 1 && line.bottom <= floor + 1
                }
            }.isSuccess
            assertTrue("$state: $seen", isInSight)
            val config = node(field).assertIsFocused().fetchSemanticsNode().config
            assertEquals(state, text to caret, config[SemanticsProperties.EditableText].text to config[SemanticsProperties.TextSelectionRange])
            for (button in listOf(TestTags.COMPOSER_CANCEL, TestTags.COMPOSER_POST)) node(button).assertIsDisplayed()
        }
        check("without a keyboard", isKeyboardOpen = false)
        keyboard = KEYBOARD
        compose.waitForIdle()
        check("with the keyboard", isKeyboardOpen = true)
        rig.writes.failures = 1
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { exists(TestTags.COMPOSER_ERROR) }
        node(TestTags.COMPOSER_ERROR).assertIsDisplayed()
        check("with a failure too", isKeyboardOpen = true)
        for (part in listOf("content", "title", "header", "preview")) {
            // Up to the tabs, then along them: one call scrolls only the nearest of the two.
            reach(TestTags.composerArticleSection(part)) {
                node(TestTags.COMPOSER_ARTICLE_SECTIONS).performScrollTo()
                node(TestTags.composerArticleSection(part)).performScrollTo()
            }
        }
        keyboard = 0.dp
        compose.waitForIdle()
        for (part in listOf("content", "preview")) reach(TestTags.composerArticleSection(part))
        node(field).assertIsFocused()
        keyboard = KEYBOARD
    }

    private fun textLayout(text: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        val config = text.fetchSemanticsNode().config
        compose.runOnUiThread { checkNotNull(config[SemanticsActions.GetTextLayoutResult].action)(layouts) }
        return layouts.single()
    }

    /** Where the caret's line is, and what is seen of the field. */
    private fun caretLine(field: String): Pair<Rect, Rect> {
        val node = node(field).fetchSemanticsNode()
        val caret = textLayout(node(field)).getCursorRect(node.config[SemanticsProperties.TextSelectionRange].end)
        val top = node.positionInRoot.y + caret.top
        return Rect(0f, top, 1f, top + caret.height) to node.boundsInRoot
    }

    /**
     * What [KEYBOARD] stands in for elsewhere. CI's emulator shows its own, though it says that it has a hardware keyboard. A device that is set
     * to show none fails this. The run's output says where the keyboard began (`device-keyboard`).
     */
    @Test
    fun theDevicesOwnKeyboardLeavesTheCaretsLine() {
        // In the activity's own window, whose insets can be asked for.
        show(ComposerRig(), DeviceConfigurationOverride.FontScale(1f))
        compose.runOnUiThread { rig.model.startArticle() }
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) }
        node(TestTags.COMPOSER_ARTICLE_BODY).assertIsFocused().performTextInput("a ".repeat(500))
        fun top(): Int? = compose.runOnUiThread {
            val insets = ViewCompat.getRootWindowInsets(view)
            val height = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
            if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true && height > 0) view.rootView.height - height else null
        }
        runCatching { compose.waitUntil(5_000) { top() != null } }
        compose.waitForIdle()
        val keyboard = top()
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("device-keyboard", keyboard?.let { "from $it px" } ?: "not shown") })
        assertNotNull("the device shows its keyboard", keyboard)
        val (line, room) = caretLine(TestTags.COMPOSER_ARTICLE_BODY)
        assertTrue("$line $room $keyboard", line.top >= room.top - 1 && line.bottom <= room.bottom + 1 && line.bottom <= checkNotNull(keyboard) + 1)
        node(TestTags.COMPOSER_ARTICLE_BODY).assertIsFocused()
    }

    @Test
    fun anArticlesCoverIsInReachInLargeText() {
        showArticle()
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
        showArticle()
        compose.runOnUiThread { rig.model.textField.edit { append("a".repeat(100)) } }
        setTitle(LONG_TITLE)
        openPart("preview")
        // The title alone can fill the screen, and what is below it is composed once it is scrolled to.
        waitFor { node(TestTags.COMPOSER_ARTICLE_PREVIEW).fetchSemanticsNode().config[SemanticsProperties.IndexForKey](0) >= 0 }
        reach(TestTags.articleBlock(0)) { node(TestTags.COMPOSER_ARTICLE_PREVIEW).performScrollToKey(0) }
        reach(TestTags.COMPOSER_TAG_FIELD) { node(TestTags.COMPOSER_ARTICLE_PREVIEW).performScrollToKey("tags") }
        // With the keyboard the tabs are the first of what scrolls.
        keyboard = KEYBOARD
        waitFor { node(TestTags.COMPOSER_ARTICLE_PREVIEW).fetchSemanticsNode().config[SemanticsProperties.IndexForKey]("header") == 0 }
        reach(TestTags.COMPOSER_TAG_FIELD) { node(TestTags.COMPOSER_ARTICLE_PREVIEW).performScrollToKey("tags") }
        reach(TestTags.composerArticleSection("content")) {
            node(TestTags.COMPOSER_ARTICLE_PREVIEW).performScrollToKey("header")
            node(TestTags.composerArticleSection("content")).performScrollTo()
        }
        openPart("content")
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) }
    }

    @Test
    fun aBodyNearItsLimitSaysSoAloudAndInReachInLargeText() {
        showArticle()
        keyboard = KEYBOARD
        compose.runOnUiThread { rig.model.textField.edit { replace(0, length, "a ".repeat(24_960)) } }
        waitFor { exists(TestTags.COMPOSER_ARTICLE_WARNING) }
        assertEquals(listOf(string(R.string.article_limit_near)), spoken(TestTags.COMPOSER_ARTICLE_WARNING))
        reach(TestTags.COMPOSER_ARTICLE_WARNING)
        assertEquals(LiveRegionMode.Polite, node(TestTags.COMPOSER_ARTICLE_WARNING).fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
    }

    private fun largeText(height: Dp) = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, height)) then DeviceConfigurationOverride.FontScale(2f)

    /** The insets of a status bar and of [keyboard], in the place of the device's, whose own keyboard would leave these forced sizes hardly a line. */
    private fun insets(): WindowInsetsCompat = with(compose.density) {
        WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, STATUS_BAR.roundToPx(), 0, 0))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, keyboard.roundToPx()))
            .setVisible(WindowInsetsCompat.Type.ime(), keyboard > 0.dp)
            .build()
    }

    /** An article just started in large text on a low screen, whose keyboard is [keyboard] and not the device's. */
    private fun showArticle() {
        show(ComposerRig(), largeText(480.dp), hasOwnInsets = true)
        compose.runOnUiThread { rig.model.startArticle() }
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) }
        compose.waitForIdle()
    }

    private fun setTitle(title: String) = compose.runOnUiThread { checkNotNull(rig.model.article).title.field.edit { append(title) } }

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
        show(ComposerRig { answering(post(moderated)) }, hasKeyboard = false)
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

    /** Without the device's keyboard when it [hasOwnInsets]: while the keyboard moves, Compose holds back the other insets. */
    private fun show(shown: ComposerRig, size: DeviceConfigurationOverride? = null, hasOwnInsets: Boolean = false, hasKeyboard: Boolean = !hasOwnInsets) {
        rig = shown
        compose.setContent {
            view = LocalView.current
            rig.Around {
                // A window of its own does not take the size of what is around it.
                if (size != null) {
                    val withInsets = if (hasOwnInsets) size then DeviceConfigurationOverride.WindowInsets(insets()) else size
                    DeviceConfigurationOverride(withInsets) {
                        WithKeyboard(hasKeyboard) { ComposerContent(rig.model, ComposerPickers({}, {}), cancel = {}) }
                    }
                } else if (isOpen) {
                    WithKeyboard(hasKeyboard) { Composer(rig.model, close = { isOpen = false }) }
                }
            }
        }
        waitFor { exists(TestTags.COMPOSER_TEXT) }
    }

    @Composable
    private fun WithKeyboard(isShown: Boolean, content: @Composable () -> Unit) = if (isShown) content() else WithoutDeviceKeyboard(content)

    /** [tag] once it has been scrolled to: again, when the layout changed meanwhile and the focused field took its place. */
    private fun reach(tag: String, scroll: () -> Unit = { node(tag).performScrollTo() }): SemanticsNodeInteraction {
        waitFor {
            scroll()
            compose.waitForIdle()
            node(tag).isDisplayed()
        }
        return node(tag)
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
        /** What a keyboard with its row of suggestions takes of a screen 480 dp high. */
        val KEYBOARD = 260.dp
        val STATUS_BAR = 24.dp
        const val LONG_TITLE = "A title that is wider than the screen"
    }
}
