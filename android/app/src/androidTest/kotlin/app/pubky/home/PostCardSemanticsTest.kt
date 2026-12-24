package app.pubky.home

import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import app.pubky.nexus.V1MediaNames
import app.pubky.posttext.PostLink
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID

/**
 * What an accessibility service is given for a card: one merged item whose text is a single list in the order the card
 * is drawn. Checks the semantics Compose exposes, not what TalkBack says aloud.
 */
@RunWith(AndroidJUnit4::class)
class PostCardSemanticsTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun aRepostWithTagsAndCountsIsOneItemWhoseTextFollowsTheCardInOrder() {
        val original = EmbeddedPost(
            post = post(ORIGINAL_AUTHOR.id, "0000ORIGINAL", ORIGINAL_AT, "The post being reposted."),
            author = ORIGINAL_AUTHOR,
            attachments = emptyList(),
        )
        val repost = TimelinePost(
            post = post(
                REPOSTER.id,
                "0000REPOST",
                REPOST_AT,
                "A few words on it.",
                reposted = original.post.details.uri,
                tags = listOf(NexusTag("first", listOf(REPOSTER.id, ORIGINAL_AUTHOR.id), 2), NexusTag("second", listOf(REPOSTER.id), 1)),
                replies = 3,
                reposts = 1,
            ),
            author = REPOSTER,
            attachments = emptyList(),
            original = original,
        )
        compose.setContent { PubkyTheme { PostCard(post = repost, viewer = null, now = REPOST_AT) } }

