package app.pubky.home

import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The card's rules that need no screen, checked against the iPhone app's own vectors where it has them. */
class PostPresentationTest {
    private val now = 1_800_000_000_000L

    @Test
    fun ageFollowsIosRelativeTime() {
        assertEquals(PostAge.Now, PostAge.of(now - 10_000, now))
        assertEquals(PostAge.Minutes(15), PostAge.of(now - 15 * 60_000, now))
        assertEquals(PostAge.Hours(3), PostAge.of(now - 3 * 3_600_000, now))
        assertEquals(PostAge.Days(2), PostAge.of(now - 2 * 86_400_000L, now))
        assertEquals(PostAge.OnDate(now - 30 * 86_400_000L), PostAge.of(now - 30 * 86_400_000L, now))
        assertEquals("a timestamp ahead of the clock", PostAge.Now, PostAge.of(now + 60_000, now))
    }

    @Test
    fun aShortPubkyKeepsTheFirstFiveAndLastFour() {
        assertEquals("5gew1…o9go", shortPubky(Fixtures.AUTHOR_A))
        assertEquals("twelve-chars", shortPubky("twelve-chars"))
    }

    @Test
    fun aBlankNameIsNoName() {
        assertEquals("Ada", displayName(post(Fixtures.AUTHOR_A, authorName = "  Ada ")))
        assertNull(displayName(post(Fixtures.AUTHOR_A, authorName = "   ")))
        assertNull(displayName(post(Fixtures.AUTHOR_A)))
    }

    @Test
    fun tagColoursMatchIos() {
        assertEquals("#FF9900", TagColor.hex("bitcoin"))
        assertEquals("#C8FF00", TagColor.hex("Pubky"))
        assertEquals("#26A17B", TagColor.hex("tether"))
        assertEquals("#FFcb00", TagColor.hex("satoshi"))
        assertEquals("#FF00f4", TagColor.hex("keys"))
        assertEquals("#4700FF", TagColor.hex("traveler"))
        assertEquals("first UTF-16 unit per code point", "#FF3d00", TagColor.hex("👀"))
        assertNotEquals(TagColor.hex("keys"), TagColor.hex("satoshi"))
    }

    @Test
    fun theViewersOwnPlainRepostShowsTheOriginalsTagsAndCounts() {
        val original = post(Fixtures.AUTHOR_B, id = ORIGINAL)
        assertEquals(original.id, actionTarget(repost(Fixtures.VIEWER, original = original), Fixtures.VIEWER)?.id)
    }

    @Test
    fun aCardOpensThePostItsCountsBelongToElseItsOwn() {
        val original = post(Fixtures.AUTHOR_B, id = ORIGINAL)
        val own = repost(Fixtures.VIEWER, original = original)
        assertEquals("the viewer's plain repost", original.link, openedPost(own, Fixtures.VIEWER))
        val theirs = repost(Fixtures.AUTHOR_C, original = original)
        assertEquals("another user's repost", theirs.link, openedPost(theirs, Fixtures.VIEWER))
        val orphan = repost(Fixtures.VIEWER, original = null)
        assertEquals("a repost of a missing post", orphan.link, openedPost(orphan, Fixtures.VIEWER))
    }

    @Test
    fun everyOtherPostShowsItsOwn() {
        val original = post(Fixtures.AUTHOR_B, id = ORIGINAL)
        val theirs = repost(Fixtures.AUTHOR_C, original = original)
        assertEquals("another user's repost", theirs.id, actionTarget(theirs, Fixtures.VIEWER)?.id)
        val quote = repost(Fixtures.VIEWER, content = "Look at this", original = original)
        assertEquals("a quote", quote.id, actionTarget(quote, Fixtures.VIEWER)?.id)
        val reply = repost(Fixtures.VIEWER, replied = "pubky://${Fixtures.AUTHOR_B}/pub/pubky.app/posts/PARENT", original = original)
        assertEquals("a reply", reply.id, actionTarget(reply, Fixtures.VIEWER)?.id)
        val deleted = repost(Fixtures.VIEWER, original = original, deleted = true)
        assertEquals("a deleted repost shows its placeholder", deleted.id, actionTarget(deleted, Fixtures.VIEWER)?.id)
        assertEquals("signed out", theirs.id, actionTarget(theirs, null)?.id)
    }

    @Test
    fun theViewersOwnRepostOfADeletedMissingOrCollectionOriginalShowsNone() {
        val tombstone = post(Fixtures.AUTHOR_B, id = ORIGINAL, deleted = true)
        assertNull(actionTarget(repost(Fixtures.VIEWER, original = tombstone), Fixtures.VIEWER))
        assertNull(actionTarget(repost(Fixtures.VIEWER, original = null), Fixtures.VIEWER))
        val collection = post(Fixtures.AUTHOR_B, id = ORIGINAL, content = "{\"name\":\"A collection\"}", kind = "collection")
        assertNull(actionTarget(repost(Fixtures.VIEWER, original = collection), Fixtures.VIEWER))
        val malformed = post(Fixtures.AUTHOR_B, id = ORIGINAL, content = "Hello", kind = "collection")
        assertEquals("a malformed one is a post", malformed.id, actionTarget(repost(Fixtures.VIEWER, original = malformed), Fixtures.VIEWER)?.id)
    }

    private fun post(
        author: String,
        id: String = "0035QPOST0000",
        content: String = "Hello",
        authorName: String? = null,
        deleted: Boolean? = null,
        kind: String = "short",
        replied: String? = null,
        reposted: String? = null,
        original: TimelinePost? = null,
    ): TimelinePost {
        val base = NexusClient.json.decodeFromString(NexusPost.serializer(), Fixtures.postJson(author, id, now, reposted = reposted))
        val post = base.copy(
            details = base.details.copy(content = content, deleted = deleted, kind = kind),
            relationships = base.relationships.copy(replied = replied),
        )
        return TimelinePost(
            post = post,
            author = authorName?.let { NexusUserDetails(id = author, name = it, indexedAt = now) },
            attachments = emptyList(),
            original = original?.let { EmbeddedPost(it.post, it.author, it.attachments) },
        )
    }

    private fun repost(
        by: String,
        content: String = "",
        replied: String? = null,
        original: TimelinePost?,
        deleted: Boolean? = null,
    ): TimelinePost = post(
        author = by,
        id = "0035QREP0ST00",
        content = content,
        deleted = deleted,
        replied = replied,
        reposted = "pubky://${Fixtures.AUTHOR_B}/pub/pubky.app/posts/$ORIGINAL",
        original = original,
    )

    private companion object {
        const val ORIGINAL = "0035Q2WK2N3QG"
    }
}
