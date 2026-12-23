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
    fun olderNotificationsAreAskedForByTheNewestToAnswerWith() {
        assertEquals("https://nexus.pubky.app/v1/user/abc/notifications?limit=20", endpoints.notifications("abc", limit = 20))
        assertEquals("https://nexus.pubky.app/v1/user/abc/notifications?limit=20&start=99", endpoints.notifications("abc", limit = 20, start = 99))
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
    fun typedTextIsOnePartOfThePathWhateverIsInIt() {
        for ((typed, sent) in listOf(
            "John Carvalho" to "John%20Carvalho",
            "a/b?c#d&e=f+g" to "a%2Fb%3Fc%23d%26e%3Df%2Bg",
            "José 🚀" to "Jos%C3%A9%20%F0%9F%9A%80",
            "50%" to "50%25",
            "O'Brien_(x)-1.0!" to "O'Brien_(x)-1.0!",
            ".." to "%2E%2E",
            "👩🏽‍💻 Alice" to "%F0%9F%91%A9%F0%9F%8F%BD%E2%80%8D%F0%9F%92%BB%20Alice",
            "x+y=z&w" to "x%2By%3Dz%26w",
            "50% off?#now" to "50%25%20off%3F%23now",
            "it's (a) ~ *!" to "it's%20(a)%20~%20*!",
            "O’Brien" to "O%E2%80%99Brien",
        )) {
            assertEquals("https://nexus.pubky.app/v1/search/users/by_name/$sent?limit=10", endpoints.searchUsersByName(typed, 10))
        }
        assertEquals("https://nexus.pubky.app/v1/search/users/by_id/o1gg?limit=5", endpoints.searchUsersById("o1gg", 5))
        assertEquals("https://nexus.pubky.app/v1/search/users/by_id/o1gg%2F96?limit=5", endpoints.searchUsersById("o1gg/96", 5))
        assertEquals("https://nexus.pubky.app/v1/search/tags/by_prefix/web%203%2Fdev?limit=5", endpoints.searchTags("web 3/dev", 5))
    }

    @Test
    fun searchUrls() {
        assertEquals("https://nexus.pubky.app/v1/search/posts/by_content?q=a%20b%26c%3D%23d&limit=10", endpoints.searchPosts("a b&c=#d", 10))
        assertEquals("https://nexus.pubky.app/v1/search/users/by_tags?tags=web%203,dev&limit=10", endpoints.searchUsersByTags(listOf("web 3", "dev"), 10))
        assertEquals("https://nexus.pubky.app/v1/tags/hot?limit=3", endpoints.hotTags(3))
    }

    /** iOS's own queries, parameter by parameter: the order of the tags is the user's. */
    @Test
    fun onboardingUrls() {
        assertEquals("https://nexus.pubky.app/v1/tags/hot?limit=21&timeframe=this_month", endpoints.interestTags(21))
        assertEquals(
            "https://nexus.pubky.app/v1/stream/users/ids?source=starter_pack&tags=music,bitcoin&viewer_id=v&limit=10",
            endpoints.starterPackIds(listOf("music", "bitcoin"), "v", 10),
        )
        assertEquals("https://nexus.pubky.app/v1/stream/users?source=influencers&timeframe=this_month&viewer_id=v&limit=10", endpoints.mostActiveUsers("v", 10))
        assertEquals("https://nexus.pubky.app/v1/ingest/v", endpoints.ingest("v"))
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
    fun aListOfPeopleAndAProfilesTagsPageByOffset() {
        val first = endpoints.userStream(UserStreamSource.FOLLOWERS, "u", "v", limit = 10)
        assertEquals("https://nexus.pubky.app/v1/stream/users?source=followers&user_id=u&viewer_id=v&limit=10", first)
        val later = endpoints.userStream(UserStreamSource.FRIENDS, "u", null, limit = 10, skip = 20)
        assertEquals("https://nexus.pubky.app/v1/stream/users?source=friends&user_id=u&limit=10&skip=20", later)
        assertEquals("https://nexus.pubky.app/v1/user/u/tags?skip_tags=0&limit_tags=20&viewer_id=v", endpoints.userTags("u", "v", skip = 0, limit = 20))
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
