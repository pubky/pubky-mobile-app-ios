package app.pubky.nexus

import app.pubky.nexus.Fixtures.AUTHOR_A
import app.pubky.nexus.Fixtures.AUTHOR_B
import app.pubky.nexus.Fixtures.HASH_1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS `SocialURITests`, case for case. */
class SocialUriTest {
    private val author = AUTHOR_A
    private val other = AUTHOR_B
    private val postId = "0035Q4D3H1SF0"
    private val editId = "0035Q4D3H1SG2"
    private val hash = HASH_1

    @Test
    fun parseSplitsAuthorityAndPathLikeTheWeb() {
        assertEquals(SocialUri.Parts(author, "/pub/social/v1/files/$hash.png"), SocialUri.parse("pubky://$author/pub/social/v1/files/$hash.png?v=1#x"))
        assertEquals(SocialUri.Parts(author, "/pub/pubky.app/posts/$postId"), SocialUri.parse("PUBKY://$author/pub/pubky.app/posts/$postId"))
        assertEquals(SocialUri.Parts(author, ""), SocialUri.parse("pubky://$author"))
        assertNull(SocialUri.parse("pubky:///pub/pubky.app/posts/$postId"))
        assertNull(SocialUri.parse("pubky://user@$author/pub/pubky.app/posts/$postId"))
        assertNull(SocialUri.parse("pubky://$author:443/pub/pubky.app/posts/$postId"))
        assertNull(SocialUri.parse("https://pubky.app/post/$author/$postId"))
        assertNull(SocialUri.parse(""))
    }

    @Test
    fun postsOfBothLayoutsAndAVersionGiveTheSameCompositeId() {
        val expected = "$author:$postId"
        assertEquals(expected, SocialUri.compositeId("pubky://$author/pub/pubky.app/posts/$postId", SocialUri.Domain.POSTS))
        assertEquals(expected, SocialUri.compositeId("pubky://$author/pub/social/v1/posts/$postId", SocialUri.Domain.POSTS))
        assertEquals(expected, SocialUri.compositeId("pubky://$author/pub/social/v1/posts/$postId/$editId.json", SocialUri.Domain.POSTS))
        assertEquals("$other:$postId", SocialUri.compositeId("pubky://$other/pub/social/v1/posts/$postId", SocialUri.Domain.POSTS))
        assertEquals(SocialUri.PostRef(author, postId), SocialUri.post("pubky://$author/pub/social/v1/posts/$postId/$editId.json"))
    }

    @Test
    fun filesGiveTheHashOrTheZeroXId() {
        assertEquals("$author:$hash", SocialUri.compositeId("pubky://$author/pub/social/v1/files/$hash.png", SocialUri.Domain.FILES))
        assertEquals("$author:$hash", SocialUri.compositeId("pubky://$author/priv/social/v1/files/$hash.png", SocialUri.Domain.FILES))
        assertEquals("$author:0035Q4D3H1SG1", SocialUri.compositeId("pubky://$author/pub/pubky.app/files/0035Q4D3H1SG1", SocialUri.Domain.FILES))
    }

    @Test
    fun malformedOrForeignUrisGiveNoCompositeId() {
        assertNull(SocialUri.compositeId("pubky://$author", SocialUri.Domain.POSTS))
        assertNull(SocialUri.compositeId("pubky://$author/pub/pubky.app/posts", SocialUri.Domain.POSTS))
        assertNull(SocialUri.compositeId("pubky://$author/pub/pubky.app/posts/", SocialUri.Domain.POSTS))
        assertNull(SocialUri.compositeId("pubky://$author/pub/pubky.app/tags/ABC", SocialUri.Domain.POSTS))
        assertNull(SocialUri.compositeId("pubky://$author/pub/social/v1/files/.png", SocialUri.Domain.FILES))
        assertNull(SocialUri.compositeId("https://pubky.app/post/$author/$postId", SocialUri.Domain.POSTS))
        assertNull(SocialUri.compositeId("not a uri", SocialUri.Domain.POSTS))
    }

    @Test
    fun isV1AddressIsAnyPathUnderTheV1Tree() {
        assertTrue(SocialUri.isV1Address("pubky://$author/pub/social/v1/files/$hash.png"))
        assertTrue(SocialUri.isV1Address("pubky://$author/priv/social/v1/files/$hash.png"))
        assertTrue(SocialUri.isV1Address("pubky://$author/pub/social/v1/files/not-a-hash"))
        assertTrue(SocialUri.isV1Address("PUBKY://$author/pub/social/v1/posts/$postId"))
        assertFalse(SocialUri.isV1Address("pubky://$author/pub/pubky.app/files/0035Q4D3H1SG1"))
        assertFalse(SocialUri.isV1Address("pubky://$author/pub/social/v2/files/$hash.png"))
        assertFalse(SocialUri.isV1Address("pubky://$author"))
        assertFalse(SocialUri.isV1Address("https://example.com/pub/social/v1/files/x.png"))
    }

    @Test
    fun compositeIdsReadMixedLayoutsInOrderWithoutRepeats() {
        val ids = NexusRepository.compositeIds(
            listOf(
                "pubky://$author/pub/social/v1/posts/0035B",
                "pubky://$author/pub/pubky.app/posts/0035A",
                "pubky://$author/pub/pubky.app/posts/0035B",
                "pubky://$other/pub/social/v1/posts/0035C/$editId.json",
                "pubky://$author/pub/social/v1/files/$hash.png",
                "https://pubky.app/post/$author/0035D",
            ),
        )
        assertEquals(listOf("$author:0035B", "$author:0035A", "$other:0035C"), ids)
    }
}
