package app.pubky.compose

import app.pubky.posttext.PostContentParser
import app.pubky.posttext.PostLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** iOS `ComposeRulesTests`, its cases on text. Those on files come with files. */
class ComposeRulesTest {
    private val objects = FakeSocialObjects()
    private val limit = 2_000
    private val pubky = "o1gg96ewuojmopcjbz8895478wdtxtzzuxnfjjz8o8e77csa1ngo"
    private val mention = "pubky$pubky"

    private fun a(count: Int) = "a".repeat(count)
    private fun fitting(replacement: String, text: String, replaced: Int = 0) =
        ComposeRules.fittingReplacement(replacement, replaced, text, limit)
    private fun labels(content: String) = ComposeRules.hashtagLabels(content, objects::tagLabel)

    @Test
    fun theComposerCountsTheTextAsTypedAndTheSpecsItsTrimmedCodePoints() {
        for ((text, composer, specs) in listOf(
            Triple("hello", 5, 5),
            Triple("", 0, 0),
            Triple("  hello \n", 9, 5),
            Triple("   \n\t  ", 7, 0),
            Triple("a  b", 4, 4),
            Triple("\u00A0hi\u3000", 4, 2),
            Triple("\u0085hi\u2028", 4, 2),
            Triple("\u200Bhi", 3, 3),
            Triple("\u001Fhi", 3, 3),
            Triple("👍", 2, 1),
            Triple("😀" + a(1_998), 2_000, 1_999),
            Triple("🇧🇷", 4, 2),
            Triple("👨‍👩‍👧", 8, 5),
            Triple("e\u0301", 2, 2),
            Triple("\u00E9", 1, 1),
        )) {
            assertEquals("composer: $text", composer, ComposeRules.length(text))
            assertEquals("specs: $text", specs, ComposeRules.specsLength(text))
        }
    }

    @Test
    fun theLimitsAreTheSpecsAndTodaysWhenTheyNameNone() {
        assertEquals(ComposeLimits(300, 3), ComposeLimits.from("""{"postNoteContentMaxLength":300,"feedTagsMaxCount":3,"other":"x"}"""))
        assertEquals(ComposeLimits(2_000, 5), ComposeLimits.from("{}"))
    }

    @Test
    fun typingLandsUntilTheLimitAndNotPastIt() {
        assertEquals("b", fitting("b", a(1_999)))
        assertNull(fitting("b", a(2_000)))
        assertEquals("  ", fitting("  ", a(1_998)))
        assertNull("a space counts too", fitting(" ", a(1_998) + "  "))
    }

    @Test
    fun aPasteThatWouldRunOverLandsThePartThatFits() {
        assertEquals("bcd", fitting("bcdefg", a(1_997)))
        assertEquals("bcd", fitting("bcd", a(1_997)))
        assertEquals("what it replaces makes room", "x", fitting("xyz", a(2_000), replaced = 1))
    }

    @Test
    fun aCharacterIsNeverSplit() {
        assertNull("an emoji is two units", fitting("😀", a(1_999)))
        assertEquals("😀", fitting("😀", a(1_998)))
        assertEquals("b", fitting("b😀", a(1_998)))
        assertNull("nor a skin tone from its emoji", fitting("👍🏽", a(1_997)))
        assertNull("nor an accent from its letter", fitting("e\u0301", a(1_999)))
    }

    @Test
    fun aDeletionAlwaysLandsAndPastTheLimitNothingElseDoes() {
        assertEquals("", fitting("", a(2_000), replaced = 1))
        assertEquals("", fitting("", a(2_010), replaced = 1))
        assertNull(fitting("b", a(2_010)))
        assertNull("the selection stays", fitting("b", a(2_010), replaced = 5))
    }

