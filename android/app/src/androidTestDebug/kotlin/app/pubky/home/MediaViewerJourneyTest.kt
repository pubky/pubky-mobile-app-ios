package app.pubky.home

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticFile
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.media.LocalMediaViewer
import app.pubky.media.MediaViewer
import app.pubky.media.MediaViewerHolder
import app.pubky.media.ViewedMedia
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.LocalPictures
import app.pubky.posttext.PostLink
import app.pubky.ui.NarrowPhoneWithLargeText
import app.pubky.ui.TestTags
import app.pubky.ui.assertTextsAreWhole
import app.pubky.ui.assertTouchable
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.UUID

/**
 * Opening the pictures, videos and files of a post, from Home and from its own screen, on the debug build's synthetic Nexus and
 * its pictures. Every activity the app tries to start is caught by the test's monitor and never launched. Zooming and pulling
 * are `ZoomStateTest`'s.
 */
@RunWith(AndroidJUnit4::class)
class MediaViewerJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val cacheRoot = File(context.cacheDir, "media-viewer-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet()),
    )
    private val container by lazy { AppContainer(syntheticHomeFeed(cacheRoot, nexus)) }
    private val started: MutableList<Intent> = Collections.synchronizedList(mutableListOf())
    private val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
            started += intent
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }

    @Before
    fun catchIntents() = instrumentation.addMonitor(monitor)

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(monitor)
        cacheRoot.deleteRecursively()
    }

    @Test
    fun theViewerHoldsWhatTheCardLeavesOutKeepsItsPageThroughARecreationAndBackReturnsToTheSamePlace() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { PubkyApp(container = container) } }
        val six = SyntheticNexus.compositeId(SyntheticNexus.CY, 41)
        val files = nexus.filesOf(six)
        scrollTo(six)
        waitFor { count(TestTags.PICTURE_LOADED, TestTags.postCard(six)) == 4 }
        val top = card(six).getBoundsInRoot().top

        // The "+2" is on the fourth picture.
        inCard(TestTags.POST_MEDIA_MORE, six).performClick()
        waitFor { exists(TestTags.MEDIA_VIEWER) }
        assertPosition(4, 6)
        waitFor { count(TestTags.PICTURE_LOADED, TestTags.viewerPage(files[3].uri)) == 1 }
        compose.onNodeWithTag(TestTags.viewerPage(files[3].uri)).assertContentDescriptionEquals(files[3].name)

        compose.onNodeWithTag(TestTags.MEDIA_VIEWER).performTouchInput { swipeLeft() }
        waitFor { position() == positionText(5, 6) }
        compose.waitForIdle()
        waitFor { count(TestTags.PICTURE_LOADED, TestTags.viewerPage(files[4].uri)) == 1 }

        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.MEDIA_VIEWER) }
        assertPosition(5, 6)

        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitFor { !exists(TestTags.MEDIA_VIEWER) }
        assertTrue(exists(TestTags.SCREEN_HOME))
        assertEquals(top, card(six).getBoundsInRoot().top)

        // On the post's own screen a tap opens the picture tapped, and the button closes.
        card(six).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && exists(TestTags.postCard(six)) }
        inCard(TestTags.media(files[1].uri), six).performClick()
        waitFor { exists(TestTags.MEDIA_VIEWER) }
        assertPosition(2, 6)
        compose.onNodeWithTag(TestTags.MEDIA_VIEWER_CLOSE)
            .assertContentDescriptionEquals(context.getString(R.string.media_viewer_close))
            .assertTouchHeightIsEqualTo(48.dp).assertTouchWidthIsEqualTo(48.dp)
            .performClick()
        waitFor { !exists(TestTags.MEDIA_VIEWER) }
        assertTrue(exists(TestTags.SCREEN_POST))
    }

    @Test
    fun aPictureThatFailsSaysSoAndOneWhoseFullSizeFailsKeepsTheCards() {
        show()
        val wide = SyntheticNexus.compositeId(SyntheticNexus.CY, 20)
        val file = nexus.filesOf(wide).single()
        val main = mainPath(file)
        nexus.pictures.failing += main
        scrollTo(wide)
        waitFor { count(TestTags.PICTURE_LOADED, TestTags.postCard(wide)) == 1 }
        inCard(TestTags.media(file.uri), wide).performClick()
        val page = TestTags.viewerPage(file.uri)
        waitFor { exists(page) }
        // Shown at once, and still there when the full one has been asked for and refused.
        assertEquals(1, count(TestTags.PICTURE_LOADED, page))
        waitFor { main in pictureRequests() }
        compose.waitForIdle()
        assertEquals(1, count(TestTags.PICTURE_LOADED, page))
        assertFalse("one picture needs no counter", exists(TestTags.MEDIA_VIEWER_COUNTER))
        close()

        val missing = SyntheticNexus.compositeId(SyntheticNexus.CY, 26)
        val lost = nexus.filesOf(missing).single()
        scrollTo(missing)
        waitFor { count(TestTags.PICTURE_FAILED, TestTags.postCard(missing)) == 1 }
        inCard(TestTags.media(lost.uri), missing).performClick()
        waitFor { count(TestTags.PICTURE_FAILED, TestTags.viewerPage(lost.uri)) == 1 }
        close()
    }

    @Test
    fun aFileOpensInTheBrowserFromARowAndAsAnActionOfTheCard() {
        show()
        val id = SyntheticNexus.compositeId(SyntheticNexus.CY, 23)
        val files = nexus.filesOf(id)
        scrollTo(id)
        fun leave() {
            val before = started.size
            compose.onNodeWithTag(TestTags.LEAVE_OPEN).performClick()
            waitFor { started.size == before + 1 && !exists(TestTags.LEAVE) }
        }
        for (file in files) {
            inCard(TestTags.media(file.uri), id).assertHeightIsAtLeast(48.dp).performClick()
            leave()
        }
        val actions = actions(id).filter { action -> files.any { it.name in action.label } }
        assertEquals(files.map { context.getString(R.string.post_a11y_open_file, it.name) }, actions.map { it.label })
        for (action in actions) {
            compose.runOnUiThread { action.action() }
            leave()
        }
        assertEquals((files + files).map { "https://synthetic-nexus.invalid${mainPath(it)}" }, started.map { it.dataString })
        for (intent in started.toList()) {
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
            assertTrue("in a task of its own", intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        }
        assertTrue("the post is not opened as well", exists(TestTags.SCREEN_HOME))
    }

    /** Beside the button that plays it (`PlaybackJourneyTest`), a tap on either is a tap on the card. */
    @Test
    fun aTapBesideThePlayButtonOfAVideoOrAnAudioFileOpensThePost() {
        show()
        for (id in listOf(SyntheticNexus.compositeId(SyntheticNexus.ADA, 21), SyntheticNexus.compositeId(SyntheticNexus.ADA, 30))) {
            scrollTo(id)
            val play = nexus.filesOf(id).map { context.getString(if (it.extension == "mp4") R.string.media_play_video else R.string.media_play, it.name) }
            assertEquals(listOf(profileAction(SyntheticNexus.ADA.name)) + play, actions(id).map { it.label })
            inCard(TestTags.media(nexus.filesOf(id).first().uri), id).performTouchInput { click(topRight + Offset(-20f, 20f)) }
            waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) }
            assertFalse(exists(TestTags.MEDIA_VIEWER))
            compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
            waitFor { exists(TestTags.SCREEN_HOME) && !exists(TestTags.SCREEN_POST) }
        }
        assertEquals(emptyList<Intent>(), started.toList())
        assertEquals("nothing was played", emptyList<String>(), nexus.media.requests.toList())
    }

    @Test
    fun ofFiveVideosOnlyTheBadgeOpensTheViewer() {
        val viewer = MediaViewerHolder()
        val opened = mutableListOf<PostLink.Post>()
        val films = (1..5).map { file("film-$it.mp4", "video/mp4") }
        val post = TimelinePost(post("0000FILMS"), author = null, attachments = films, original = null)
        showCard(post, viewer) { opened += it }
        compose.onNodeWithTag(TestTags.media(films[0].uri), useUnmergedTree = true).performClick()
        assertEquals(listOf(post.link), opened)
        assertEquals(null, viewer.shown)

        compose.onNodeWithTag(TestTags.POST_MEDIA_MORE, useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(films, viewer.shown?.files)
        assertEquals(3, viewer.shown?.start)
        assertEquals("the post is not opened as well", 1, opened.size)
    }

    /** Each post's own pictures, told apart, and the viewer never holds the other's. */
    @Test
    fun aQuoteOffersItsPicturesAndThoseOfTheOriginalApart() {
        val viewer = MediaViewerHolder()
        val own = listOf(file("own.png", "image/png"))
        val theirs = listOf(file("a.mp4", "video/mp4"), file("b.png", "image/png"), file("c.png", "image/png"))
        val original = EmbeddedPost(post("0000ORIGINAL"), author = null, attachments = theirs)
        val quote = TimelinePost(post("0000QUOTE", reposted = original.post.details.uri), author = null, attachments = own, original = original)
        showCard(quote, viewer) {}

        val resources = context.resources
        val one = resources.getQuantityString(R.plurals.post_a11y_pictures, 1, 1)
        val several = resources.getQuantityString(R.plurals.post_a11y_pictures, 2, 2) + ", " + resources.getQuantityString(R.plurals.post_a11y_videos, 1, 1)
        val expected = listOf(
            context.getString(R.string.post_a11y_open_media, one),
            context.getString(R.string.post_a11y_open_original_media, several),
        )
        val actions = actions(quote.id).filter { it.label in expected }
        assertEquals(expected, actions.map { it.label })
        compose.runOnUiThread { actions[0].action() }
        assertEquals(own, viewer.shown?.files)
        viewer.close()
        compose.runOnUiThread { actions[1].action() }
        assertEquals(theirs, viewer.shown?.files)
        assertEquals("on the first picture", 1, viewer.shown?.start)
        viewer.close()
        compose.onNodeWithTag(TestTags.media(theirs[2].uri), useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(theirs, viewer.shown?.files)
        assertEquals(2, viewer.shown?.start)
    }

    /** The card is given another version of its post, as a refresh does, while the viewer is open on it. */
    @Test
    fun theViewerFollowsItsPostWhenARefreshChangesIt() {
        val viewer = MediaViewerHolder()
        val pictures = (1..3).map { file("$it.png", "image/png") }
        val film = file("film.mp4", "video/mp4")
        fun version(files: List<NexusFileDetails>, deleted: Boolean? = null) =
            post("0000LIVE").let { TimelinePost(it.copy(details = it.details.copy(deleted = deleted)), author = null, attachments = files, original = null) }
        var shown by mutableStateOf(version(pictures))
        compose.setContent {
            CompositionLocalProvider(LocalMediaViewer provides viewer) {
                PubkyTheme {
                    PostCard(post = shown, viewer = null, now = 0, openPost = {})
                    viewer.shown?.let { MediaViewer(it, close = viewer::close, turnedTo = viewer::turnedTo) }
                }
            }
        }
        fun open(file: NexusFileDetails) {
            compose.onNodeWithTag(TestTags.media(file.uri), useUnmergedTree = true).performClick()
            waitFor { exists(TestTags.MEDIA_VIEWER) }
        }
        open(pictures[0])
        compose.onNodeWithTag(TestTags.MEDIA_VIEWER).performTouchInput { swipeLeft() }
        waitFor { position() == positionText(2, 3) }
        compose.waitForIdle()

        // One before it more, the one after it gone: the picture swiped to stays.
        compose.runOnUiThread { shown = version(listOf(film, pictures[0], pictures[1])) }
        waitFor { position() == positionText(3, 3) }
        assertTrue(exists(TestTags.viewerPage(pictures[1].uri)))
        compose.runOnUiThread { shown = version(listOf(film, pictures[0])) }
        waitFor { !exists(TestTags.MEDIA_VIEWER) }

        open(pictures[0])
        compose.runOnUiThread { shown = version(emptyList(), deleted = true) }
        waitFor { !exists(TestTags.MEDIA_VIEWER) }

        // The post in a repost: deleted, then replaced by nothing at all.
        val quoted = version(pictures)
        fun quote(original: EmbeddedPost?) = TimelinePost(post("0000QUOTE", reposted = quoted.details.uri), author = null, attachments = emptyList(), original = original)
        val live = EmbeddedPost(quoted.post, author = null, attachments = pictures)
        val gone = EmbeddedPost(version(emptyList(), deleted = true).post, author = null, attachments = emptyList())
        for (next in listOf(gone, null)) {
            compose.runOnUiThread { shown = quote(live) }
            compose.waitForIdle()
            open(pictures[2])
            compose.runOnUiThread { shown = quote(next) }
            waitFor { !exists(TestTags.MEDIA_VIEWER) }
        }
    }

    @Test
    fun onANarrowPhoneAtTwiceTheTextSizeTheViewersControlsAreInReachAndAFailureIsWhole() {
        val post = listOf(SyntheticNexus.ADA, SyntheticNexus.BO, SyntheticNexus.CY).map { SyntheticNexus.compositeId(it, 28) }.single { it in nexus.compositeIds }
        val film = nexus.filesOf(post).first { it.extension == "mp4" }
        nexus.media.corrupt += mainPath(film)
        // The film, and a v1 picture, which Nexus has no details of: they are built from its address, as in the app.
        val files = nexus.filesOf(post).map { checkNotNull(it.details ?: NexusFileDetails.v1Media(it.uri, CrateV1MediaNames)) }
        val media = checkNotNull(ViewedMedia.of(post, files, checkNotNull(film.details)))
        compose.setContent {
            NarrowPhoneWithLargeText {
                CompositionLocalProvider(LocalPictures provides container.pictures(context)) { PubkyTheme { MediaViewer(media, close = {}, turnedTo = {}) } }
            }
        }
        waitFor { exists(TestTags.MEDIA_VIEWER) }
        fun inViewer(tag: String) = compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(TestTags.MEDIA_VIEWER)), useUnmergedTree = true)
        inViewer(TestTags.MEDIA_VIEWER_CLOSE).assertIsDisplayed().assertTouchable()
        inViewer(TestTags.MEDIA_VIEWER_COUNTER).assertIsDisplayed()
        inViewer(TestTags.mediaPlay(film.uri)).assertIsDisplayed().assertTouchable().performClick()
        // The player starts and gives up: as long as `PlaybackJourneyTest` waits for that.
        compose.waitUntil(timeoutMillis = 20_000L) { exists(TestTags.mediaFailed(film.uri)) }
        inViewer(TestTags.mediaFailed(film.uri)).performScrollTo().assertIsDisplayed()
        assertEquals(1, compose.assertTextsAreWhole(TestTags.mediaFailed(film.uri)))
        inViewer(TestTags.mediaPlay(film.uri)).performScrollTo().assertIsDisplayed().assertTouchable()
    }

    private fun show() = compose.setContent { PubkyTheme { PubkyApp(container = container) } }

    private fun showCard(post: TimelinePost, viewer: MediaViewerHolder, openPost: (PostLink.Post) -> Unit) = compose.setContent {
        CompositionLocalProvider(LocalMediaViewer provides viewer) {
            PubkyTheme { PostCard(post = post, viewer = null, now = 0, openPost = openPost) }
        }
    }

    private fun file(name: String, type: String) = NexusFileDetails(
        id = name,
        name = name,
        src = "",
        contentType = type,
        size = 0,
        createdAt = 0,
        indexedAt = 0,
        ownerId = AUTHOR,
        uri = "pubky://$AUTHOR/pub/pubky.app/files/$name",
        urls = NexusFileUrls(main = "$AUTHOR/$name/main", feed = null, small = null),
    )

    private fun post(id: String, reposted: String? = null) = NexusPost(
        details = NexusPostDetails(
            id = id,
            content = "Synthetic words.",
            indexedAt = 0,
            author = AUTHOR,
            kind = "note",
            uri = "pubky://$AUTHOR/pub/pubky.app/posts/$id",
        ),
        counts = NexusPostCounts(tags = 0, uniqueTags = 0, replies = 0, reposts = 0),
        tags = emptyList(),
        relationships = NexusPostRelationships(reposted = reposted, mentioned = emptyList()),
    )

    private fun mainPath(file: SyntheticFile): String = (if (file.isLegacy) "" else "/v1") + "/static/files/${file.path}/main"

    private fun profileAction(name: String): String = context.getString(R.string.post_a11y_open_profile, name)

    private fun positionText(position: Int, count: Int): String = context.getString(R.string.media_viewer_position, position, count)

    private fun position(): String =
        compose.onNodeWithTag(TestTags.MEDIA_VIEWER_COUNTER).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }

    private fun assertPosition(position: Int, count: Int) = assertEquals(positionText(position, count), position())

    private fun close() {
        compose.onNodeWithTag(TestTags.MEDIA_VIEWER_CLOSE).performClick()
        waitFor { !exists(TestTags.MEDIA_VIEWER) }
    }

    /** Down Home's list, page by page, to the post [id]. */
    private fun scrollTo(id: String) {
        for (listed in nexus.compositeIds) {
            waitFor { hasKey(listed) }
            compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(listed)
            if (listed == id) break
        }
        compose.waitForIdle()
    }

    private fun hasKey(key: Any): Boolean = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes()
        .singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key)?.let { it >= 0 } == true

    private fun card(id: String): SemanticsNodeInteraction = compose.onNodeWithTag(TestTags.postCard(id))

    private fun actions(id: String): List<CustomAccessibilityAction> =
        card(id).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()

    private fun inCard(tag: String, id: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true)

    /** How many there are of [tag] inside what is tagged [place]: the viewer's picture and the card's have the same tag. */
    private fun count(tag: String, place: String): Int =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(place)), useUnmergedTree = true).fetchSemanticsNodes().size

    /** Under the list's own lock: requests are added from other threads. */
    private fun pictureRequests(): List<String> = synchronized(nexus.pictures.requests) { nexus.pictures.requests.toList() }

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        /** An invented account, shaped like a pubky. */
        const val AUTHOR = "testxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxauth"
    }
}
