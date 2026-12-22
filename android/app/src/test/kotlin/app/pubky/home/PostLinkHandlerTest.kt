package app.pubky.home

import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusPostDetails
import app.pubky.posttext.PostContentParser
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import app.pubky.posttext.RichText
import app.pubky.posttext.WebUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PostLinkHandlerTest {
    @Test
    fun webAndPostLinksCanBeUsedUntilTheOtherScreensExist() {
        val opened = mutableListOf<WebUrl>()
        val posts = mutableListOf<PostLink.Post>()
        val handler = PostLinkHandler(openPost = { posts += it }) { opened += it }
        val url = checkNotNull(WebUrl.parse("https://example.com/a"))
        checkNotNull(handler.actionFor(PostLink.External(url))).invoke()
        assertEquals(listOf(url), opened)
        assertNull(handler.actionFor(PostLink.Profile(Fixtures.AUTHOR_A)))
        assertNull(handler.actionFor(PostLink.Tag("pubky")))
        val post = PostLink.Post(Fixtures.AUTHOR_A, "P1")
        checkNotNull(handler.actionFor(post)).invoke()
        assertEquals(listOf(post), posts)
        assertNull("where no post can be opened", PostLinkHandler { opened += it }.actionFor(post))
    }

    @Test
    fun aCardOffersItsFirstLinksUpToTheLimitCountingBothTexts() {
        val opened = mutableListOf<String>()
        val handler = PostLinkHandler { opened += it.address }
        fun text(hosts: IntRange) = PostContentParser.parse(hosts.joinToString(" ") { "https://h$it.example/x" })
        fun names(vararg texts: RichText) = linkActions(texts.toList(), handler).map { it.name }

        val all = (1..MAX_LINK_ACTIONS).map { "h$it.example" }
        assertEquals("at the limit", all, names(text(1..10), text(11..MAX_LINK_ACTIONS)))
        assertEquals("over it", all, names(text(1..10), text(11..MAX_LINK_ACTIONS + 1)))
        assertEquals("a repeated address counts once", all, names(text(1..10), text(5..MAX_LINK_ACTIONS)))
        linkActions(listOf(text(1..1), text(2..2)), handler).last().open()
        assertEquals(listOf("https://h2.example/x"), opened)
    }

    @Test
    fun linksToTwoPostsOfOneAuthorAreToldApart() {
        val opened = mutableListOf<PostLink.Post>()
        val handler = PostLinkHandler(openPost = { opened += it }) {}
        fun actions(vararg posts: PostLink.Post) = linkActions(
            listOf(PostContentParser.parse(posts.joinToString(" ") { "https://pubky.app/post/${it.author}/${it.id}" })),
            handler,
        )
        val first = PostLink.Post(Fixtures.AUTHOR_A, Fixtures.id(1))
        val second = PostLink.Post(Fixtures.AUTHOR_A, Fixtures.id(2))
        val name = "post by @${shortPubky(Fixtures.AUTHOR_A)}"

        assertEquals(listOf(name), actions(first).map { it.name })
        val both = actions(first, second)
        assertEquals(listOf("$name, ${first.id}", "$name, ${second.id}"), both.map { it.name })
        both.forEach { it.open() }
        assertEquals(listOf(first, second), opened)
    }

    @Test
    fun articlesAndCollectionsStayRaw() {
        val content = "{\"title\":\"**x**\",\"body\":\"https://example.com\"}"
        fun shown(kind: String) = postText(
            NexusPostDetails(id = "P", content = content, indexedAt = 0, author = Fixtures.AUTHOR_A, kind = kind, uri = ""),
            PostTextCache(),
        )
        assertEquals(RichText.plain(content), shown("long"))
        assertEquals(RichText.plain(content), shown("collection"))
        assertEquals("{\"title\":\"x\",\"body\":\"example.com\"}", shown("short").text)
    }
}
