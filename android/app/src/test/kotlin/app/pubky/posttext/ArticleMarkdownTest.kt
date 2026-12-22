package app.pubky.posttext

import app.pubky.nexus.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases of iOS's `MarkdownBlockParserTests` and `LinkSafetyTests`, and CommonMark's rules around them. */
class ArticleMarkdownTest {
    /** Each block in a line: what it is, then its words. */
    private fun outline(body: String): List<String> = ArticleMarkdown.parse(body).map { block ->
        when (block) {
            is ArticleBlock.Heading -> "h${block.level} ${block.text.text}"
            is ArticleBlock.Paragraph -> "p ${block.text.text}"
            is ArticleBlock.ListItem -> "${block.ordinal ?: "-"}/${block.depth} ${block.text.text}"
            is ArticleBlock.Quote -> "> ${block.text.text}"
            is ArticleBlock.Code -> "code ${block.text}"
            is ArticleBlock.Image -> "image ${block.address} ${block.alt}"
            ArticleBlock.Rule -> "rule"
        }
    }

    private fun runs(body: String): List<RichRun> = (ArticleMarkdown.parse(body).single() as ArticleBlock.Paragraph).text.runs

    @Test
    fun headingsParagraphsListsQuotesCodeAndRulesAreBlocks() {
        val body = "Intro paragraph with **bold**.\n\n## Loopky\n\n- first item\n- second item\n\n1. one\n2. two\n\n> quoted\n\n```\nlet x = 1\n```\n\n---\n\nTail."
        assertEquals(
            listOf("p Intro paragraph with bold.", "h2 Loopky", "-/1 first item", "-/1 second item", "1/1 one", "2/1 two", "> quoted", "code let x = 1", "rule", "p Tail."),
            outline(body),
        )
        assertTrue((ArticleMarkdown.parse(body).first() as ArticleBlock.Paragraph).text.runs.any { it.text == "bold" && TextStyleMark.BOLD in it.marks })
        assertEquals("with a carriage return in each line", outline(body), outline(body.replace("\n", "\r\n")))
    }

    @Test
    fun blocksNeedNoEmptyLineBetweenThem() {
        assertEquals(listOf("p a", "h1 b", "p c", "-/1 d", "> e", "code f", "p g"), outline("a\n# b\nc\n- d\n> e\n~~~\nf\n~~~\ng"))
        assertEquals("a number other than 1 does not break off a paragraph", listOf("p born in 1984. Yes"), outline("born in\n1984. Yes"))
        assertEquals(listOf("h1 Title", "h2 Second", "p text"), outline("Title\n===\nSecond\n---\ntext"))
        assertEquals(listOf("h2 a", "h3 b#", "p #c", "p ####### d"), outline("## a ##\n### b#\n\n#c\n\n####### d"))
    }

    @Test
    fun aLineBreakIsMeantOnlyAfterTwoSpacesOrABackslash() {
        assertEquals(listOf("p one two\nthree\nfour"), outline("one\n  two  \nthree\\\nfour"))
        assertEquals("a paragraph of a list item goes on under it", listOf("-/1 one two"), outline("- one\ntwo"))
    }

    @Test
    fun listsNestAndCountFromTheirFirstNumber() {
        assertEquals(listOf("-/1 a", "-/2 b", "-/3 c", "-/1 d"), outline("- a\n  - b\n    - c\n- d"))
        assertEquals(listOf("3/1 a", "4/1 b", "-/2 c", "5/1 d"), outline("3. a\n3. b\n   - c\n\n9. d"))
        assertEquals("another sign is another list", listOf("1/1 a", "1/1 b"), outline("1. a\n1) b"))
        assertEquals(listOf("-/1 a", "code x\n\ny", "> b", "-/1 c"), outline("- a\n\n  ```\n  x\n\n  y\n  ```\n> b\n- c"))
        assertEquals("a tab indents", listOf("-/1 a", "-/2 b"), outline("- a\n\t- b"))
        assertEquals("a quote inside a list is its item", listOf("-/1 a"), outline("- > a"))
    }

