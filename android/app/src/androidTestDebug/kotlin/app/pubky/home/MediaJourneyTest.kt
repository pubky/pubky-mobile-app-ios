package app.pubky.home

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch

/**
 * Pictures and other attachments in Home and on a post's own screen, on the debug build's synthetic Nexus and its pictures (no
 * network). Debug-only, as `HomeFeedJourneyTest`.
 */
@RunWith(AndroidJUnit4::class)
class MediaJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "media-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet()),
    )

    @After
    fun cleanUp() {
        nexus.pictures.gate?.countDown()
        cacheRoot.deleteRecursively()
    }

    @Test
    fun aCardShowsFourPicturesAndThePostsOwnScreenTheRest() {
        show()
        // Two pictures, one of each file format, and their author's.
        val two = SyntheticNexus.compositeId(SyntheticNexus.ADA, 10)
        scrollTo(two)
        waitFor { count(TestTags.PICTURE_LOADED, two) == 2 && count(TestTags.AVATAR_PICTURE, two) == 1 }

        // The same post, reposted, has them too.
        val quote = SyntheticNexus.compositeId(SyntheticNexus.BO, 19)
        scrollTo(quote)
        waitFor { count(TestTags.PICTURE_LOADED, quote) == 2 }

        val six = SyntheticNexus.compositeId(SyntheticNexus.CY, 41)
        scrollTo(six)
        waitFor { count(TestTags.PICTURE_LOADED, six) == 4 }
        assertEquals(1, count(TestTags.POST_MEDIA_MORE, six))
        assertEquals("Cy's own picture is missing", 0, count(TestTags.AVATAR_PICTURE, six))

        // Not with a tap, which on a picture opens the viewer (`MediaViewerJourneyTest`).
        card(six).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) }
        waitFor { count(TestTags.PICTURE_LOADED, six) == 6 }
        assertEquals(0, count(TestTags.POST_MEDIA_MORE, six))
        val said = context.resources.getQuantityString(R.plurals.post_a11y_pictures, 6, 6)
        assertTrue("$said in ${spoken(six)}", spoken(six).any { it.startsWith(said) })
    }

    @Test
    fun aPictureThatIsLateOrFailsHoldsItsPlace() {
        nexus.pictures.gate = CountDownLatch(1)
        show()
        val slow = SyntheticNexus.compositeId(SyntheticNexus.BO, 25)
        scrollTo(slow)
        waitFor { count(TestTags.PICTURE_LOADING, slow) == 1 }
        val place = inCard(TestTags.media(nexus.filesOf(slow).single().uri), slow).getBoundsInRoot()
        assertEquals(1.6f, place.width / place.height, 0.02f)
        nexus.pictures.gate?.countDown()
        waitFor { count(TestTags.PICTURE_LOADED, slow) == 1 }

        for ((author, number) in listOf(SyntheticNexus.CY to 26, SyntheticNexus.CY to 32)) {
            val failed = SyntheticNexus.compositeId(author, number)
            scrollTo(failed)
            waitFor { count(TestTags.PICTURE_FAILED, failed) == 1 }
            val bounds = inCard(TestTags.media(nexus.filesOf(failed).single().uri), failed).getBoundsInRoot()
            assertEquals("the place it was loading in", place.height.value, bounds.height.value, 1f)
        }
    }

    /** What a listener is told of each kind of file, in the one item the card is; no part of it is a control. */
    @Test
    fun aCardSaysHowManyAttachmentsItHasAndTheirNames() {
        show()
        val resources = context.resources
        fun named(plural: Int, vararg files: Int, of: String): String {
            val names = files.joinToString(", ") { nexus.filesOf(of)[it].name }
            return context.getString(R.string.post_a11y_media_named, resources.getQuantityString(plural, files.size, files.size), names)
        }
        val documents = SyntheticNexus.compositeId(SyntheticNexus.CY, 23)
        val film = SyntheticNexus.compositeId(SyntheticNexus.BO, 28)
        val songs = SyntheticNexus.compositeId(SyntheticNexus.ADA, 30)
        val expected = listOf(
            documents to named(R.plurals.post_a11y_files, 0, 1, of = documents),
            film to named(R.plurals.post_a11y_pictures, 1, of = film) + ", " + named(R.plurals.post_a11y_videos, 0, of = film),
            songs to named(R.plurals.post_a11y_audio, 0, 1, of = songs),
        )
        for ((post, said) in expected) {
            scrollTo(post)
            assertTrue("$said in ${spoken(post)}", said in spoken(post))
            assertFalse(SemanticsProperties.ContentDescription in card(post).fetchSemanticsNode().config)
        }
    }

    private fun show() {
        val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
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

    private fun spoken(id: String): List<String> = card(id).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }

    private fun inCard(tag: String, id: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true)

    private fun count(tag: String, id: String): Int =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
