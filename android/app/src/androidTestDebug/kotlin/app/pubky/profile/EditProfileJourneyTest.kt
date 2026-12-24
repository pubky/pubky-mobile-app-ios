package app.pubky.profile

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.TestPictures
import app.pubky.compose.ComposerDraftStore
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.FeedFilter
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/** Edit profile from the profile and back, over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class EditProfileJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "edit-profile-${UUID.randomUUID()}")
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
    private val offered = mutableListOf<Uri>()

    /** The bytes of each picture as they were uploaded. */
    private val uploaded: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())

    @After
    fun cleanUp() {
        scope.cancel()
        offered.forEach { context.contentResolver.delete(it, null, null) }
        root.deleteRecursively()
    }

    /** Acceptance S1: another client sets the status while the bio is edited here, and both survive. */
    @Test
    fun aBioSavedHereAndAStatusSetElsewhereBothSurvive() {
        show()
        openForm()
        writes.profileJson = """{"name":"Elsewhere","bio":null,"image":null,"links":null,"status":"sick","new_member":7}"""
        type(TestTags.EDIT_PROFILE_BIO, "Written here")
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { exists(TestTags.SCREEN_PROFILE) && !exists(TestTags.SCREEN_EDIT_PROFILE) }
        assertTrue(shows(string(R.string.publish_notice_profile)))
        val stored = Json.parseToJsonElement(checkNotNull(writes.profileJson)).jsonObject
        assertEquals(listOf("Elsewhere", "Written here", "sick", "7"), listOf("name", "bio", "status", "new_member").map { stored[it]?.jsonPrimitive?.contentOrNull })

        // Nexus has not caught up yet, also when it is asked again.
        node(TestTags.PROFILE_NAME).performScrollTo().assertTextEquals("Elsewhere")
        assertTrue("the initial in the bottom bar", showsInBar("E"))
        val action = node(TestTags.PROFILE_OVERVIEW).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnUiThread { action.action() }
        compose.waitForIdle()
        node(TestTags.PROFILE_NAME).assertTextEquals("Elsewhere")
        assertTrue(shows("Written here"))
        assertEquals("one write", 1, writes.sent.size)
    }

    @Test
    fun aRefusedSaveKeepsTheFormSaysSoAndThenWorks() {
        show()
        openForm()
        type(TestTags.EDIT_PROFILE_NAME, "ab")
        assertEquals(context.getString(R.string.edit_profile_name_short, 3), error(TestTags.EDIT_PROFILE_NAME))
        node(TestTags.EDIT_PROFILE_ERROR).performScrollTo().assertIsDisplayed()
        node(TestTags.EDIT_PROFILE_SAVE).assertIsNotEnabled()
        type(TestTags.EDIT_PROFILE_NAME, "New Name")
        assertEquals(null, error(TestTags.EDIT_PROFILE_NAME))
        for (script in listOf(ScriptedWrites.Script.FAIL_ONCE, ScriptedWrites.Script.LOSE_ONCE)) {
            writes.script = script
            press(TestTags.EDIT_PROFILE_SAVE)
            waitFor { shows(string(R.string.edit_profile_try_again)) }
            waitFor { exists(TestTags.WRITE_ERROR) && shows(string(R.string.edit_profile_failed)) }
            assertEquals("New Name", typed(TestTags.EDIT_PROFILE_NAME))
        }
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { exists(TestTags.SCREEN_PROFILE) }
        node(TestTags.PROFILE_NAME).performScrollTo().assertTextEquals("New Name")
        assertFalse("it no longer holds", exists(TestTags.WRITE_ERROR))
    }

    @Test
    fun aLinkIsAddedAndRemovedAndLeavingDropsWhatWasTyped() {
        show()
        openOwn()
        node(TestTags.PROFILE_OVERVIEW).performScrollToNode(hasTestTag(TestTags.PROFILE_ADD_LINK))
        node(TestTags.PROFILE_ADD_LINK).performClick()
        waitFor { exists(TestTags.EDIT_PROFILE_NAME) }
        type(TestTags.EDIT_PROFILE_NAME, "Never saved")
        press(TestTags.EDIT_PROFILE_CANCEL)
        waitFor { exists(TestTags.SCREEN_PROFILE) && !exists(TestTags.SCREEN_EDIT_PROFILE) }
        assertTrue("without a question, as on iOS", writes.sent.isEmpty())

        openForm()
        assertEquals(SyntheticNexus.VIEWER.name, typed(TestTags.EDIT_PROFILE_NAME))
        press(TestTags.editProfileRemoveLink(0))
        waitFor { !exists(TestTags.editProfileLink(1)) }
        type(TestTags.editProfileLink(0), "@satoshi")
        press(TestTags.EDIT_PROFILE_ADD_LINK)
        waitFor { exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        node(TestTags.EDIT_PROFILE_SAVE_LINK).assertIsNotEnabled()
        type(TestTags.EDIT_PROFILE_NEW_LABEL, "Blog")
        type(TestTags.EDIT_PROFILE_NEW_URL, "https://blog.example/")
        press(TestTags.EDIT_PROFILE_SAVE_LINK)
        waitFor { exists(TestTags.editProfileLink(1)) && !exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { exists(TestTags.SCREEN_PROFILE) }
        node(TestTags.PROFILE_OVERVIEW).performScrollToNode(hasTestTag(TestTags.profileLink(1)))
        assertTrue(checkNotNull(writes.profileJson).contains("https://x.com/satoshi"))
        assertTrue(checkNotNull(writes.profileJson).contains("https://blog.example/"))
    }

    /** Rotation as the app sees it: a new composition. */
    @Test
    fun whatIsTypedAndASaveUnderWaySurviveARotation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, rememberNavController()) } } }
        waitFor { exists(TestTags.HOME_LIST) }
        openForm()
        type(TestTags.EDIT_PROFILE_NAME, "New Name")
        press(TestTags.EDIT_PROFILE_ADD_LINK)
        waitFor { exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        type(TestTags.EDIT_PROFILE_NEW_LABEL, "Blog")
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        assertEquals("Blog", typed(TestTags.EDIT_PROFILE_NEW_LABEL))
        type(TestTags.EDIT_PROFILE_NEW_URL, "https://blog.example/")
        press(TestTags.EDIT_PROFILE_SAVE_LINK)
        waitFor { !exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
        assertEquals("New Name", typed(TestTags.EDIT_PROFILE_NAME))

        val answer = CompletableDeferred<Unit>()
        writes.held = answer
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { writes.sent.isNotEmpty() }
        restoration.emulateSavedInstanceStateRestore()
        waitFor { shows(string(R.string.edit_profile_saving_profile)) }
        node(TestTags.EDIT_PROFILE_CANCEL).assertIsNotEnabled()
        node(TestTags.EDIT_PROFILE_SAVE).assertIsNotEnabled()
        answer.complete(Unit)
        waitFor { exists(TestTags.SCREEN_PROFILE) && !exists(TestTags.SCREEN_EDIT_PROFILE) }
        node(TestTags.PROFILE_NAME).performScrollTo().assertTextEquals("New Name")
    }

    /** As on iOS, wherever the user is by then. */
    @Test
    fun aSaveGoesOnWhenItsScreenIsLeftAndThenShowsTheProfile() {
        show()
        openForm()
        type(TestTags.EDIT_PROFILE_NAME, "New Name")
        val answer = CompletableDeferred<Unit>()
        writes.held = answer
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { writes.sent.isNotEmpty() }
        node(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.HOME_LIST) }
        answer.complete(Unit)
        waitFor { exists(TestTags.SCREEN_PROFILE) && exists(TestTags.PROFILE_NAME) }
        assertFalse(exists(TestTags.SCREEN_EDIT_PROFILE))
        node(TestTags.TAB_PROFILE).assertIsSelected()
        node(TestTags.PROFILE_NAME).performScrollTo().assertTextEquals("New Name")
    }

    /** From the system's picker, which does not open here, to the viewer's own post in Home; rotated at every step. */
    @Test
    fun aPickedAvatarIsCroppedUploadedWithoutItsPlaceAndShownOnTheViewersPosts() {
        val restoration = StateRestorationTester(compose)
        writes.onUpload = { _, file -> uploaded += file.readBytes() }
        restoration.setContent { WithPicker() }
        waitFor { exists(TestTags.HOME_LIST) }
        val own = publish()
        assertFalse("the viewer has no picture yet", hasPicture(card(own)) || hasPicture(TestTags.TAB_PROFILE))
        openForm()
        val photo = TestPictures.taggedJpeg(TestPictures.jpeg(TestPictures.marked(400, 300)))
        assertTrue("the original says where it was taken", TestPictures.metadata(photo).isNotEmpty())
        press(TestTags.EDIT_PROFILE_CHOOSE_AVATAR)
        assertEquals("pictures only", "image/*", picker.asked.single().second.type)
        restoration.emulateSavedInstanceStateRestore()
        picker.answer(offer(photo))
        waitFor { exists(TestTags.SCREEN_AVATAR_CROP) }
        assertEquals("the picked copy is gone", emptyList<File>(), files())
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.SCREEN_AVATAR_CROP) }
        node(TestTags.AVATAR_CROP_DONE).performClick()
        waitFor { !exists(TestTags.SCREEN_AVATAR_CROP) && hasPicture(TestTags.EDIT_PROFILE_FORM) }

        val answer = CompletableDeferred<Unit>()
        writes.held = answer
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { writes.sent.isNotEmpty() }
        restoration.emulateSavedInstanceStateRestore()
        waitFor { shows(string(R.string.edit_profile_uploading_avatar)) }
        answer.complete(Unit)
        waitFor { exists(TestTags.SCREEN_PROFILE) && !exists(TestTags.SCREEN_EDIT_PROFILE) }
        assertEquals(emptyList<String>(), TestPictures.metadata(uploaded.single()))
        assertEquals("the file, then the profile that names it", writes.sent.first().first, storedImage())
        assertEquals(2, writes.sent.size)
        waitFor { hasPicture(TestTags.PROFILE_AVATAR) && hasPicture(TestTags.TAB_PROFILE) }
        node(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.HOME_LIST) }
        waitFor { hasPicture(card(own)) }
        val asked = synchronized(nexus.pictures.requests) { nexus.pictures.requests.filter { SyntheticNexus.VIEWER.id in it } }
        assertEquals("nothing was asked of the CDN", emptyList<String>(), asked)
        assertEquals("only what is shown is kept", 1, files().size)
    }

    @Test
    fun aRefusedAvatarIsKeptForTheNextTryAndARemovedOneIsGoneEverywhere() {
        compose.setContent { WithPicker() }
        waitFor { exists(TestTags.HOME_LIST) }
        val own = publish()
        openForm()
        press(TestTags.EDIT_PROFILE_AVATAR_ACTION)
        picker.answer(offer(TestPictures.png(TestPictures.marked(300, 400))))
        waitFor { exists(TestTags.SCREEN_AVATAR_CROP) }
        node(TestTags.AVATAR_CROP_CANCEL).performClick()
        waitFor { !exists(TestTags.SCREEN_AVATAR_CROP) }
        assertFalse(hasPicture(TestTags.EDIT_PROFILE_FORM))
        assertEquals("nothing is left of a cancelled crop", emptyList<File>(), files())

        press(TestTags.EDIT_PROFILE_AVATAR_ACTION)
        picker.answer(offer(TestPictures.png(TestPictures.marked(300, 400))))
        waitFor { exists(TestTags.SCREEN_AVATAR_CROP) }
        node(TestTags.AVATAR_CROP_DONE).performClick()
        waitFor { hasPicture(TestTags.EDIT_PROFILE_FORM) }
        val before = storedImage()
        writes.script = ScriptedWrites.Script.FAIL_UPLOAD
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { exists(TestTags.WRITE_ERROR) && shows(string(R.string.edit_profile_try_again)) }
        assertEquals("no profile without its picture", listOf(1, before), listOf(writes.sent.size, storedImage()))
        assertTrue(hasPicture(TestTags.EDIT_PROFILE_FORM))
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { exists(TestTags.SCREEN_PROFILE) && hasPicture(TestTags.PROFILE_AVATAR) }
        assertEquals("the same file again", writes.sent[0].first, writes.sent[1].first)
        node(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.HOME_LIST) }
        waitFor { hasPicture(card(own)) }

        openForm()
        press(TestTags.EDIT_PROFILE_AVATAR_ACTION)
        assertFalse(hasPicture(TestTags.EDIT_PROFILE_FORM))
        press(TestTags.EDIT_PROFILE_SAVE)
        waitFor { exists(TestTags.SCREEN_PROFILE) && !exists(TestTags.SCREEN_EDIT_PROFILE) }
        assertEquals(null, storedImage())
        assertFalse(hasPicture(TestTags.PROFILE_AVATAR) || hasPicture(TestTags.TAB_PROFILE))
        node(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.HOME_LIST) }
        assertFalse(hasPicture(card(own)))
        assertEquals("nor is its file kept", emptyList<File>(), files())
    }

    @Test
    fun everythingCanBeReachedAndTouchedOnANarrowPhoneAtTheLargestText() {
        val feed = checkNotNull(container.feed(context))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                WithoutDeviceKeyboard { PubkyTheme { EditProfileRoute(checkNotNull(feed.composers).profile, SyntheticNexus.VIEWER.id, back = {}) } }
            }
        }
        waitFor { exists(TestTags.EDIT_PROFILE_NAME) }
        type(TestTags.editProfileLink(0), "no address")
        assertEquals(string(R.string.edit_profile_link_invalid), error(TestTags.editProfileLink(0)))
        type(TestTags.editProfileLink(0), "")
        val controls = listOf(
            TestTags.EDIT_PROFILE_NAME, TestTags.EDIT_PROFILE_BIO, TestTags.editProfileLink(0), TestTags.editProfileRemoveLink(0),
            TestTags.EDIT_PROFILE_ADD_LINK, TestTags.EDIT_PROFILE_CHOOSE_AVATAR, TestTags.EDIT_PROFILE_AVATAR_ACTION,
            TestTags.EDIT_PROFILE_CANCEL, TestTags.EDIT_PROFILE_SAVE,
        )
        for (tag in controls) {
            assertTakesTouches(tag, node(tag).performScrollTo().assertIsDisplayed().assertIsEnabled())
        }
        // Drawn lower than that: a touch beside what is drawn, at the end of the 48 dp, opens the sheet.
        node(TestTags.EDIT_PROFILE_ADD_LINK).performScrollTo().performTouchInput { click(center + Offset(0f, 23.dp.toPx())) }
        waitFor { exists(TestTags.EDIT_PROFILE_NEW_LABEL) }
    }

    @Composable
    private fun WithPicker() = CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
        WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, rememberNavController()) } }
    }

    /** The activity's place for results, which outlives the screens as the real one does. */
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
            put(MediaStore.MediaColumns.DISPLAY_NAME, "avatar-${UUID.randomUUID()}")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        }
        val address = checkNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)).also { offered += it }
        checkNotNull(context.contentResolver.openOutputStream(address)).use { it.write(bytes) }
        return address
    }

    private fun files() = directory.listFiles().orEmpty().toList()

    private fun storedImage() = Json.parseToJsonElement(checkNotNull(writes.profileJson)).jsonObject["image"]?.jsonPrimitive?.contentOrNull

    /** In 48 dp, where a button is drawn lower than that. */
    private fun assertTakesTouches(tag: String, control: SemanticsNodeInteraction) {
        val node = control.fetchSemanticsNode()
        val least = with(node.layoutInfo.density) { 48.dp.toPx() } - 1f
        val area = node.touchBoundsInRoot
        assertTrue("$tag: $area, at least $least", area.height >= least && area.width >= least)
    }

    /** A post in the viewer's own words, with nobody's picture but theirs: the synthetic feed's one of theirs reposts another's. Its id. */
    private fun publish(): String {
        node(TestTags.HOME_COMPOSE).performClick()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        node(TestTags.COMPOSER_TEXT).performTextReplacement("Synthetic words of the viewer.")
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) && exists(TestTags.PUBLISH_NOTICE) }
        val feed = checkNotNull(container.feed(context))
        val id = compose.runOnUiThread {
            checkNotNull(feed.composers).run { dismiss(checkNotNull(notice)) }
            feed.ownPosts.published.onTop(FeedFilter(), emptyList()).single().id
        }
        compose.waitForIdle()
        writes.sent.clear()
        return id
    }

    /** The card of the post [id] in Home, scrolled to. */
    private fun card(id: String): String {
        node(TestTags.HOME_LIST).performScrollToKey(id)
        compose.waitForIdle()
        return TestTags.postCard(id)
    }

    private fun hasPicture(ancestor: String) = compose.onAllNodes(hasTestTag(TestTags.AVATAR_PICTURE) and hasAnyAncestor(hasTestTag(ancestor)), useUnmergedTree = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun showsInBar(text: String) = compose.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag(TestTags.TAB_PROFILE_AVATAR)), useUnmergedTree = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun show() {
        compose.setContent { WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, rememberNavController()) } } }
        waitFor { exists(TestTags.HOME_LIST) }
    }

    private fun openOwn() {
        node(TestTags.TAB_PROFILE).performClick()
        waitFor { exists(TestTags.SCREEN_PROFILE) && exists(TestTags.PROFILE_NAME) }
        compose.waitForIdle()
    }

    private fun openForm() {
        openOwn()
        press(TestTags.PROFILE_EDIT)
        waitFor { exists(TestTags.EDIT_PROFILE_NAME) }
        compose.waitForIdle()
    }

    private fun press(tag: String) {
        node(tag).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun type(tag: String, text: String) {
        node(tag).performScrollTo().performTextReplacement(text)
        compose.waitForIdle()
    }

    private fun typed(tag: String) = node(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun error(tag: String) = node(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Error)

    private fun string(id: Int) = context.getString(id)

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
