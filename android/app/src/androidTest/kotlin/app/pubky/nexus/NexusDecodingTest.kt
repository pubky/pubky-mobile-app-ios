package app.pubky.nexus

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URI
import java.util.UUID

/**
 * The Nexus client decodes and hydrates the synthetic fixtures (`src/test/resources/nexus/`, their README) on a device
 * as the JVM tests say it does, with the production media names ([CrateV1MediaNames], the crate). CI runs it against
 * the debug build and against the minified (R8) build, where kotlinx.serialization's generated serializers, the custom
 * ones (`NexusFileUrlsSerializer`, the strict primitives, the lossy lists) and the cache's encoding have been through
 * R8. A fake transport answers from the fixtures; nothing reaches a network.
 */
@RunWith(AndroidJUnit4::class)
class NexusDecodingTest {
    private val directory =
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "nexus-decoding-${UUID.randomUUID()}")
    private val endpoints = NexusEndpoints(NexusConfiguration.PRODUCTION)
    private val repository = NexusRepository(NexusClient(FixtureTransport), endpoints, CrateV1MediaNames, NexusCache(directory))

    @After
    fun deleteCache() {
        directory.deleteRecursively()
    }

    @Test
    fun aMixedFeedDecodesAndHydrates() {
        val page = runBlocking { repository.fetchTimeline(FeedFilter(reach = FeedReach.ALL), VIEWER) }

        // Order kept, the repeated post's first copy wins, the two malformed elements are skipped.
        assertEquals(
            listOf(
                "$AUTHOR_A:${id(1)}", "$AUTHOR_B:${id(2)}", "$AUTHOR_C:${id(3)}", "$AUTHOR_A:${id(4)}",
                "$AUTHOR_C:${id(6)}", "$AUTHOR_B:${id(7)}", "$AUTHOR_A:${id(8)}", "$AUTHOR_C:${id(9)}",
            ),
            page.posts.map { it.id },
        )
        val posts = page.posts.associateBy { it.details.id }
        assertEquals("Hello from a 0.x post", posts.getValue(id(1)).details.content)

        // A 0.x file from its metadata, with `urls` as a JSON string.
        val legacy = posts.getValue(id(1)).attachments.single()
        assertEquals("photo.png", legacy.name)
        assertEquals("https://nexus.pubky.app/static/files/$AUTHOR_A/0FX00000000F1/feed", endpoints.fileUrl(legacy.urls.feedOrMain))

        // v1 media built from the URI by the crate's rules: the repeated URI once, the /priv/ file dropped, video with
        // `main` only.
        val v1 = posts.getValue(id(2)).attachments
        assertEquals(listOf(v1File(AUTHOR_B, "$HASH_1.png"), v1File(AUTHOR_B, "$HASH_2.mp4")), v1.map { it.uri })
        assertEquals(listOf("image/png", "video/mp4"), v1.map { it.contentType })
        assertEquals("https://nexus.pubky.app/v1/static/files/$AUTHOR_B/$HASH_1.png/feed", endpoints.fileUrl(v1[0].urls.feedOrMain))
        assertNull(v1[1].urls.feed)

        // A 0.x URI Nexus has no metadata for is dropped.
        assertEquals(emptyList<NexusFileDetails>(), posts.getValue(id(9)).attachments)

        // Authors: the first of a repeated user wins; a stub keeps its id as name and reads its null bio as empty.
        assertEquals("Fixture Author A", posts.getValue(id(1)).author?.name)
        assertEquals(AUTHOR_C, posts.getValue(id(3)).author?.name)
        assertEquals("", posts.getValue(id(3)).author?.bio)
        assertEquals("pubky://$AUTHOR_A/pub/pubky.app/posts/${id(1)}", posts.getValue(id(3)).post.relationships.replied)

        // Tombstones, by flag and by legacy content.
        assertTrue(posts.getValue(id(7)).isTombstone)
        assertTrue(posts.getValue(id(8)).isTombstone)
    }

    @Test
    fun repostsAndQuotesCarryTheirOriginal() {
        val posts = runBlocking { repository.fetchTimeline(FeedFilter(reach = FeedReach.ALL), VIEWER) }
            .posts.associateBy { it.details.id }

        val repost = posts.getValue(id(4))
        assertTrue(repost.isPlainRepost)
        val original = checkNotNull(repost.original)
        assertEquals("$AUTHOR_B:${id(5)}", original.post.details.compositeId)
        assertEquals("Fixture Author B", original.author?.name)
        assertEquals(
            listOf("pubky://$AUTHOR_B/pub/pubky.app/files/0FX00000000F2", v1File(AUTHOR_B, "$HASH_4.jpg")),
            original.attachments.map { it.uri },
        )
        // `urls` as an object with null variants.
        assertEquals("$AUTHOR_B/0FX00000000F2/main", original.attachments[0].urls.feedOrMain)
        assertEquals("image/jpeg", original.attachments[1].contentType)

        val quote = posts.getValue(id(6))
        assertFalse(quote.isPlainRepost)
        assertEquals("$AUTHOR_B:${id(2)}", quote.original?.post?.details?.compositeId)
        assertEquals(2, quote.original?.attachments?.size)
    }

    @Test
    fun aPostViewAUserViewAndAStubDecode() {
        val post = runBlocking { repository.fetchPost(AUTHOR_C, id(3), VIEWER) }
        assertEquals(AUTHOR_C, post.author?.id)
        assertEquals("A reply", post.details.content)

        val user = runBlocking { repository.fetchUser(AUTHOR_A, VIEWER) }
        assertEquals(AUTHOR_A, user.details.id)
        assertEquals("networked", user.socialGraphStatus)
        assertTrue(user.relationship.following)
        assertFalse(user.relationship.followedBy)
        assertEquals(0L, user.counts.bookmarks)

        val stub = runBlocking { repository.fetchUserDetails(AUTHOR_C) }
        assertEquals("", stub.bio)
        assertEquals(stub.id, stub.name)
        assertNull(stub.image)
    }

    /** Nexus as the fixtures: each endpoint answers its whole fixture. */
    private object FixtureTransport : NexusTransport {
        override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
            val fixture = when (val path = URI(request.url).rawPath) {
                "/v1/stream/posts" -> "mixed-feed.json"
                "/v1/stream/users/by_ids" -> "users-by-ids.json"
                "/v0/files/by_ids" -> "files-by-ids.json"
                "/v1/stream/posts/by_ids" -> "posts-by-ids.json"
                "/v1/user/$AUTHOR_A" -> "user-view.json"
                "/v1/user/$AUTHOR_C/details" -> "user-details-stub.json"
                else -> if (path.startsWith("/v1/post/")) "post-view.json" else return NexusHttpResponse(404, ByteArray(0))
            }
            val bytes = checkNotNull(NexusDecodingTest::class.java.getResource("/nexus/$fixture")) { fixture }.readBytes()
            return NexusHttpResponse(200, bytes)
        }
    }

    private companion object {
        // The fixtures' synthetic identifiers (src/test/kotlin/app/pubky/nexus/NexusTestSupport.kt, `Fixtures`).
        const val AUTHOR_A = "5gew1966n75ruspnjftqu36g8hig7wb93ftoy5kmqp314bdwo9go"
        const val AUTHOR_B = "cf7w976qet3stfe18jq6539gsisonzh1xi5ceq4ppgek5t1pgo7o"
        const val AUTHOR_C = "6jrmwematx56c8oknzokx56qdpsp1zitt15n4chozgncbhasewdy"
        const val VIEWER = "jnpcbe96u1ota9zzk9hh1u1ie1esjyym1akqkjat5j16f4uki9rg"
        const val HASH_1 = "8871ZKDXXQYF62W49MYTGBKTVC"
        const val HASH_2 = "K8M03SKMSPPEMKZCD1TNHVQ584"
        const val HASH_4 = "H8P8GGZJV3DTG2GEDR6YMPZRTW"

        fun id(n: Int) = "0FX000000000$n"

        fun v1File(author: String, filename: String) = "pubky://$author/pub/social/v1/files/$filename"
    }
}
