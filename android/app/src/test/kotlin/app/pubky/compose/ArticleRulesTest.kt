package app.pubky.compose

import app.pubky.compose.ArticleRules.Blocker
import app.pubky.compose.ArticleRules.LengthWarning
import app.pubky.nexus.CrateRulesV1MediaNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS `ArticleRulesTests`, over Android's own markdown parser. */
class ArticleRulesTest {
    private val limits = ComposeLimits.from("{}")
    private val objects = FakeSocialObjects()
    private val author = "o1gg96ewuojmopcjbz8895478wdtxtzzuxnfjjz8o8e77csa1ngo"
    private val other = "8pinxxgqs41n4aididenw5apqp1urfmzdztr8jt4abrkdn435ewo"
    private val v1Name = "AKSZ57W2RFKHV1EHK007FQQ8TW"
    private val ownFile = "![f](pubky://$author/pub/pubky.app/files/0035Q4D3H1SF0)"

    private fun blocker(body: String, keptSlots: Int = 0) = ArticleRules.blocker(body, author, keptSlots, CrateRulesV1MediaNames)
    private fun canPublish(title: String, body: String) = ArticleRules.canPublish(title, body, limits)
    private fun labels(body: String) = ArticleRules.hashtagLabels(body, objects::tagLabel)

    @Test
    fun anArticleNeedsATitleAndABodyWithinTheirLimitsInUtf16() {
        assertEquals(100 to 50_000, limits.articleTitle to limits.articleBody)
        val short = ComposeLimits.from("""{"articleTitleMaxLength":3,"articleBodyMaxLength":4}""")
        assertEquals("the crate's", 3 to 4, short.articleTitle to short.articleBody)
        for ((title, body) in listOf(
            "T" to "B", "\u0085" to "B", "t".repeat(100) to "B", "🎉".repeat(50) to "B", "T" to "b".repeat(50_000),
        )) assertTrue("${title.take(3)} ${title.length} ${body.length}", canPublish(title, body))
        for ((title, body) in listOf(
            "" to "B", "  \n" to "B", "\uFEFF" to "B", "\u3000" to "B", "T" to "", "T" to " \t ",
            "t".repeat(101) to "B", "🎉".repeat(51) to "B", "T" to "b".repeat(50_001), "T" to "🎉".repeat(25_001),
        )) assertFalse("${title.take(3)} ${title.length} ${body.length}", canPublish(title, body))
    }

    @Test
    fun theWarningComesUnderAHundredCharactersBeforeTheLimit() {
        fun warning(remaining: Int) = ArticleRules.lengthWarning("b".repeat(50_000 - remaining), limits)
        assertNull(warning(50_000))
        assertNull(warning(100))
        for (remaining in listOf(99, 1)) assertEquals(LengthWarning.APPROACHING, warning(remaining))
        for (remaining in listOf(0, -1)) assertEquals(LengthWarning.REACHED, warning(remaining))
    }

    // What stops a publish

    @Test
    fun anAttachmentReferenceTypedByHandStopsAPublish() {
        for (body in listOf(
            "![x](attachment:0)",
            "![x](ATTACHMENT:0)",
            "![x](attachment:7)",
            "![](attachment:1)",
            "![x](&#97;ttachment:0)",
            "![x][ref]\n\n[ref]: attachment:3",
            "text ![a](https://example.com/a.png) ![b](attachment:2)",
            "[![x](attachment:0)](https://example.com)",
            "- item\n\n  > ![x](attachment:0)",
        )) assertEquals(body, Blocker.ATTACHMENT_REFERENCE, blocker(body))
    }

    @Test
    fun aBlobStopsAPublishWhoseverItIs() {
        for (body in listOf(
            "![x](blob:https://pubky.app/9f2c)",
            "![x](pubky://$author/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER)",
            "![x](pubky://$other/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER)",
            "![x](PUBKY://$other/pub/pubky.app/bl%6Fbs/B?a#b)",
        )) assertEquals(body, Blocker.BLOB_URL, blocker(body))
    }

    @Test
    fun aFileOfTheAuthorsOwnStopsAPublish() {
        for (body in listOf(
            ownFile,
            "![x](pubky://${author.uppercase()}/pub/pubky.app/files/0035Q4D3H1SF0)",
            "![x](pubky://$author/pub/social/v1/files/$v1Name.png)",
        )) assertEquals(body, Blocker.FOREIGN_FILE, blocker(body))
    }

