package app.pubky.posttext

import app.pubky.home.shortPubky
import app.pubky.nexus.Fixtures
import app.pubky.posttext.TextStyleMark.BOLD
import app.pubky.posttext.TextStyleMark.CODE
import app.pubky.posttext.TextStyleMark.ITALIC
import app.pubky.posttext.TextStyleMark.STRIKETHROUGH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.FutureTask

private const val PUBKY = Fixtures.AUTHOR_A
private const val OTHER = Fixtures.AUTHOR_B

private fun parse(content: String) = PostContentParser.parse(content)

/** The links of a post: what each shows and where it leads. */
private fun links(content: String): List<Pair<String, PostLink>> =
    parse(content).runs.mapNotNull { run -> run.link?.let { run.text to it } }

private fun external(address: String) = PostLink.External(checkNotNull(WebUrl.parse(address)))

/** iOS's `PostContentParserTests`, and the hashtag cases of `ComposeRulesTests` that say which text is a hashtag. */
class PostContentParserTest {
    @Test
    fun aLabelledLinkIsUnfoldedWhereverItsLabelStarts() {
        for ((content, shown) in listOf(
            "[[a](b)" to "[a (b)",
            "[a] [b](c) [d" to "[a] b (c) [d",
            "[a](b c) [d](e(f g)h)" to "[a](b c) d (e(f g)h)",
            "[a](b(c(d))) [](e)" to "[a](b(c(d)))  (e)",
            "[a]([b](c)" to "[a](b (c)",
        )) {
            assertEquals(content, shown, parse(content).text)
        }
    }

    @Test
    fun aBareAddressIsShownAsItsHost() {
        assertEquals(
            listOf("github.com" to external("https://www.github.com/pubky/pubky-app-ios")),
            links("Read https://www.github.com/pubky/pubky-app-ios now"),
        )
    }

    @Test
    fun hashtagsLeadToTagFeedsAndStopAtAComma() {
        assertEquals(
            listOf("#pubky" to PostLink.Tag("pubky"), "#bitcoin" to PostLink.Tag("bitcoin")),
            links("Loving #pubky and #bitcoin, but not#this"),
        )
    }

    @Test
    fun whatIsAHashtagFollowsIos() {
        fun tags(content: String) = links(content).mapNotNull { (_, link) -> (link as? PostLink.Tag)?.label }
        assertEquals(listOf("first", "second", "first"), tags("#first\n#second\n#first"))
        assertEquals("the first character is ASCII", listOf("Café"), tags("#Café and #Ünï and #École"))
        assertEquals(listOf("123", "a👀"), tags("#123 and #a👀"))
        assertEquals(emptyList<String>(), tags("not#this and # alone and #-dash and #👀"))
        assertEquals(listOf("tag", "pubky.app"), tags("#tag:rest #pubky.app"))
        assertEquals("code is literal", listOf("real"), tags("`#code` ``#double`` and #real"))
        assertEquals("an address keeps its fragment", emptyList<String>(), tags("https://example.com/#frag"))
        assertEquals(listOf("bold", "it", "gone"), tags("**#bold** and _#it_ and ~~#gone~~"))
        assertEquals(listOf("docs"), tags("see [#docs](https://example.com/x) now"))
    }

    @Test
    fun mentionsLeadToProfiles() {
        val shown = "@" + shortPubky(PUBKY)
        assertEquals(
            listOf(shown to PostLink.Profile(PUBKY), shown to PostLink.Profile(PUBKY)),
            links("cc pk:$PUBKY and pubky$PUBKY"),
        )
        assertEquals("a bare key is not a mention", emptyList<Any>(), links("follow $PUBKY"))
    }

    @Test
    fun aMarkdownLinkIsNotHonouredAndItsAddressStaysInSight() {
        val content = "See [my site](https://example.com/path) today"
        assertEquals(listOf("example.com" to external("https://example.com/path")), links(content))
        assertEquals("See my site (example.com) today", parse(content).text)
    }

