package app.pubky.linkpreview

import app.pubky.moderation.ModerationRules
import app.pubky.moderation.Protections
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.NexusTag
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostTextCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreviewedLinkTest {
    private val author = "synthetic" + "x".repeat(42) + "y"

    private fun post(content: String, kind: String = "short", tags: List<NexusTag> = emptyList()) = TimelinePost(
        post = NexusPost(
            details = NexusPostDetails("1", content, 0, author, kind, "pubky://$author/pub/pubky.app/posts/1"),
            counts = NexusPostCounts(tags = 0, uniqueTags = 0, replies = 0, reposts = 0),
            tags = tags,
            relationships = NexusPostRelationships(mentioned = emptyList()),
        ),
        author = null,
        attachments = emptyList(),
    )

    private fun link(post: TimelinePost, protections: Protections = Protections()) = previewedLink(post, protections, PostTextCache())?.address

    @Test
    fun itIsTheFirstWebLinkOfTheTextAsItIsWritten() {
        assertEquals("https://Example.com/a?b=c#d", link(post("Read https://Example.com/a?b=c#d and https://example.org")))
        assertEquals("http://www.pubky.app/x", link(post("mail me mailto:a@b.co or visit www.pubky.app/x")))
        assertEquals("a labelled one", "https://example.com/x", link(post("[read this](https://example.com/x)")))
        assertNull(link(post("no links here #tag, tel:+15550100")))
    }

    @Test
    fun aLinkIntoPubkyHasNoCardAndTheNextOneHas() {
        val inApp = "https://pubky.app/post/$author/0035Q2WK2N3QG pubky://$author pk:$author"
        assertNull(link(post(inApp)))
        assertEquals("https://example.com", link(post("$inApp https://example.com")))
        assertEquals("a page of the web app that is no screen here", "https://pubky.app/about", link(post("https://pubky.app/about")))
    }

    @Test
    fun aDeletedPostAnArticleAndACollectionHaveNone() {
        assertNull(link(post("[DELETED]")))
        assertNull(link(post("""{"title":"T","body":"https://example.com"}""", kind = "article")))
        assertNull(link(post("""{"name":"N","description":"https://example.com","items":[]}""", kind = "collection")))
    }

    /** Without a link nothing is looked up: the card is what asks. */
    @Test
    fun aCoveredPostHasNoneUntilTheReaderShowsIt() {
        val rules = ModerationRules.PRODUCTION
        val covered = post("https://example.com", tags = listOf(NexusTag(rules.labels.first(), listOf(rules.moderatorId), 1)))
        val protections = Protections(rules)
        assertNull(link(covered, protections))
        protections.reveal(covered.id)
        assertEquals("https://example.com", link(covered, protections))
    }
}
