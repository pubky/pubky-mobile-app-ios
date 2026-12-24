package app.pubky.nexus

import app.pubky.nexus.Fixtures.AUTHOR_A
import app.pubky.nexus.Fixtures.AUTHOR_B
import app.pubky.nexus.Fixtures.AUTHOR_C
import app.pubky.nexus.Fixtures.HASH_1
import app.pubky.nexus.Fixtures.HASH_2
import app.pubky.nexus.Fixtures.HASH_4
import app.pubky.nexus.Fixtures.VIEWER
import app.pubky.nexus.Fixtures.compositeId
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * Hydration and attachment resolution, against a recording fake of Nexus over the synthetic fixtures. The cache is
 * never activated here, so it reads and keeps nothing: NexusRepositoryCacheTest covers it.
 */
class NexusRepositoryTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @get:Rule
    val folder = TemporaryFolder()

    private val endpoints = NexusEndpoints(NexusConfiguration.PRODUCTION)

    private fun repository(responder: (NexusHttpRequest) -> NexusHttpResponse = FixtureNexus()): Pair<NexusRepository, RecordingTransport> {
        val transport = RecordingTransport(responder)
        val cache = NexusCache(folder.newFolder())
        return NexusRepository(NexusClient(transport), endpoints, CrateRulesV1MediaNames, cache) to transport
    }

    private fun <T> run(block: suspend () -> T): T = runBlocking { withTimeout(10_000) { block() } }

    @Test
    fun aMixedFeedHydratesInOrderAndNoV1UriEntersTheLegacyLookup() {
        val (repository, transport) = repository()

        val page = run { repository.fetchTimeline(FeedFilter(reach = FeedReach.ALL), VIEWER) }

        // Order kept, the repeated post's first copy wins, the two malformed elements are skipped.
        val expected = listOf(
            compositeId(AUTHOR_A, 1), compositeId(AUTHOR_B, 2), compositeId(AUTHOR_C, 3), compositeId(AUTHOR_A, 4),
            compositeId(AUTHOR_C, 6), compositeId(AUTHOR_B, 7), compositeId(AUTHOR_A, 8), compositeId(AUTHOR_C, 9),
        )
        assertEquals(expected, page.posts.map { it.id })
        assertEquals("Hello from a 0.x post", page.posts[0].details.content)

        // Every legacy lookup, for the page and for the reposted originals, holds 0.x URIs only.
        val fileLookups = transport.requestsTo("/v0/files/by_ids")
        val sentUris = fileLookups.flatMap { it.bodyStrings("uris") }
        assertTrue("no v1 URI is sent: $sentUris", sentUris.none { SocialUri.isV1Address(it) || "/social/v1/" in it })
        assertEquals(
            listOf(
                listOf(Fixtures.legacyFileUri(AUTHOR_A, "0FX00000000F1"), Fixtures.legacyFileUri(AUTHOR_C, "0FX00000000F9")),
                listOf(Fixtures.legacyFileUri(AUTHOR_B, "0FX00000000F2")),
            ),
            fileLookups.map { it.bodyStrings("uris") },
        )

        // The requests, in order: the stream, the page's authors and files, the originals and their files. The
        // originals' author (B) came with the page's authors, so it is not asked for again (iOS finds it in its cache).
        assertEquals(
            listOf("/v1/stream/posts", "/v1/stream/users/by_ids", "/v0/files/by_ids", "/v1/stream/posts/by_ids", "/v0/files/by_ids"),
            transport.requests.map { it.path },
        )
        assertEquals(listOf(AUTHOR_A, AUTHOR_B, AUTHOR_C).sorted(), transport.requestsTo("/v1/stream/users/by_ids")[0].bodyStrings("user_ids"))
        val originalsRequest = transport.requestsTo("/v1/stream/posts/by_ids").single()
        assertEquals(listOf(compositeId(AUTHOR_B, 5), compositeId(AUTHOR_B, 2)), originalsRequest.bodyStrings("post_ids"))
        assertEquals(VIEWER, originalsRequest.bodyJson().jsonObject.getValue("viewer_id").jsonPrimitive.content)
        assertEquals("false", originalsRequest.bodyJson().jsonObject.getValue("include_attachment_metadata").toString())
    }

    @Test
    fun v1MediaResolvesToV1StaticUrlsAndLegacyMediaToItsMetadata() {
        val (repository, _) = repository()
        val posts = run { repository.fetchTimeline(FeedFilter(reach = FeedReach.ALL), VIEWER) }.posts.associateBy { it.details.id }

        val legacy = posts.getValue(Fixtures.id(1)).attachments.single()
        assertEquals("photo.png", legacy.name)
        assertEquals("https://nexus.pubky.app/static/files/$AUTHOR_A/0FX00000000F1/feed", endpoints.fileUrl(legacy.urls.feedOrMain))

        // A repeated v1 URI appears once, the /priv/ URI the data model refuses is dropped, video has only `main`.
        val v1 = posts.getValue(Fixtures.id(2)).attachments
        assertEquals(listOf(Fixtures.v1FileUri(AUTHOR_B, "$HASH_1.png"), Fixtures.v1FileUri(AUTHOR_B, "$HASH_2.mp4")), v1.map { it.uri })
        assertEquals("https://nexus.pubky.app/v1/static/files/$AUTHOR_B/$HASH_1.png/feed", endpoints.fileUrl(v1[0].urls.feedOrMain))
        assertEquals("image/png", v1[0].contentType)
        assertEquals("video/mp4", v1[1].contentType)
        assertNull(v1[1].urls.feed)
        assertEquals("https://nexus.pubky.app/v1/static/files/$AUTHOR_B/$HASH_2.mp4/main", endpoints.fileUrl(v1[1].urls.feedOrMain))

        // A 0.x URI Nexus has no metadata for is dropped.
        assertEquals(emptyList<NexusFileDetails>(), posts.getValue(Fixtures.id(9)).attachments)
    }

    @Test
    fun repostsAndQuotesCarryTheirHydratedOriginal() {
        val (repository, _) = repository()
        val posts = run { repository.fetchTimeline(FeedFilter(reach = FeedReach.ALL), VIEWER) }.posts.associateBy { it.details.id }

        val repost = posts.getValue(Fixtures.id(4))
        assertTrue(repost.isPlainRepost)
        val original = checkNotNull(repost.original)
        assertEquals(compositeId(AUTHOR_B, 5), original.post.details.compositeId)
        assertEquals("Fixture Author B", original.author?.name)
        assertEquals(
            listOf(Fixtures.legacyFileUri(AUTHOR_B, "0FX00000000F2"), Fixtures.v1FileUri(AUTHOR_B, "$HASH_4.jpg")),
            original.attachments.map { it.uri },
        )
        assertEquals("image/jpeg", original.attachments[1].contentType)

        // A quote names a v1 version of its original (`posts/{id}/{editId}.json`) and resolves to the post itself.
        val quote = posts.getValue(Fixtures.id(6))
        assertFalse(quote.isPlainRepost)
        assertEquals(compositeId(AUTHOR_B, 2), quote.original?.post?.details?.compositeId)
        assertEquals(2, quote.original?.attachments?.size)

        assertNull(posts.getValue(Fixtures.id(1)).original)
    }

    @Test
    fun authorsRepliesAndTombstonesComeThrough() {
        val (repository, _) = repository()
        val posts = run { repository.fetchTimeline(FeedFilter(reach = FeedReach.ALL), VIEWER) }.posts.associateBy { it.details.id }

        // The first of a repeated user wins; a Nexus stub keeps its id as name and reads its null bio as empty.
        assertEquals("Fixture Author A", posts.getValue(Fixtures.id(1)).author?.name)
        assertEquals(AUTHOR_C, posts.getValue(Fixtures.id(3)).author?.name)
        assertEquals("", posts.getValue(Fixtures.id(3)).author?.bio)
        assertEquals(Fixtures.legacyPostUri(AUTHOR_A, 1), posts.getValue(Fixtures.id(3)).post.relationships.replied)

        assertTrue("deleted: true", posts.getValue(Fixtures.id(7)).isTombstone)
        assertTrue("[DELETED] content", posts.getValue(Fixtures.id(8)).isTombstone)
        assertFalse(posts.getValue(Fixtures.id(1)).isTombstone)

        // Moderation tags are decoded as plain tags, for the slice that blurs.
        assertEquals(listOf(Fixtures.MODERATOR), posts.getValue(Fixtures.id(2)).post.tags.first { it.label == "nudity" }.taggers)
    }

    @Test
    fun aPageOfV1MediaOnlySendsNoLegacyLookup() {
        val feed = "[" + Fixtures.postJson(AUTHOR_B, Fixtures.id(1), 2, attachments = listOf(Fixtures.v1FileUri(AUTHOR_B, "$HASH_1.mp4"))) + "]"
        val (repository, transport) = repository { request ->
            if (request.path == "/v1/stream/posts") ok(feed) else FixtureNexus()(request)
        }

        val page = run { repository.fetchTimeline(FeedFilter(reach = FeedReach.ALL), VIEWER) }

        assertEquals("video/mp4", page.posts.single().attachments.single().contentType)
        assertTrue(transport.requestsTo("/v0/files/by_ids").isEmpty())
    }

    @Test
    fun originalsAreRequestedInChunksOfTwenty() {
        val reposts = (1..25).map { n ->
            Fixtures.postJson(AUTHOR_A, "R%012d".format(n), 100L - n, content = "", reposted = "pubky://$AUTHOR_B/pub/social/v1/posts/O%012d".format(n))
        }
        val originals = (1..25).associate { n -> "$AUTHOR_B:O%012d".format(n) to Fixtures.postJson(AUTHOR_B, "O%012d".format(n), 1) }
        val (repository, transport) = repository { request ->
            when (request.path) {
                "/v1/stream/posts" -> ok(reposts.joinToString(",", "[", "]"))
                "/v1/stream/posts/by_ids" -> ok(request.bodyStrings("post_ids").mapNotNull { originals[it] }.joinToString(",", "[", "]"))
                "/v1/stream/users/by_ids" -> ok("[" + Fixtures.userJson(AUTHOR_A, "A") + "," + Fixtures.userJson(AUTHOR_B, "B") + "]")
                else -> notFound
            }
        }

        val page = run { repository.fetchTimeline(FeedFilter(reach = FeedReach.ALL), VIEWER) }

        assertEquals(listOf(20, 5), transport.requestsTo("/v1/stream/posts/by_ids").map { it.bodyStrings("post_ids").size })
        assertEquals(25, page.posts.count { it.original != null })
        assertEquals("$AUTHOR_B:O%012d".format(25), page.posts.last().original?.post?.details?.compositeId)
    }

    @Test
    fun knownUsersFilesAndPostsAreUsedWithoutRequests() {
        val (repository, transport) = repository { error("no request expected, got ${it.url}") }
        // The fixtures hold malformed elements; read them lossily, as the client does.
        val posts = NexusClient.json.decodeFromString(LossyListSerializer(NexusPost.serializer()), Fixtures.text("posts-by-ids.json"))
        val users = NexusClient.json.decodeFromString(LossyListSerializer(NexusUser.serializer()), Fixtures.text("users-by-ids.json"))
        val files = NexusClient.json.decodeFromString(LossyListSerializer(NexusFileDetails.serializer()), Fixtures.text("files-by-ids.json"))
        val quote = NexusClient.json.decodeFromString(NexusPost.serializer(), Fixtures.postJson(AUTHOR_A, Fixtures.id(9), 1, reposted = Fixtures.v1PostUri(AUTHOR_B, 5)))

        val hydrated = run {
            repository.hydrate(
                posts + quote,
                VIEWER,
                knownUsers = users.associate { it.details.id to it.details },
                knownFiles = files.associateBy { it.uri },
                knownPosts = posts.associateBy { it.details.compositeId },
            )
        }

        assertTrue(transport.requests.isEmpty())
        assertEquals(compositeId(AUTHOR_B, 5), hydrated.last().original?.post?.details?.compositeId)
        assertEquals("sound.mp3", hydrated.first().attachments.first().name)
    }

    @Test
    fun theNextPageStartsBelowTheOldestOrSkipsForPopularity() {
        val (repository, transport) = repository { ok("[]") }

        run { repository.fetchMoreTimeline(FeedFilter(reach = FeedReach.FOLLOWING), VIEWER, before = 1000, skip = 10) }
        run { repository.fetchMoreTimeline(FeedFilter(reach = FeedReach.ALL, sort = FeedSort.POPULARITY), VIEWER, before = 1000, skip = 10) }

        assertEquals("source=following&observer_id=$VIEWER&viewer_id=$VIEWER&sorting=timeline&limit=10&start=999", transport.requests[0].query)
        assertEquals("source=all&viewer_id=$VIEWER&sorting=total_engagement&limit=10&skip=10", transport.requests[1].query)
    }

    @Test
    fun repliesAreOldestFirstUpToTheStreamLimit() {
        val (repository, transport) = repository()

        val page = run { repository.fetchReplies(AUTHOR_A, Fixtures.id(1), viewer = null) }

        assertEquals(
            "source=post_replies&author_id=$AUTHOR_A&post_id=${Fixtures.id(1)}&sorting=timeline&order=ascending&limit=50",
            transport.requests.first().query,
        )
        assertEquals(8, page.posts.size)
    }

    @Test
    fun laterRepliesStartAtTheTimeOfTheLastLoaded() {
        val (repository, transport) = repository()

        run { repository.fetchMoreReplies(AUTHOR_A, Fixtures.id(1), VIEWER, after = 1000) }

        assertEquals(
            "source=post_replies&author_id=$AUTHOR_A&viewer_id=$VIEWER&post_id=${Fixtures.id(1)}".split('&').toSet() +
                setOf("sorting=timeline", "order=ascending", "limit=50", "end=1000"),
            transport.requests.first().query?.split('&')?.toSet(),
        )
    }

    @Test
    fun thePlaceOfAPagesLastPostIsAskedForWithThatPagesQuery() {
        val (repository, transport) = repository { ok("{\"post_keys\":[\"a:b\"],\"last_post_score\":7}") }

        assertEquals(7L, run { repository.lastPlaceInTimeline(FeedFilter(reach = FeedReach.FOLLOWING), VIEWER, before = 1000) })
        assertEquals(7L, run { repository.lastPlaceInReplies(AUTHOR_A, Fixtures.id(1), viewer = null, after = 1000) })

        assertEquals(listOf("/v1/stream/posts/keys", "/v1/stream/posts/keys"), transport.requests.map { it.path })
        assertEquals("source=following&observer_id=$VIEWER&viewer_id=$VIEWER&sorting=timeline&limit=10&start=999", transport.requests[0].query)
        assertEquals("source=post_replies&author_id=$AUTHOR_A&post_id=${Fixtures.id(1)}&sorting=timeline&order=ascending&limit=50&end=1000", transport.requests[1].query)
    }

    @Test
    fun aPostViewIsHydrated() {
        val (repository, transport) = repository { request ->
            if (request.path.startsWith("/v1/post/")) ok(Fixtures.bytes("post-view.json")) else FixtureNexus()(request)
        }

        val post = run { repository.fetchPost(AUTHOR_C, Fixtures.id(3), VIEWER) }

        assertEquals("https://nexus.pubky.app/v1/post/$AUTHOR_C/${Fixtures.id(3)}?viewer_id=$VIEWER", transport.requests.first().url)
        assertEquals(AUTHOR_C, post.author?.id)
        assertEquals("A reply", post.details.content)
    }

    @Test
    fun postsByIdsKeepTheAskedOrderAndDropUnknownIds() {
        val (repository, _) = repository()

        val page = run { repository.fetchPosts(listOf(compositeId(AUTHOR_B, 2), "unknown:id", compositeId(AUTHOR_B, 5), compositeId(AUTHOR_B, 2)), VIEWER) }

        assertEquals(listOf(compositeId(AUTHOR_B, 2), compositeId(AUTHOR_B, 5)), page.posts.map { it.id })
    }

    @Test
    fun userDetailsComeInTheAskedOrderFromOneRequest() {
        val (repository, transport) = repository()

        val details = run { repository.userDetails(listOf(AUTHOR_C, "unknown", AUTHOR_A, AUTHOR_C), VIEWER) }

        assertEquals(listOf(AUTHOR_C, AUTHOR_A), details.map { it.id })
        assertEquals("Fixture Author A", details[1].name)
        assertEquals(listOf(listOf(AUTHOR_A, AUTHOR_C, "unknown").sorted()), transport.requests.map { it.bodyStrings("user_ids") })
        assertEquals("0", transport.requests.single().bodyJson().jsonObject.getValue("depth").toString())
    }

    @Test
    fun aUserViewAndDetailsUseTheirEndpoints() {
        val (repository, transport) = repository { request ->
            when (request.path) {
                "/v1/user/$AUTHOR_A" -> ok(Fixtures.bytes("user-view.json"))
                "/v1/user/$AUTHOR_C/details" -> ok(Fixtures.bytes("user-details-stub.json"))
                else -> notFound
            }
        }

        val user = run { repository.fetchUser(AUTHOR_A, VIEWER) }
        val stub = run { repository.fetchUserDetails(AUTHOR_C) }

        assertEquals("networked", user.socialGraphStatus)
        assertTrue(user.relationship.following)
        assertEquals("", stub.bio)
        assertEquals(
            listOf("https://nexus.pubky.app/v1/user/$AUTHOR_A?viewer_id=$VIEWER", "https://nexus.pubky.app/v1/user/$AUTHOR_C/details"),
            transport.requests.map { it.url },
        )
    }

    @Test
    fun aRepeatedPostOnAPageIsKeptOnce() {
        val (repository, _) = repository()
        val page = run { repository.fetchTimeline(FeedFilter(reach = FeedReach.ALL), VIEWER) }

        val doubled = TimelinePage(page.posts + page.posts.first().copy(attachments = emptyList()))

        assertEquals(page.posts, doubled.posts)
        assertEquals(1790000002000, page.oldestIndexedAt)
    }

    @Test
    fun postsByIdsKeepTheFirstOfTwoRecordsForOneId() {
        val first = Fixtures.postJson(AUTHOR_B, Fixtures.id(5), 2, content = "first")
        val second = Fixtures.postJson(AUTHOR_B, Fixtures.id(5), 1, content = "second")
        val (repository, _) = repository { request ->
            when (request.path) {
                "/v1/stream/posts/by_ids" -> ok("[$first,$second]")
                "/v1/stream/users/by_ids" -> ok("[" + Fixtures.userJson(AUTHOR_B, "B") + "]")
                else -> notFound
            }
        }

        val page = run { repository.fetchPosts(listOf(compositeId(AUTHOR_B, 5)), VIEWER) }

        assertEquals(listOf("first"), page.posts.map { it.details.content })
    }

    @Test
    fun userDetailsKeepTheFirstOfTwoRecordsForOneId() {
        val (repository, _) = repository { request ->
            if (request.path == "/v1/stream/users/by_ids") {
                ok("[" + Fixtures.userJson(AUTHOR_A, "first") + "," + Fixtures.userJson(AUTHOR_A, "second") + "]")
            } else {
                notFound
            }
        }

        assertEquals("first", run { repository.fetchUserDetails(listOf(AUTHOR_A), VIEWER) }.getValue(AUTHOR_A).name)
        assertEquals(listOf("first"), run { repository.userDetails(listOf(AUTHOR_A), VIEWER) }.map { it.name })
    }
}