    @Test
    fun textWithoutALinkIsANote() {
        for (content in listOf(
            "hello world",
            "",
            "loving #pubky and #bitcoin",
            "cc $mention and pk:$pubky",
            "e.g. this, 3.14 and file.txt",
            "me@example.com",
            "mailto:me@example.com",
            "ftp://files.example.com/a.zip",
            "see [my site](https://example.com) here",
            "see [a (b) c](https://example.com/a_(b)) here",
            "loving #pubky.app today",
            "pubky://$pubky/pub/pubky.app/posts/0035Q4D3H1SF0",
        )) assertEquals(content, PostKind.NOTE, ComposeRules.inferKind(content))
    }

    @Test
    fun aFirstLinkMakesALinkPost() {
        for (content in listOf(
            "read https://example.com/article now",
            "http://example.com",
            "example.com",
            "check example.com now",
            "www.example.com/path?q=1",
            "visit example.com/path#frag.",
            "[docs](https://a.example) and https://b.example",
            "mail me@example.com or see example.com",
            "https://pubky.app/post/$pubky/0035Q4D3H1SF0",
            "https://www.youtube.com/@channel",
            "https://www.youtube.com/watch?v=short",
            "https://www.youtube.com/playlist?list=PL0123456789",
            "https://notyoutube.com/watch?v=dQw4w9WgXcQ",
            "https://vimeo.com/about",
            "https://vimeo.com/video/123456789",
            "https://example.com/clip.mp4.html",
            "https://example.com then https://youtu.be/dQw4w9WgXcQ",
        )) assertEquals(content, PostKind.LINK, ComposeRules.inferKind(content))
    }

