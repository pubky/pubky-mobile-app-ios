package app.pubky.home

import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.PictureUrls
import app.pubky.posttext.ArticleBlock
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.PostTextCache
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What an article's own screen is given to draw. */
class OpenArticleTest {
    private val urls = PictureUrls(NexusConfiguration("https://nexus.example", "https://cdn.example/static"), CrateRulesV1MediaNames)
    private val owner = Fixtures.AUTHOR_A
    private val picture = NexusFileDetails(
        id = "PICTURE", name = "PICTURE", src = "", contentType = "image/png", size = 1, createdAt = 0, indexedAt = 0, ownerId = owner,
        uri = "pubky://$owner/pub/pubky.app/files/PICTURE", urls = NexusFileUrls(main = "$owner/PICTURE/main", feed = null, small = null),
    )

    private fun post(content: String, kind: String = "article") = TimelinePost(
        post = NexusPost(
            details = NexusPostDetails(id = "P", content = content, indexedAt = 0, author = owner, kind = kind, uri = "", attachments = listOf(picture.uri)),
            counts = NexusPostCounts(tags = 0, uniqueTags = 0, replies = 0, reposts = 0),
            tags = emptyList(),
            relationships = NexusPostRelationships(mentioned = emptyList()),
        ),
        author = null,
        attachments = listOf(picture),
        original = null,
    )

    private fun open(body: String, urls: PictureUrls? = this.urls): OpenArticle =
        checkNotNull(openArticle(post(buildJsonObject { put("title", "T"); put("body", body) }.toString()), urls, PostTextCache()))

    @Test
    fun aPictureThatCannotBeShownIsNoRowAndTheOthersKeepTheirPlaceInTheBody() {
        val body = "First.\n\n![](https://elsewhere.example/a.png)\n\n![](attachment:0)\n\n![](attachment:7)\n\nLast."
        val address = "https://cdn.example/static/files/$owner/PICTURE/main"
        assertEquals(listOf(0 to null, 2 to address, 4 to null), open(body).parts.map { it.index to it.picture })
        assertEquals("nowhere to load from", listOf(0, 4), open(body, urls = null).parts.map { it.index })
    }

    @Test
    fun theLongestArticlesAreARowForEachOfTheirParts() {
        assertEquals(10_000, open("- a\n".repeat(10_000)).parts.count { it.block is ArticleBlock.ListItem })
        assertEquals(2_000, open("![](attachment:0)\n\n".repeat(2_000)).parts.count { it.picture != null })
        assertEquals(500, open(("word ".repeat(19) + "end\n\n").repeat(500)).parts.size)
    }

    @Test
    fun aPreviewNeedsNoPostAndThatOfAnEditHasThePostsPictures() {
        val body = "Words.\n\n![](attachment:0)"
        val fresh = openArticle(ArticleContent("T", body), body, details = null, files = emptyList(), urls = urls, cache = PostTextCache())
        assertEquals(listOf(0) to null, fresh.parts.map { it.index } to fresh.cover)
        val edited = post("""{"title":"T","body":"Old"}""")
        val again = openArticle(ArticleContent("T", body), body, edited.details, edited.attachments, urls, PostTextCache())
        assertEquals(listOf(0, 1), again.parts.map { it.index })
    }

    @Test
    fun anotherPostAndAMalformedArticleAreNone() {
        assertNull(openArticle(post("""{"title":"T","body":"B"}""", kind = "note"), urls, PostTextCache()))
        assertNull(openArticle(post("""{"title":"T"}"""), urls, PostTextCache()))
        assertNull(openArticle(post("[DELETED]"), urls, PostTextCache()))
    }
}
