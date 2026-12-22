package app.pubky.home

import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import app.pubky.nexus.NexusPostDetails
import app.pubky.pictures.PictureUrls
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.CollectionContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The cases of iOS's `ArticleCoverTests` and `CollectionContentTests`, over Android's host rule. */
class PostCoversTest {
    private val covers = PostCovers(PictureUrls(NexusConfiguration("https://nexus.example", "https://cdn.example/static"), CrateRulesV1MediaNames))
    private val owner = "synthetic" + "x".repeat(42) + "y"
    private val name = "0123456789ABCDEFGHJKMNPQR0"
    private val v1 = "pubky://$owner/pub/social/v1/files/$name.png"
    private val v1Pdf = "pubky://$owner/pub/social/v1/files/$name.pdf"
    private val picture = legacy("PICTURE")
    private val other = legacy("OTHER")
    private val film = legacy("FILM", "video/mp4")

    private fun legacy(id: String, type: String = "image/png") = NexusFileDetails(
        id = id, name = id, src = "", contentType = type, size = 1, createdAt = 0, indexedAt = 0, ownerId = owner, uri = "pubky://$owner/pub/pubky.app/files/$id",
        urls = NexusFileUrls(main = "$owner/$id/main", feed = "$owner/$id/feed", small = null),
    )

    private fun details(uris: List<String>?) =
        NexusPostDetails(id = "P", content = "", indexedAt = 0, author = owner, kind = "article", uri = "", attachments = uris)

    private fun cover(article: ArticleContent, files: List<NexusFileDetails>, uris: List<String>? = files.map { it.uri }, isFull: Boolean = false) =
        covers.article(article, details(uris), files, isFull)

    private fun envelope(cover: String) = checkNotNull(ArticleContent.parse("{\"title\":\"T\",\"body\":\"B\",\"cover_image\":$cover}"))

    @Test
    fun aV1CoverIsAskedForSmallInACardAndWholeOnTheArticlesScreen() {
        assertEquals("https://cdn.example/v1/static/files/$owner/$name.png/feed", cover(envelope("\"$v1\""), emptyList()))
        assertEquals("https://cdn.example/v1/static/files/$owner/$name.png/main", cover(envelope("\"$v1\""), emptyList(), isFull = true))
        assertEquals("a 0.x file among the attachments", "https://cdn.example/static/files/$owner/OTHER/feed", cover(envelope("\"${other.uri}\""), listOf(picture, other)))
    }

    @Test
    fun aCoverThatIsNullEmptyOrUnusableNeverBecomesTheFirstAttachment() {
        val unusable = listOf("null", "\"\"", "7", "\"not-a-uri\"", "\"$v1Pdf\"", "\"pubky://$owner/priv/social/v1/files/$name.png\"", "\"https://elsewhere.example/a.png\"", "\"${film.uri}\"")
        for (value in unusable) assertNull(value, cover(envelope(value), listOf(picture, film)))
    }

    @Test
    fun aLegacyArticlesCoverIsItsFirstAttachmentUnlessTheBodyShowsIt() {
        val feed = "https://cdn.example/static/files/$owner/PICTURE/feed"
        assertEquals(feed, cover(ArticleContent("T", "B"), listOf(picture, other)))
        assertEquals(feed, cover(ArticleContent("T", "![x](attachment:1)"), listOf(picture, other)))
        assertNull(cover(ArticleContent("T", "![x](attachment:0)"), listOf(picture, other)))
        assertNull("not a picture", cover(ArticleContent("T", "B"), listOf(film, picture)))
        assertNull("one Nexus does not know is not replaced by the next", cover(ArticleContent("T", "B"), listOf(other), uris = listOf(picture.uri, other.uri)))
        assertNull(cover(ArticleContent("T", "B"), emptyList(), uris = null))
    }

    @Test
    fun aPictureInTheBodyIsTheAttachmentAtItsPlaceAndNoOtherHosts() {
        val post = details(listOf("pubky://$owner/pub/pubky.app/files/GONE", other.uri, v1, film.uri))
        fun inBody(address: String) = covers.inBody(address, post, listOf(other, film))
        assertNull("unknown to Nexus", inBody("attachment:0"))
        assertEquals("https://cdn.example/static/files/$owner/OTHER/main", inBody("attachment:1"))
        assertEquals("https://cdn.example/v1/static/files/$owner/$name.png/main", inBody("attachment:2"))
        for (address in listOf("attachment:3", "attachment:4", "attachment:01", "attachment:x", "https://elsewhere.example/a.png", "http://cdn.example/a.png", "javascript:alert(1)", "a.png", "")) {
            assertNull(address, inBody(address))
        }
        assertEquals("https://cdn.example/static/a.png", inBody("https://cdn.example/static/a.png"))
    }

    @Test
    fun aCollectionsCoverIsAHomeserverFileOrOnTheCdn() {
        fun cover(address: String?) = covers.collection(CollectionContent("c", null, emptyList(), address))
        assertEquals("https://cdn.example/v1/static/files/$owner/$name.png/feed", cover(" $v1 "))
        assertEquals("https://cdn.example/static/files/$owner/0035ABC/feed", cover("pubky://$owner/pub/pubky.app/files/0035ABC"))
        assertEquals("https://cdn.example/static/x.png", cover("https://cdn.example/static/x.png"))
        val none = listOf(
            null, "  ", "https://elsewhere.example/cover.png", "http://cdn.example/x.png", v1Pdf, v1.removeSuffix(".png"),
            "pubky://$owner/priv/social/v1/files/$name.png", "pubky://$owner/pub/pubky.app/blobs/x", "pubky://$owner/pub/pubky.app/files/a/b", "pubky://$owner/pub/pubky.app/files/..",
        )
        for (address in none) assertNull(address, cover(address))
    }
}