    @Test
    fun anImageStandsOnItsOwnWhereverItIs() {
        assertEquals(listOf("p Look:", "image attachment:1 Eiffel", "p Done."), outline("Look: ![Eiffel](attachment:1) Done."))
        assertEquals(listOf("image attachment:0 "), outline("![](attachment:0)"))
        assertEquals("with a title, and inside a link", listOf("image https://a.example/x.png a b", "image attachment:2 c"), outline("![a *b*](https://a.example/x.png \"t\") [![c](attachment:2)](https://b.example)"))
        assertEquals(listOf("-/1 a", "image attachment:1 b", "-/1 c"), outline("- a ![b](attachment:1) c"))
        assertEquals("defined further down", listOf("image attachment:3 x"), outline("![x][Pic  one]\n\n[pic one]: <attachment:3> 'title'"))
        assertEquals(listOf("p ![x](a b) ![y][none] !z"), outline("![x](a b) ![y][none] !z"))
    }

    @Test
    fun aLinkKeepsItsTextAndLeadsIntoTheAppWhereItCan() {
        val pubky = Fixtures.AUTHOR_A
        val runs = runs("See [pk:gujx](https://pubky.app/profile/$pubky), [the *docs*](https://example.com/docs) and #tag")
        assertEquals("See pk:gujx, the docs and #tag", runs.joinToString("") { it.text })
        val docs = PostLink.External(checkNotNull(WebUrl.parse("https://example.com/docs")))
        assertEquals(listOf(PostLink.Profile(pubky), docs, docs, PostLink.Tag("tag")), runs.mapNotNull { it.link })
        assertTrue(runs.any { it.text == "docs" && TextStyleMark.ITALIC in it.marks })
        assertEquals("example.com and example.org", runs("https://example.com/a and [https://example.org/b](https://example.org/b)").joinToString("") { it.text })
        assertEquals("[not](a link) [nor][this]", runs("[not](a link) [nor][this]").joinToString("") { it.text })
        assertEquals("code is no link, but an address in it is, as on iOS", "[not](example.com)", (ArticleMarkdown.parse("`[not](https://example.com)`").single() as ArticleBlock.Paragraph).text.text)
    }

    /** No label hides where a link leads: another host's address, or an address the app does not follow, is said after it. */
    @Test
    fun aLinkThatReadsLikeAnotherAddressSaysWhereItLeads() {
        fun shown(body: String) = runs(body).joinToString("") { it.text }
        assertEquals("paypal.com (evil.example)", shown("[paypal.com](https://evil.example)"))
        assertEquals("in two looks", "paypal.com (evil.example)", shown("[**pay**pal.com](https://evil.example/x)"))
        assertEquals("call me (tel:123)", shown("[call me](tel:123)"))
        val note = runs("[paypal.com](https://evil.example)").last()
        assertEquals(setOf(TextStyleMark.NOTE), note.marks)
        assertEquals("the note is no link", null, note.link)
        assertTrue(runs("[call me](tel:123)").all { it.link == null })

        fun disguised(text: String, address: String) = PostContentParser.isDisguised(text, checkNotNull(WebUrl.parse(address)))
        for (text in listOf("paypal.com", " paypal.com ", "http://paypal.com:8080/x?y#z")) assertTrue(text, disguised(text, "https://evil.example"))
        assertTrue("a subdomain is another host", disguised("paypal.com", "https://sub.paypal.com"))
        assertFalse(disguised("paypal.com", "https://paypal.com/"))
        assertFalse(disguised("paypal.com", "https://WWW.PayPal.com."))
        for (text in listOf("pay pal.com", "1.2.3", "docs", "")) assertFalse(text, disguised(text, "https://evil.example"))
    }

    @Test
    fun aTableStaysReadableAndAnOverlongBodyIsShownAsItIs() {
        assertEquals(listOf("p | a | b |\n| 1 | 2 |"), outline("| a | b |\n|---|:-:|\n| 1 | 2 |"))
        val long = "# " + "x".repeat(ArticleMarkdown.MAX_BODY_CODE_POINTS)
        assertEquals(listOf("p $long"), outline(long))
        assertEquals(emptyList<String>(), outline(" \n\n"))
    }

