package app.pubky.compose

import android.app.Activity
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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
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
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.TestPictures
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.TopLevelDestination
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.ArticleContent
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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

/**
 * An article from the composer to the feed and back into the editor (iOS `ArticleComposeUITests`), over the synthetic Nexus and a homeserver in
 * this process ([ScriptedWrites]). The photo picker does not open: its answer is a picture of the MediaStore.
 */
@RunWith(AndroidJUnit4::class)
class ArticleJourneyTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "article-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        origin = System.currentTimeMillis() - 3_600_000,
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val drafts = ComposerDraftStore(File(root, "drafts"))
    private val scope = MainScope()
    private val restoration = StateRestorationTester(compose)
    private val picker = Picker()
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

    private fun newProcess() = AppContainer(
        syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(drafts, scope, AttachmentScratch(File(root, "attachments")))),
    )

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

    @Test
    fun anArticleWithACoverIsPublishedShownAtOnceAndEdited() {
        show()
        node(TestTags.COMPOSER_TEXT).performTextInput("A paragraph with [a link](https://example.com/a).")
        startArticle()
        assertEquals("what was typed is the body", "A paragraph with [a link](https://example.com/a).", typed(TestTags.COMPOSER_ARTICLE_BODY))
        assertEquals(string(R.string.composer_publish_article), text(TestTags.COMPOSER_POST))
        assertFalse("no toolbar", listOf(TestTags.COMPOSER_MENTION, TestTags.COMPOSER_ADD_IMAGE, TestTags.COMPOSER_ADD_ARTICLE).any(::exists))
        node(TestTags.COMPOSER_POST).assertIsNotEnabled()
        node(TestTags.COMPOSER_TAG_FIELD).performScrollTo().performTextInput("kept")
        node(TestTags.COMPOSER_TAG_FIELD).performImeAction()
        waitFor { exists(TestTags.composerTag("kept")) }

        open("preview")
        assertEquals(string(R.string.article_untitled), text(TestTags.ARTICLE_TITLE))
        open("title")
        node(TestTags.COMPOSER_ARTICLE_TITLE).performTextInput("The first title")
        node(TestTags.COMPOSER_POST).assertIsEnabled()

        val tagged = TestPictures.taggedJpeg(TestPictures.jpeg(TestPictures.marked(400, 300)))
        assertTrue("the original says where it was taken", TestPictures.metadata(tagged).isNotEmpty())
        pickCover(tagged)
        node(TestTags.COMPOSER_COVER_REMOVE).performClick()
        waitFor { exists(TestTags.COMPOSER_COVER_ADD) && !exists(TestTags.COMPOSER_COVER) }
        pickCover(tagged)

        open("preview")
        waitFor { exists(TestTags.articleBlock(0)) && isIn(TestTags.PICTURE_LOADED, TestTags.ARTICLE_COVER) }
        assertEquals("The first title", text(TestTags.ARTICLE_TITLE))
        assertEquals("A paragraph with a link.", text(TestTags.articleBlock(0)))
        node(TestTags.articleBlock(0)).performClick()
        compose.waitForIdle()
        assertTrue("a link does nothing", exists(TestTags.COMPOSER_ARTICLE_PREVIEW))

        val post = publish()
        assertEquals("article", post.details.kind)
        assertEquals("nothing in it says where it was taken", emptyList<String>(), TestPictures.metadata(uploaded.single()))
        assertEquals("the cover, the article and its tag", 3, writes.sent.size)
        inHome(post.id)
        waitFor { isIn(TestTags.PICTURE_LOADED, TestTags.postCard(post.id)) }
        assertEquals("The first title", within(TestTags.postCard(post.id), TestTags.ARTICLE_TITLE))
        node(TestTags.PUBLISH_NOTICE_VIEW).performClick()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && isIn(TestTags.PICTURE_LOADED, TestTags.ARTICLE_COVER) }
        assertEquals("The first title", text(TestTags.ARTICLE_TITLE))
        compose.runOnUiThread { navigation.popBackStack(TopLevelDestination.Home.startRoute, inclusive = false) }

        inHome(post.id)
        compose.onNode(hasTestTag(TestTags.POST_MENU) and hasAnyAncestor(hasTestTag(TestTags.postCard(post.id))), useUnmergedTree = true)
            .performScrollTo().performClick()
        waitFor { exists(TestTags.POST_MENU_EDIT) }
        node(TestTags.POST_MENU_EDIT).performClick()
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) }
        assertFalse("the cover stays as it is", exists(TestTags.composerArticleSection("header")) || exists(TestTags.COMPOSER_TAG_FIELD))
        node(TestTags.COMPOSER_ARTICLE_BODY).performTextReplacement("Better words.")
        open("title")
        assertEquals("The first title", typed(TestTags.COMPOSER_ARTICLE_TITLE))
        node(TestTags.COMPOSER_ARTICLE_TITLE).performTextReplacement("The second title")
        open("preview")
        waitFor { isIn(TestTags.PICTURE_LOADED, TestTags.ARTICLE_COVER) }
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) }

        inHome(post.id)
        waitFor { within(TestTags.postCard(post.id), TestTags.ARTICLE_TITLE) == "The second title" }
        waitFor { isIn(TestTags.PICTURE_LOADED, TestTags.postCard(post.id)) }
        node(TestTags.postCard(post.id)).performClick()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && exists(TestTags.articleBlock(0)) }
        assertEquals("The second title" to "Better words.", text(TestTags.ARTICLE_TITLE) to text(TestTags.articleBlock(0)))
        waitFor { isIn(TestTags.PICTURE_LOADED, TestTags.ARTICLE_COVER) }
        assertEquals("the cover was not uploaded again", 1, uploaded.size)
    }

    @Test
    fun aPublishThatIsStoppedOrRefusedKeepsEverythingAndThenSucceeds() {
        show()
        startArticle()
        node(TestTags.COMPOSER_ARTICLE_BODY).performTextInput("![x](attachment:0)")
        open("title")
        node(TestTags.COMPOSER_ARTICLE_TITLE).performTextInput("A title")
        pickCover()
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { message() == string(R.string.article_blocked_attachment) }
        assertEquals("announced", LiveRegionMode.Polite, node(TestTags.COMPOSER_ERROR).fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
        assertEquals("nothing was sent", 0, writes.sent.size)

        open("content")
        node(TestTags.COMPOSER_ARTICLE_BODY).performTextReplacement("A body")
        waitFor { !exists(TestTags.COMPOSER_ERROR) }
        writes.script = ScriptedWrites.Script.REFUSE_POST
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { message() == string(R.string.composer_failed_post) }
        assertEquals("the cover is taken back", listOf(writes.sent[0].first), writes.deleted)
        assertEquals("A body", typed(TestTags.COMPOSER_ARTICLE_BODY))
        open("title")
        assertEquals("A title", typed(TestTags.COMPOSER_ARTICLE_TITLE))
        open("header")
        assertTrue(exists(TestTags.COMPOSER_COVER))

        val post = publish()
        val article = checkNotNull(ArticleContent.parse(post.details.content))
        assertEquals("A title" to "A body", article.title to article.body)
        assertEquals("one article", 1, compose.runOnUiThread { ownPosts.published.onTop(FeedFilter(), emptyList()) }.size)
        inHome(post.id)
    }

    @Test
    fun aDraftComesBackAsAnArticleWithoutItsCover() {
        show()
        openPhotos()
        picker.answer(photo())
        waitFor { exists(TestTags.composerAttachment(0)) }
        startArticle()
        assertEquals("the photo went, which is said", string(R.string.article_one_cover), message())
        assertFalse(exists(TestTags.COMPOSER_ATTACHMENTS))
        node(TestTags.COMPOSER_ARTICLE_BODY).performTextInput("Half a tho")
        node(TestTags.COMPOSER_TAG_FIELD).performScrollTo().performTextInput("hal")
        open("title")
        node(TestTags.COMPOSER_ARTICLE_TITLE).performTextInput("Half a title")
        pickCover()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor { runBlocking { drafts.read(SyntheticNexus.VIEWER.id) }?.articleTitle == "Half a title" }

        container = newProcess()
        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) }
        assertEquals("Half a tho" to "hal", typed(TestTags.COMPOSER_ARTICLE_BODY) to typed(TestTags.COMPOSER_TAG_FIELD))
        open("title")
        assertEquals("Half a title", typed(TestTags.COMPOSER_ARTICLE_TITLE))
        open("header")
        assertTrue(exists(TestTags.COMPOSER_COVER_ADD) && !exists(TestTags.COMPOSER_COVER))
    }

    @Test
    fun aRotationInEachPartKeepsThePartTheTextsTheCaretAndTheCover() {
        show()
        startArticle()
        node(TestTags.COMPOSER_ARTICLE_BODY).performTextInput("The body")
        node(TestTags.COMPOSER_ARTICLE_BODY).performTextInputSelection(TextRange(3))
        open("title")
        node(TestTags.COMPOSER_ARTICLE_TITLE).performTextInput("The title")
        node(TestTags.COMPOSER_ARTICLE_TITLE).performTextInputSelection(TextRange(4))
        pickCover()
        val shown = mapOf(
            "header" to TestTags.COMPOSER_COVER,
            "title" to TestTags.COMPOSER_ARTICLE_TITLE,
            "preview" to TestTags.COMPOSER_ARTICLE_PREVIEW,
            "content" to TestTags.COMPOSER_ARTICLE_BODY,
        )
        for ((part, element) in shown) {
            open(part)
            restoration.emulateSavedInstanceStateRestore()
            waitFor { exists(element) }
            node(TestTags.composerArticleSection(part)).assertIsSelected()
            when (part) {
                "header" -> waitFor { isIn(TestTags.PICTURE_LOADED, TestTags.COMPOSER_COVER) }
                "title" -> assertEquals("The title" to TextRange(4), typed(element) to caret(element))
                "preview" -> {
                    waitFor { exists(TestTags.articleBlock(0)) }
                    assertEquals("The title" to "The body", text(TestTags.ARTICLE_TITLE) to text(TestTags.articleBlock(0)))
                }
                else -> assertEquals("The body" to TextRange(3), typed(element) to caret(element))
            }
        }
    }

    // The screen

    private fun show() {
        writes.onUpload = { _, file -> uploaded += file.readBytes() }
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, rememberNavController().also { navigation = it }) } }
            }
        }
        waitFor { exists(TestTags.HOME_COMPOSE) }
        node(TestTags.HOME_COMPOSE).performClick()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
    }

    private fun startArticle() {
        node(TestTags.COMPOSER_ADD_ARTICLE).performClick()
        waitFor { exists(TestTags.COMPOSER_ARTICLE_BODY) && !exists(TestTags.COMPOSER_TEXT) }
    }

    /** Shows the part [section]. */
    private fun open(section: String) {
        val tab = TestTags.composerArticleSection(section)
        node(tab).performScrollTo().performClick()
        waitFor { node(tab).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected) == true }
        compose.waitForIdle()
    }

    private fun openPhotos() {
        node(TestTags.COMPOSER_ADD_IMAGE).performClick()
        waitFor { exists(TestTags.COMPOSER_PICK_PHOTOS) }
        node(TestTags.COMPOSER_PICK_PHOTOS).performClick()
        waitFor { picker.asked.isNotEmpty() }
    }

    private fun pickCover(bytes: ByteArray = TestPictures.jpeg(TestPictures.marked(40, 30))) {
        open("header")
        val before = picker.asked.size
        node(TestTags.COMPOSER_COVER_ADD).performClick()
        waitFor { picker.asked.size > before }
        assertEquals("pictures only", "image/*", picker.asked.last().second.type)
        picker.answer(photo(bytes))
        waitFor { isIn(TestTags.PICTURE_LOADED, TestTags.COMPOSER_COVER) }
        assertEquals(string(R.string.article_cover), described(TestTags.COMPOSER_COVER))
    }

    private fun photo(bytes: ByteArray = TestPictures.jpeg(TestPictures.marked(40, 30))): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "photo-${UUID.randomUUID()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        }
        val address = checkNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)).also { offered += it }
        checkNotNull(context.contentResolver.openOutputStream(address)).use { it.write(bytes) }
        return address
    }

    private val ownPosts get() = checkNotNull(container.feed(context)).ownPosts

    private fun publish(): TimelinePost {
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) && exists(TestTags.PUBLISH_NOTICE) }
        return compose.runOnUiThread { ownPosts.published.onTop(FeedFilter(), emptyList()).first() }
    }

    /** Waits for the card of [id] on top of Home, and scrolls to it. */
    private fun inHome(id: String) {
        waitFor {
            compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(id) == 0
        }
        node(TestTags.HOME_LIST).performScrollToKey(id)
    }

    // What is seen

    private fun string(id: Int): String = context.getString(id)

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun typed(tag: String): String = node(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun caret(tag: String): TextRange = node(tag).fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

    private fun described(tag: String): String = node(tag).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].first()

    private fun text(tag: String): String = node(tag).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { it.text }

    /** The text of [tag] in [ancestor]; empty without one. */
    private fun within(ancestor: String, tag: String): String =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(ancestor)), useUnmergedTree = true).fetchSemanticsNodes()
            .singleOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()

    /** The line over the keyboard; empty without one. */
    private fun message(): String = compose.onAllNodesWithTag(TestTags.COMPOSER_ERROR).fetchSemanticsNodes().singleOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun isIn(tag: String, ancestor: String) =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(ancestor)), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 20_000L, condition = condition)
}
