package app.pubky.posttext

import app.pubky.home.excerptOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases of iOS's `ArticleContentTests` and `CollectionContentTests`, and what else a malformed envelope can hold. */
class ArticleContentTest {
    private fun article(body: String) = ArticleContent("t", body)

    @Test
    fun anArticleNeedsAStringTitleAndBody() {
        val article = checkNotNull(ArticleContent.parse("{\"title\":\"Pubky weekly\",\"body\":\"Intro.\\n\\n## Loopky\",\"other\":[1]}"))
        assertEquals("Pubky weekly", article.title)
        assertEquals("Intro.\n\n## Loopky", article.body)
        val malformed = listOf("plain text", "", "[]", "null", "\"text\"", "{\"title\":\"x\"}", "{\"title\":1,\"body\":\"x\"}", "{\"title\":\"x\",\"body\":null}", "{\"title\":\"x\",\"body\":\"y\"")
        for (content in malformed) assertNull(content, ArticleContent.parse(content))
    }

    @Test
    fun aCoverThatIsNullOrEmptyIsStillSaid() {
        fun cover(field: String) = checkNotNull(ArticleContent.parse("{\"title\":\"T\",\"body\":\"B\"$field}")).let { it.hasCoverImageField to it.coverImage }
        assertEquals(false to null, cover(""))
        assertEquals(true to null, cover(",\"cover_image\":null"))
        assertEquals(true to null, cover(",\"cover_image\":\"  \""))
        assertEquals(true to null, cover(",\"cover_image\":7"))
        assertEquals(true to "pubky://a/b", cover(",\"cover_image\":\" pubky://a/b \""))
    }

    @Test
    fun theFirstAttachmentIsUsedByTheBodyOnlyAsAnImage() {
        for (body in listOf("text ![inline](attachment:0) more", "![](attachment:0)", "![x][ref]\n\n[ref]: attachment:0", "![x](attachment:&#48;)", "- a\n- ![x](attachment:0)", "![cover](attachment:0)\n\n```\ncode\n```")) {
            assertTrue(body, article(body).referencesSlotZero)
        }
        val others = listOf(
            "text ![cover](attachment:1)",
            "How to:\n\n```\n![cover](attachment:0)\n```",
            "Write `![cover](attachment:0)` to use it",
            "    ![cover](attachment:0)",
            "[a link](attachment:0)",
            "![x](attachment:&#49;)",
            "![x](attachment:00)",
            "\\![x](attachment:0)",
            "[ref]: attachment:0",
        )
        for (body in others) assertFalse(body, article(body).referencesSlotZero)
        assertEquals(setOf(2, 10), ArticleContent.attachmentReferences("![a](attachment:2) ![b](attachment:10)"))
        assertEquals(listOf(0, 12, null, null, null, null), listOf("0", "12", "01", "-1", "", "99999999999").map { ArticleContent.attachmentSlot("attachment:$it") })
    }

    @Test
    fun theExcerptIsTheFirstParagraphWithoutImagesOrHeadings() {
        assertEquals("First paragraph spans lines.", article("![cover](attachment:0)\n\n# Heading\n\n---\n\nFirst paragraph\nspans lines.\n\nSecond.").excerpt)
        assertEquals("With a  picture.", article("With a ![x](y) picture.").excerpt)
        assertEquals("![open](x", article("![open](x").excerpt)
        assertEquals("![a] ", article("![a] ![b](c) ").excerpt + " ")
        assertEquals("", article("").excerpt)
    }

    @Test
    fun aLongExcerptIsCutAtASpaceOrWhereThereIsNoneBetweenCharacters() {
        fun shown(body: String) = excerptOf(article(body), PostTextCache())
        assertEquals("a".repeat(900), shown("a".repeat(900) + " " + "b".repeat(900))?.text)
        assertEquals("語".repeat(1_000), shown("語".repeat(1_500))?.text)
        assertEquals("an early space is no place to cut", 1_000, shown("ab " + "語".repeat(1_500))?.text?.length)
        assertEquals("no half of a pair", "語" + "😀".repeat(499), shown("語" + "😀".repeat(900))?.text)
        assertNull(shown("# Only a heading"))
    }

    /** Else the excerpt would link to another address than the article does, even on another host. */
    @Test
    fun anAddressOrMentionTheCutGoesThroughIsNoLinkAndOneBeforeItIs() {
        /** The links of an excerpt cut between [before] and [after]. */
        fun links(before: String, after: String) =
            checkNotNull(excerptOf(article("語".repeat(1_000 - before.length) + before + after + "語".repeat(100)), PostTextCache())).runs.mapNotNull { it.link }
        fun web(address: String) = PostLink.External(checkNotNull(WebUrl.parse(address)))
        val through = listOf(
            "（https://example.com" to "/path",
            "（https://example.com." to "other.example/path",
            "（https://example.com/a?" to "b=1",
            "（https://example.com/a?b=1&" to "c=2",
            "（https://example.com/a," to "b",
            "（https://example.com/a!" to "b",
            "（https://example.com/a_(b)" to "_c",
            "（https://example.com/a)" to "/b",
            "**（https://example.com.**" to "other.example/path",
            "（[text](https://example.com." to "other.example/path)",
            // The label is no address in the complete paragraph, whose link goes on past the next space.
            "x[https://example.com" to ". more](https://other.example)",
            "（https:\\//example.com." to "other.example/path",
            "\u3000pk:" + "y".repeat(51) to "o",
            "（pubky://" + "y".repeat(52) + "/pub/pubky.app/posts/0000" to "000000000",
        )
        for ((before, after) in through) {
            assertEquals("$before|$after", emptyList<PostLink>(), links(before, after))
            val earlier = "（https://first.example/x）語"
            assertEquals("the one before $before|$after", listOf(web("https://first.example/x")), links(earlier + before, after))
        }
        assertEquals(listOf(web("https://example.com/a")), links("（https://example.com/a", "）"))
        assertEquals(listOf(web("https://example.com/a")), links("（https://example.com/a）", ""))
        assertEquals(listOf(web("https://example.com/a")), links("（https://example.com/a", ". Then"))
        // Cut at a space, which can be inside a link's label.
        fun cutAtSpace(text: String) =
            checkNotNull(excerptOf(article("語".repeat(900) + text + "語".repeat(100)), PostTextCache())).runs.mapNotNull { it.link }
        assertEquals(emptyList<PostLink>(), cutAtSpace("x[https://example.com more](https://other.example)"))
        assertEquals(listOf(web("https://example.com/a")), cutAtSpace("（https://example.com/a more"))
        assertEquals(listOf(PostLink.Profile("y".repeat(52))), links("\u3000pk:" + "y".repeat(52), "。"))
    }

    @Test
    fun aCollectionNeedsOnlyANameAndReadsItsItemsInBothSpellings() {
        val collection = checkNotNull(
            CollectionContent.parse("{\"name\":\"Mixed\",\"items\":[{\"uri\":\"pubky://a/1\",\"note\":\"n\"},\"pubky://a/2\",{\"note\":\"no uri\"},7,{\"uri\":3},null],\"cover_image\":null}"),
        )
        assertEquals(listOf("pubky://a/1", "pubky://a/2"), collection.items)
        assertNull(collection.description)
        assertNull(collection.coverImage)
        assertEquals(emptyList<String>(), CollectionContent.parse("{\"name\":\"x\",\"items\":\"no list\"}")?.items)
        for (content in listOf("not json", "{\"description\":\"x\"}", "{\"name\":3}", "[]")) assertNull(content, CollectionContent.parse(content))
    }
}
