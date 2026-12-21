package app.pubky.nexus

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The URLs iOS builds, as strings (`NexusEndpointsTests`, `SocialV1MediaTests`): each expected value here is the
 * `absoluteString` an iOS test pins, or follows the same rule.
 */
class NexusEndpointsTest {
    private val endpoints = NexusEndpoints(NexusConfiguration.PRODUCTION)
    private val hash = Fixtures.HASH_1

    @Test
    fun aStreamUrlSendsOnlyPresentParametersInIosOrder() {
        val url = endpoints.postStream(PostStreamQuery(StreamSource.FOLLOWING, observerId = "obs", viewerId = "view", end = 123))
        assertEquals("https://nexus.pubky.app/v1/stream/posts?source=following&observer_id=obs&viewer_id=view&sorting=timeline&limit=10&end=123", url)

        val older = endpoints.postStream(PostStreamQuery(StreamSource.ALL, start = 999))
        assertEquals("https://nexus.pubky.app/v1/stream/posts?source=all&sorting=timeline&limit=10&start=999", older)

        val everything = PostStreamQuery(
            StreamSource.AUTHOR_REPLIES, observerId = "o", viewerId = "v", authorId = "a", postId = "p",
            sorting = StreamSorting.ENGAGEMENT, order = StreamOrder.DESCENDING, kind = "image", tags = listOf("x", "y"),
            limit = 50, skip = 20, start = 2, end = 1,
        )
        assertEquals(
            listOf("source", "observer_id", "viewer_id", "author_id", "post_id", "sorting", "order", "kind", "tags", "limit", "skip", "start", "end"),
            everything.queryItems.map { it.first },
        )
        assertEquals("x,y", everything.queryItems.first { it.first == "tags" }.second)
    }

    @Test
    fun emptyValuesAreLeftOut() {
        val url = endpoints.postStream(PostStreamQuery(StreamSource.ALL, viewerId = "", kind = "", tags = emptyList()))
        assertEquals("https://nexus.pubky.app/v1/stream/posts?source=all&sorting=timeline&limit=10", url)
    }

    @Test
    fun repliesCarryAuthorPostAndOrder() {
        val url = endpoints.postStream(PostStreamQuery(StreamSource.POST_REPLIES, authorId = "a", postId = "p", order = StreamOrder.ASCENDING))
        assertEquals("https://nexus.pubky.app/v1/stream/posts?source=post_replies&author_id=a&post_id=p&sorting=timeline&order=ascending&limit=10", url)
    }

    @Test
    fun queryValuesAreEncodedAsUrlComponentsEncodesThem() {
        // `&`, `=`, `#`, space and non-ASCII are escaped; `+`, `,`, `/`, `?`, `:` and `@` are left as they are.
        val url = endpoints.postStream(PostStreamQuery(StreamSource.ALL, tags = listOf("a b", "c+d", "e&f=g", "h#i", "é", "j/k?l:m@n")))
        assertEquals(
            "https://nexus.pubky.app/v1/stream/posts?source=all&sorting=timeline&tags=a%20b,c+d,e%26f%3Dg,h%23i,%C3%A9,j/k?l:m@n&limit=10",
            url,
        )
    }

    @Test
    fun postUserAndCdnUrls() {
        assertEquals("https://nexus.pubky.app/v1/post/a/p?viewer_id=v", endpoints.postView("a", "p", "v"))
        assertEquals("https://nexus.pubky.app/v1/post/a/p", endpoints.postView("a", "p", null))
        assertEquals("https://nexus.pubky.app/v1/user/u?viewer_id=v", endpoints.userView("u", "v"))
        assertEquals("https://nexus.pubky.app/v1/user/u", endpoints.userView("u", null))
        assertEquals("https://nexus.pubky.app/v1/user/u/details", endpoints.userDetails("u"))
        assertEquals("https://nexus.pubky.app/v1/stream/users/by_ids", endpoints.usersByIds)
        assertEquals("https://nexus.pubky.app/v1/stream/posts/by_ids", endpoints.postsByIds)
        assertEquals("https://nexus.pubky.app/v0/files/by_ids", endpoints.filesByIds)
        assertEquals("https://nexus.pubky.app/static/avatar/u?v=7", endpoints.avatarUrl("u", 7))
        assertEquals("https://nexus.pubky.app/static/files/owner/file/feed", endpoints.fileUrl("owner/file/feed"))
    }

    @Test
    fun aFileIdWithAnExtensionTakesTheV1Route() {
        assertEquals("https://nexus.pubky.app/v1/static/files/owner/$hash.png/feed", endpoints.fileUrl("owner/$hash.png/feed"))
        assertEquals("https://nexus.pubky.app/v1/static/files/owner/$hash.mp4/main", endpoints.fileUrl("owner/$hash.mp4/main"))
        assertEquals("https://nexus.pubky.app/static/files/owner/file/feed", endpoints.fileUrl("owner/file/feed"))
        assertEquals("https://nexus.pubky.app/v1/static", endpoints.v1StaticUrl)
    }

    @Test
    fun theV1BaseDropsOnlyATrailingStatic() {
        fun v1Base(cdn: String) = NexusEndpoints(NexusConfiguration("https://nexus.example", cdn)).v1StaticUrl
        assertEquals("https://cdn.example/v1/static", v1Base("https://cdn.example/static/"))
        assertEquals("https://cdn.example/v1/static", v1Base("https://cdn.example"))
        assertEquals("https://cdn.example/files/v1/static", v1Base("https://cdn.example/files"))
    }

    @Test
    fun pathPartsAreEncodedOneSegmentEach() {
        assertEquals("https://nexus.pubky.app/v1/user/a%20b%3Fc%23d", endpoints.userDetails("a b?c#d").removeSuffix("/details"))
        assertEquals("https://nexus.pubky.app/v1/post/a:b@c/p", endpoints.postView("a:b@c", "p", null))
    }
}
