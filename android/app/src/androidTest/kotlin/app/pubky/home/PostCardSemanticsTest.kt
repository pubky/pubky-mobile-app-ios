package app.pubky.home

import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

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
            listOf("See example.com example.com example.org #tag @${shortPubky(ORIGINAL_AUTHOR.id)}", "At example.org, tel:+15550100"),
            card[SemanticsProperties.Text].map { it.text }.filter { "example" in it },
        )
    }

    /**
     * What the platform's accessibility node of a card holds, with more links in its two texts than Compose lets an item
     * have actions (it throws from 32): the first [MAX_LINK_ACTIONS] as actions, and none a second time as a link span.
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
            PubkyTheme { PostCard(post = quote, viewer = null, now = REPOST_AT) }
        }

        fun nodeInfo(id: Int): AccessibilityNodeInfo? =
            compose.runOnUiThread { view.accessibilityNodeProvider.createAccessibilityNodeInfo(id) }
        val tag = TestTags.postCard(quote.id)
        val card = checkNotNull(nodeInfo(compose.onNodeWithTag(tag).fetchSemanticsNode().id))
        assertEquals(
            (1..MAX_LINK_ACTIONS).map { context.getString(R.string.post_a11y_open_link, "h$it.example") },
            card.actionList.mapNotNull { it.label?.toString() },
        )

        val texts = compose.onAllNodes(hasAnyAncestor(hasTestTag(tag)) and hasText("h", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes().mapNotNull { nodeInfo(it.id)?.text }.filter { ".example" in it }
        assertEquals("the post's text and the reposted post's", 2, texts.size)
        for (text in texts) {
            assertEquals(0, (text as? Spanned)?.getSpans(0, text.length, ClickableSpan::class.java)?.size ?: 0)
        }
    }

    /** The lines are full, with no line break: the case where Compose counts all the hidden text as the last line's. */
    @Test
    fun aLinkCutOffByTheEllipsisTakesNoTaps() {
        val content = "https://shown.example " + "words ".repeat(300) + "https://hidden.example"
        val long = TimelinePost(post = post(REPOSTER.id, "0000LONG", REPOST_AT, content), author = REPOSTER, attachments = emptyList())
        compose.setContent {
            PubkyTheme { Box(Modifier.width(320.dp)) { PostCard(post = long, viewer = null, now = REPOST_AT) } }
        }
        val text = compose.onNodeWithTag(TestTags.POST_TEXT, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnUiThread { text.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        assertTrue("the end of the text is cut off", layouts.single().hasVisualOverflow)

        // Each link that takes taps is a node of its own over the text it covers.
        val links = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker), useUnmergedTree = true)
        val regions = links.fetchSemanticsNodes().map { it.boundsInRoot }.filter { !it.isEmpty }
        assertEquals(1, regions.size)
        assertEquals("on the first line, where the shown link is", text.boundsInRoot.top, regions.single().top, 8f)
    }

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
        const val REPOST_AT = 1_798_675_140_000L
        const val ORIGINAL_AT = REPOST_AT - 86_400_000L
    }
}