    /** iOS's own rewriting misses these forms, and its markdown parser then honours them; here none hides an address. */
    @Test
    fun aMarkdownLinkInAnyOtherFormCannotHideItsAddressEither() {
        val target = external("https://evil.example/login")
        for (content in listOf("[bank.example](https://evil.example/login \"title\")", "[bank.example](<https://evil.example/login>)")) {
            assertEquals(content, listOf("evil.example" to target), links(content))
        }
    }

    @Test
    fun inlineMarkdownSurvivesAroundLinks() {
        assertEquals(
            listOf(
                RichRun("This is "),
                RichRun("bold", setOf(BOLD)),
                RichRun(" and "),
                RichRun("italic", setOf(ITALIC)),
                RichRun(" "),
                RichRun("#tag", link = PostLink.Tag("tag")),
            ),
            parse("This is **bold** and _italic_ #tag").runs,
        )
    }

    @Test
    fun anAddressEndsBeforeTheSentencesPunctuation() {
        fun addresses(content: String) = links(content).map { (_, link) -> (link as PostLink.External).url.address }
        assertEquals(listOf("https://example.com/a"), addresses("Look (https://example.com/a), then."))
        assertEquals(listOf("https://example.com/a_(b)"), addresses("https://example.com/a_(b)."))
        assertEquals(listOf("https://example.com/~me/~x_y_z"), addresses("**https://example.com/~me/~x_y_z**"))
        assertEquals(listOf("http://www.example.com/x"), addresses("mail me mailto:a@b.co or visit www.example.com/x"))
        assertEquals("a line break ends it", listOf("https://example.com", "https://example.org"), addresses("https://example.com\nhttps://example.org"))
    }

    /** Different from iOS, whose data detector links these; recorded in docs/feature-parity.md. */
    @Test
    fun aDomainTypedAloneIsText() {
        assertEquals(emptyList<Any>(), links("example.com and README.md, v2.0, e.g."))
    }

    @Test
    fun anotherPubkyAppsAddressIsShortenedAndNoLink() {
        val text = parse("deck pubky://$PUBKY/pub/loopky/decks/1 here")
        assertEquals("deck pubky://${shortPubky(PUBKY)}/pub/loopky/decks/1 here", text.text)
        assertTrue(text.runs.none { it.link != null })
    }
}

/** The markdown a short post can hold: CommonMark's inline rules and GitHub's strikethrough. */
class InlineMarkdownTest {
    private fun runs(content: String) = parse(content).runs.map { it.text to it.marks }

    @Test
    fun aCommentHoldsNoMarkdownAndAnUnclosedOneIsText() {
        val text = parse("<!-- *a* --> *b* <!-- *c* -- >")
        assertEquals("<!-- *a* --> b <!-- c -- >", text.text)
        assertEquals(listOf("b", "c"), text.runs.filter { ITALIC in it.marks }.map { it.text })
    }

    @Test
    fun aTagIsShownAsWrittenAndWhatOnlyLooksLikeOneIsMarkdown() {
        for (tag in listOf("<a>", "<a/>", "<a b>", "<a b = '*c*' d=\"*e*\"\n_f:g.h=*i*/ />", "</a >")) {
            assertEquals(RichText.plain(tag), parse(tag))
        }
        for (notTag in listOf("<a *b*>", "<a b='*c*>", "<a b='c'd=*e*>", "<a b= *c*", "</a *b*>")) {
            assertEquals(notTag, notTag.replace("*", ""), parse(notTag).text)
        }
    }

    @Test
    fun marksNestAndCombine() {
        assertEquals(listOf("both" to setOf(BOLD, ITALIC)), runs("***both***"))
        assertEquals(
            listOf("a " to setOf(BOLD), "b" to setOf(BOLD, ITALIC), " c" to setOf(BOLD)),
            runs("**a *b* c**"),
        )
        assertEquals(listOf("one" to setOf(STRIKETHROUGH), " " to emptySet(), "two" to setOf(STRIKETHROUGH)), runs("~one~ ~~two~~"))
    }

    @Test
    fun charactersThatMarkNothingStayAsTyped() {
        for (text in listOf("2 * 3 * 4", "snake_case_name", "**open", "a ~~~b~~~", "~a~~", "`open", "a < b & c", "[x] (y)", "<3")) {
            assertEquals(text, listOf(text to emptySet<TextStyleMark>()), runs(text))
        }
    }

