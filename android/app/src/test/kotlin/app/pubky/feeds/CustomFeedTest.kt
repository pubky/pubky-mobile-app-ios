package app.pubky.feeds

import app.pubky.R
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** iOS's `CustomFeedTests` and `FeedTabSelectionTests`. */
class CustomFeedTest {
    private fun parse(json: String, name: String = "FEED1.json") = CustomFeed.parse("${feedsOf()}$name", json)

    @Test
    fun aFilesFeedIsItsNameItsIconAndAFilter() {
        val feed = checkNotNull(
            parse("""{"name":"Mining","icon":"pickaxe","created_at":1789000000000,"feed":{"tags":["mining","bitcoin"],"reach":"wot","sort":"popularity","layout":"columns","content":"image"}}"""),
        )
        assertEquals("FEED1", feed.id)
        assertEquals("Mining", feed.name)
        assertEquals("pickaxe", feed.icon)
        assertEquals(FeedFilter(FeedReach.NETWORK, FeedSort.POPULARITY, FeedKind.IMAGES, listOf("mining", "bitcoin")), feed.filter)
        assertEquals(1_789_000_000_000, feed.createdAt)
    }

    @Test
    fun whatIsNotKnownFallsBackToTheDefaultsAndWhatIsNoFeedIsNone() {
        val odd = checkNotNull(parse("""{"name":"Odd","feed":{"reach":"galaxy","sort":"weird","content":"hologram"}}"""))
        assertEquals(FeedFilter(FeedReach.ALL, FeedSort.RECENT, FeedKind.ALL), odd.filter)
        assertNull(odd.icon)
        for (json in listOf("""{"feed":{}}""", """{"name":1,"feed":{}}""", """{"name":"No filters"}""", """{"name":"x","feed":[]}""", "[]", "nope", "")) assertNull(json, parse(json))
    }

    @Test
    fun theFilterReadsEveryValueOfTheSpecsInAnyCase() {
        fun filter(reach: String = "all", sort: String = "recent", content: String? = null) =
            CustomFeedConfig(null, null, reach, "columns", sort, content).filter
        val reaches = mapOf(
            "following" to FeedReach.FOLLOWING, "followers" to FeedReach.FOLLOWING, "friends" to FeedReach.FRIENDS,
            "wot" to FeedReach.NETWORK, "me" to FeedReach.ME, "all" to FeedReach.ALL, "WoT" to FeedReach.NETWORK,
        )
        for ((raw, reach) in reaches) assertEquals(raw, reach, filter(reach = raw).reach)
        assertEquals(FeedSort.POPULARITY, filter(sort = "Popularity").sort)
        val kinds = mapOf(
            "note" to FeedKind.POSTS, "short" to FeedKind.POSTS, "article" to FeedKind.ARTICLES, "long" to FeedKind.ARTICLES,
            "collection" to FeedKind.COLLECTIONS, "image" to FeedKind.IMAGES, "video" to FeedKind.VIDEOS, "link" to FeedKind.LINKS, "file" to FeedKind.FILES,
            "IMAGE" to FeedKind.IMAGES, "Note" to FeedKind.POSTS, "Short" to FeedKind.POSTS, "LONG" to FeedKind.ARTICLES,
        )
        for ((raw, kind) in kinds) assertEquals(raw, kind, filter(content = raw).kind)
    }

    /** An edit writes the config back, so nothing of it may be lost, in the cache either. */
    @Test
    fun theStoredConfigIsKeptAsItIs() {
        val feed = checkNotNull(
            parse("""{"name":"Odd","icon":"pickaxe","created_at":5,"feed":{"tags":["a","b"],"domain_tags":["x"],"reach":"followers","layout":"cards","sort":"popularity","content":"image"}}"""),
        )
        assertEquals(CustomFeedConfig(listOf("a", "b"), listOf("x"), "followers", "cards", "popularity", "image"), feed.config)
        val bare = checkNotNull(parse("""{"name":"Bare","feed":{}}"""))
        assertEquals("what the file lacks stays missing", CustomFeedConfig(null, null, "", "", "", null), bare.config)
        for (one in listOf(feed, bare)) assertEquals(one, Json.decodeFromString(CustomFeed.serializer(), Json.encodeToString(CustomFeed.serializer(), one)))
    }

    @Test
    fun aFeedHasItsOwnIconWhereTheAppHasItAndElseATag() {
        fun icon(name: String?) = feed(MINING).copy(icon = name).iconRes
        assertEquals(R.drawable.ic_activity, icon("activity"))
        assertEquals(R.drawable.ic_trash_2, icon("trash-2"))
        for (none in listOf("pickaxe", "Activity", "", null)) assertEquals(R.drawable.ic_tag, icon(none))
    }

    /** Neither the layout nor the profile tags are in a filter, so two feeds can list the same posts, and one what the drawer does. */
    @Test
    fun theChosenTabGoesByTheIdAlone() {
        val columns = feed(MINING)
        val cards = columns.copy(id = "FEEDB", config = columns.config.copy(layout = "cards"))
        assertEquals(columns.filter, cards.filter)
        val feeds = listOf(columns, cards)
        assertNull("the drawer's", selectedFeed(feeds, null))
        assertEquals(cards, selectedFeed(feeds, "FEEDB"))
        assertEquals(columns, selectedFeed(feeds, MINING))
        assertNull("not listed: the drawer's", selectedFeed(feeds, "FEEDGONE"))
    }

    @Test
    fun nothingOfASavedFeedIsPrinted() {
        val feed = feed(MINING)
        assertEquals(
            listOf("CustomFeed(<redacted>)", "CustomFeedConfig(<redacted>)", "SavedFeedsState(<redacted>)"),
            listOf(feed, feed.config, SavedFeedsState(listOf(feed))).map { it.toString() },
        )
    }
}
