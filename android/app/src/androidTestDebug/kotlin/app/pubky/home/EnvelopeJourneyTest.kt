package app.pubky.home

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.FeedKind
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import app.pubky.post.ROW_POST
import app.pubky.posttext.ArticleBlock
import app.pubky.posttext.ArticleMarkdown
import app.pubky.posttext.PostLink
import app.pubky.profile.ProfileTab
import app.pubky.ui.TestTags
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
 * Articles and collections, whose content is an envelope: their cards in Home, in a repost, above a reply and in a profile, and an
 * article to read, on the debug build's synthetic Nexus. Every activity the app tries to start is caught and never launched.
 */
@RunWith(AndroidJUnit4::class)
class EnvelopeJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val cacheRoot = File(context.cacheDir, "envelopes-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet()),
        withProtected = true,
    )
    private val container by lazy { AppContainer(syntheticHomeFeed(cacheRoot, nexus)) }
    private val started: MutableList<Intent> = Collections.synchronizedList(mutableListOf())
    private val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
            started += intent
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }

    private val v1Article = SyntheticNexus.compositeId(SyntheticNexus.ADA, 24)
    private val legacyArticle = SyntheticNexus.compositeId(SyntheticNexus.BO, 31)
    private val malformedArticle = SyntheticNexus.compositeId(SyntheticNexus.CY, 38)
    private val collections = (1..SyntheticNexus.ADA_COLLECTIONS).map { SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.COLLECTIONS_FROM + it) }
    private val cover = context.getString(R.string.article_cover)

    @Before
    fun catchIntents() = instrumentation.addMonitor(monitor)

    @After
    fun cleanUp() {
        instrumentation.removeMonitor(monitor)
        cacheRoot.deleteRecursively()
    }

    @Test
    fun anArticlesCardShowsItsTitleExcerptAndCoverAndItsOwnScreenAllOfIt() {
        show()
        list(FeedKind.ARTICLES)
        scrollTo(v1Article)
        waitFor { count(TestTags.PICTURE_LOADED, v1Article) == 1 }
        val said = spoken(v1Article)
        val title = said.indexOf("A synthetic article in the v1 layout")
        assertTrue("$said", title >= 0)
        assertTrue(said[title + 1], said[title + 1].startsWith("The first paragraph of an invented article"))
        assertEquals("in the order drawn", cover, said[title + 2])
        assertTrue("no raw content", said.none { "cover_image" in it || "attachment:" in it })
        assertEquals("its attachments are not listed", 0, count(TestTags.POST_MEDIA, v1Article))
        assertEquals(1, actions(v1Article).count { "docs.example.com" in it.label })

        // One without its body is a post like any other.
        scrollTo(malformedArticle)
        assertTrue(spoken(malformedArticle).any { "\"title\"" in it })
        assertEquals(0, count(TestTags.ARTICLE_TITLE, malformedArticle))

        scrollTo(v1Article)
        card(v1Article).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_HOME) && exists(TestTags.ARTICLE_TITLE) }
        assertTrue(SemanticsProperties.Heading in compose.onNodeWithTag(TestTags.ARTICLE_TITLE).fetchSemanticsNode().config)
        compose.onNodeWithTag(TestTags.ARTICLE_COVER).assertContentDescriptionEquals(cover)

        val blocks = ArticleMarkdown.parse(SyntheticNexus.ARTICLE_BODY)
        val files = nexus.filesOf(v1Article)
        blocks.forEachIndexed { index, block ->
            val row = "article.$index"
            if (block is ArticleBlock.Image && !block.address.startsWith("attachment:")) {
                assertFalse("nothing is loaded from another host", hasKey(TestTags.POST_DETAIL_LIST, row))
                return@forEachIndexed
            }
            compose.onNodeWithTag(TestTags.POST_DETAIL_LIST).performScrollToKey(row)
            assertTrue("$block", isDrawn(TestTags.articleBlock(index)))
            val node = compose.onNodeWithTag(TestTags.articleBlock(index))
            if (block is ArticleBlock.Heading) assertTrue(SemanticsProperties.Heading in node.fetchSemanticsNode().config)
            if (block is ArticleBlock.Image) node.assertContentDescriptionEquals(block.alt.ifEmpty { context.getString(R.string.article_image) })
        }
        for (file in files) waitFor { pictureRequests().any { file.path in it && it.endsWith("/main") } }

        // A labelled link leads where it says, as an action of its own paragraph.
        compose.onNodeWithTag(TestTags.POST_DETAIL_LIST).performScrollToKey(ROW_POST)
        val link = compose.onNodeWithTag(TestTags.articleBlock(0)).fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnUiThread { link.action() }
        compose.onNodeWithTag(TestTags.LEAVE_OPEN).performClick()
        waitFor { started.size == 1 }
        assertEquals("https://docs.example.com/start", started.single().dataString)
        assertTrue("the card offers none of them", actions(v1Article).none { "example" in it.label })
    }

    @Test
    fun aLegacyArticleShowsItsFirstAttachmentAsItsCoverInARepostAndAboveAReply() {
        show()
        val quote = SyntheticNexus.compositeId(SyntheticNexus.BO, 22)
        scrollTo(quote)
        waitFor { count(TestTags.PICTURE_LOADED, quote) == 1 }
        val said = spoken(quote)
        val title = said.indexOfFirst { it.startsWith("A synthetic article of the 0.x layout") }
        assertTrue("after the quote's own words", title > said.indexOfFirst { it.startsWith("Synthetic") })
        assertEquals("The first paragraph of a 0.x article. Its cover is its first attachment.", said[title + 1])
        assertEquals(cover, said[title + 2])
        val picture = nexus.filesOf(legacyArticle).single()
        assertTrue(pictureRequests().any { picture.path in it && it.endsWith("/feed") })
        assertTrue("its picture is a cover, not one to open", actions(quote).none { it.label == originalPictures(1) })

        inCard(TestTags.ARTICLE_TITLE, quote).performClick()
        waitFor { isDrawn(TestTags.articleBlock(0)) && !exists(TestTags.SCREEN_HOME) }
        val reply = nexus.replyIds(legacyArticle).first()
        compose.onNodeWithTag(TestTags.POST_DETAIL_LIST).performScrollToKey(reply)
        card(reply).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.POST_DETAIL_PARENT) && inside(TestTags.ARTICLE_TITLE, TestTags.POST_DETAIL_PARENT) == 1 }
        val above = compose.onNodeWithTag(TestTags.POST_DETAIL_PARENT).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertTrue("$above", cover in above && above.none { "\"title\"" in it })
    }

    @Test
    fun aCollectionsCardSaysWhatItHoldsAndIsTheSameInARepostAndInItsOwnersProfile() {
        show()
        val repost = SyntheticNexus.compositeId(SyntheticNexus.BO, 40)
        scrollTo(repost)
        waitFor { count(TestTags.COLLECTION_COVER, repost) == 1 }
        val name = context.getString(R.string.collection_a11y_name, "Synthetic collection 1")
        val two = context.resources.getQuantityString(R.plurals.collection_a11y_posts, 2, 2)
        val description = "Two invented posts, in the 0.x layout."
        assertInOrder(listOf(name, two, description), spoken(repost))
        val profile = context.getString(R.string.post_a11y_open_profile, SyntheticNexus.ADA.name)
        assertEquals(1, actions(repost).count { it.label == profile })

        list(FeedKind.COLLECTIONS)
        val (first, second, foreign, malformed) = collections
        scrollTo(first)
        assertInOrder(listOf(name, two, description), spoken(first))
        assertEquals("its owner, and nothing that does not work", listOf(profile), actions(first).map { it.label })
        scrollTo(second)
        waitFor { count(TestTags.COLLECTION_COVER, second) == 1 }
        assertTrue(context.resources.getQuantityString(R.plurals.collection_a11y_posts, 1, 1) in spoken(second))
        scrollTo(foreign)
        assertEquals(1, count(TestTags.COLLECTION_CARD, foreign))
        assertEquals("a cover on another host is not loaded", 0, count(TestTags.COLLECTION_COVER, foreign))
        scrollTo(malformed)
        assertEquals(0, count(TestTags.COLLECTION_CARD, malformed))
        assertTrue(spoken(malformed).any { "\"description\"" in it })

        // The owner's picture opens the owner, anything else the collection's post.
        scrollTo(first)
        inCard(TestTags.COLLECTION_OWNER, first).performClick()
        waitFor { exists(TestTags.SCREEN_USER_PROFILE) && !exists(TestTags.SCREEN_HOME) }
        val tab = ProfileTab.COLLECTIONS.rawValue
        val profileList = TestTags.profileList(tab).list
        compose.onNodeWithTag(TestTags.profileTab(tab)).performScrollTo().performClick()
        waitFor { hasKey(profileList, first) }
        compose.onNodeWithTag(profileList).performScrollToKey(first)
        assertInOrder(listOf(name, two, description), spoken(first))
        card(first).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_USER_PROFILE) && exists(TestTags.postCard(first)) }
        assertEquals(1, count(TestTags.COLLECTION_CARD, first))
        assertFalse("nothing to open on its own screen", SemanticsActions.OnClick in card(first).fetchSemanticsNode().config)
    }

    /** Compose runs the first action with a given label, so the owner of a reposted collection must have one of their own. */
    @Test
    fun theOwnerOfARepostedCollectionIsToldApartFromSomeoneOfTheSameNameAndOfferedOnce() {
        val same = "Same Name"
        val owner = SyntheticNexus.BO.id
        var reposter by mutableStateOf(SyntheticNexus.ADA.id)
        val opened = mutableListOf<PostLink.Profile>()
        fun user(id: String) = NexusUserDetails(id = id, name = same, bio = "", links = emptyList(), status = null, image = null, indexedAt = 0)
        fun post(author: String, id: String, kind: String, content: String, reposted: String? = null) = NexusPost(
            details = NexusPostDetails(id = id, content = content, indexedAt = 0, author = author, kind = kind, uri = "pubky://$author/pub/pubky.app/posts/$id"),
            counts = NexusPostCounts(tags = 0, uniqueTags = 0, replies = 0, reposts = 0),
            tags = emptyList(),
            relationships = NexusPostRelationships(reposted = reposted, mentioned = emptyList()),
        )
        val collection = post(owner, "0000COLLECTION", "collection", """{"name":"A collection"}""")
        compose.setContent {
            PubkyTheme {
                val quote = post(reposter, "0000QUOTE", "note", "Words.", reposted = collection.details.uri)
                val shown = TimelinePost(quote, user(reposter), emptyList(), EmbeddedPost(collection, user(owner), emptyList()))
                PostCard(post = shown, viewer = null, now = 0, openProfile = { opened += it })
            }
        }
        val profile = context.getString(R.string.post_a11y_open_profile, same)
        val apart = context.getString(R.string.post_a11y_open_profile, "$same, ${shortPubky(owner)}")
        val both = actions("$reposter:0000QUOTE")
        assertEquals(listOf(profile, apart), both.map { it.label })
        compose.runOnUiThread { both.forEach { it.action() } }
        assertEquals(listOf(reposter, owner), opened.map { it.pubky })

        compose.runOnUiThread { reposter = owner }
        compose.waitForIdle()
        assertEquals("their own collection", listOf(profile), actions("$owner:0000QUOTE").map { it.label })
    }

    /** Title, excerpt, cover, name and description are all hidden, and no cover is asked for. */
    @Test
    fun aModeratedArticleAndCollectionTellNothingUntilTheyAreShown() {
        show()
        val article = SyntheticNexus.compositeId(SyntheticNexus.GIL, SyntheticNexus.MODERATED_ARTICLE)
        val repost = SyntheticNexus.compositeId(SyntheticNexus.CY, SyntheticNexus.MODERATED_COLLECTION_REPOST)
        for (id in listOf(repost, article)) {
            scrollTo(id)
            assertEquals(1, count(TestTags.POST_MODERATED, id))
            val told = spoken(id) + actions(id).map { it.label }
            assertTrue("$told", told.none { SyntheticNexus.HIDDEN_TEXT in it || "hidden.example.com" in it || it == cover })
            for (tag in listOf(TestTags.ARTICLE_TITLE, TestTags.ARTICLE_COVER, TestTags.COLLECTION_CARD)) assertEquals(tag, 0, count(tag, id))
        }
        // The author's picture has arrived, so a cover would have been asked for by now.
        waitFor { count(TestTags.AVATAR_PICTURE, article) + count(TestTags.AVATAR_BLURRED, article) > 0 }
        val covers = "/files/${SyntheticNexus.GIL.id}/"
        assertEquals(emptyList<String>(), pictureRequests().filter { covers in it && nexus.filesOf(media).none { file -> file.path in it } })

        inCard(TestTags.POST_MODERATED, article).performClick()
        waitFor { count(TestTags.PICTURE_LOADED, article) == 1 }
        assertTrue(spoken(article).any { it.startsWith(SyntheticNexus.HIDDEN_TEXT) })
        assertTrue(cover in spoken(article))
        assertTrue(exists(TestTags.SCREEN_HOME))
    }

    private val media = SyntheticNexus.compositeId(SyntheticNexus.GIL, SyntheticNexus.MODERATED_MEDIA)

    private fun show() = compose.setContent { PubkyTheme { PubkyApp(container = container) } }

    private fun originalPictures(count: Int): String =
        context.getString(R.string.post_a11y_open_original_media, context.resources.getQuantityString(R.plurals.post_a11y_pictures, count, count))

    private fun assertInOrder(expected: List<String>, said: List<String>) = assertEquals("$said", expected, said.filter { it in expected })

    /** Home with only [kind] in it, the drawer closed again. */
    private fun list(kind: FeedKind) {
        compose.onNodeWithTag(TestTags.HOME_FILTERS_BUTTON).performClick()
        waitFor { exists(TestTags.FILTER_DRAWER) }
        compose.onNodeWithTag(TestTags.filterOption("content", kind.rawValue)).performScrollTo().performClick()
        compose.onNodeWithTag(TestTags.FILTER_DRAWER).performSemanticsAction(SemanticsActions.Dismiss)
        waitFor { !exists(TestTags.FILTER_DRAWER) }
        val wanted = if (kind == FeedKind.COLLECTIONS) collections.first() else v1Article
        waitFor { hasKey(TestTags.HOME_LIST, wanted) }
    }

    /** Down Home's list to the post [id], page by page where it is not there yet. */
    private fun scrollTo(id: String) {
        if (!hasKey(TestTags.HOME_LIST, id)) {
            for (listed in nexus.compositeIds.filterNot { it.startsWith(SyntheticNexus.MO.id) }) {
                waitFor { hasKey(TestTags.HOME_LIST, listed) }
                compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(listed)
                if (listed == id) break
            }
        }
        compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(id)
        compose.waitForIdle()
    }

    private fun hasKey(list: String, key: Any): Boolean = compose.onAllNodesWithTag(list).fetchSemanticsNodes()
        .singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key)?.let { it >= 0 } == true

    private fun card(id: String): SemanticsNodeInteraction = compose.onNodeWithTag(TestTags.postCard(id))

    private fun spoken(id: String): List<String> = card(id).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }

    private fun actions(id: String): List<CustomAccessibilityAction> =
        card(id).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()

    private fun inCard(tag: String, id: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))), useUnmergedTree = true)

    private fun count(tag: String, id: String): Int = inside(tag, TestTags.postCard(id))

    private fun inside(tag: String, place: String): Int =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(place)), useUnmergedTree = true).fetchSemanticsNodes().size

    /** Under the list's own lock: requests are added from other threads. */
    private fun pictureRequests(): List<String> = synchronized(nexus.pictures.requests) { nexus.pictures.requests.toList() }

    /** Also what is no accessibility item of its own. */
    private fun isDrawn(tag: String): Boolean = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