    @Test
    fun codeIsLiteral() {
        assertEquals(listOf("**x** &amp; \\" to setOf(CODE)), runs("`**x** &amp; \\`"))
        assertEquals(listOf("a`b" to setOf(CODE)), runs("``a`b``"))
    }

    @Test
    fun escapesAndCharacterReferencesAreRead() {
        assertEquals("*plain* & < é \\d", parse("\\*plain\\* &amp; &lt; &#xE9; \\d").text)
    }

    @Test
    fun blocksLineBreaksAndHtmlStayAsTyped() {
        val content = "# Title\n\n- one\n- two  \n> quote\n<b title=\"*x*\">hi</b>"
        assertEquals(content, parse(content).text)
    }

    /** The longest content a post can have, in the shapes that cost a parser most. */
    @Test
    fun hostileContentAtTheLimitIsParsedAndKept() {
        val empty = mutableListOf<String>()
        val overflowed = mutableListOf<String>()
        // A quarter of the JVM's usual stack: whether a pattern that recurses overflows the usual one depends on how
        // warm the JVM is.
        val work = FutureTask {
            for ((name, content) in HOSTILE) {
                try {
                    if (parse(content).runs.isEmpty()) empty += name
                } catch (_: StackOverflowError) {
                    overflowed += name
                }
            }
        }
        Thread(null, work, "small stack", 256 * 1024).start()
        // Rethrows anything else the thread threw, which joining it would lose.
        work.get()
        assertEquals("overflowed", emptyList<String>(), overflowed)
        assertEquals("lost", emptyList<String>(), empty)
        assertEquals("nothing is lost where nothing is marked", HOSTILE.getValue("brackets"), parse(HOSTILE.getValue("brackets")).text)
    }

    @Test
    fun contentLongerThanAPostCanBeIsShownAsItIs() {
        val limit = PostContentParser.MAX_CONTENT_CODE_POINTS
        val start = "**b** "
        // Counted in code points, as the crate does: an emoji is one.
        val longest = start + "\uD83D\uDE00".repeat(limit - start.length)
        assertEquals(RichRun("b", setOf(BOLD)), parse(longest).runs.first())
        assertEquals(RichText.plain(longest + "x"), parse(longest + "x"))
        assertEquals(RichText.plain("a.".repeat(100_000)), parse("a.".repeat(100_000)))
    }
}

/** Each at the length limit: many labels, brackets to drop, unclosed and nested marks, tags and links. */
private val HOSTILE: Map<String, String> = mapOf(
    "host labels" to "https://" + "a.".repeat(990) + "example",
    "a host of one label" to "https://" + "a".repeat(1_990),
    "closing brackets" to "https://a.b/" + ")".repeat(1_988),
    "mixed closing brackets" to "https://a.b/" + ")]}".repeat(662),
    "brackets" to "[".repeat(2_000),
    "link labels" to "[a](".repeat(500),
    "parentheses in a link" to "[a](" + "()".repeat(998),
    "a link of many parentheses" to "[a](" + "(b)".repeat(665) + ")",
    "nested emphasis" to "*a ".repeat(333) + "b" + " a*".repeat(333),
    "nested bold" to "**a".repeat(333) + "b" + "a**".repeat(333),
    "alternating emphasis" to "*a_b".repeat(500),
    "openers that never close" to "*a ".repeat(666),
    "closers that never open" to "a_ ".repeat(666),
    "strikethrough of two lengths" to "~a ~~b ".repeat(285),
    "code of growing length" to (1..60).joinToString(" ") { "`".repeat(it) },
    "an unclosed tag" to "<a" + " b".repeat(999),
    // 1,999 code points: overflowed the JVM's stack when the pattern repeated a group for each attribute.
    "a tag of many attributes" to "<a" + " b=c".repeat(499) + ">",
    "tags" to "<a b='c'>".repeat(222),
    "a mail address of many labels" to "<a@b" + ".c".repeat(997) + ">",
    "an unclosed comment" to "<!--".repeat(500),
    "autolinks" to "<a:".repeat(666),
    "references" to "&#1;".repeat(500),
    "short links" to "www.a.b ".repeat(250),
    "hashtags" to "#a ".repeat(666),
    "lone surrogates" to "\uD800".repeat(2_000),
)