        val card = compose.onNodeWithTag(TestTags.postCard(repost.id)).fetchSemanticsNode().config
        val resources = context.resources
        assertEquals(
            listOf(
                context.getString(R.string.post_reposted),
                REPOSTER.name,
                dateTime(REPOST_AT),
                "A few words on it.",
                ORIGINAL_AUTHOR.name,
                dateTime(ORIGINAL_AT),
                "The post being reposted.",
                context.getString(R.string.post_a11y_tag, "first", 2),
                context.getString(R.string.post_a11y_tag, "second", 1),
                listOf(
                    resources.getQuantityString(R.plurals.post_a11y_tags, 2, 2),
                    resources.getQuantityString(R.plurals.post_a11y_replies, 3, 3),
                    resources.getQuantityString(R.plurals.post_a11y_reposts, 1, 1),
                ).joinToString(", "),
            ),
            card[SemanticsProperties.Text].map { it.text },
        )
        // Nothing is said apart from that list, so nothing is read out of order.
        assertFalse(SemanticsProperties.ContentDescription in card)
    }

    /** The card offers each address once, by its host. */
    @Test
    fun eachWebLinkOfTheTextAndOfTheRepostedPostIsAnActionOfTheCard() {
        val original = EmbeddedPost(
            post = post(ORIGINAL_AUTHOR.id, "0000ORIGINAL", ORIGINAL_AT, "At https://example.org/b, tel:+15550100"),
            author = ORIGINAL_AUTHOR,
            attachments = emptyList(),
        )
        val quote = TimelinePost(
            post = post(
                REPOSTER.id,
                "0000QUOTE",
                REPOST_AT,
                "See https://www.example.com/1 https://example.com/2 https://example.org/b #tag pk:${ORIGINAL_AUTHOR.id}",
                reposted = original.post.details.uri,
            ),
            author = REPOSTER,
            attachments = emptyList(),
            original = original,
        )
        compose.setContent { PubkyTheme { PostCard(post = quote, viewer = null, now = REPOST_AT) } }

        val card = compose.onNodeWithTag(TestTags.postCard(quote.id)).fetchSemanticsNode().config
        assertEquals(
            listOf("https://www.example.com/1", "https://example.com/2", "example.org")
                .map { context.getString(R.string.post_a11y_open_link, it) },
            card[SemanticsActions.CustomActions].map { it.label },
        )
        assertEquals(
            // The card of each post's first web link comes after its text.
            listOf(
                "See example.com example.com example.org #tag @${shortPubky(ORIGINAL_AUTHOR.id)}",
                "At example.org, tel:+15550100",
                context.getString(R.string.link_preview_a11y_link, "example.org"),
                context.getString(R.string.link_preview_a11y_link, "example.com"),
            ),
            card[SemanticsProperties.Text].map { it.text }.filter { "example" in it },
        )
    }

    @Test
    fun aCardIsOneButtonThatOpensItsPostAndOffersTheRepostedPostAsAnAction() {
        val original = post(ORIGINAL_AUTHOR, "The post being reposted.")
        val quote = post(REPOSTER, "A few words on it.", original = EmbeddedPost(original.post, ORIGINAL_AUTHOR, emptyList()))
        val opened = mutableListOf<PostLink.Post>()
        compose.setContent { PubkyTheme { PostCard(post = quote, viewer = null, now = REPOST_AT, openPost = { opened += it }) } }

        // Nothing inside the card is a control of its own.
        val card = compose.onNode(hasClickAction()).assert(hasTestTag(TestTags.postCard(quote.id)))
        val config = card.fetchSemanticsNode().config
        assertEquals(Role.Button, config[SemanticsProperties.Role])
        assertEquals(context.getString(R.string.post_a11y_open), config[SemanticsActions.OnClick].label)
        compose.onNodeWithTag(TestTags.POST_TEXT, useUnmergedTree = true).performClick()
        assertEquals(listOf(quote.link), opened)

        val action = config[SemanticsActions.CustomActions].single()
        assertEquals(context.getString(R.string.post_a11y_open_original), action.label)
        compose.runOnUiThread { action.action() }
        compose.onNodeWithTag(TestTags.POST_REPOST_PREVIEW, useUnmergedTree = true).performClick()
        assertEquals(listOf(quote.link, original.link, original.link), opened)
    }

    /** The author is offered once, though the text mentions them too, and a tap on them does not open the post. */
    @Test
    fun theAuthorAndThePeopleMentionedAreActionsOfTheCardAndTheAuthorTakesTaps() {
        val shown = post(REPOSTER, "pk:${REPOSTER.id} and pk:${ORIGINAL_AUTHOR.id} say hello.")
        val posts = mutableListOf<PostLink.Post>()
        val profiles = mutableListOf<PostLink.Profile>()
        compose.setContent {
            PubkyTheme { PostCard(post = shown, viewer = null, now = REPOST_AT, openPost = { posts += it }, openProfile = { profiles += it }) }
        }
        // The card is still the one item: the author is no control of its own to a service.
        val config = compose.onNodeWithTag(TestTags.postCard(shown.id)).fetchSemanticsNode().config
        assertEquals(context.getString(R.string.post_a11y_open), config[SemanticsActions.OnClick].label)
        val actions = config[SemanticsActions.CustomActions]
        assertEquals(
            listOf(REPOSTER.name, shortPubky(ORIGINAL_AUTHOR.id)).map { context.getString(R.string.post_a11y_open_profile, it) },
            actions.map { it.label },
        )
        compose.runOnUiThread { for (action in actions) action.action() }
        compose.onNodeWithTag(TestTags.POST_AUTHOR, useUnmergedTree = true).performClick()
        assertEquals(listOf(REPOSTER.id, ORIGINAL_AUTHOR.id, REPOSTER.id).map { PostLink.Profile(it) }, profiles)
        assertEquals(emptyList<PostLink.Post>(), posts)
    }

    @Test
    fun thePostOnItsOwnScreenDoesNotOpenItselfAndSaysItsDateAfterItsText() {
        val shown = post(REPOSTER, "The whole text.")
        compose.setContent {
            PubkyTheme { PostCard(post = shown, viewer = null, now = REPOST_AT, openPost = {}, isExpanded = true) }
        }
        val card = compose.onNodeWithTag(TestTags.postCard(shown.id)).assertHasNoClickAction().fetchSemanticsNode().config
        assertEquals(
            listOf(REPOSTER.name, "The whole text.", dateTime(REPOST_AT)),
            card[SemanticsProperties.Text].map { it.text }.take(3),
        )
    }

    /**
     * What the platform's accessibility node of a card holds, with more links in its two texts than Compose lets an item
     * have actions (it throws from 32): opening the post, once; opening the author, and the reposted post; then the first [MAX_LINK_ACTIONS]
     * links, and none of them a second time as a link span.
     */
    @Test
    fun aCardFullOfLinksOffersEachOnceUpToTheLimit() {
        fun links(numbers: IntRange) = numbers.joinToString(" ") { "https://h$it.example" }
        val original = EmbeddedPost(
            post = post(ORIGINAL_AUTHOR.id, "0000ORIGINAL", ORIGINAL_AT, links(21..40)),
            author = ORIGINAL_AUTHOR,
            attachments = emptyList(),
        )
        val quote = TimelinePost(
            post = post(REPOSTER.id, "0000QUOTE", REPOST_AT, links(1..20), reposted = original.post.details.uri),
            author = REPOSTER,
            attachments = emptyList(),
            original = original,
        )
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            PubkyTheme { PostCard(post = quote, viewer = null, now = REPOST_AT, openPost = {}, openProfile = {}) }
        }

        fun nodeInfo(id: Int): AccessibilityNodeInfo? =
            compose.runOnUiThread { view.accessibilityNodeProvider.createAccessibilityNodeInfo(id) }
        val tag = TestTags.postCard(quote.id)
        val card = checkNotNull(nodeInfo(compose.onNodeWithTag(tag).fetchSemanticsNode().id))
        val (click, others) = card.actionList.filter { it.label != null }.partition { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        assertEquals(context.getString(R.string.post_a11y_open), click.single().label.toString())
        assertEquals(
            listOf(context.getString(R.string.post_a11y_open_profile, REPOSTER.name), context.getString(R.string.post_a11y_open_original)) +
                (1..MAX_LINK_ACTIONS).map { context.getString(R.string.post_a11y_open_link, "h$it.example") },
            others.map { it.label.toString() },
        )

        for (part in listOf(TestTags.POST_TEXT, TestTags.POST_PREVIEW_TEXT)) {
            val node = compose.onNode(hasTestTag(part) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            val text = checkNotNull(nodeInfo(node.fetchSemanticsNode().id)?.text)
            assertTrue("$part holds its links", ".example" in text)
            assertEquals(0, (text as? Spanned)?.getSpans(0, text.length, ClickableSpan::class.java)?.size ?: 0)
        }
    }

    /** iOS's hints of the "More" button, after its name; they follow what the menu offers. */
    @Test
    fun theMenusActionSaysWhatItOffersAtThatMoment() {
        val shown = post(REPOSTER, "Some words.")
        var entries by mutableStateOf(PostMenuEntries(link = "", text = null, canEdit = true, canDelete = true))
        val actions = object : PostActions {
            override fun reply(post: TimelinePost) = Unit
            override fun repost(post: TimelinePost) = Unit
            override fun replyTo(post: TimelinePost) = Unit
            override fun menu(post: TimelinePost) = entries
            override fun edit(post: TimelinePost) = Unit
            override fun delete(post: TimelinePost) = Unit
            override fun report(post: TimelinePost) = Unit
            override suspend fun viewer(): NexusUserDetails? = null
        }
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalPostActions provides actions) {
                PubkyTheme { PostCard(post = shown, viewer = null, now = REPOST_AT, openPost = {}) }
            }
        }
        fun said(): String {
            compose.waitForIdle()
            val id = compose.onNodeWithTag(TestTags.postCard(shown.id)).fetchSemanticsNode().id
            val card = checkNotNull(compose.runOnUiThread { view.accessibilityNodeProvider.createAccessibilityNodeInfo(id) })
            return card.actionList.mapNotNull { it.label?.toString() }.single { it.startsWith("More") }
        }
        assertEquals("More: Copy link or text, edit or delete this post", said())
        compose.runOnIdle { entries = entries.copy(canEdit = false) }
        assertEquals("More: Copy link or text, or delete this post", said())
        compose.runOnIdle { entries = entries.copy(canDelete = false) }
        assertEquals("More: Copy link or text", said())
        compose.runOnIdle { entries = entries.copy(canReport = true) }
        assertEquals("More: Copy link or text, or report this post", said())
    }

    /** On its own screen "More links" goes through all of them, never offering more than a card may hold, and then starts over. */
    @Test
    fun onItsOwnScreenEveryLinkOfAPostIsReached() {
        val shown = post(REPOSTER, (1..50).joinToString(" ") { "https://h$it.example" })
        compose.setContent {
            PubkyTheme { PostCard(post = shown, viewer = null, now = REPOST_AT, openPost = {}, openProfile = {}, isExpanded = true) }
        }
        fun actions() = compose.onNodeWithTag(TestTags.postCard(shown.id)).fetchSemanticsNode().config[SemanticsActions.CustomActions]
        val more = context.getString(R.string.post_a11y_more_links)
        val first = actions().map { it.label }
        val offered = mutableListOf<String>()
        do {
            val labels = actions().map { it.label }
            assertEquals("the author, the links and the way to more", more, labels.last())
            assertTrue("${labels.size}", labels.size <= MAX_LINK_ACTIONS + 1)
            offered += labels.drop(1).dropLast(1)
            compose.runOnUiThread { actions().last().action() }
            compose.waitForIdle()
        } while (actions().map { it.label } != first && offered.size <= 50)
        assertEquals((1..50).map { context.getString(R.string.post_a11y_open_link, "h$it.example") }, offered)
    }

    /** The hashtag has no screen yet, so a tap on it is a tap on the card, however close the mention above it is. */
    @Test
    fun aTapOnAHashtagRightUnderAMentionOpensThePostAndOneOnTheMentionItsProfile() {
        val shown = post(REPOSTER, "pk:${ORIGINAL_AUTHOR.id}\n#tag")
        val posts = mutableListOf<PostLink.Post>()
        val profiles = mutableListOf<PostLink.Profile>()
        compose.setContent {
            PubkyTheme {
                Box(Modifier.width(320.dp)) {
                    PostCard(post = shown, viewer = null, now = REPOST_AT, openPost = { posts += it }, openProfile = { profiles += it })
                }
            }
        }
        val text = compose.onNodeWithTag(TestTags.POST_TEXT, useUnmergedTree = true)
        val layout = layoutOf(text)
        val mention = linkRanges(layout).single()
        val mentionBox = layout.getPathForRange(mention.start, mention.end).getBounds()
        val hashtag = layout.layoutInput.text.text.indexOf("#tag").let { it until it + "#tag".length }
        assertEquals(layout.getLineForOffset(mention.end - 1) + 1, layout.getLineForOffset(hashtag.first))

        // On the upper part of each character, and on its middle.
        val points = hashtag.map(layout::getBoundingBox).flatMap { listOf(it.center.copy(y = it.top + it.height / 4), it.center) }
        val reach = with(compose.density) { (48.dp.toPx() - mentionBox.height) / 2 }
        for (point in points) {
            assertTrue("under the mention", point.x > mentionBox.left && point.x < mentionBox.right && point.y > mentionBox.bottom)
        }
        assertTrue("some within 48 dp of the mention's middle", points.any { it.y - mentionBox.bottom < reach })
        for (point in points) text.performTouchInput { click(point) }
        compose.waitForIdle()
        assertEquals(emptyList<PostLink.Profile>(), profiles)
        assertEquals(points.map { shown.link }, posts)

        text.performTouchInput { click(mentionBox.center) }
        compose.waitForIdle()
        assertEquals(listOf(PostLink.Profile(ORIGINAL_AUTHOR.id)), profiles)
        assertEquals("the post is not opened as well", points.size, posts.size)
    }

    /** The lines are full, with no line break: the case where Compose counts all the hidden text as the last line's. */
    @Test
    fun aLinkCutOffByTheEllipsisTakesNoTaps() {
        show { post(REPOSTER, "https://shown.example " + "words ".repeat(300) + "https://hidden.example") }
        val text = compose.onNodeWithTag(TestTags.POST_TEXT, useUnmergedTree = true)
        assertTrue("the end of the text is cut off", layoutOf(text).hasVisualOverflow)
        assertEquals(listOf("shown.example"), linkTexts(layoutOf(text)))
        val region = tapRegions().single()
        assertEquals("on the first line, where the shown link is", text.fetchSemanticsNode().boundsInRoot.top, region.top, 8f)
    }

    @Test
    fun aLinkThatCrossesTheEllipsisTakesTapsUpToIt() {
        show { post(REPOSTER, crossing(lines = 12)) }
        assertCrosses(compose.onNodeWithTag(TestTags.POST_TEXT, useUnmergedTree = true), lines = 12)
    }

    @Test
    fun aLinkThatCrossesTheEllipsisOfTheRepostedPostTakesTapsUpToIt() {
        val original = post(ORIGINAL_AUTHOR, crossing(lines = 8))
        show {
            post(REPOSTER, "A few words on it.", original = EmbeddedPost(original.post, ORIGINAL_AUTHOR, emptyList()))
        }
        assertCrosses(compose.onNodeWithTag(TestTags.POST_PREVIEW_TEXT, useUnmergedTree = true), lines = 8)
    }

    @Test
    fun aMentionNameThatPushesALinkPastTheEllipsisTakesItsTapsAway() {
        val name = CompletableDeferred<String>()
        val directory = File(context.cacheDir, "post-card-${UUID.randomUUID()}")
        val scope = CoroutineScope(Dispatchers.Main + Job())
        try {
            show(mentionNames(name, directory, scope)) {
                post(REPOSTER, "pk:${ORIGINAL_AUTHOR.id}\n" + "word\n".repeat(8) + "https://moved.example")
            }
            val text = compose.onNodeWithTag(TestTags.POST_TEXT, useUnmergedTree = true)
            assertFalse("all of it is shown", layoutOf(text).hasVisualOverflow)
            assertEquals(listOf("moved.example"), linkTexts(layoutOf(text)))
            assertEquals(1, tapRegions().size)

            name.complete("Long name ".repeat(24).trim())
            compose.waitUntil(5_000) { layoutOf(text).layoutInput.text.startsWith("@Long name") }
            compose.waitForIdle()
            assertTrue("the end of the text is cut off", layoutOf(text).hasVisualOverflow)
            assertEquals(emptyList<String>(), linkTexts(layoutOf(text)))
            assertEquals(emptyList<Rect>(), tapRegions())
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    /** The link of the second text starts after the point where the first was cut off. */
    @Test
    fun aTextThatIsNoLongerCutOffHasItsLinkBack() {
        var shown by mutableStateOf(post(REPOSTER, "x\n".repeat(30)))
        show { shown }
        val text = compose.onNodeWithTag(TestTags.POST_TEXT, useUnmergedTree = true)
        assertTrue("the end of the text is cut off", layoutOf(text).hasVisualOverflow)

        compose.runOnIdle { shown = post(REPOSTER, "This text is short enough to be shown whole: https://back.example") }
        compose.waitForIdle()
        assertFalse("all of it is shown", layoutOf(text).hasVisualOverflow)
        assertEquals(listOf("back.example"), linkTexts(layoutOf(text)))
        assertEquals(1, tapRegions().size)
    }

    /** A card as wide as a small phone's. */
    private fun show(names: MentionNames? = null, post: () -> TimelinePost) = compose.setContent {
        PubkyTheme { Box(Modifier.width(320.dp)) { PostCard(post = post(), viewer = null, now = REPOST_AT, mentionNames = names) } }
    }

    private fun layoutOf(text: SemanticsNodeInteraction): TextLayoutResult {
        val config = text.fetchSemanticsNode().config
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnUiThread { config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        return layouts.single()
    }

    private fun linkRanges(layout: TextLayoutResult) = layout.layoutInput.text.let { it.getLinkAnnotations(0, it.length) }

    private fun linkTexts(layout: TextLayoutResult): List<String> =
        linkRanges(layout).map { layout.layoutInput.text.text.substring(it.start, it.end) }

    /** Each link that takes taps is a node of its own over the text it covers. */
    private fun tapRegions(): List<Rect> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.boundsInRoot }.filter { !it.isEmpty }

    /** Short lines, then a link that starts on the third line from the last one shown and is longer than what is left. */
    private fun crossing(lines: Int) = "word\n".repeat(lines - 3) + "https://$LONG_HOST"

    private fun assertCrosses(text: SemanticsNodeInteraction, lines: Int) {
        val layout = layoutOf(text)
        val shownEnd = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
        val start = layout.layoutInput.text.text.indexOf(LONG_HOST)
        assertEquals(lines, layout.lineCount)
        assertTrue("the link starts before the ellipsis and ends after it", shownEnd in start + 1 until start + LONG_HOST.length)
        assertEquals(listOf(start to shownEnd), linkRanges(layout).map { it.start to it.end })
        assertEquals(1, tapRegions().size)
    }

    /** The names as Nexus gives them, where [ORIGINAL_AUTHOR] is called [name] once that is known. */
    private fun mentionNames(name: CompletableDeferred<String>, directory: File, scope: CoroutineScope): MentionNames {
        val transport = NexusTransport {
            val user = """{"details":{"id":"${ORIGINAL_AUTHOR.id}","name":"${name.await()}","indexed_at":0},""" +
                """"counts":{"tagged":0,"tags":0,"unique_tags":0,"posts":0,"replies":0,"collections":0,"following":0,""" +
                """"followers":0,"friends":0},"tags":[],"relationship":{"following":false,"followed_by":false}}"""
            NexusHttpResponse(200, "[$user]".encodeToByteArray())
        }
        val noMedia = object : V1MediaNames {
            override fun filename(uri: String): String? = null

            override fun mediaType(filename: String): String = "application/octet-stream"
        }
        val endpoints = NexusEndpoints(NexusConfiguration("https://nexus.invalid", "https://nexus.invalid/static"))
        val repository = NexusRepository(NexusClient(transport), endpoints, noMedia, NexusCache(directory))
        return MentionNames(NexusReader(REPOSTER.id, repository), scope)
    }

    private fun post(author: NexusUserDetails, content: String, original: EmbeddedPost? = null) = TimelinePost(
        post = post(author.id, "0000TEXT", REPOST_AT, content, reposted = original?.post?.details?.uri),
        author = author,
        attachments = emptyList(),
        original = original,
    )

    private fun dateTime(epochMillis: Long): String =
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(context.resources.configuration.locales[0])
            .format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))

    private fun post(
        author: String,
        id: String,
        indexedAt: Long,
        content: String,
        reposted: String? = null,
        tags: List<NexusTag> = emptyList(),
        replies: Long = 0,
        reposts: Long = 0,
    ) = NexusPost(
        details = NexusPostDetails(
            id = id,
            content = content,
            indexedAt = indexedAt,
            author = author,
            kind = "short",
            uri = "pubky://$author/pub/pubky.app/posts/$id",
        ),
        counts = NexusPostCounts(tags = tags.sumOf { it.taggersCount }, uniqueTags = tags.size.toLong(), replies = replies, reposts = reposts),
        tags = tags,
        relationships = NexusPostRelationships(reposted = reposted, mentioned = emptyList()),
    )

    private companion object {
        // Invented accounts, shaped like pubkys (52 characters).
        val REPOSTER = NexusUserDetails(id = "testxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxrep1", name = "Test Reposter", indexedAt = 0)
        val ORIGINAL_AUTHOR = NexusUserDetails(id = "testxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxori1", name = "Test Author", indexedAt = 0)

        /** 247 characters, within the longest host there is; wide letters, so many lines of a card. */
        val LONG_HOST = "mmmm.".repeat(48) + "example"
        const val REPOST_AT = 1_798_675_140_000L
        const val ORIGINAL_AT = REPOST_AT - 86_400_000L
    }
}