    /** Ten times what a body holds, so that work that grows with the square of the length cannot pass. */
    @Test(timeout = 20_000)
    fun emphasisIsMatchedInProportionToItsLength() {
        val size = 10 * ArticleMarkdown.MAX_BODY_CODE_POINTS
        val shapes = mapOf(
            "runs around openers" to "*".repeat(size / 4) + " _a".repeat(size / 6) + "*".repeat(size / 4),
            "openers, then single closers" to " *a".repeat(size / 6) + "a* ".repeat(size / 6),
        )
        for ((name, text) in shapes) {
            val started = System.nanoTime()
            assertTrue(name, InlineMarkdown.parse(text, Labels(emptyMap())).isNotEmpty())
            val millis = (System.nanoTime() - started) / 1_000_000
            assertTrue("$name: $millis ms", millis < 2_000)
        }
    }

    /** Repeated links to one definition would each write its address out: the body is then what its author typed. */
    @Test
    fun linksThatWouldAddMoreThanABodyHoldsLeaveItAsTyped() {
        val unsupported = "[x]: ftp://" + "y".repeat(1_900) + "\n\n"
        val disguised = "[paypal.com]: https://" + "e".repeat(50) + ".example/\n\n"
        for ((definition, reference) in listOf(unsupported to "[x] ", disguised to "[paypal.com] ")) {
            val few = outline(definition + reference.repeat(3)).single()
            assertEquals(3, few.split(" (").size - 1)
            val count = (ArticleMarkdown.MAX_BODY_CODE_POINTS - definition.length) / reference.length
            val body = definition + reference.repeat(count)
            assertEquals(listOf("p $body"), outline(body))
        }
        // Blocks that each stay under what may be added, 19,000 characters of it in each, and go over it together.
        fun blocks(count: Int) = unsupported + List(count) { "[x] ".repeat(10).trim() }.joinToString("\n\n")
        assertEquals(2, outline(blocks(2)).size)
        val three = blocks(3)
        assertTrue(three.length <= ArticleMarkdown.MAX_BODY_CODE_POINTS)
        assertEquals("p $three", outline(three).single())
        // An address written with each link is there to begin with.
        val written = "[x](ftp://example.com/abcdef) ".repeat(1_600)
        assertEquals(1_600, outline(written).single().split("(ftp://example.com/abcdef)").size - 1)
    }

    /** Anyone can publish these, and a card reads them while it is drawn: the work must stay in proportion to the length. */
    @Test(timeout = 20_000)
    fun hostileBodiesAreReadInReasonableTime() {
        val size = ArticleMarkdown.MAX_BODY_CODE_POINTS
        val patterns = listOf("[", "![", "[a](", "![a](", "[[a](b)", "[a](b \"", "[a]", "> ", "- ", "*a ", "*a* ", "`a``", "<a b=\"", "&", "[a]: b\n", "- a\n", "\\", "(", "_*", "1. ", "\t", "a\n\n", "|-\n")
        val third = size / 3
        val bodies = patterns.associateWith { it.repeat(size / it.length) } + mapOf(
            "runs around openers" to "*".repeat(third) + " _a".repeat(third / 3) + "*".repeat(third),
            "one opener, then runs" to "a" + "*".repeat(third) + "b _a".repeat(third / 4) + " a*".repeat(third / 3),
            "openers, then single closers" to " *a".repeat(size / 6) + "a* ".repeat(size / 6),
            "single closers among openers" to " _a".repeat(size / 6) + " a*".repeat(size / 6),
            "a run opened, closed one by one" to "*".repeat(third) + "a* ".repeat(third / 2),
        )
        for ((name, body) in bodies) {
            for (text in listOf(body, "$body&")) {
                val started = System.nanoTime()
                val article = ArticleContent("t", text)
                ArticleMarkdown.parse(text)
                article.excerpt
                val millis = (System.nanoTime() - started) / 1_000_000
                assertTrue("${name.trim()}: $millis ms", millis < 3_000)
            }
        }
    }
}