/** iOS's `LinkSafetyTests` for short posts: only web and Pubky addresses are links. */
class LinkSafetyTest {
    private val dangerous = listOf(
        "pubkyauth:///?caps=/pub/pubky.app/:rw&relay=https://evil.example/inbox&secret=abc",
        "bitkit://pubky-auth/signin?caps=/pub/pubky.app/:rw&relay=https://evil.example/inbox&secret=abc",
        "pubkyring://sign?x=1",
        "tel:+15551234567",
        "sms:+15551234567",
        "facetime:someone@example.com",
        "mailto:someone@example.com",
        "javascript:alert(1)",
        "whatsapp://send?text=hi",
        "ftp://files.example.com/a.zip",
        "pubkyapp://profile/$PUBKY",
        // Android's own way to name any app's screen.
        "intent://scan/#Intent;scheme=zxing;end",
        "content://com.example/x",
        "file:///sdcard/x",
    )

    @Test
    fun anAutolinkOfAnotherSchemeIsPlainText() {
        for (destination in dangerous) {
            assertEquals(listOf(RichRun("Tap $destination now")), parse("Tap <$destination> now").runs)
        }
    }

    /** As on iOS, a destination that embeds a web address (`relay=https://…`) links that address. */
    @Test
    fun aBareDestinationOfAnotherSchemeIsPlainText() {
        for (destination in dangerous.filter { "https://" !in it }) {
            assertEquals(listOf(RichRun("Tap $destination now")), parse("Tap $destination now").runs)
        }
    }

    @Test
    fun aMarkdownLinkOfAnotherSchemeShowsItsDestinationAsText() {
        assertEquals(
            listOf(RichRun("Verify (pubkyauth://x?secret=abc) then call (tel:+1555)")),
            parse("[Verify](pubkyauth://x?secret=abc) then [call](tel:+1555)").runs,
        )
    }

    @Test
    fun aMailAutolinkIsPlainText() {
        assertEquals(listOf(RichRun("Write to someone@example.com today")), parse("Write to <someone@example.com> today").runs)
    }

    @Test
    fun webLinksStayLinks() {
        assertEquals(
            listOf("https://example.com/a", "http://example.org/b", "http://www.example.net").map(::external),
            links("See <https://example.com/a> and http://example.org/b and www.example.net").map { it.second },
        )
    }

    @Test
    fun onlyAWebAddressWithAHostIsAWebUrl() {
        for (destination in dangerous + listOf("https:///no-host", "https://", "http://?x", "https://exa mple.com", " https://example.com", "https:example.com")) {
            assertEquals(destination, null, WebUrl.parse(destination))
        }
        assertEquals("http://Example.com", WebUrl.parse("HTTP://Example.com")?.address)
    }

    /** What the card shows is where the browser goes. */
    @Test
    fun theLabelIsTheRealHost() {
        fun label(address: String) = WebUrl.parse(address)?.label
        assertEquals("evil.example", label("https://bank.example@evil.example/x"))
        assertEquals("evil.example", label("https://bank.example:443@evil.example:8443"))
        assertEquals("a backslash is a slash to a browser", null, label("https://evil.example\\@bank.example"))
        assertEquals("no direction overrides", null, label("https://evil.example/\u202Emoc.knab"))
        assertEquals("letters of another alphabet are spelled out", "xn--mnchen-3ya.example", label("https://münchen.example/x"))
    }

    @Test
    fun aHostABrowserWouldRewriteOrRefuseIsNoLink() {
        val hosts = listOf(
            "127.1", "0177.0.0.1", "0x7f000001", "0X7F.1", "2130706433", "127.0.0.1.", "127.0.0.256", "1.2.3.4.5", "example.0x", "example.1",
            "１２７.１", "[::1]", "[:::]", "example..com", ".example.com", "exam%70le.com",
            "example.com:65536", "example.com:99999999999999999999", "a".repeat(254), "a.".repeat(2_000) + "example",
        )
        for (host in hosts) assertEquals(host, null, WebUrl.parse("https://$host/x"))
        assertEquals("shown as typed", listOf(RichRun("go to http://127.1/x now")), parse("go to http://127.1/x now").runs)
        for (host in listOf("127.0.0.1", "example.com", "example.com.", "1.example", "3com.example", "a_b.example-c.com")) {
            assertEquals(host, WebUrl.parse("https://$host:065535/x")?.host)
        }
    }

