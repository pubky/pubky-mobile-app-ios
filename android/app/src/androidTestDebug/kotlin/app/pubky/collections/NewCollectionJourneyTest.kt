package app.pubky.collections

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.core.app.ActivityOptionsCompat
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.IntakeResult
import app.pubky.attachments.PickedContent
import app.pubky.attachments.TestPictures
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.ui.NARROW_WITH_LARGE_TEXT
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.assertTextsAreWhole
import app.pubky.ui.assertTouchable
import app.pubky.ui.tapInPlace
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/** New Collection from the destination to the page of what it made (iOS `CollectionWritesUITests`), over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class NewCollectionJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "new-collection-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val directory = File(root, "attachments")
    private val container = AppContainer(
        syntheticHomeFeed(
            root,
            nexus,
            login = writes.login,
            composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope, AttachmentScratch(directory)),
        ),
    )
    private val picker = Picker()
    private var offered: Uri? = null

    /** The bytes of each picture as they were uploaded. */
    private val uploaded: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())

    @After
    fun cleanUp() {
        scope.cancel()
        offered?.let { context.contentResolver.delete(it, null, null) }
        root.deleteRecursively()
    }

    @Test
    fun theFirstCollectionIsMadeWithACoverAfterARefusalAndItsPageOpens() {
        writes.onUpload = { _, file -> uploaded += file.readBytes() }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) { PubkyTheme { PubkyApp(container, rememberNavController()) } }
        }
        waitFor { exists(TestTags.HOME_LIST) }
        node(TestTags.TAB_COLLECTIONS).performClick()
        waitFor { exists(TestTags.COLLECTIONS_NEW_BUTTON) && isEnabled(TestTags.COLLECTIONS_NEW_BUTTON) }
        assertEquals(listOf(string(R.string.collection_new)), described(TestTags.COLLECTIONS_NEW_BUTTON))
        node(TestTags.COLLECTIONS_LIST).performScrollToKey("new")
        node(TestTags.COLLECTIONS_NEW).performClick()
        waitFor { exists(TestTags.COLLECTIONS_INTRO_CONTINUE) }
        press(TestTags.COLLECTIONS_INTRO_CONTINUE)

        node(TestTags.COLLECTION_FORM_SAVE).performScrollTo().assertIsNotEnabled()
        node(TestTags.COLLECTION_FORM_NAME).performScrollTo().performTextInput(NAME)
        val list = TestTags.collectionFormLayout("list")
        press(list)
        node(list).assertIsSelected()
        assertEquals(listOf(string(R.string.collection_layout_list)), described(list))
        press(TestTags.COLLECTION_FORM_ADD_IMAGE)
        assertEquals("pictures only", "image/*", picker.asked.single().second.type)
        val photo = TestPictures.taggedJpeg(TestPictures.jpeg(TestPictures.marked(400, 300)))
        assertTrue("the original says where it was taken", TestPictures.metadata(photo).isNotEmpty())
        picker.answer(offer(photo))
        waitFor { exists(TestTags.COLLECTION_FORM_COVER) && exists(TestTags.COLLECTION_FORM_REMOVE_IMAGE) }
        assertEquals("the original is gone", 1, directory.listFiles().orEmpty().size)

        writes.script = ScriptedWrites.Script.REFUSE_POST
        press(TestTags.COLLECTION_FORM_SAVE)
        waitFor { exists(TestTags.COLLECTION_FORM_ERROR) }
        assertTrue(shows(string(R.string.collection_create_failed)))
        assertTrue("the form is as it was", exists(TestTags.COLLECTION_FORM_COVER))
        press(TestTags.COLLECTION_FORM_SAVE)

        waitFor { exists(TestTags.POST_DETAIL_LIST) && exists(TestTags.COLLECTION_COVER) }
        assertTrue(shows(string(R.string.collection_created)))
        assertTrue("the card says its name", shows(context.getString(R.string.collection_a11y_name, NAME)))
        waitFor { !exists(TestTags.COLLECTIONS_NEW_SHEET) }
        assertTrue(uploaded.isNotEmpty())
        for (picture in uploaded) assertEquals(emptyList<String>(), TestPictures.metadata(picture))
    }

    /** What the sheet holds, in its place: a sheet would ignore the size. */
    @Test
    fun theIntroAndTheFormAreWholeAndInReachOnANarrowPhoneAtTwiceTheTextSize() {
        val covers = CoverPicker(
            accept = { _, _, _ -> IntakeResult.Refused(AttachmentRefusal.UNSUPPORTED_TYPE) },
            prepare = { error("no picture is taken") },
            scratch = AttachmentScratch(directory),
            isBroken = { false },
        )
        val form = NewCollectionModel(needsIntro = true, CollectionLimits(), covers, scope) { it.failed(R.string.collection_create_failed) }
        compose.setContent {
            DeviceConfigurationOverride(NARROW_WITH_LARGE_TEXT) {
                WithoutDeviceKeyboard { PubkyTheme { NewCollectionSteps(form, chooseCover = {}, cancel = {}) } }
            }
        }
        fun assertWhole() = assertTrue(compose.assertTextsAreWhole(TestTags.COLLECTIONS_NEW_SHEET) > 0)
        fun assertInReach(vararg tags: String) {
            for (tag in tags) node(tag).performScrollTo().assertIsDisplayed().assertTouchable()
        }
        assertWhole()
        assertInReach(TestTags.COLLECTIONS_INTRO_CANCEL, TestTags.COLLECTIONS_INTRO_CONTINUE)
        press(TestTags.COLLECTIONS_INTRO_CONTINUE)

        val name = node(TestTags.COLLECTION_FORM_NAME)
        name.performScrollTo().performTextInput(NAME)
        name.performTextClearance()
        compose.runOnUiThread { form.pick(NOTHING) }
        waitFor { exists(TestTags.EDIT_PROFILE_ERROR) && exists(TestTags.COLLECTION_FORM_COVER_ERROR) }
        assertWhole()
        val layouts = CollectionLayout.entries.map { TestTags.collectionFormLayout(it.wire) }.toTypedArray()
        assertInReach(TestTags.COLLECTION_FORM_NAME, TestTags.COLLECTION_FORM_DESCRIPTION, *layouts)
        // Under the button, whose touch area is larger than itself and must not be cut by the end of the screen.
        node(TestTags.COLLECTION_FORM_COVER_ERROR).performScrollTo().assertIsDisplayed()
        node(TestTags.COLLECTION_FORM_ADD_IMAGE).assertIsDisplayed().assertTouchable()
        assertInReach(TestTags.COLLECTION_FORM_CANCEL, TestTags.COLLECTION_FORM_SAVE)

        name.performScrollTo().performTextInput(NAME)
        compose.runOnUiThread { form.removeCover() }
        compose.waitForIdle()
        press(TestTags.COLLECTION_FORM_SAVE)
        waitFor { exists(TestTags.COLLECTION_FORM_ERROR) }
        node(TestTags.COLLECTION_FORM_ERROR).performScrollTo().assertIsDisplayed()
        assertWhole()
    }

    /** The system's, which does not open here. */
    private inner class Picker :
        ActivityResultRegistry(),
        ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        val asked = mutableListOf<Pair<Int, Intent>>()

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            asked += requestCode to contract.createIntent(context, input)
        }

        fun answer(picked: Uri) = compose.runOnUiThread { dispatchResult(asked.last().first, Activity.RESULT_OK, Intent().setData(picked)) }
    }

    /** A picture of the MediaStore, a provider in another process. */
    private fun offer(bytes: ByteArray): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "cover-${UUID.randomUUID()}")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        }
        val address = checkNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)).also { offered = it }
        checkNotNull(context.contentResolver.openOutputStream(address)).use { it.write(bytes) }
        return address
    }

    private fun press(tag: String) {
        compose.tapInPlace(tag, scrollTo = true)
        compose.waitForIdle()
    }

    private fun string(id: Int) = context.getString(id)

    private fun shows(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun described(tag: String) = node(tag).fetchSemanticsNode().config[SemanticsProperties.ContentDescription]

    private fun isEnabled(tag: String) = node(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        const val NAME = "My first list"

        /** What was picked, which is refused unread. */
        val NOTHING = object : PickedContent {
            override fun declared() = null

            override fun open() = error("not read")

            override fun cancel() = Unit
        }
    }
}
