package app.pubky.collections

import app.pubky.collections.CollectionEnvelope.Item
import app.pubky.compose.FRIEND
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** iOS's `CollectionRulesTests`. */
class CollectionRulesTest {
    private val rules = CollectionRules(CollectionLimits())

    private fun member(id: String) = "pubky://$FRIEND/pub/pubky.app/posts/$id"

    private fun v1(id: String) = "pubky://$FRIEND/pub/social/v1/posts/$id"

    private fun many(count: Int) = List(count) { member("%013d".format(it)) }

    private fun envelope(items: List<String> = emptyList(), name: String = "Reading list", description: String = "", cover: String? = null) =
        CollectionEnvelope(name, description, items.map { Item(it) }, cover, CollectionLayout.GRID)

    private fun refusal(body: () -> Unit): CollectionRefusal? = try {
        body()
        null
    } catch (error: CollectionRuleException) {
        error.reason
    }

    private fun refusalOf(envelope: CollectionEnvelope) = refusal { rules.normalize(envelope) }

    private val CollectionEnvelope.uris get() = items.map { it.uri }

    @Test
    fun whatIsWrittenIsTrimmedAndHasEachPostOnce() {
        val given = envelope(listOf(" ${member("A")} ", member("A"), "https://example.com/post"), name = "  Reading list ", description = " About ", cover = "   ")
        val written = rules.normalize(given)
        assertEquals("Reading list", written.name)
        assertEquals("About", written.description)
        assertEquals(listOf(member("A"), "https://example.com/post"), written.uris)
        assertNull("an empty cover is left out", written.cover)
        assertEquals("https://example.com/c.png", rules.normalize(envelope(cover = " https://example.com/c.png ")).cover)
        assertEquals("what is none of the three is Cards", CollectionLayout.GRID, CollectionLayout.of("weird"))
        assertEquals(CollectionLayout.VISUAL, CollectionLayout.of("visual"))
    }

    @Test
    fun whatTheSpecsWouldRefuseIsRefusedFirst() {
        assertEquals(CollectionRefusal.NAME_REQUIRED, refusalOf(envelope(name = "  ")))
        assertEquals(CollectionRefusal.NAME_TOO_LONG, refusalOf(envelope(name = "n".repeat(101))))
        assertNull(refusalOf(envelope(name = "n".repeat(100))))
        assertEquals(CollectionRefusal.DESCRIPTION_TOO_LONG, refusalOf(envelope(description = "d".repeat(501))))
        assertNull(refusalOf(envelope(description = "d".repeat(500))))
        assertEquals(CollectionRefusal.TOO_MANY_ITEMS, refusalOf(envelope(many(101))))
        assertNull(refusalOf(envelope(many(100))))
        assertEquals(CollectionRefusal.ITEM_REQUIRED, refusalOf(envelope(listOf(member("A"), "  "))))
        assertEquals(CollectionRefusal.ITEM_TOO_LONG, refusalOf(envelope(listOf("https://example.com/" + "p".repeat(1005)))))
        assertEquals(CollectionRefusal.ITEM_INVALID, refusalOf(envelope(listOf("ftp://example.com/post"))))
        assertEquals(CollectionRefusal.ITEM_INVALID, refusalOf(envelope(listOf("not a url"))))
        assertEquals(CollectionRefusal.COVER_TOO_LONG, refusalOf(envelope(cover = "https://example.com/" + "p".repeat(281))))
        assertEquals(CollectionRefusal.COVER_INVALID, refusalOf(envelope(cover = "ftp://example.com/cover.png")))
        assertEquals("the members are checked before the name", CollectionRefusal.ITEM_INVALID, refusalOf(envelope(listOf("not a url"), name = "")))
    }

    @Test
    fun lengthsAreCountedInCodePoints() {
        val family = "👨‍👩‍👧"
        assertNull("20 × 5 = 100", refusalOf(envelope(name = family.repeat(20))))
        assertEquals(CollectionRefusal.NAME_TOO_LONG, refusalOf(envelope(name = family.repeat(21))))
    }

    @Test
    fun theLimitsAreTheCrates() {
        assertEquals(CollectionLimits(name = 7), CollectionLimits.from("""{"collectionNameMaxLength":7,"collectionItemsMaxCount":0}"""))
    }

    @Test
    fun aCollectionIsReadStrictlyBeforeItIsChanged() {
        val read = rules.parse("""{"name":"Reading list","items":["${member("A")}",{"uri":"${v1("B")}","note":"why"}],"layout":"list"}""")
        assertEquals(CollectionEnvelope("Reading list", "", listOf(Item(member("A")), Item(v1("B"), "why")), null, CollectionLayout.LIST), read)
        assertNotNull("a null cover is none", rules.parse("""{"name":"A","cover_image":null}"""))
        val broken = listOf(
            """{"name":7}""", """{"items":[]}""", """{"name":"A","description":3}""", """{"name":"A","description":null}""", """{"name":"A","items":"x"}""",
            """{"name":"A","items":["${member("A")}",5]}""", """{"name":"A","cover_image":5}""", """{"name":"A","items":["ftp://x/y"]}""", """{"name":"  "}""",
            "[DELETED]", "[1,2]",
        )
        for (content in broken) assertNull(content, rules.parse(content))
    }

    @Test
    fun aPostIsPutInFirstAndOnce() {
        val one = rules.adding(member("A"), envelope())
        val two = rules.adding(" ${member("B")} ", one)
        assertEquals(listOf(member("B"), member("A")), two.uris)
        assertSame(two, rules.adding(member("A"), two))
        assertSame("in there under its other address", two, rules.adding(v1("A"), two))
        assertEquals(CollectionRefusal.TOO_MANY_ITEMS, refusal { rules.adding(member("A"), envelope(many(100))) })
        assertEquals(CollectionRefusal.ITEM_INVALID, refusal { rules.adding("not a url", one) })
    }

    @Test
    fun onlyThatPostIsTakenOutUnderAnyOfItsAddresses() {
        val all = envelope(listOf(member("A"), member("B"), member("C")))
        assertEquals(listOf(member("A"), member("C")), rules.removing(member("B"), all).uris)
        assertSame(all, rules.removing(member("D"), all))
        val spellings = listOf(v1("A"), "${v1("A")}/E1.json", "PUBKY://$FRIEND/pub/pubky.app/posts/A?ref=web")
        for (spelling in spellings) assertEquals(spelling, listOf(member("B")), rules.removing(member("A"), envelope(listOf(spelling, member("B")))).uris)
        assertEquals("no post is compared as it is", listOf(v1("A")), rules.removing("https://example.com/post", envelope(listOf(v1("A"), "https://example.com/post"))).uris)
    }
}