    /** `ſ` (U+017F) is an `s` to a regex that ignores case; `PostTextOnDeviceTest` runs this on Android's engine. */
    @Test
    fun aSchemeThatOnlyLooksLikeHttpsIsNoLink() {
        assertEquals(null, WebUrl.parse("http\u017F://example.com"))
        assertEquals(emptyList<Any>(), links("http\u017F://example.com <http\u017F://example.com>"))
    }
}

/** iOS's `InAppLinkResolverTests`. */
class InAppLinkResolverTest {
    private val resolver = InAppLinkResolver.PRODUCTION
    private val post = PostLink.Post(PUBKY, "0035Q4D3H1SF0")

    @Test
    fun theWebAppsPagesAreScreens() {
        assertEquals(PostLink.Profile(PUBKY), resolver.target("https://pubky.app/profile/$PUBKY"))
        assertEquals(PostLink.Profile(PUBKY), resolver.target("https://www.pubky.app/profile/$PUBKY/posts"))
        assertEquals(post, resolver.target("https://pubky.app/post/$PUBKY/0035Q4D3H1SF0"))
        assertEquals(post, resolver.target("https://pubky.app/collections/$PUBKY/0035Q4D3H1SF0"))
        assertEquals(PostLink.Tag("bitcoin"), resolver.target("https://pubky.app/search?tags=bitcoin,pubky"))
        assertEquals(PostLink.Tag("café+x"), resolver.target("https://pubky.app/search?q=1&tags=caf%C3%A9+x"))
    }

    @Test
    fun otherOrMalformedPagesStayExternal() {
        for (address in listOf(
            "https://example.com/post/$PUBKY/1",
            "https://pubky.app/post/not-a-pubky/1",
            "https://pubky.app/post/$PUBKY",
            "https://pubky.app/hot",
            "https://pubky.app/search?q=hello",
        )) {
            assertEquals(external(address), resolver.target(address))
        }
    }

    @Test
    fun pubkyAddressesOfEitherLayoutAreScreens() {
        assertEquals(PostLink.Profile(PUBKY), resolver.target("pubky://$PUBKY"))
        for (root in listOf("pub/pubky.app", "pub/social/v1")) {
            assertEquals(PostLink.Profile(PUBKY), resolver.target("pubky://$PUBKY/$root/profile.json"))
            assertEquals(post, resolver.target("pubky://$PUBKY/$root/posts/0035Q4D3H1SF0"))
        }
        assertEquals("a version opens its post", post, resolver.target("pubky://$PUBKY/pub/social/v1/posts/0035Q4D3H1SF0/0035Q4D3H1SG2.json"))
        for (path in listOf(
            "pub/pubky.app/tags/abc",
            "pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.png",
            "priv/social/v1/posts/0035Q4D3H1SF0",
            "pub/social/v2/posts/0035Q4D3H1SF0",
        )) {
            assertEquals(path, null, resolver.target("pubky://$PUBKY/$path"))
        }
    }

    @Test
    fun postTextShowsTheDestinationOfAppLinks() {
        assertEquals(
            listOf(
                "post by @" + shortPubky(OTHER) to PostLink.Post(OTHER, "0035Q4D3H1SF0"),
                "post by @" + shortPubky(PUBKY) to PostLink.Post(PUBKY, "P1"),
                "@" + shortPubky(PUBKY) to PostLink.Profile(PUBKY),
                "example.com" to external("https://example.com"),
            ),
            links(
                "See https://pubky.app/post/$OTHER/0035Q4D3H1SF0 and pubky://$PUBKY/pub/pubky.app/posts/P1 and " +
                    "<https://pubky.app/profile/$PUBKY> plus https://example.com",
            ),
        )
    }
}

