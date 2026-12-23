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
import org.junit.Assert.assertTrue
import org.junit.Test

class PostLinkHandlerTest {
    @Test
    fun everyLinkCanBeUsedWhereSomethingOpensIt() {
        val opened = mutableListOf<WebUrl>()
        val posts = mutableListOf<PostLink.Post>()
        val profiles = mutableListOf<PostLink.Profile>()
        val handler = PostLinkHandler(openPost = { posts += it }, openProfile = { profiles += it }) { opened += it }
        val url = checkNotNull(WebUrl.parse("https://example.com/a"))
        checkNotNull(handler.actionFor(PostLink.External(url))).invoke()
        assertEquals(listOf(url), opened)
        val profile = PostLink.Profile(Fixtures.AUTHOR_A)
        checkNotNull(handler.actionFor(profile)).invoke()
        assertEquals(listOf(profile), profiles)
        assertNull("where no profile can be opened", PostLinkHandler { opened += it }.actionFor(profile))
        assertNull("where no tag can be searched for", handler.actionFor(PostLink.Tag("pubky")))
        val tags = mutableListOf<String>()
        checkNotNull(PostLinkHandler(openTag = { tags += it }) { opened += it }.actionFor(PostLink.Tag("pubky"))).invoke()
        assertEquals(listOf("pubky"), tags)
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
    fun thePagesOfAPostsLinksHoldEachOnceAndStartOver() {
        val all = (1..60).toList()
        val pages = (0..2).map { linkPage(all, MAX_LINK_ACTIONS, it) }
        assertEquals(all, pages.flatten())
        assertTrue("room for the action that turns the page", pages.all { it.size < MAX_LINK_ACTIONS })
        assertEquals(pages.first(), linkPage(all, MAX_LINK_ACTIONS, 3))
        assertEquals("one page", all.take(MAX_LINK_ACTIONS), linkPage(all.take(MAX_LINK_ACTIONS), MAX_LINK_ACTIONS, 0))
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
    fun aMentionIsNamedAsTheTextShowsItAndTheAuthorIsLeftOut() {
        val (author, known, unknown, namesake) = listOf(Fixtures.AUTHOR_A, Fixtures.AUTHOR_B, Fixtures.AUTHOR_C, Fixtures.MODERATOR)
        val opened = mutableListOf<PostLink.Profile>()
        val handler = PostLinkHandler(openProfile = { opened += it }) {}
        val names = mapOf(author to "Author", known to "Bo", namesake to "Bo")
        fun actions(vararg pubkys: String) = linkActions(
            listOf(PostContentParser.parse(pubkys.joinToString(" ") { "pk:$it" } + " https://pubky.app/profile/${pubkys.last()}")),
            handler,
            names,
            PostLink.Profile(author),
        )
        assertEquals(listOf("Bo", shortPubky(unknown)), actions(author, known, unknown).map { it.name })
        val twoBos = actions(known, namesake)
        assertEquals(listOf("Bo, ${shortPubky(known)}", "Bo, ${shortPubky(namesake)}"), twoBos.map { it.name })
        twoBos.first().open()
        assertEquals(listOf(PostLink.Profile(known)), opened)
    }

    @Test
    fun articlesAndCollectionsAreReadByTheirKindAndMalformedOnesAreWords() {
        val article = "{\"title\":\"**x**\",\"body\":\"At https://example.com\"}"
        val collection = "{\"name\":\"**x**\"}"
        fun shown(kind: String, content: String) = bodyOf(
            NexusPostDetails(id = "P", content = content, indexedAt = 0, author = Fixtures.AUTHOR_A, kind = kind, uri = ""),
            PostTextCache(),
        )
        for (kind in listOf("article", "long", "Article")) {
            val body = shown(kind, article) as ShownBody.Article
            assertEquals("a title has no markdown", "**x**", body.article.title)
            assertEquals("At example.com", body.text?.text)
        }
        assertEquals("**x**", (shown("collection", collection) as ShownBody.Collection).collection.name)
        assertEquals("{\"title\":\"x\",\"body\":\"At example.com\"}", shown("short", article)?.text?.text)
        assertEquals("{\"name\":\"x\"}", (shown("article", collection) as ShownBody.Words).text.text)
        assertEquals("{\"title\":\"x\",\"body\":\"At example.com\"}", (shown("collection", article) as ShownBody.Words).text.text)
        assertEquals(null, shown("article", ""))
    }
}
