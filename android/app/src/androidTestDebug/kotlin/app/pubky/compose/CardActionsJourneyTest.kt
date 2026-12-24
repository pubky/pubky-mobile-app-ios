package app.pubky.compose

import android.content.ClipboardManager
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.media.endlessPlayback
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.TopLevelDestination
import app.pubky.navigation.openPost
import app.pubky.navigation.openProfile
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.TimelinePost
import app.pubky.post.ROW_ARTICLE_END
import app.pubky.post.ROW_POST
import app.pubky.post.ROW_REPLIES
import app.pubky.posttext.PostLink
import app.pubky.profile.ProfileTab
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.tapInPlace
import app.pubky.ui.theme.PubkyTheme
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

/** What a card and a post's screen let the viewer do, from the tap to what every list shows after it, over the synthetic Nexus and [ScriptedWrites]. */
@RunWith(AndroidJUnit4::class)
class CardActionsJourneyTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "card-actions-${UUID.randomUUID()}")

    /** An hour old, so that what is published is newer than all of it. */
    private val origin = System.currentTimeMillis() - 3_600_000
    private val nexus = SyntheticNexus(
        origin = origin,
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet()),
        withProtected = true,
    )
    private val writes = ScriptedWrites(latencyMillis = 0)
    private val scope = MainScope()
    private val container =
        AppContainer(syntheticHomeFeed(root, nexus, login = writes.login, composers = writes.composers(ComposerDraftStore(File(root, "drafts")), scope)))
    private val published get() = checkNotNull(container.feed(context)).ownPosts.published
    private lateinit var navigation: NavHostController
    private lateinit var view: View

    /** Ada's first post, which has replies and a repost. */
    private val answered = SyntheticNexus.compositeId(SyntheticNexus.ADA, 1)

    @After
    fun cleanUp() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun aReplyFromACardIsInItsThreadOnceAndCountedOnceAlsoWhenNexusHasIt() {
        val replies = nexus.replyIds(answered)
        show()
        tap(answered, TestTags.POST_REPLY)
        waitFor { exists(TestTags.COMPOSER_PARENT) }
        publish("My answer.")
        val reply = newest(FeedFilter(author = SyntheticNexus.VIEWER.id, authorReplies = true))
        assertEquals(SyntheticNexus.ADA.id, reply.post.relationships.replied?.substringAfter("//")?.substringBefore('/'))
        waitFor { says(answered, R.plurals.post_a11y_replies, replies.size + 1) }

        node(TestTags.PUBLISH_NOTICE_VIEW).performClick()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && indexOf(TestTags.POST_DETAIL_LIST, reply.id) >= 0 }
        fun checkThread() {
            assertEquals(indexOf(TestTags.POST_DETAIL_LIST, replies.last()) + 1, indexOf(TestTags.POST_DETAIL_LIST, reply.id))
            node(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_REPLIES)
            val heading = node(TestTags.POST_DETAIL_REPLIES).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            assertEquals(context.getString(R.string.post_detail_replies_count, replies.size + 1), heading)
            node(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_POST)
            assertTrue(says(answered, R.plurals.post_a11y_replies, replies.size + 1))
        }
        checkThread()

        nexus.index(reply.post)
        refresh(TestTags.POST_DETAIL_LIST)
        waitFor { compose.runOnUiThread { published.post(reply.id) } == null }
        checkThread()
        backHome()
        refresh(TestTags.HOME_LIST)
        waitFor { indexOf(TestTags.HOME_LIST, reply.id) >= 0 }
        node(TestTags.HOME_LIST).performScrollToKey(answered)
        waitFor { says(answered, R.plurals.post_a11y_replies, replies.size + 1) }
    }

    @Test
    fun aPlainRepostIsOnTopOnceCountsOnceAndItsPillsAndViewLeadToTheOriginal() {
        show()
        tap(answered, TestTags.POST_REPOST)
        waitFor { exists(TestTags.COMPOSER_REPOST_PREVIEW) }
        publish("")
        val repost = newest()
        viewLeadsToTheOriginal(repost.id)
        backHome()
        waitFor { indexOf(TestTags.HOME_LIST, repost.id) == 0 && says(answered, R.plurals.post_a11y_reposts, 2) }
        node(TestTags.HOME_LIST).performScrollToKey(repost.id)
        assertTrue("it shows the original's counts", says(repost.id, R.plurals.post_a11y_reposts, 2))

        nexus.index(repost.post)
        refresh(TestTags.HOME_LIST)
        waitFor { compose.runOnUiThread { published.post(repost.id) } == null }
        compose.waitForIdle()
        assertEquals(0, indexOf(TestTags.HOME_LIST, repost.id))
        assertEquals(1, compose.onAllNodesWithTag(TestTags.postCard(repost.id)).fetchSemanticsNodes().size)
        for (id in listOf(repost.id, answered)) {
            node(TestTags.HOME_LIST).performScrollToKey(id)
            waitFor { says(id, R.plurals.post_a11y_reposts, 2) }
        }

        tap(repost.id, TestTags.POST_REPLY)
        waitFor { exists(TestTags.COMPOSER_PARENT) }
        publish("To the original.")
        assertTrue(writes.sent.last().second.contains(answered.substringAfter(':')))
        viewLeadsToTheOriginal(repost.id)
    }

    /** Taps the notice's "View": what opens is the screen of [answered] with its replies, not that of [repost]. */
    private fun viewLeadsToTheOriginal(repost: String) {
        waitFor { exists(TestTags.PUBLISH_NOTICE_VIEW) }
        node(TestTags.PUBLISH_NOTICE_VIEW).performClick()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && exists(TestTags.postCard(answered)) }
        assertFalse(exists(TestTags.postCard(repost)))
        waitFor { indexOf(TestTags.POST_DETAIL_LIST, nexus.replyIds(answered).first()) >= 0 }
    }

    @Test
    fun aQuoteIsAPostOfItsOwnThatCountsOnTheQuotedOne() {
        show()
        tap(answered, TestTags.POST_REPOST)
        waitFor { exists(TestTags.COMPOSER_REPOST_PREVIEW) }
        publish("What I say to it.")
        val quote = newest()
        waitFor { indexOf(TestTags.HOME_LIST, quote.id) == 0 && says(answered, R.plurals.post_a11y_reposts, 2) }
        nexus.index(quote.post)
        refresh(TestTags.HOME_LIST)
        waitFor { compose.runOnUiThread { published.post(quote.id) } == null }
        compose.waitForIdle()
        node(TestTags.HOME_LIST).performScrollToKey(quote.id)
        assertEquals(1, compose.onAllNodesWithTag(TestTags.postCard(quote.id)).fetchSemanticsNodes().size)
        assertTrue("its own counts", says(quote.id, R.plurals.post_a11y_reposts, 0))
        node(TestTags.HOME_LIST).performScrollToKey(answered)
        waitFor { says(answered, R.plurals.post_a11y_reposts, 2) }
    }

    /** The reply bar lies under the thread; a collection and a deleted post have none. Two authors have no name, and can be answered too. */
    @Test
    fun theReplyBarAnswersThePostOfTheScreen() {
        val nameless = SyntheticNexus.compositeId(SyntheticNexus.NAMELESS, 6)
        val unknown = SyntheticNexus.compositeId(SyntheticNexus.UNINDEXED, 7)
        show()
        for (id in listOf(nameless, unknown)) {
            open(id)
            waitFor { exists(TestTags.POST_DETAIL_REPLY_BAR) }
            val label = context.getString(R.string.post_a11y_reply_to, context.getString(R.string.post_reply_nameless))
            assertEquals(label, node(TestTags.POST_DETAIL_REPLY_BAR).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single())
            node(TestTags.POST_DETAIL_REPLY_BAR).performClick()
            waitFor { exists(TestTags.COMPOSER_PARENT) }
            publish("An answer to $id")
            waitFor { compose.runOnUiThread { published.replies(id, emptyList()) }.any { indexOf(TestTags.POST_DETAIL_LIST, it.id) >= 0 } }
            assertFalse("it is seen in the thread, so nothing says so", exists(TestTags.PUBLISH_NOTICE))
            backHome()
        }
        for (id in listOf(
            SyntheticNexus.compositeId(SyntheticNexus.BO, 8),
            SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.COLLECTIONS_FROM + 1),
        )) {
            open(id)
            waitFor { exists(TestTags.postCard(id)) }
            assertFalse(id, exists(TestTags.POST_DETAIL_REPLY_BAR))
            assertFalse(id, isDrawn(id, TestTags.POST_REPLY))
            backHome()
        }
    }

    @Test
    fun anOpenArticleAndAProfilesListHaveThePillsToo() {
        val article = SyntheticNexus.compositeId(SyntheticNexus.ADA, 24)
        show()
        open(article)
        waitFor { indexOf(TestTags.POST_DETAIL_LIST, ROW_ARTICLE_END) >= 0 }
        node(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_ARTICLE_END)
        val labels = node(TestTags.ARTICLE_END).fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label }
        assertEquals(listOf(R.string.post_a11y_show_tags, R.string.post_a11y_reply, R.string.post_a11y_repost, R.string.save_title, R.string.post_a11y_menu_report).map(context::getString), labels)
        within(TestTags.ARTICLE_END, TestTags.POST_REPOST).performClick()
        waitFor { exists(TestTags.COMPOSER_REPOST_PREVIEW) }
        node(TestTags.COMPOSER_CANCEL).performClick()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) }

        compose.runOnUiThread { navigation.openProfile(PostLink.Profile(SyntheticNexus.ADA.id)) }
        val tab = TestTags.profileTab(ProfileTab.POSTS.rawValue)
        waitFor { exists(tab) }
        node(tab).performScrollTo().performClick()
        val list = TestTags.profileList(ProfileTab.POSTS.rawValue).list
        waitFor { exists(list) && indexOf(list, answered) >= 0 }
        node(list).performScrollToKey(answered)
        within(TestTags.postCard(answered), TestTags.POST_REPLY).performScrollTo().performClick()
        waitFor { exists(TestTags.COMPOSER_PARENT) }
    }

    // The "More" menu

    @Test
    fun theMenuOfSomeoneElsesPostCopiesItsLinkAndTextAndNeitherEditsNorDeletesIt() {
        show()
        choose(answered, TestTags.POST_MENU_COPY_LINK) {
            assertFalse(exists(TestTags.POST_MENU_EDIT) || exists(TestTags.POST_MENU_DELETE))
        }
        val (author, id) = answered.split(':')
        waitFor { copied() == "https://pubky.app/post/$author/$id" }
        waitFor { said() == context.getString(R.string.post_a11y_link_copied) }
        // As TalkBack opens it.
        val more = actionsOf(answered).single { it.label == context.getString(R.string.post_a11y_menu_report) }
        compose.runOnUiThread { more.action() }
        waitFor { exists(TestTags.POST_MENU_COPY_TEXT) }
        node(TestTags.POST_MENU_COPY_TEXT).performClick()
        waitFor { copied()?.startsWith("Welcome to the synthetic feed") == true }
        waitFor { said() == context.getString(R.string.post_a11y_text_copied) }

        val collection = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.COLLECTIONS_FROM + 1)
        open(collection)
        waitFor { exists(TestTags.postCard(collection)) }
        assertFalse(isDrawn(collection, TestTags.POST_MENU))
    }

    @Test
    fun anEditIsOnEveryCopyOfThePost() {
        show()
        node(TestTags.HOME_COMPOSE).performClick()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        publish("The first words.")
        val post = newest()
        tap(post.id, TestTags.POST_REPOST)
        waitFor { exists(TestTags.COMPOSER_REPOST_PREVIEW) }
        publish("A quote of it.")
        val quote = newest()

        choose(post.id, TestTags.POST_MENU_EDIT)
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        assertEquals("The first words.", node(TestTags.COMPOSER_TEXT).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        node(TestTags.COMPOSER_TEXT).performTextReplacement("Better words.")
        publish("")
        for (id in listOf(post.id, quote.id)) {
            node(TestTags.HOME_LIST).performScrollToKey(id)
            waitFor { "Better words." in spoken(id) && "The first words." !in spoken(id) }
        }
        open(post.id)
        waitFor { "Better words." in spoken(post.id) }
        compose.runOnUiThread { navigation.openProfile(PostLink.Profile(SyntheticNexus.VIEWER.id)) }
        val tab = TestTags.profileTab(ProfileTab.POSTS.rawValue)
        waitFor { exists(tab) }
        node(tab).performScrollTo().performClick()
        val list = TestTags.profileList(ProfileTab.POSTS.rawValue).list
        waitFor { exists(list) && indexOf(list, post.id) >= 0 }
        node(list).performScrollToKey(post.id)
        waitFor { "Better words." in spoken(post.id) }
        // The post, the quote and the edit, which is a version of the post.
        assertEquals(3, writes.sent.size)
        assertTrue(writes.sent.last().first.contains(post.id.substringAfter(':')))
    }

    @Test
    fun aPostNothingPointsAtIsGoneOnceItsDeletionIsConfirmed() {
        show()
        val own = SyntheticNexus.compositeId(SyntheticNexus.VIEWER, 3)
        choose(own, TestTags.POST_MENU_DELETE)
        waitFor { exists(TestTags.POST_DELETE_CANCEL) }
        node(TestTags.POST_DELETE_CANCEL).performClick()
        waitFor { !exists(TestTags.POST_DELETE_CANCEL) }
        assertTrue(indexOf(TestTags.HOME_LIST, own) >= 0 && writes.deleted.isEmpty())

        delete(own)
        waitFor { indexOf(TestTags.HOME_LIST, own) < 0 }
        waitFor { said() == context.getString(R.string.post_a11y_deleted) }
        assertEquals(1, writes.deleted.size)
        assertFalse(exists(TestTags.WRITE_ERROR))
        refresh(TestTags.HOME_LIST)
        compose.waitForIdle()
        assertTrue("Nexus still lists it", indexOf(TestTags.HOME_LIST, own) < 0)
    }

    @Test
    fun aPostWithAReplyStaysAsAPlaceholderAndItsScreenClosesWhenItIsDeletedThere() {
        show()
        node(TestTags.HOME_COMPOSE).performClick()
        waitFor { exists(TestTags.COMPOSER_TEXT) }
        publish("Soon answered.")
        val post = newest()
        open(post.id)
        waitFor { exists(TestTags.POST_DETAIL_REPLY_BAR) }
        node(TestTags.POST_DETAIL_REPLY_BAR).performClick()
        waitFor { exists(TestTags.COMPOSER_PARENT) }
        publish("The answer.")
        val reply = compose.runOnUiThread { published.replies(post.id, emptyList()) }.single()

        node(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_POST)
        waitFor { isDrawn(post.id, TestTags.POST_MENU) }
        within(TestTags.postCard(post.id), TestTags.POST_MENU).performScrollTo().performClick()
        waitFor { exists(TestTags.POST_MENU_DELETE) }
        node(TestTags.POST_MENU_DELETE).performClick()
        confirm()
        waitFor { exists(TestTags.SCREEN_HOME) && !exists(TestTags.SCREEN_POST) }
        node(TestTags.HOME_LIST).performScrollToKey(post.id)
        waitFor { context.getString(R.string.post_deleted) in spoken(post.id) }
        assertFalse(isDrawn(post.id, TestTags.POST_MENU) || isDrawn(post.id, TestTags.POST_REPLY))

        open(post.id)
        waitFor { indexOf(TestTags.POST_DETAIL_LIST, reply.id) >= 0 }
        assertFalse(exists(TestTags.POST_DETAIL_REPLY_BAR))
        // A reply deleted in the thread leaves the thread open.
        node(TestTags.POST_DETAIL_LIST).performScrollToKey(reply.id)
        within(TestTags.postCard(reply.id), TestTags.POST_MENU).performScrollTo().performClick()
        waitFor { exists(TestTags.POST_MENU_DELETE) }
        node(TestTags.POST_MENU_DELETE).performClick()
        confirm()
        waitFor { indexOf(TestTags.POST_DETAIL_LIST, reply.id) < 0 }
        assertTrue(exists(TestTags.SCREEN_POST))
    }

    @Test
    fun aRefusedDeletionBringsThePostBackAndSaysSo() {
        show()
        val own = SyntheticNexus.compositeId(SyntheticNexus.VIEWER, 3)
        val place = indexOf(TestTags.HOME_LIST, own)
        writes.script = ScriptedWrites.Script.FAIL_ONCE
        delete(own)
        waitFor { exists(TestTags.WRITE_ERROR) }
        assertEquals(place, indexOf(TestTags.HOME_LIST, own))
        assertTrue(said() != context.getString(R.string.post_a11y_deleted))
        delete(own)
        waitFor { indexOf(TestTags.HOME_LIST, own) < 0 && !exists(TestTags.WRITE_ERROR) }
    }

    /** Its card and its screen are gone long before the answer, and another screen is open. */
    @Test
    fun aDeletionGoesOnAfterItsScreenIsGone() {
        show()
        val own = SyntheticNexus.compositeId(SyntheticNexus.VIEWER, 3)
        open(own)
        waitFor { isDrawn(own, TestTags.POST_MENU) }
        writes.script = ScriptedWrites.Script.SLOW
        within(TestTags.postCard(own), TestTags.POST_MENU).performScrollTo().performClick()
        waitFor { exists(TestTags.POST_MENU_DELETE) }
        node(TestTags.POST_MENU_DELETE).performClick()
        confirm()
        waitFor { exists(TestTags.SCREEN_HOME) && !exists(TestTags.SCREEN_POST) }
        open(answered)
        val deletions = checkNotNull(container.feed(context)).ownPosts.deleted
        assertTrue("on its way", compose.runOnUiThread { deletions.isPending(own) })
        waitFor { said() == context.getString(R.string.post_a11y_deleted) }
        assertTrue(compose.runOnUiThread { !deletions.isPending(own) && deletions.takesNoEdit(own) })
        backHome()
        assertTrue(indexOf(TestTags.HOME_LIST, own) < 0)
        assertEquals(1, writes.deleted.size)
    }

    /** Compose throws while it describes an item with 32 actions; this card has every kind there is, and more links than fit. */
    @Test
    fun aCardWithEveryActionStillHasRoomForThePills() {
        val pictures = nexus.filesOf(SyntheticNexus.compositeId(SyntheticNexus.ADA, 10)).map { it.uri }
        val links = (1..30).joinToString(" ") { "https://h$it.example" }
        val id = "${SyntheticNexus.BO.id}:SYNTHETICFULL"
        nexus.index(
            NexusPost(
                details = NexusPostDetails("SYNTHETICFULL", links, origin + 5_000, SyntheticNexus.BO.id, "short", uriOf(id), attachments = pictures),
                counts = NexusPostCounts(tags = 0, uniqueTags = 0, replies = 0, reposts = 0),
                tags = emptyList(),
                relationships = NexusPostRelationships(reposted = SyntheticNexus.postUri(SyntheticNexus.ADA, 10), mentioned = emptyList()),
            ),
        )
        show()
        fun check() {
            waitFor { actionsOf(id).size > 6 }
            val labels = actionsOf(id).map { it.label }
            assertTrue("${labels.size}", labels.size < 32)
            assertTrue(labels.containsAll(listOf(R.string.post_a11y_show_tags, R.string.post_a11y_reply, R.string.post_a11y_repost, R.string.save_title, R.string.post_a11y_menu_report).map(context::getString)))
            val node = node(TestTags.postCard(id)).fetchSemanticsNode().id
            val described = compose.runOnUiThread { view.accessibilityNodeProvider.createAccessibilityNodeInfo(node) }
            assertTrue(checkNotNull(described).actionList.mapNotNull { it.label?.toString() }.containsAll(labels))
        }
        check()
        open(id)
        check()
        val reply = actionsOf(id).single { it.label == context.getString(R.string.post_a11y_reply) }
        compose.runOnUiThread { reply.action() }
        waitFor { exists(TestTags.COMPOSER_PARENT) }
    }

    // Videos and audio in a card with pills and a menu

    /** Of its own and of the post it quotes: videos and audio, pictures and files; and more links than fit. The jumps come once a video is open. */
    @Test
    fun aCardThatAlsoPlaysHasRoomForEveryAction() {
        val film = nexus.filesOf(numbered(42)).single()
        val songs = nexus.filesOf(numbered(30))
        val picture = nexus.filesOf(numbered(28)).last()
        val documents = nexus.filesOf(numbered(23))
        val quotedFilm = nexus.filesOf(numbered(35)).first()
        val id = "${SyntheticNexus.BO.id}:SYNTHETICPLAYS"
        val files = listOf(film, picture) + songs + documents
        nexus.index(post(id, (1..30).joinToString(" ") { "https://h$it.example" }, files.map { it.uri }, reposted = uriOf(numbered(35))))
        show()
        fun check(vararg more: String) {
            val expected = listOf(R.string.post_a11y_show_tags, R.string.post_a11y_reply, R.string.post_a11y_repost, R.string.save_title, R.string.post_a11y_menu_report).map(context::getString) +
                songs.map { context.getString(R.string.media_play, it.name) } +
                documents.map { context.getString(R.string.post_a11y_open_file, it.name) } +
                context.getString(R.string.media_play_video, quotedFilm.name) + more
            waitFor { actionsOf(id).map { it.label }.containsAll(expected) }
            val labels = actionsOf(id).map { it.label }
            assertTrue("${labels.size}", labels.size < 32)
            assertEquals("each once", labels.distinct(), labels)
            assertTrue("a link", labels.any { "h1.example" in it })
            val node = node(TestTags.postCard(id)).fetchSemanticsNode().id
            val described = compose.runOnUiThread { view.accessibilityNodeProvider.createAccessibilityNodeInfo(node) }
            assertTrue(checkNotNull(described).actionList.mapNotNull { it.label?.toString() }.containsAll(labels))
        }
        val play = context.getString(R.string.media_play_video, film.name)
        fun checkBeforeAndWhilePlaying() {
            check(play)
            whileNoFileArrives {
                val action = actionsOf(id).single { it.label == play }
                compose.runOnUiThread { action.action() }
                check(*listOf(R.string.media_pause, R.string.media_a11y_forward, R.string.media_a11y_back).map { context.getString(it, film.name) }.toTypedArray())
            }
        }
        node(TestTags.HOME_LIST).performScrollToKey(id)
        checkBeforeAndWhilePlaying()
        open(id)
        checkBeforeAndWhilePlaying()
    }

    /** All but the restored draft, which is `ComposerJourneyTest`'s. */
    @Test
    fun everyWayIntoTheComposerPausesWhatPlays() {
        val own = "${SyntheticNexus.VIEWER.id}:SYNTHETICOWN"
        nexus.index(post(own, "Words to edit.", emptyList()))
        show()
        val playback = endlessPlayback(coordinator)
        fun check(way: String, typed: String = "", asksToDiscard: Boolean = typed.isNotEmpty(), open: () -> Unit) {
            compose.runOnUiThread { playback.play() }
            assertTrue(way, isPlaying())
            open()
            waitFor { exists(TestTags.COMPOSER_TEXT) }
            waitFor { !isPlaying() }
            if (typed.isNotEmpty()) node(TestTags.COMPOSER_TEXT).performTextInput(typed)
            compose.tapInPlace(TestTags.COMPOSER_CANCEL)
            if (asksToDiscard) {
                waitFor { exists(TestTags.COMPOSER_DISCARD) }
                node(TestTags.COMPOSER_DISCARD).performClick()
            }
            waitFor { !exists(TestTags.SCREEN_COMPOSER) }
            assertFalse("$way: it stays paused", isPlaying())
        }
        check("a new post") { node(TestTags.HOME_COMPOSE).performClick() }
        check("a reply") { tap(answered, TestTags.POST_REPLY) }
        check("a repost") { tap(answered, TestTags.POST_REPOST) }
        check("a quote, which is a repost with text", typed = "What I say to it.") { tap(answered, TestTags.POST_REPOST) }
        check("an edit", asksToDiscard = true) { choose(own, TestTags.POST_MENU_EDIT) }
        open(answered)
        waitFor { exists(TestTags.POST_DETAIL_REPLY_BAR) }
        check("the reply bar") { node(TestTags.POST_DETAIL_REPLY_BAR).performClick() }
    }

    @Test
    fun playThePillsTheMenuAndTheCardEachTakeOnlyTheirOwnTap() {
        val film = nexus.filesOf(numbered(42)).single().uri
        val id = "${SyntheticNexus.BO.id}:SYNTHETICPLAYS"
        nexus.index(post(id, "It plays a video.", listOf(film)))
        val play = TestTags.mediaPlay(film)
        fun opened() = listOf(TestTags.SCREEN_COMPOSER, TestTags.POST_MENU_COPY_LINK, TestTags.SCREEN_POST, TestTags.MEDIA_VIEWER).filter(::exists)
        show()
        tap(id, TestTags.POST_REPLY)
        waitFor { opened() == listOf(TestTags.SCREEN_COMPOSER) }
        node(TestTags.COMPOSER_CANCEL).performClick()
        waitFor { opened().isEmpty() }
        tap(id, TestTags.POST_REPOST)
        waitFor { opened() == listOf(TestTags.SCREEN_COMPOSER) }
        node(TestTags.COMPOSER_CANCEL).performClick()
        waitFor { opened().isEmpty() }
        choose(id, TestTags.POST_MENU_COPY_LINK) { assertEquals(listOf(TestTags.POST_MENU_COPY_LINK), opened()) }
        assertFalse(isPlaying())
        whileNoFileArrives {
            assertEquals("nothing was played", emptyList<String>(), nexus.media.requests.toList())
            tap(id, play)
            waitFor { isPlaying() }
            compose.waitForIdle()
            assertEquals(emptyList<String>(), opened())
            choose(id, TestTags.POST_MENU_COPY_LINK)
            assertTrue("the menu leaves it playing", isPlaying())

            node(TestTags.HOME_LIST).performScrollToKey(id)
            node(TestTags.postCard(id)).performTouchInput { click(topCenter + Offset(0f, 10f)) }
            waitFor { TestTags.SCREEN_POST in opened() && !exists(TestTags.SCREEN_HOME) }
            assertEquals(listOf(TestTags.SCREEN_POST), opened())
        }
    }

    /** As on iOS: the media goes from the card, or the card itself does, and what is gone from sight is let go. */
    @Test
    fun deletingAPostStopsWhatPlaysInIt() {
        val film = nexus.filesOf(numbered(42)).single().uri
        val song = nexus.filesOf(numbered(30)).first().uri
        val (gone, kept, opened) = listOf("SYNTHETICGONE", "SYNTHETICKEPT", "SYNTHETICOPENED").map { "${SyntheticNexus.VIEWER.id}:$it" }
        nexus.index(post(gone, "It plays a video.", listOf(film)))
        nexus.index(post(kept, "It plays a song, and has an answer.", listOf(song), replies = 1))
        nexus.index(post(opened, "It plays on its own screen.", listOf(film)))
        show()
        fun playAndDelete(id: String, file: String) {
            within(TestTags.postCard(id), TestTags.mediaPlay(file)).performScrollTo().performClick()
            waitFor { isPlaying() }
            within(TestTags.postCard(id), TestTags.POST_MENU).performScrollTo().performClick()
            waitFor { exists(TestTags.POST_MENU_DELETE) }
            node(TestTags.POST_MENU_DELETE).performClick()
            waitFor { exists(TestTags.POST_DELETE_CONFIRM) }
            assertTrue("it plays until the deletion is confirmed", isPlaying())
            confirm()
            waitFor { !isPlaying() }
        }
        whileNoFileArrives {
            node(TestTags.HOME_LIST).performScrollToKey(gone)
            playAndDelete(gone, film)
            waitFor { indexOf(TestTags.HOME_LIST, gone) < 0 }
            node(TestTags.HOME_LIST).performScrollToKey(kept)
            playAndDelete(kept, song)
            waitFor { context.getString(R.string.post_deleted) in spoken(kept) }
            open(opened)
            waitFor { isDrawn(opened, TestTags.POST_MENU) }
            playAndDelete(opened, film)
            waitFor { exists(TestTags.SCREEN_HOME) && !exists(TestTags.SCREEN_POST) }
        }
        assertEquals(3, writes.deleted.size)
    }

    @Test
    fun atTheLargestTextOnTheNarrowestScreenThePillsAreWholeAndNothingLiesOverThem() {
        show(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f))
        fun check(card: String, floor: String) {
            for (pill in listOf(TestTags.POST_REPLY, TestTags.POST_REPOST, TestTags.POST_SAVE, TestTags.POST_MENU)) {
                val whole = within(card, pill).getUnclippedBoundsInRoot()
                assertTrue("$whole", whole.right - whole.left >= 48.dp && whole.bottom - whole.top >= 48.dp)
                assertTrue("$whole", whole.left >= 0.dp && whole.right <= 320.dp)
                assertTrue("$whole above $floor", whole.bottom <= node(floor).getBoundsInRoot().top)
            }
        }
        for (id in nexus.compositeIds.filterNot { it.startsWith(SyntheticNexus.MO.id) }) {
            waitFor { indexOf(TestTags.HOME_LIST, id) >= 0 }
            node(TestTags.HOME_LIST).performScrollToKey(id)
        }
        repeat(4) { node(TestTags.HOME_LIST).performTouchInput { swipeUp() } }
        compose.waitForIdle()
        check(TestTags.postCard(nexus.compositeIds.last()), TestTags.HOME_COMPOSE)

        open(answered)
        waitFor { indexOf(TestTags.POST_DETAIL_LIST, nexus.replyIds(answered).last()) >= 0 }
        node(TestTags.POST_DETAIL_LIST).performScrollToKey(nexus.replyIds(answered).last())
        repeat(4) { node(TestTags.POST_DETAIL_LIST).performTouchInput { swipeUp() } }
        compose.waitForIdle()
        check(TestTags.postCard(nexus.replyIds(answered).last()), TestTags.POST_DETAIL_REPLY_BAR)
        assertTrue(node(TestTags.POST_DETAIL_REPLY_BAR).getBoundsInRoot().bottom <= node(TestTags.BOTTOM_BAR).getBoundsInRoot().top)
    }

    private fun show(size: DeviceConfigurationOverride? = null) {
        compose.setContent {
            navigation = rememberNavController()
            view = LocalView.current
            val shell: @Composable () -> Unit = { WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, navigation) } } }
            if (size == null) shell() else DeviceConfigurationOverride(size, shell)
        }
        waitFor { exists(TestTags.HOME_LIST) && indexOf(TestTags.HOME_LIST, answered) >= 0 }
    }

    private val coordinator get() = checkNotNull(container.pictures(context)).players.coordinator

    private fun isPlaying(): Boolean = compose.runOnUiThread { coordinator.isPlaying }

    /** Runs [block] while every video and audio file asked for is kept waiting, by the lock its request is noted under: none reaches its end. */
    private fun whileNoFileArrives(block: () -> Unit) = synchronized(nexus.media.requests, block)

    /** The post that is number [number] in the feed. */
    private fun numbered(number: Int): String = nexus.compositeIds.single { it.substringAfter("SYNTHETIC").toIntOrNull() == number }

    private fun post(id: String, text: String, attachments: List<String>, reposted: String? = null, replies: Long = 0) = id.split(':').let { (author, post) ->
        NexusPost(
            details = NexusPostDetails(post, text, origin + 5_000, author, "short", uriOf(id), attachments = attachments),
            counts = NexusPostCounts(tags = 0, uniqueTags = 0, replies = replies, reposts = 0),
            tags = emptyList(),
            relationships = NexusPostRelationships(reposted = reposted, mentioned = emptyList()),
        )
    }

    /** The pill [pill] of the card of [id] in Home. */
    private fun tap(id: String, pill: String) {
        node(TestTags.HOME_LIST).performScrollToKey(id)
        within(TestTags.postCard(id), pill).performScrollTo().performClick()
    }

    /** Opens the menu of the card of [id] in Home and, after [look], chooses [entry]. */
    private fun choose(id: String, entry: String, look: () -> Unit = {}) {
        tap(id, TestTags.POST_MENU)
        waitFor { exists(entry) }
        look()
        node(entry).performClick()
        waitFor { !exists(entry) }
    }

    private fun delete(id: String) {
        choose(id, TestTags.POST_MENU_DELETE)
        confirm()
    }

    private fun confirm() {
        waitFor { exists(TestTags.POST_DELETE_CONFIRM) }
        node(TestTags.POST_DELETE_CONFIRM).performClick()
        waitFor { !exists(TestTags.POST_DELETE_CONFIRM) }
    }

    /** What accessibility services were told last, for as long as it is there. */
    private fun said(): String? =
        node(TestTags.ANNOUNCEMENT).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull()

    private fun copied(): String? = compose.runOnUiThread {
        context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
    }

    private fun publish(text: String) {
        if (text.isNotEmpty()) node(TestTags.COMPOSER_TEXT).performTextInput(text)
        node(TestTags.COMPOSER_POST).performClick()
        waitFor { !exists(TestTags.SCREEN_COMPOSER) }
    }

    private fun open(id: String) {
        compose.runOnUiThread { id.split(':').let { (author, post) -> navigation.openPost(PostLink.Post(author, post)) } }
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) }
    }

    private fun backHome() {
        compose.runOnUiThread { navigation.popBackStack(TopLevelDestination.Home.startRoute, inclusive = false) }
        waitFor { exists(TestTags.HOME_LIST) && !exists(TestTags.SCREEN_POST) }
    }

    private fun refresh(list: String) {
        val action = node(list).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnUiThread { action.action() }
    }

    private fun newest(filter: FeedFilter = FeedFilter()): TimelinePost = compose.runOnUiThread { published.onTop(filter, emptyList()) }.first()

    private fun uriOf(id: String) = id.split(':').let { (author, post) -> "pubky://$author/pub/pubky.app/posts/$post" }

    /** Whether the card of [id] says [count] of [plural], which is a part of its one phrase for the counts. */
    private fun says(id: String, plural: Int, count: Int): Boolean =
        spoken(id).lastOrNull().orEmpty().split(", ").contains(context.resources.getQuantityString(plural, count, count))

    private fun spoken(id: String): List<String> = compose.onAllNodesWithTag(TestTags.postCard(id)).fetchSemanticsNodes(atLeastOneRootRequired = false)
        .singleOrNull()?.config?.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun actionsOf(id: String) = compose.onAllNodesWithTag(TestTags.postCard(id)).fetchSemanticsNodes().singleOrNull()
        ?.config?.getOrNull(SemanticsActions.CustomActions).orEmpty()

    /** Which row of [list] is keyed [key]; -1 when none is. */
    private fun indexOf(list: String, key: Any): Int =
        compose.onAllNodesWithTag(list).fetchSemanticsNodes().singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key) ?: -1

    private fun within(ancestor: String, tag: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(ancestor)), useUnmergedTree = true)

    private fun isDrawn(id: String, tag: String): Boolean =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun node(tag: String): SemanticsNodeInteraction = compose.onNodeWithTag(tag)

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