    @Test
    fun anotherUsersFilesPicturesOfTheWebAndLinksAreFine() {
        for (body in listOf(
            "![x](pubky://$other/pub/pubky.app/files/0035Q4D3H1SF0)",
            "![x](pubky://$other/pub/social/v1/files/$v1Name.png)",
            "![x](pubky://$author/priv/social/v1/files/$v1Name.png)",
            "![x](pubky://$author/pub/social/v1/files/$v1Name)",
            "![x](https://example.com/a.png) ![y](http://example.com/b.png)",
            "[own file](pubky://$author/pub/pubky.app/files/0035Q4D3H1SF0)",
            "![x](pubky://$author/pub/pubky.app/posts/0035Q4D3H1SF0)",
            "![x](pubky://$author/pub/pubky.app/files/)",
            "![x](pubky://$author/pub/pubky.app/files/0035Q4D3H1SF0/extra)",
            "![x](pubky://$author/pub/pubky.app/files/100%)".replace(author, other),
            "No images here.",
            "",
        )) assertNull(body, blocker(body))
    }

    @Test
    fun anAddressWrittenWithEntitiesIsTheSameAddress() {
        val path = ownFile.substringAfter("](pubky://").removeSuffix(")")
        for ((address, expected) in listOf(
            "attachment&colon;0" to Blocker.ATTACHMENT_REFERENCE,
            "attachment&#58;0" to Blocker.ATTACHMENT_REFERENCE,
            "blob&colon;abc" to Blocker.BLOB_URL,
            "pubky&colon;//$path" to Blocker.FOREIGN_FILE,
            "pubky:&sol;&sol;${path.replace("/", "&sol;")}" to Blocker.FOREIGN_FILE,
        )) assertEquals(address, expected, blocker("![x]($address)"))
    }

    @Test
    fun anImageInCodeIsNone() {
        for (body in listOf(
            "```\n![x](attachment:0)\n```",
            "Use `![a](attachment:0)` to add one",
            "    ![x](blob:abc)\n\nindented code above",
            "```\n$ownFile\n```",
        )) assertNull(body, blocker(body))
    }

    @Test
    fun anEditKeepsItsOwnAttachmentsOnly() {
        assertNull(blocker("![a](attachment:0) ![b](attachment:1)", keptSlots = 2))
        for (address in listOf("attachment:2", "attachment:01", "ATTACHMENT:0")) {
            assertEquals(address, Blocker.ATTACHMENT_REFERENCE, blocker("![a]($address)", keptSlots = 2))
        }
    }

    @Test
    fun theFirstReasonIsGivenAndAnOwnFileLast() {
        for ((body, expected) in listOf(
            "![a](blob:x) ![b](attachment:0)" to Blocker.BLOB_URL,
            "![b](attachment:0) ![a](blob:x)" to Blocker.ATTACHMENT_REFERENCE,
            "$ownFile ![b](attachment:0)" to Blocker.ATTACHMENT_REFERENCE,
            "![b](attachment:0) $ownFile" to Blocker.ATTACHMENT_REFERENCE,
            "$ownFile ![a](blob:x)" to Blocker.BLOB_URL,
        )) assertEquals(body, expected, blocker(body))
    }

    // Tags

    @Test
    fun hashtagsComeFromPlainTextOnly() {
        val body = """
            # Heading #notag

            Intro with #Swift and **bold #strong** and *em #emph* and [link #label](https://example.com) and `code #incode`.

            ```
            #fenced
            ```

            - item with #listed

            > quoted #quoted

            Again #swift and #Pubky today
        """.trimIndent()
        assertEquals(listOf("swift", "listed", "quoted", "pubky"), labels(body))
        for (none in listOf("No tags here", "", "![alt #notag](attachment:1)", "Under\n===\n\n<b title=\"#x\">", "#heading")) {
            assertEquals(none, if (none == "#heading") listOf("heading") else emptyList<String>(), labels(none))
        }
        assertEquals("on the next line of a paragraph", listOf("b"), labels("a\n#b"))
        assertEquals("after what is bold a text starts anew", listOf("x"), labels("**b**#x"))
    }

    @Test
    fun theLongestBodiesAreRead() {
        val tagged = "#tag word ".repeat(5_000)
        assertEquals(50_000, tagged.length)
        assertEquals(listOf("tag"), labels(tagged))
        assertEquals(Blocker.ATTACHMENT_REFERENCE, blocker("a ".repeat(24_990) + "![](attachment:0)"))
    }
}
