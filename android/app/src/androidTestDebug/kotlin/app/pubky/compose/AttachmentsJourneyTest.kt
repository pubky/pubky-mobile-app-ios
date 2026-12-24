package app.pubky.compose

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTypes
import app.pubky.attachments.PicturePreparer
import app.pubky.attachments.TestPictures
import app.pubky.attachments.TestVideos
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.SyntheticPictures
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.TopLevelDestination
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.TimelinePost
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/**
 * Photos and files from the system's pickers to the feed, over the synthetic Nexus and a homeserver in this process. The pickers do not
 * open: what they are asked for is looked at here, and what they answer is a file of the MediaStore, a provider in another process.
 */
@RunWith(AndroidJUnit4::class)
class AttachmentsJourneyTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "attachments-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        origin = System.currentTimeMillis() - 3_600_000,
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val drafts = ComposerDraftStore(File(root, "drafts"))
    private val directory = File(root, "attachments")
    private val scope = MainScope()
    private val restoration = StateRestorationTester(compose)
    private val pickers = Pickers()
    private lateinit var navigation: NavHostController
    private val offered = mutableListOf<Uri>()

    /** The bytes of each file as they were uploaded. */
    private val uploaded: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())

    /** Not snapshot state: another one stands for another process, which the old screens never see. */
    private var container = newProcess()

    @After
    fun cleanUp() {
        scope.cancel()
        offered.forEach { context.contentResolver.delete(it, null, null) }
        root.deleteRecursively()
    }

    private fun newProcess() =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(drafts, scope, AttachmentScratch(directory))))

    /** The activity's place for results, which outlives the screens as the real one does. */
    private inner class Pickers :
        ActivityResultRegistry(),
        ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this

        /** What was asked for, and under which number it is answered. */
        val asked = mutableListOf<Pair<Int, Intent>>()

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            asked += requestCode to contract.createIntent(context, input)
        }

        fun answer(vararg picked: Uri) = compose.runOnUiThread {
            val result = Intent()
            if (picked.isNotEmpty()) {
                result.clipData = ClipData.newRawUri(null, picked.first()).apply { picked.drop(1).forEach { addItem(ClipData.Item(it)) } }
            }
            dispatchResult(asked.last().first, if (picked.isEmpty()) Activity.RESULT_CANCELED else Activity.RESULT_OK, result)
        }
    }

    @Test
    fun aPhotoIsSeenPublishedWithoutItsPlaceAndShownAtOnceFromTheDevice() {
        show()
        val tagged = TestPictures.taggedJpeg(TestPictures.jpeg(TestPictures.marked(400, 300)))
        assertTrue("the original says where it was taken", TestPictures.metadata(tagged).isNotEmpty())
        openPicker(TestTags.COMPOSER_PICK_PHOTOS)
        assertOffersVideos(pickers.asked.single().second)
        pickers.answer(photo(tagged))
        waitFor { hasAttached(1) }
        assertEquals(string(R.string.composer_a11y_picture, 1, 1), described(0))

        val post = publish()
        assertEquals("an image alone", "image", post.details.kind)
        assertEquals(emptyList<String>(), TestPictures.metadata(uploaded.single()))
        val picture = post.attachments.single().uri
        node(TestTags.PUBLISH_NOTICE_VIEW).performClick()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && isIn(TestTags.PICTURE_LOADED, TestTags.media(picture)) }
        node(TestTags.media(picture)).performClick()
        waitFor { isIn(TestTags.PICTURE_LOADED, TestTags.viewerPage(picture)) }
        node(TestTags.MEDIA_VIEWER_CLOSE).performClick()
        waitFor { !exists(TestTags.MEDIA_VIEWER) }
        compose.runOnUiThread { navigation.popBackStack(TopLevelDestination.Home.startRoute, inclusive = false) }
        waitFor { indexInHome(post.id) == 0 }
        waitFor { isIn(TestTags.PICTURE_LOADED, TestTags.media(picture)) }
        val name = picture.substringAfterLast('/')
        assertFalse("nothing was asked of the CDN", synchronized(nexus.pictures.requests) { nexus.pictures.requests.any { name in it } })
        assertEquals("only the published copy is left", 1, files().size)
    }

    @Test
    fun aVideoAnAudioFileAndADocumentGoAsTheyAreAndPlayFromTheDevice() {
        show()
        openPicker(TestTags.COMPOSER_PICK_FILES)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, pickers.asked.single().second.action)
        // Ten seconds, for the reason the next test gives.
        val clip = recorded(seconds = 10)
        val tone = synthetic("mp3")
        val pdf = "synthetic".toByteArray()
        pickers.answer(file("clip.mp4", "video/mp4", clip), file("tone.mp3", "audio/mpeg", tone), file("notes.pdf", "application/pdf", pdf))
        waitFor { hasAttached(3) }
        listOf("clip", "tone", "notes").forEachIndexed { index, name -> assertTrue(described(index), name in described(index)) }
        node(TestTags.COMPOSER_TEXT).performTextInput("Three files.")

        val post = publish()
        // Two at a time, in whichever order they are done.
        assertEquals(listOf(clip, tone, pdf).map { it.toList() }.toSet(), uploaded.map { it.toList() }.toSet())
        val asked = synchronized(nexus.media.requests) { nexus.media.requests.size }
        waitFor { indexInHome(post.id) == 0 }
        val (video, audio) = post.attachments.map { it.uri }
        waitFor { exists(TestTags.mediaPlay(video)) }
        node(TestTags.mediaPlay(video)).performClick()
        waitUntilPlayed(video)
        node(TestTags.mediaPlay(audio)).performClick()
        waitFor { exists(TestTags.mediaPause(audio)) }
        // To its end, by itself.
        waitFor { exists(TestTags.mediaPlay(audio)) }
        assertFalse(exists(TestTags.mediaFailed(video)) || exists(TestTags.mediaFailed(audio)))
        assertEquals("nothing was asked of the CDN", asked, synchronized(nexus.media.requests) { nexus.media.requests.size })
    }

    @Test
    fun aVideoOfTheLibraryIsPublishedWithoutItsPlaceAndPlaysFromTheDevice() {
        // Long enough to be seen on its way. The slider asks for the position by the test's clock, which a slow emulator lets fall far behind the
        // player's, and at its end a video goes back to the start: a short one can be over before the slider has moved.
        val clip = recorded(seconds = 10)
        show()
        openPicker(TestTags.COMPOSER_PICK_PHOTOS)
        pickers.answer(video(clip))
        waitFor { hasAttached(1) }
        assertEquals("not its random name", string(R.string.composer_a11y_library_video, 1, 1), described(0))
        assertEquals("the original is gone", 1, files().size)

        val post = publish()
        val sent = text(uploaded.single())
        for (trace in listOf(TestVideos.PLACE, "\u00a9xyz", "com.android", "udta", "meta")) assertFalse(trace, trace in sent)
        assertEquals("video", post.details.kind)
        assertFalse("nor when it was taken", "PXL" in post.attachments.single().name)
        val asked = synchronized(nexus.media.requests) { nexus.media.requests.size }
        waitFor { indexInHome(post.id) == 0 }
        val address = post.attachments.single().uri
        waitFor { exists(TestTags.mediaPlay(address)) }
        node(TestTags.mediaPlay(address)).performClick()
        waitUntilPlayed(address)
        assertFalse(exists(TestTags.mediaFailed(address)))
        assertEquals("nothing was asked of the CDN", asked, synchronized(nexus.media.requests) { nexus.media.requests.size })
    }

    @Test
    fun aVideoThatCannotBeCleanedIsSaidAndThePictureBesideItStays() {
        // QuickTime by its brand, as an iPhone writes it.
        val movie = recorded().also { "qt  ".toByteArray().copyInto(it, 8) }
        show()
        openPicker(TestTags.COMPOSER_PICK_PHOTOS)
        pickers.answer(video(movie), photo())
        waitFor { hasAttached(1) && message().isNotEmpty() }
        assertEquals(context.resources.getQuantityString(R.plurals.composer_refused_file_load, 1, 1), message())
        assertEquals(string(R.string.composer_a11y_picture, 1, 1), described(0))
        assertEquals("only the picture's file is left", 1, files().size)
    }

    @Test
    fun aClosedPickerPicksNothingAndWhatCannotBeAttachedIsSaid() {
        show()
        openPicker(TestTags.COMPOSER_PICK_PHOTOS)
        pickers.answer()
        compose.waitForIdle()
        assertFalse(exists(TestTags.COMPOSER_ATTACHMENTS) || exists(TestTags.COMPOSER_ERROR))

        openPicker(TestTags.COMPOSER_PICK_FILES)
        val tooLarge = TestPictures.jpeg(TestPictures.marked(8, 8)).copyOf(PicturePreparer.MAX_RAW_BYTES.toInt() + 1)
        pickers.answer(
            file("large.jpg", "image/jpeg", tooLarge),
            file("drawing.svg", "image/svg+xml", "<svg/>".toByteArray()),
            file("notes.txt", "text/plain", "synthetic".toByteArray()),
        )
        waitFor { message().lines().size == 2 && hasAttached(1) }
        val lines = setOf(
            context.resources.getQuantityString(R.plurals.composer_refused_picture_size, 1, 1),
            context.resources.getQuantityString(R.plurals.composer_refused_type, 1, 1, AttachmentTypes.supportedList),
        )
        assertEquals(lines, message().lines().toSet())
        assertEquals("announced", LiveRegionMode.Polite, node(TestTags.COMPOSER_ERROR).fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
        assertTrue("the text file stays", "notes" in described(0))

        node(TestTags.composerRemoveAttachment(0)).performScrollTo().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        waitFor { !exists(TestTags.COMPOSER_ATTACHMENTS) }
        assertFalse(exists(TestTags.COMPOSER_ERROR))
        assertEquals("no file is left", emptyList<File>(), files())
    }

    @Test
    fun aFailureKeepsThePreviewAndTheNextTryPublishesOnePost() {
        writes.script = ScriptedWrites.Script.FAIL_UPLOAD
        show()
        openPicker(TestTags.COMPOSER_PICK_PHOTOS)
        pickers.answer(photo())
        waitFor { hasAttached(1) }
        fun postAndFail() {
            node(TestTags.COMPOSER_POST).performClick()
            waitFor { message() == string(R.string.composer_failed_post) }
            assertEquals(string(R.string.composer_a11y_picture, 1, 1), described(0))
        }
        postAndFail()
        assertEquals("no post without its picture", 1, writes.sent.size)

        writes.script = ScriptedWrites.Script.REFUSE_POST
        postAndFail()
        val file = writes.sent[0].first
        assertEquals("a refused post takes its picture back", listOf(file), writes.deleted)

        writes.script = ScriptedWrites.Script.LOSE_ANSWER
        postAndFail()
        val uploads = uploaded.size
        val post = publish()
        assertEquals("nothing was uploaded again", uploads, uploaded.size)
        val posts = writes.sent.filter { "/posts/" in it.first }
        assertEquals("the lost one was sent again as it was", posts[posts.size - 2], posts.last())
        assertNotEquals("the refused one was another", posts.first().first, posts.last().first)
        assertEquals(listOf(file), post.details.attachments)
        assertEquals(listOf(file), writes.deleted)
    }

    @Test
    fun whatIsPickedArrivesOnceInTheComposerItWasPickedForAlsoAfterARotation() {
        show()
        node(TestTags.COMPOSER_TEXT).performTextInput("Half a thought")
        openPicker(TestTags.COMPOSER_PICK_PHOTOS)
        restoration.emulateSavedInstanceStateRestore()
        pickers.answer(photo())
        waitFor { hasAttached(1) }
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.composerAttachment(0)) }
        assertFalse("once", exists(TestTags.composerAttachment(1)))

        // The process was killed behind the picker: its composer is gone, and the one of the draft gets nothing.
        openPicker(TestTags.COMPOSER_PICK_PHOTOS)
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor { runBlocking { drafts.read(SyntheticNexus.VIEWER.id) }?.text == "Half a thought" }
        container = newProcess()
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        pickers.answer(photo())
        compose.waitForIdle()
        assertEquals("Half a thought", node(TestTags.COMPOSER_TEXT).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertFalse(exists(TestTags.COMPOSER_ATTACHMENTS) || exists(TestTags.COMPOSER_ERROR))
    }

    @Test
    fun aRotationWhilePublishingLeavesItRunning() {
        val answers = Job()
        writes.held = answers
        show()
        openPicker(TestTags.COMPOSER_PICK_PHOTOS)
        pickers.answer(photo())
        waitFor { hasAttached(1) }
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { writes.sent.size == 1 }
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.composerAttachment(0)) }
        node(TestTags.composerRemoveAttachment(0)).assertIsNotEnabled()
        node(TestTags.COMPOSER_ADD_IMAGE).assertIsNotEnabled()
        answers.complete()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) && exists(TestTags.PUBLISH_NOTICE) }
        assertEquals("one file and one post", 2, writes.sent.size)
    }

    // The screen

    private fun show() {
        writes.onUpload = { _, file -> uploaded += file.readBytes() }
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides pickers) {
                PubkyTheme { PubkyApp(container, rememberNavController().also { navigation = it }) }
            }
        }
        waitFor { exists(TestTags.HOME_COMPOSE) }
        node(TestTags.HOME_COMPOSE).performClick()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
    }

    private fun openPicker(item: String) {
        val before = pickers.asked.size
        press(TestTags.COMPOSER_ADD_IMAGE)
        waitFor { exists(item) }
        press(item)
        waitFor { pickers.asked.size > before }
    }

    /**
     * Not by touch: the button stands on the device's keyboard, which another process slides in at a time of its own. One that moves between finger down and
     * up takes no tap, and Compose does not know that anything is still to come.
     */
    private fun press(tag: String) {
        node(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun publish(): TimelinePost {
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) && exists(TestTags.PUBLISH_NOTICE) }
        return compose.runOnUiThread { checkNotNull(container.feed(context)).ownPosts.published.onTop(FeedFilter(), emptyList()).first() }
    }

    // What is picked

    private fun photo(bytes: ByteArray = TestPictures.jpeg(TestPictures.marked(40, 30))) =
        insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "photo.jpg", "image/jpeg", bytes)

    /** As the platform's muxer writes it, with a place. */
    private fun recorded(seconds: Int = 1): ByteArray {
        val file = File(root, "recorded").also { root.mkdirs() }
        TestVideos.record(file, seconds)
        return file.readBytes().also { file.delete() }
    }

    private fun video(bytes: ByteArray): Uri {
        val address = insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "PXL_20261223_153000.mp4", "video/mp4", bytes)
        val given = text(checkNotNull(context.contentResolver.openInputStream(address)).use { it.readBytes() })
        assertTrue("the library hands out the place too", TestVideos.PLACE in given)
        return address
    }

    private fun text(bytes: ByteArray) = String(bytes, Charsets.ISO_8859_1)

    private fun assertOffersVideos(asked: Intent) {
        // The photo picker's own way to say both, and the document picker's.
        val types = asked.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)
        assertTrue("pictures and videos", if (asked.type == "*/*") types?.toSet() == setOf("image/*", "video/*") else asked.type == null)
    }

    private fun file(name: String, type: String, bytes: ByteArray) = insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, name, type, bytes)

    private fun insert(collection: Uri, name: String, type: String, bytes: ByteArray): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${name.substringBeforeLast('.')}-${UUID.randomUUID()}.${name.substringAfterLast('.')}")
            put(MediaStore.MediaColumns.MIME_TYPE, type)
        }
        val address = checkNotNull(context.contentResolver.insert(collection, values)).also { offered += it }
        checkNotNull(context.contentResolver.openOutputStream(address)).use { it.write(bytes) }
        return address
    }

    /** A file of the synthetic CDN's. */
    private fun synthetic(extension: String): ByteArray {
        val file = nexus.compositeIds.asSequence().flatMap { nexus.filesOf(it) }.first { it.extension == extension }
        val url = "https://${SyntheticPictures.HOST}${if (file.isLegacy) "" else "/v1"}/static/files/${file.path}/main"
        return nexus.media.client.newCall(Request.Builder().url(url).build()).execute().use { it.body.bytes() }
    }

    private fun files(): List<File> = directory.listFiles().orEmpty().toList()

    // What is seen

    private fun string(id: Int, vararg arguments: Any): String = context.getString(id, *arguments)

    private fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)

    /** So many tiles, none of which still loads. */
    private fun hasAttached(count: Int): Boolean =
        exists(TestTags.composerAttachment(count - 1)) && !exists(TestTags.composerAttachment(count)) &&
            (0 until count).none { described(it).startsWith("Loading") }

    private fun described(index: Int): String =
        node(TestTags.composerAttachment(index)).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].first()

    /** The line over the toolbar; empty without one. */
    private fun message(): String = compose.onAllNodesWithTag(TestTags.COMPOSER_ERROR).fetchSemanticsNodes().singleOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()

    private fun played(uri: String): Float = compose.onAllNodesWithTag(TestTags.mediaSeek(uri), useUnmergedTree = true).fetchSemanticsNodes()
        .singleOrNull()?.config?.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current ?: -1f

    /** Until the slider of the video at [uri] has moved, which only its player does. Else it fails, saying what was seen in the meantime. */
    private fun waitUntilPlayed(uri: String) {
        val seen = mutableListOf<String>()
        fun state(): String {
            val slider = compose.onAllNodesWithTag(TestTags.mediaSeek(uri), useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
            return when {
                exists(TestTags.mediaFailed(uri)) -> "failed"
                slider == null -> "no player"
                SemanticsProperties.Disabled in slider.config -> "waiting for its length"
                exists(TestTags.mediaPause(uri)) -> "playing"
                else -> "stopped"
            }
        }
        try {
            waitFor {
                state().let { if (it != seen.lastOrNull()) seen += it }
                seen.last() == "failed" || played(uri) > 0f
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("The slider did not move. Seen: $seen", error)
        }
        assertNotEquals("Seen: $seen", "failed", seen.last())
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun isIn(tag: String, ancestor: String) =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(ancestor)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun indexInHome(id: String): Int {
        val list = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes().singleOrNull() ?: return -1
        val index = list.config[SemanticsProperties.IndexForKey](id)
        if (index >= 0) compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(id)
        return index
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 20_000L, condition = condition)
}
