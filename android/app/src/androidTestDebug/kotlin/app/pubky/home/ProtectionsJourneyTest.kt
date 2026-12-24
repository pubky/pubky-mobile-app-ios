package app.pubky.home

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.SyntheticViewerPolicy
import app.pubky.debug.syntheticHomeFeed
import app.pubky.moderation.LocalProtections
import app.pubky.moderation.ViewerPolicy
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.FeedKind
import app.pubky.nexus.NexusUserDetails
import app.pubky.pictures.LocalPictures
import app.pubky.ui.Avatar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Moderated posts, flagged people's pictures and muted authors in Home and on a post's own screen, on the debug build's
 * synthetic Nexus: the iPhone app's `ModerationBlurUITests`, and its mutes.
 */
@RunWith(AndroidJUnit4::class)
class ProtectionsJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "protections-journey-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet()),
        withProtected = true,
    )

    private val moderated = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.MODERATED)
    private val repost = SyntheticNexus.compositeId(SyntheticNexus.BO, SyntheticNexus.MODERATED_REPOST)
    private val media = SyntheticNexus.compositeId(SyntheticNexus.GIL, SyntheticNexus.MODERATED_MEDIA)
    private val unflagged = SyntheticNexus.compositeId(SyntheticNexus.GIL, SyntheticNexus.UNFLAGGED)
    private val placeholder = context.getString(R.string.post_moderated)
    private val showAction = context.getString(R.string.post_moderated_show)

    @After
    fun cleanUp() {
        cacheRoot.deleteRecursively()
    }

    @Test
    fun aModeratedPostIsCoveredWhereverItIsDrawnUntilTheReaderShowsIt() {
        show()
        // Neither what is drawn nor what a listener is told or offered has anything of the post, in its card or in a repost of it.
        for (id in listOf(moderated, repost, media)) {
            scrollTo(id)
            assertEquals(1, count(TestTags.POST_MODERATED, id))
            assertNothingOfItIn(id)
            assertTrue(placeholder in spoken(id))
            assertTrue(showAction in actions(id))
            if (id == repost) assertTrue("the reposter's own words stay", spoken(id).any { it.startsWith("My words") })
        }
        assertEquals(0, count(TestTags.POST_MEDIA, media))
        // Its pictures and file cannot be opened either: the card offers its author and to show the post, and nothing else.
        val profileAction = context.getString(R.string.post_a11y_open_profile, SyntheticNexus.GIL.name)
        assertEquals(listOf(profileAction, showAction), actions(media))
        val hidden = nexus.filesOf(media).map { it.path }
        // The author's picture has arrived, so the post's would have been asked for by now.
        waitFor { count(TestTags.AVATAR_PICTURE, media) + count(TestTags.AVATAR_BLURRED, media) > 0 }
        assertEquals(emptyList<String>(), pictureRequests().filter { path -> hidden.any { it in path } })

        // Nor is anything asked about its link.
        fun askedAbout() = synchronized(nexus.links.requests) { nexus.links.requests.count { "hidden.example.com" in it } }
        assertEquals(0, askedAbout())

        // A tap shows the post and does not open it; the repost shows it too.
        scrollTo(moderated)
        inCard(TestTags.POST_MODERATED, moderated).performClick()
        waitFor { count(TestTags.POST_MODERATED, moderated) == 0 }
        assertTrue(exists(TestTags.SCREEN_HOME))
        assertTrue(spoken(moderated).any { it.startsWith(SyntheticNexus.HIDDEN_TEXT) })
        waitFor { askedAbout() == 1 }
        scrollTo(repost)
        assertEquals(0, count(TestTags.POST_MODERATED, repost))
        assertTrue(spoken(repost).any { it.startsWith(SyntheticNexus.HIDDEN_TEXT) })

        // The other one is still covered on its own screen. The action a listener has shows it there, and back in the feed.
        scrollTo(media)
        card(media).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && exists(TestTags.postCard(media)) }
        assertEquals(1, count(TestTags.POST_MODERATED, media))
        assertNothingOfItIn(media)
        val action = card(media).fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == showAction }
        compose.runOnUiThread { action.action() }
        waitFor { count(TestTags.PICTURE_LOADED, media) == 2 }
        val pictures = context.resources.getQuantityString(R.plurals.post_a11y_pictures, 2, 2)
        assertEquals(
            listOf(
                profileAction,
                context.getString(R.string.post_a11y_open_media, pictures),
                context.getString(R.string.post_a11y_open_file, nexus.filesOf(media).last().name),
            ),
            actions(media),
        )
        assertFalse(exists(TestTags.MEDIA_VIEWER))
        assertTrue(spoken(media).any { it.startsWith(SyntheticNexus.HIDDEN_TEXT) })
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.SCREEN_HOME) && !exists(TestTags.SCREEN_POST) }
        scrollTo(media)
        assertEquals(0, count(TestTags.POST_MODERATED, media))
    }

    @Test
    fun aModeratedCollectionIsCoveredInItsCardAndInARepost() {
        show()
        val said = context.getString(R.string.post_collection_moderated)
        val reposted = SyntheticNexus.compositeId(SyntheticNexus.CY, SyntheticNexus.MODERATED_COLLECTION_REPOST)
        scrollTo(reposted)
        assertTrue(said in spoken(reposted))
        assertNothingOfItIn(reposted)

        compose.onNodeWithTag(TestTags.HOME_FILTERS_BUTTON).performClick()
        waitFor { exists(TestTags.FILTER_DRAWER) }
        compose.onNodeWithTag(TestTags.filterOption("content", FeedKind.COLLECTIONS.rawValue)).performScrollTo().performClick()
        val collection = SyntheticNexus.compositeId(SyntheticNexus.GIL, SyntheticNexus.MODERATED_COLLECTION)
        waitFor { hasKey(collection) }
        assertEquals("the whole card is the placeholder", listOf(said), spoken(collection))
        card(collection).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { spoken(collection).any { SyntheticNexus.HIDDEN_TEXT in it } }
        assertFalse(exists(TestTags.SCREEN_POST))
    }

    @Test
    fun aFlaggedPersonsPictureIsCoveredUntilItIsTappedWhichDoesNotOpenThem() {
        show()
        scrollTo(unflagged)
        waitFor { count(TestTags.AVATAR_BLURRED, unflagged) == 1 }
        assertEquals("their post is not", 0, count(TestTags.POST_MODERATED, unflagged))
        inCard(TestTags.AVATAR_BLURRED, unflagged).performClick()
        waitFor { count(TestTags.AVATAR_BLURRED, unflagged) == 0 }
        assertTrue(exists(TestTags.SCREEN_HOME))
        assertEquals(1, count(TestTags.AVATAR_PICTURE, unflagged))

        card(unflagged).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) }
        waitFor { count(TestTags.AVATAR_PICTURE, unflagged) == 1 }
        assertEquals("shown on the post's own screen too", 0, count(TestTags.AVATAR_BLURRED, unflagged))
    }

    /** Before Android 12 nothing can be blurred, so nothing of the picture is drawn. */
    @Test
    fun whereNothingCanBeBlurredTheInitialStandsInForAFlaggedPicture() {
        val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus))
        val gil = runBlocking {
            checkNotNull(container.homeReader).read { repository, epoch ->
                repository.fetchUser(SyntheticNexus.GIL.id, SyntheticNexus.VIEWER.id, epoch)
            }
        }.details
        showAvatar(container, gil)
        waitFor { avatarCount(TestTags.AVATAR_BLURRED) == 1 }
        assertEquals(0, avatarCount(TestTags.AVATAR_PICTURE))
        compose.onNodeWithTag(TestTags.AVATAR_BLURRED, useUnmergedTree = true).performClick()
        waitFor { avatarCount(TestTags.AVATAR_PICTURE) == 1 }
        assertEquals(0, avatarCount(TestTags.AVATAR_BLURRED))
    }

    @Test
    fun postsByAMutedAuthorAreAbsentAndPagingGoesOnPastThem() {
        show()
        val after = SyntheticNexus.compositeId(SyntheticNexus.BO, SyntheticNexus.MUTED_REPOST)
        scrollTo(after)
        assertTrue("someone else's repost of one stays", spoken(after).any { it.startsWith("Synthetic post 1 by a muted author") })
        // The last post: every page was reached.
        val last = nexus.compositeIds.last()
        scrollTo(last)
        for (id in nexus.compositeIds) assertEquals(id, !id.startsWith(SyntheticNexus.MO.id), hasKey(id))
    }

    /** The policy's own set changes in place, and nothing is asked of Nexus again. */
    @Test
    fun mutingAndUnmutingChangesTheListOnScreen() {
        val muted = mutableStateSetOf<String>()
        show(
            object : ViewerPolicy {
                override val blursModerated = true
                override val mutedAuthors = muted
            },
        )
        val first = nexus.compositeIds.first()
        val author = first.substringBefore(':')
        val other = nexus.compositeIds.first { !it.startsWith(author) }
        waitFor { hasKey(first) && hasKey(other) }

        compose.runOnUiThread { muted += author }
        waitFor { !hasKey(first) }
        assertTrue(hasKey(other))
        compose.runOnUiThread { muted -= author }
        waitFor { hasKey(first) }
        assertTrue(hasKey(other))
    }

    @Test
    fun aFeedWithNothingButMutedAuthorsSaysSo() {
        val everyone = object : ViewerPolicy {
            override val blursModerated = true
            override val mutedAuthors = nexus.compositeIds.map { it.substringBefore(':') }.toSet()
        }
        show(everyone)
        waitFor { exists(TestTags.HOME_EMPTY) }
        val text = context.getString(R.string.home_empty_muted)
        val shown = compose.onAllNodes(hasAnyAncestor(hasTestTag(TestTags.HOME_EMPTY))).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
        assertTrue("$text in $shown", text in shown)
    }

    private fun show(policy: ViewerPolicy = SyntheticViewerPolicy) {
        val container = AppContainer(syntheticHomeFeed(cacheRoot, nexus, policy = policy))
        compose.setContent { PubkyTheme { PubkyApp(container = container) } }
    }

    private fun showAvatar(container: AppContainer, user: NexusUserDetails) = compose.setContent {
        CompositionLocalProvider(
            LocalPictures provides container.pictures(context),
            LocalProtections provides checkNotNull(container.protections),
        ) {
            PubkyTheme { Avatar(name = user.name, size = 64.dp, user = user, canBlur = false) }
        }
    }

    private fun assertNothingOfItIn(id: String) {
        val files = nexus.filesOf(id).map { it.name }
        val told = spoken(id) + actions(id)
        for (hidden in files + listOf(SyntheticNexus.HIDDEN_TEXT, "hidden.example.com", SyntheticNexus.DEE.name)) {
            assertFalse("$hidden in $told", told.any { hidden in it })
        }
        assertFalse(SemanticsProperties.ContentDescription in card(id).fetchSemanticsNode().config)
    }

    /** Down Home's list, page by page, to the post [id]; from the top, as the list may be past it. */
    private fun scrollTo(id: String) {
        if (hasKey(id)) {
            compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(id)
        } else {
            for (listed in nexus.compositeIds.filterNot { it.startsWith(SyntheticNexus.MO.id) }) {
                waitFor { hasKey(listed) }
                compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(listed)
                if (listed == id) break
            }
        }
        compose.waitForIdle()
    }

    private fun hasKey(key: Any): Boolean = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes()
        .singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key)?.let { it >= 0 } == true

    private fun card(id: String): SemanticsNodeInteraction = compose.onNodeWithTag(TestTags.postCard(id))

    private fun spoken(id: String): List<String> = card(id).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }

    private fun actions(id: String): List<String> =
        card(id).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

    private fun inCard(tag: String, id: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true)

    private fun count(tag: String, id: String): Int =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun avatarCount(tag: String): Int = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size

    /** Under the list's own lock: requests are added from other threads. */
    private fun pictureRequests(): List<String> = synchronized(nexus.pictures.requests) { nexus.pictures.requests.toList() }

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