/** iOS's `MentionMarkerTests`. */
class MentionMarkerTest {
    @Test
    fun aProfileAddressLooksLikeAMentionButIsNotOne() {
        val text = parse("see https://pubky.app/profile/$PUBKY and [my friend](https://pubky.app/profile/$PUBKY)")
        assertEquals("see @${shortPubky(PUBKY)} and my friend (@${shortPubky(PUBKY)})", text.text)
        assertEquals(emptyList<String>(), text.mentionedPubkys)
        assertEquals("and is never renamed", text, text.withMentionNames(mapOf(PUBKY to "Alice")))
    }

    @Test
    fun mentionedPubkysAreInOrderWithoutRepeats() {
        assertEquals(listOf(OTHER, PUBKY), parse("pubky$OTHER pubky$PUBKY pk:$OTHER").mentionedPubkys)
    }

    @Test
    fun knownNamesReplaceTheShortPubkyAndKeepTheLink() {
        val named = parse("hi pubky$PUBKY, pubky$OTHER and pubky$PUBKY **again**").withMentionNames(mapOf(PUBKY to "Alice"))
        assertEquals("hi @Alice, @${shortPubky(OTHER)} and @Alice again", named.text)
        assertEquals(listOf(PUBKY, OTHER, PUBKY), named.runs.mapNotNull { (it.link as? PostLink.Profile)?.pubky })
        assertEquals("the marker stays, so a later name can still apply", listOf(PUBKY, OTHER), named.mentionedPubkys)
        assertEquals(RichRun("again", setOf(BOLD)), named.runs.last())
    }

    @Test
    fun namesAreShownAsTheyAre() {
        val named = parse("pubky$PUBKY").withMentionNames(mapOf(PUBKY to "**Al** #ice 🌴"))
        assertEquals(listOf("@**Al** #ice 🌴"), named.runs.map { it.text })
    }
}

/** iOS's `PostRenderCacheTests`, for text. */
class PostTextCacheTest {
    /** iOS `theCachedTextIsUnchangedButForTheMarker`. */
    @Test
    fun aCachedMentionAndProfileAddressShowTheSameWayAndOnlyTheMentionIsMarked() {
        val text = PostTextCache().text("hey pubky$PUBKY https://pubky.app/profile/$OTHER")
        assertEquals("hey @${shortPubky(PUBKY)} @${shortPubky(OTHER)}", text.text)
        assertEquals(listOf(PUBKY), text.mentionedPubkys)
    }

    @Test
    fun textIsParsedOncePerContentAndResolver() {
        val content = "See https://example.test/profile/$PUBKY, **bold**"
        val cache = PostTextCache()
        repeat(10) { assertEquals(PostContentParser.parse(content), cache.text(content)) }
        assertEquals(CacheStats(hits = 9, misses = 1), cache.stats)

        val custom = InAppLinkResolver(setOf("example.test"))
        assertEquals(PostContentParser.parse(content, custom), cache.text(content, custom))
        assertEquals(PostLink.Profile(PUBKY), cache.text(content, custom).runs[1].link)
        assertEquals("another resolver, another result", external("https://example.test/profile/$PUBKY"), cache.text(content).runs[1].link)
        assertEquals(CacheStats(hits = 11, misses = 2), cache.stats)
    }

    @Test
    fun theCacheStaysWithinItsBudgetAndDropsTheLeastRecentlyUsed() {
        val cache = BoundedCache<Int, String>(costLimit = 100)
        for (key in 0 until 50) cache.value(key, cost = 10) { "v$key" }
        assertTrue(cache.totalCost <= 100 && cache.count <= 10)
        // Reading a key keeps it while older ones go.
        cache.value(45, cost = 10) { "again" }
        for (key in 100 until 106) cache.value(key, cost = 10) { "v$key" }
        assertEquals("v45", cache.value(45, cost = 10) { "recomputed" })
        assertTrue(cache.totalCost <= 100)
    }

    @Test
    fun somethingBiggerThanTheBudgetIsNotKept() {
        val cache = BoundedCache<String, String>(costLimit = 10)
        cache.value("small", cost = 5) { "s" }
        cache.value("huge", cost = 50) { "h" }
        assertEquals("it did not push the small entry out", 1, cache.count)
        assertEquals("and is computed again", "h2", cache.value("huge", cost = 50) { "h2" })
    }
}