    @Test
    fun aVideosAddressMakesAVideoPost() {
        for (content in listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s",
            "watch this: https://youtu.be/dQw4w9WgXcQ.",
            "youtu.be/dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ?t=42",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/embed/dQw4w9WgXcQ",
            "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
            "https://www.youtube.com/live/dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/v/dQw4w9WgXcQ",
            "https://vimeo.com/123456789",
            "https://vimeo.com/123456789?share=copy",
            "https://player.vimeo.com/video/123456789",
            "https://vimeo.com/channels/staffpicks/123456789",
            "https://vimeo.com/groups/motion/videos/123456789",
            "https://vimeo.com/album/2222/video/123456789",
            "https://example.com/media/clip.MP4",
            "https://example.com/clip.webm?dl=1",
            "https://youtu.be/dQw4w9WgXcQ and https://example.com",
        )) assertEquals(content, PostKind.VIDEO, ComposeRules.inferKind(content))
    }

    @Test
    fun withoutALinkTheFilesMakeTheKind() {
        val (video, picture, pdf) = listOf("video/mp4", "image/png", "application/pdf")
        fun kind(vararg mimeTypes: String, content: String = "look") = ComposeRules.inferKind(content, mimeTypes.toList())
        assertEquals(PostKind.VIDEO, kind(pdf, picture, video))
        assertEquals(PostKind.IMAGE, kind(pdf, picture))
        assertEquals(PostKind.FILE, kind(pdf, "audio/mpeg"))
        assertEquals("a link comes first", PostKind.LINK, kind(video, content = "https://example.com"))
    }

    @Test
    fun theFirstLinkIsReturnedAsTyped() {
        assertEquals("example.com/x", ComposeRules.firstLink("go to example.com/x now"))
        assertEquals("https://b.example", ComposeRules.firstLink("[a](https://a.example) https://b.example"))
        assertNull("the card shows it as a hashtag", ComposeRules.firstLink("#foo.com"))
        assertNull(ComposeRules.firstLink("nothing here"))
    }

    @Test
    fun aVideosIdIsElevenCharacters() {
        assertTrue(ComposeRules.isVideoUrl("https://youtu.be/AbC_-12345x"))
        assertFalse(ComposeRules.isVideoUrl("https://youtu.be/AbC_-12345"))
        assertFalse(ComposeRules.isVideoUrl("https://youtu.be/AbC_-12345xy"))
        assertTrue(ComposeRules.isVideoUrl("HTTPS://WWW.YOUTUBE.COM/watch?v=dQw4w9WgXcQ"))
        assertFalse(ComposeRules.isVideoUrl("ftp://youtu.be/dQw4w9WgXcQ"))
        assertFalse(ComposeRules.isVideoUrl(""))
    }

    @Test
    fun aVideosIdComesOnlyFromAYouTubeAddressOfAVideo() {
        assertEquals("CVvJp3d8xGQ", ComposeRules.youTubeVideoId("https://www.youtube.com/watch?v=CVvJp3d8xGQ"))
        assertEquals("dQw4w9WgXcQ", ComposeRules.youTubeVideoId("https://m.youtube.com/watch?v=dQw4w9WgXcQ&t=1"))
        assertEquals("dQw4w9WgXcQ", ComposeRules.youTubeVideoId("youtu.be/dQw4w9WgXcQ"))
        assertEquals("it keeps its case", "aBcDeFgHiJk", ComposeRules.youTubeVideoId("https://YouTube.com/shorts/aBcDeFgHiJk"))
        for (other in listOf("https://notyoutube.com/watch?v=dQw4w9WgXcQ", "https://www.youtube.com/@pubky", "https://vimeo.com/76979871")) {
            assertEquals(other, null, ComposeRules.youTubeVideoId(other))
        }
    }

    @Test
    fun hashtagsAreStoredOnceInOrder() {
        assertEquals(listOf("pubky", "bitcoin", "nostr"), labels("Loving #Pubky and #bitcoin, #PUBKY again #nostr"))
        assertEquals(listOf("first", "second"), labels("#first\n#second\n#first"))
        assertEquals("it starts with a plain letter or digit", listOf("café"), labels("#Café and #Ünï and #École"))
        assertEquals("only ASCII is folded", listOf("aÉcole"), labels("#aÉCOLE"))
        assertEquals(listOf("123", "a👀"), labels("#123 and #a👀"))
        assertEquals(emptyList<String>(), labels("not#this and # alone and #-dash and #👀"))
        assertEquals(listOf("tag", "x", "pubky.app"), labels("#tag:rest #x,rest #pubky.app"))
    }

    @Test
    fun aHashtagThatIsNoLabelStaysOne() {
        val twenty = "x".repeat(20)
        assertEquals(listOf(twenty, "ok"), labels("#$twenty #${twenty}y #ok"))
    }

    @Test
    fun codeAndAddressesHoldNoHashtags() {
        assertEquals(listOf("real"), labels("`#code` and ``#double`` and #real"))
        assertEquals(emptyList<String>(), labels("https://example.com/#frag"))
        assertEquals("shown as a tag, but not typed as one", emptyList<String>(), labels("https://pubky.app/search?tags=foo"))
        assertEquals(listOf("tag"), labels("$mention #tag"))
        assertEquals(listOf("bold", "it", "gone"), labels("**#bold** and _#it_ and ~~#gone~~"))
        assertEquals(listOf("docs"), labels("see [#docs](https://example.com/x) now"))
    }

    @Test
    fun theHashtagsAreThoseThePostShows() {
        for (content in listOf(
            "Loving #pubky and #bitcoin, but not#this",
            "#start of text\n#second line #dup #dup",
            "`#code` and ``#also code`` but #plain",
            "**#bold** _#it_ [#linked](https://example.com) x #after",
            "https://example.com/#frag #tag pk:$pubky #x",
            "#tag:rest #a,#b #ok.",
            "```\n#fenced\n```\n#outside",
            "#${"y".repeat(30)} #short",
            "a #b\u2028#c #Ünï",
        )) {
            val shown = PostContentParser.parse(content).runs.filter { it.link is PostLink.Tag }.map { it.text.drop(1) }
            assertEquals(content, shown.mapNotNull(objects::tagLabel).distinct(), labels(content))
        }
    }

    @Test
    fun explicitTagsComeFirstAndHashtagsFillTheRest() {
        fun merged(explicit: String, hashtags: String, max: Int = 5) = ComposeRules.mergeTagLabels(
            explicit.split(" ").filter { it.isNotEmpty() },
            hashtags.split(" ").filter { it.isNotEmpty() },
            max,
        ).joinToString(" ")
        assertEquals("a b c d e", merged("a b", "c d e f g"))
        assertEquals("c d", merged("", "c d"))
        assertEquals("a", merged("a", ""))
        assertEquals("explicit ones are never dropped", "a b c d e f", merged("a b c d e f", "x"))
        assertEquals("a", merged("a", "x", max = 0))
        assertEquals("one named twice takes one place", "a b c d e", merged("a b a", "a b c d e f"))
    }

    @Test
    fun anEditOverTheLimitLandsAsFarAsItFitsWhereItWasMade() {
        val limit = 10
        fun assertLands(text: String, caret: Int, before: String, after: String, afterCaret: Int = after.length) =
            assertEquals("“$before” to “$after”", ComposeRules.Edited(text, caret), ComposeRules.fittingEdit(before, after, afterCaret, limit))
        assertLands("0123456789", 10, before = "01234567", after = "0123456789ab")
        assertLands("0123456789", 10, before = "0123456789", after = "0123456789a")
        assertLands("01abc56789", 5, before = "0156789", after = "01abcdef56789", afterCaret = 8)
        assertLands("aaaabaaaaa", 6, before = "aaaaaaaa", after = "aaaababaaaa", afterCaret = 7)
        assertLands("0123456", 7, before = "0123456", after = "0123456👩🏽‍💻")
        assertLands("👍👍👍👍", 8, before = "👍👍👍👍", after = "👍👍👍👍👎🏽")
        // Half of a character is shared with what replaced it, or the first of those joined in it.
        assertLands("01234567😁", 10, before = "01234567😀", after = "01234567😁x")
        assertLands("0123456👩", 9, before = "0123456👩", after = "0123456👩‍👧")
        assertLands("012345👩", 8, before = "012345👩", after = "012345👩🏽‍💻")
        assertLands("012345👧", 8, before = "012345👧", after = "012345👩‍👧")
        // Over the limit already: it only gets shorter, and keeps its end.
        assertLands("0123456789abc", 13, before = "0123456789abc", after = "0123456789abcd")
        assertLands("0123456789abc", 1, before = "0123456789abc", after = "x123456789abc", afterCaret = 1)
        assertLands("0123456789abc", 3, before = "0123456789abc", after = "01xyz3456789abc")
        assertLands("0123456789ab", 12, before = "0123456789abc", after = "0123456789ab")
        assertLands("0123456789👩", 12, before = "0123456789👩‍👧", after = "0123456789👩")
    }

    @Test
    fun whatAnEditDidNotReplaceStaysAlsoWhenWhatWasPutInWouldJoinIt() {
        fun landed(before: String, after: String, caret: Int, replaced: IntRange?) = ComposeRules.fittingEdit(before, after, caret, 10, replaced)
        for (replaced in listOf(7 until 7, null)) {
            assertEquals(ComposeRules.Edited("0123456X👧", 8), landed("0123456👧", "0123456X👩‍👧", 11, replaced))
        }
        assertEquals("nor does a part join what is before it", ComposeRules.Edited("0123456👩", 9), landed("0123456👩", "0123456👩‍👧", 12, 9 until 9))
    }

    @Test
    fun whatTheFieldSaysWasReplacedIsWhereAnEditIsCut() {
        fun landed(before: String, after: String, caret: Int, replaced: IntRange) = ComposeRules.fittingEdit(before, after, caret, 10, replaced)
        assertEquals("a paste over the end", ComposeRules.Edited("012345678c", 10), landed("012345678b", "012345678cb", 11, 9 until 10))
        assertEquals("a paste over everything", ComposeRules.Edited("abcdefghij", 10), landed("0123456789", "abcdefghijkl", 12, 0 until 10))
        assertEquals("which has it at its end", ComposeRules.Edited("xxxxxxxxxx", 10), landed(".", "xxxxxxxxxx.", 11, 0 until 1))
        assertEquals("and around the rest", ComposeRules.Edited("a xxxxxxxx", 10), landed("a b", "a xxxxxxxxx b", 13, 0 until 3))
        assertEquals("a letter in the middle", ComposeRules.Edited("0123456789", 3), landed("0123456789", "012x3456789", 4, 3 until 3))
        assertEquals("over the limit, at the end", ComposeRules.Edited("0123456789ab", 12), landed("0123456789ab", "0123456789abx", 13, 12 until 12))
        assertEquals("a word further up", ComposeRules.Edited("0abc456789", 4), landed("0123456789", "0abcde456789", 6, 1 until 4))
        // Not what the texts show: they are compared.
        for (wrong in listOf(10 until 10, 0 until 2, 4 until 20, 6 until 3)) {
            assertEquals("$wrong", ComposeRules.Edited("abc3456789", 3), landed("0123456789", "abcd3456789", 4, wrong))
        }
    }

    /** Against the longest start that fits, looked for here one by one. */
    @Test
    fun anyEditKeepsWhatItDidNotReplaceAndLandsTheLongestStartThatFits() {
        val random = Random(20_261_223)
        val pieces = listOf("a", "b", "c", "👩", "👧", "👍", "👎", "🏽", "\u200D", "👩‍👧", "👩🏽‍💻", "👍🏽", "e\u0301", "\u0301")
        fun text(count: Int) = buildString { repeat(count) { append(pieces.random(random)) } }
        fun places(text: String) = (0..text.length).filter { it == 0 || it == text.length || !text[it].isLowSurrogate() }
        var cut = 0
        var refused = 0
        repeat(50_000) {
            val before = text(random.nextInt(12))
            val limit = maxOf(1, before.length + random.nextInt(-2, 6))
            val (start, end) = List(2) { places(before).random(random) }.sorted()
            val put = text(random.nextInt(6))
            val leading = before.substring(0, start)
            val trailing = before.substring(end)
            val after = leading + put + trailing
            val ends = Regex("\\X").findAll(after).map { it.range.last + 1 - start }.toSet()
            val landed = when {
                put.isEmpty() || after.length <= limit -> put.length
                else -> (put.length downTo 1).firstOrNull { it in ends && leading.length + it + trailing.length <= limit }
            }
            val expected = if (landed == null) before else leading + put.take(landed) + trailing
            val said = "“$before” $start-$end “$put” in $limit"
            val result = ComposeRules.fittingEdit(before, after, start + put.length, limit, start until end)
            assertEquals(said, expected, result.text)
            if (landed != null) assertEquals(said, start + landed, result.caret) else assertTrue(said, result.caret in end..before.length)
            if (landed == null) refused++ else if (landed < put.length) cut++

            // As the keyboard's edits are reported: what is around the selection stays, and no character is halved.
            val (first, last) = trimmed(before, start, end, put)
            val typed = ComposeRules.fittingEdit(before, after, start + put.length, limit, first until last).text
            assertTrue("$said, typed: “$typed”", typed.startsWith(leading) && typed.endsWith(trailing) && typed.length >= leading.length + trailing.length)
            assertTrue("$said, typed: “$typed”", typed.length <= limit || typed == before || put.isEmpty() || typed.length < before.length)
            assertEquals("$said, typed", typed, String(typed.toByteArray()))
        }
        assertTrue("$cut cut, $refused refused", cut > 1_000 && refused > 1_000)
    }

    /** What Compose reports as replaced when the keyboard puts [put] over [start] to [end] (`imeReplace`): not what they share at both ends. */
    private fun trimmed(before: String, start: Int, end: Int, put: String): Pair<Int, Int> {
        var first = start
        while (first < end && first - start < put.length && before[first] == put[first - start]) first++
        var last = end
        var left = put.length
        while (last > first && left > first - start && before[last - 1] == put[left - 1]) {
            last--
            left--
        }
        return first to last
    }
}
