package app.pubky.compose

import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusTag
import app.pubky.session.SessionLogin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `LocalPostsModelTests`, without its files. */
@OptIn(ExperimentalCoroutinesApi::class)
class PublishedPostsTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val feed = FeedFilter()
    private val parent = "$FRIEND:P"

    private fun onRig(body: suspend TestScope.(OwnPostsRig) -> Unit) = runTest {
        body(OwnPostsRig(disk.root, UnconfinedTestDispatcher(testScheduler)))
    }

    private suspend fun OwnPostsRig.publish(vararg ids: String) = ids.forEach { published.record(prepared(it), emptyList(), null) }

    private suspend fun OwnPostsRig.reply(id: String, count: Long?) = published.record(prepared(id, parent = parent), emptyList(), null, parentReplyCount = count)

    private fun OwnPostsRig.onTop(filter: FeedFilter = feed) = published.onTop(filter, emptyList()).ids()

    @Test
    fun itIsThePostNexusWillReport() = onRig { rig ->
        rig.published.record(rig.prepared("1", "Hello #a", parent = parent, kind = PostKind.LINK, tags = listOf("a", "b")), listOf("a"), null)
        val post = checkNotNull(rig.published.post("$VIEWER:1"))
        assertEquals("Hello #a", post.details.content)
        assertEquals("link", post.details.kind)
        assertEquals(rig.time, post.details.indexedAt)
        assertEquals(uri("$VIEWER:1"), post.details.uri)
        assertEquals(uri(parent), post.post.relationships.replied)
        assertEquals("only what was written", listOf(NexusTag("a", listOf(VIEWER), 1, relationship = true)), post.post.tags)
        assertEquals(1L to 0L, post.post.counts.tags to post.post.counts.replies)
    }

    @Test
    fun aPlainRepostsTagsAreTheOriginalsAndAQuotesItsOwn() = onRig { rig ->
        val original = nexusPost("P", FRIEND)
        rig.published.record(rig.prepared("1", "", reposted = parent, tags = listOf("a")), listOf("a"), null, original = original.embedded())
        rig.published.record(rig.prepared("2", "Look", reposted = parent, tags = listOf("a")), listOf("a"), null, original = original.embedded())
        val (quote, repost) = rig.published.onTop(feed, emptyList())
        assertEquals(emptyList<NexusTag>(), repost.post.tags)
        assertEquals(1, quote.post.tags.size)
        assertEquals(listOf(original.embedded(), original.embedded()), listOf(quote.original, repost.original))
    }

    @Test
    fun recordingTheSamePostAgainReplacesIt() = onRig { rig ->
        rig.publish("1", "2", "1")
        assertEquals(listOf("1", "2"), rig.onTop())
        assertEquals(12L, rig.published.ownPostCount(10))
    }

    @Test
    fun postsComeNewestFirstWithoutWhatIsLoaded() = onRig { rig ->
        rig.publish("1", "2", "3")
        assertEquals(listOf("3", "2", "1"), rig.onTop())
        assertEquals(listOf("3", "1"), rig.published.onTop(feed, listOf(nexusPost("2"))).ids())
    }

    @Test
    fun onlyRecentListsWithoutATagThatCanHoldAPostGetIt() = onRig { rig ->
        rig.publish("1")
        rig.reply("2", 0)
        for (reach in FeedReach.entries) assertEquals("$reach", listOf("1"), rig.onTop(FeedFilter(reach)))
        assertEquals(listOf("1"), rig.onTop(FeedFilter(author = VIEWER)))
        assertEquals("replies are on their own tab only", listOf("2"), rig.onTop(FeedFilter(author = VIEWER, authorReplies = true)))
        val without = listOf(
            FeedFilter(sort = FeedSort.POPULARITY),
            FeedFilter(tags = listOf("a")),
            FeedFilter(author = FRIEND),
            FeedFilter(author = FRIEND, authorReplies = true),
            FeedFilter(authorReplies = true),
        )
        for (filter in without) assertEquals("$filter", emptyList<String>(), rig.onTop(filter))
    }

    @Test
    fun aContentFilterTakesThePostsOfItsKind() = onRig { rig ->
        rig.publish("1")
        rig.published.record(rig.prepared("2", kind = PostKind.LINK), emptyList(), null)
        assertEquals(listOf("2", "1"), rig.onTop(FeedFilter(kind = FeedKind.ALL)))
        assertEquals(listOf("1"), rig.onTop(FeedFilter(kind = FeedKind.POSTS)))
        assertEquals(listOf("2"), rig.onTop(FeedFilter(kind = FeedKind.LINKS)))
        assertEquals(emptyList<String>(), rig.onTop(FeedFilter(kind = FeedKind.IMAGES)))
    }

    @Test
    fun anArticleIsAmongTheArticles() = onRig { rig ->
        rig.publish("1")
        rig.published.record(rig.prepared("2", """{"title":"T","body":"B"}""", kind = PostKind.ARTICLE), emptyList(), null)
        assertEquals(listOf("2", "1"), rig.onTop(FeedFilter(kind = FeedKind.ALL)))
        assertEquals(listOf("2"), rig.onTop(FeedFilter(kind = FeedKind.ARTICLES)))
        assertEquals(listOf("1"), rig.onTop(FeedFilter(kind = FeedKind.POSTS)))
    }

    @Test
    fun repliesComeOldestFirstWithoutWhatIsLoaded() = onRig { rig ->
        for (id in listOf("1", "2", "3")) rig.reply(id, 0)
        assertEquals(listOf("1", "3"), rig.published.replies(parent, listOf(nexusPost("2"))).ids())
        assertEquals(emptyList<String>(), rig.published.replies("$FRIEND:other", emptyList()).ids())
    }

    @Test
    fun aListThatHasThePostEndsItsCopyAndNoOther() = onRig { rig ->
        rig.publish("1", "2")
        rig.published.reconcile(listOf(nexusPost("2"), nexusPost("1", FRIEND)))
        assertEquals(listOf("1"), rig.onTop())
        assertNull(rig.published.post("$VIEWER:2"))
    }

    @Test
    fun itEndsAfterFifteenMinutes() = onRig { rig ->
        rig.publish("1")
        rig.reply("2", 4)
        val answered = nexusPost("P", FRIEND, replies = 4)
        rig.time += 15 * MINUTE - 1
        rig.publish("3")
        assertEquals(listOf("3", "1"), rig.onTop())
        assertEquals(5, rig.published.replyCount(answered))
        rig.time += 1
        assertEquals("with nothing asked of it in between", listOf("3"), rig.onTop())
        assertEquals(emptyList<String>(), rig.published.replies(parent, emptyList()).ids())
        assertEquals(4, rig.published.replyCount(answered))
        assertNull(rig.published.post("$VIEWER:1"))
    }

    // Counts

    @Test
    fun aReplyIsCountedOnceBeforeAndAfterNexusCountsIt() = onRig { rig ->
        fun count(reported: Long) = rig.published.replyCount(nexusPost("P", FRIEND, replies = reported))
        assertEquals(3, count(3))
        rig.reply("1", 3)
        assertEquals("not counted by Nexus", 4, count(3))
        assertEquals("counted, and in no list yet", 4, count(4))
        rig.reply("2", 4)
        for (reported in 3L..5L) assertEquals("$reported reported", 5, count(reported))
        assertEquals("others answered too", 9, count(9))
        assertEquals("another post's count", 3, rig.published.replyCount(nexusPost("Q", FRIEND, replies = 3)))
        rig.published.reconcile(listOf(nexusPost("1"), nexusPost("2")))
        assertEquals(5, count(5))
    }

    @Test
    fun withoutACountFromBeforeAReplyIsAddedToTheReportedOne() = onRig { rig ->
        rig.reply("1", null)
        assertEquals(4, rig.published.replyCount(nexusPost("P", FRIEND, replies = 3)))
    }

    @Test
    fun aRepostIsCountedOnceAndNoLongerOnceDeleted() = onRig { rig ->
        fun count(reported: Long) = rig.published.repostCount(nexusPost("P", FRIEND, reposts = reported))
        rig.published.record(rig.prepared("1", "", reposted = parent), emptyList(), null, original = nexusPost("P", FRIEND, reposts = 2).embedded())
        assertEquals(listOf(3L, 3L, 5L), listOf(count(2), count(3), count(5)))
        rig.published.setDeleted("$VIEWER:1", true)
        assertEquals(2, count(2))
    }

    @Test
    fun theProfilesCountsTakeEachPostOnce() = onRig { rig ->
        rig.cacheProfile(posts = 10, replies = 20)
        rig.publish("1")
        rig.cacheProfile(posts = 11, replies = 20)
        rig.publish("2")
        rig.reply("3", 0)
        for (reported in 10L..12L) assertEquals("$reported reported", 12, rig.published.ownPostCount(reported))
        assertEquals("the profile was not cached again", listOf(21L, 21L, 25L), listOf(20L, 21L, 25L).map(rig.published::ownReplyCount))
        rig.publish("4")
        rig.published.reconcile(listOf(nexusPost("1"), nexusPost("2")))
        for (reported in 12L..13L) assertEquals("$reported reported", 13, rig.published.ownPostCount(reported))
    }

    // Caches

    @Test
    fun aPostDropsTheRecentFeedsThatWouldHoldItAndTheProfile() = onRig { rig ->
        val dropped = FeedReach.entries.flatMap { reach ->
            listOf(FeedFilter(reach), FeedFilter(reach, kind = FeedKind.POSTS), FeedFilter(reach, tags = listOf("a")))
        } + FeedFilter(author = VIEWER) + FeedFilter(kind = FeedKind.POSTS, author = VIEWER)
        val kept = listOf(FeedFilter(sort = FeedSort.POPULARITY), FeedFilter(kind = FeedKind.LINKS), FeedFilter(tags = listOf("b")), FeedFilter(author = FRIEND), FeedFilter(author = VIEWER, authorReplies = true))
            .map { Key.timeline(it, VIEWER) } + Key.post(parent, VIEWER)
        rig.fill(kept + dropped.map { Key.timeline(it, VIEWER) } + Key.userView(VIEWER, VIEWER))
        rig.published.record(rig.prepared("1", tags = listOf("a")), emptyList(), null)
        assertEquals(kept.toSet(), rig.left(kept + dropped.map { Key.timeline(it, VIEWER) } + Key.userView(VIEWER, VIEWER)))
    }

    @Test
    fun aReplyDropsItsParentAndARepostItsOriginal() = onRig { rig ->
        val home = Key.timeline(feed, VIEWER)
        val replies = Key.timeline(FeedFilter(author = VIEWER, authorReplies = true), VIEWER)
        val all = listOf(Key.post(parent, VIEWER), Key.replies(parent, VIEWER), replies, home)
        rig.fill(all)
        rig.reply("1", 0)
        assertEquals(setOf(home), rig.left(all))
        rig.fill(all)
        rig.published.record(rig.prepared("2", "", reposted = parent), emptyList(), null)
        assertEquals(setOf(Key.replies(parent, VIEWER), replies), rig.left(all))
    }

    // The login

    @Test
    fun aPostOfAnotherLoginIsNotRecorded() = onRig { rig ->
        for (login in listOf(SessionLogin(VIEWER, 2), SessionLogin(FRIEND, 1))) {
            rig.published.record(rig.prepared("1", login = login), emptyList(), null)
        }
        assertEquals(emptyList<String>(), rig.onTop())
    }

    @Test
    fun onceTheLoginHasEndedNothingIsShownRecordedOrDropped() = onRig { rig ->
        val home = Key.timeline(feed, VIEWER)
        rig.publish("1")
        rig.reply("2", 3)
        rig.fill(listOf(home))
        rig.reader.close()
        rig.publish("3")
        assertEquals(emptyList<String>(), rig.onTop())
        assertEquals(emptyList<String>(), rig.published.replies(parent, emptyList()).ids())
        assertEquals(3, rig.published.replyCount(nexusPost("P", FRIEND, replies = 3)))
        assertEquals(setOf(home), rig.left(listOf(home)))
        assertFalse(rig.reader.isOpen)
    }
}
