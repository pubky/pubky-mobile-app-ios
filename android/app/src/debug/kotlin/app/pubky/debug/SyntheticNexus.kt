package app.pubky.debug

import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.NexusUser
import app.pubky.nexus.NexusUserCounts
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.NexusUserRelationship
import app.pubky.nexus.V1MediaNames
import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * A made-up Nexus inside the debug build: it answers the requests the app's repository sends (`v1/stream/posts`,
 * `v1/post/…`, `v1/stream/users/by_ids`, `v1/stream/posts/by_ids`) from synthetic posts and users, through the same [NexusTransport]
 * the real client uses, so the repository, the cache and Home run exactly as they will on real data. It never opens a
 * connection: every request is answered here, and [CONFIGURATION]'s host is under `.invalid`, which never resolves.
 *
 * The feed: [POST_COUNT] posts, newest first, [STEP_MILLIS] apart counting back from [origin]. The debug app keeps one
 * origin for as long as its synthetic cache exists ([syntheticOrigin]), so a process started later (after process death,
 * on another day) answers with the posts the cached page holds and pages on from its cursor without a gap.
 * Each older page starts [OVERLAP] posts before its cursor, so consecutive pages overlap as Nexus's can; the last page is
 * short, which is the end of the list. Among the posts: reposts (plain, quoted, of a deleted original and of one Nexus
 * does not have), a deleted post, a reply, a long post, attachments, tags, and authors without a name or without a
 * profile; and every case of post text: markdown, code, hashtags, mentions (of an author, of someone looked up for it, of
 * someone without a profile), web links, addresses that point into Pubky, and other schemes, which stay text. Every
 * name, key and text is invented; the viewer and authors say so, and every web address is under a reserved domain.
 *
 * The threads: every post has as many replies as it counts. Post 5 has [LONG_THREAD], more than one page of them, the last
 * one being post 2 of the feed; its first reply has two replies of its own. Post 6 has none. Post 17 answers a deleted post
 * and post 18 one this Nexus does not have.
 *
 * What fails and what changes is [script]'s: by default the third older-page request fails once, so the page error and
 * its retry can be seen, and every first-page request after the first finds one new post on top, so a refresh shows what
 * it brought and that the post being read stays in place, and the first request for a later page of replies fails. Tests and the debug launch extras (`DebugPubkyApplication`)
 * change it.
 */
class SyntheticNexus(
    /** When the newest post was indexed, in epoch milliseconds; every timestamp of the feed counts from it. */
    origin: Long = System.currentTimeMillis(),
    /** How long each answer takes, so loading states can be seen; 0 in tests. */
    private val latencyMillis: Long = DEFAULT_LATENCY_MILLIS,
    val script: Script = Script(),
) : NexusTransport {
    /** Which requests fail, as a network failure would. Counters are per source instance and thread-safe. */
    class Script(
        /** The next this-many first-page requests fail. */
        failFirstPages: Int = 0,
        /** The ordinals (1 is the first) of the older-page requests that fail. */
        val failOlderPages: Set<Int> = setOf(3),
        /** How many new posts each first-page request after the first finds on top of the feed. */
        val newPostsPerRefresh: Int = 1,
        /** The next this-many requests for a single post (a detail, or a reply's parent) fail. */
        failPosts: Int = 0,
        /** The next this-many requests for a post's first replies fail. */
        failReplies: Int = 0,
        /** The ordinals (1 is the first) of the requests for later pages of replies that fail. */
        val failReplyPages: Set<Int> = setOf(1),
    ) {
        val firstPagesToFail = AtomicInteger(failFirstPages)
        val olderPageRequests = AtomicInteger(0)
        val postsToFail = AtomicInteger(failPosts)
        val repliesToFail = AtomicInteger(failReplies)
        val replyPageRequests = AtomicInteger(0)
    }

    private val base: Long = origin
    private val feed: List<NexusPost> = buildFeed()

    /** Posts that arrived after the first first-page request, newest first. */
    private var arrived: List<NexusPost> = emptyList()
    private var firstPageRequests = 0
    private val postsById: Map<String, NexusPost> = withReplies(feed + deletedOriginal()).associateBy { it.details.compositeId }

    /** Replies by the URI of the post they answer, oldest first. */
    private val repliesByParent: Map<String, List<NexusPost>> = postsById.values
        .filter { it.relationships.replied != null }
        .sortedBy { it.details.indexedAt }
        .groupBy { checkNotNull(it.relationships.replied) }

    /** The composite ids of the whole feed as it stands, newest first: posts that arrived with refreshes, then the rest. */
    val compositeIds: List<String>
        get() = currentFeed().map { it.details.compositeId }

    /** The composite ids of the replies to the post [compositeId], oldest first. */
    fun replyIds(compositeId: String): List<String> =
        repliesByParent[find(compositeId)?.details?.uri].orEmpty().map { it.details.compositeId }

    /** Every request answered, in order. */
    val requests: MutableList<NexusHttpRequest> = java.util.Collections.synchronizedList(mutableListOf())

    override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
        requests += request
        if (latencyMillis > 0) delay(latencyMillis)
        val url = URI(request.url)
        val path = url.rawPath.removePrefix("/")
        return when (path) {
            "v1/stream/posts" -> query(url).let { if (it["source"] == "post_replies") replies(it) else stream(it) }
            "v1/stream/users/by_ids" -> users(ids(request, "user_ids"))
            "v1/stream/posts/by_ids" -> posts(ids(request, "post_ids"))
            else -> if (path.startsWith(POST_PATH)) view(path.removePrefix(POST_PATH).replace('/', ':')) else NOT_FOUND
        }
    }

    private fun view(compositeId: String): NexusHttpResponse {
        if (script.postsToFail.failsNext()) throw IOException("synthetic post failure")
        return find(compositeId)?.let { ok(NexusPost.serializer(), it) } ?: NOT_FOUND
    }

    private fun replies(query: Map<String, String>): NexusHttpResponse {
        val end = query["end"]?.toLongOrNull()
        if (end != null) {
            if (script.replyPageRequests.incrementAndGet() in script.failReplyPages) throw IOException("synthetic reply page failure")
        } else if (script.repliesToFail.failsNext()) {
            throw IOException("synthetic replies failure")
        }
        val parent = find("${query["author_id"]}:${query["post_id"]}") ?: return NOT_FOUND
        val later = repliesByParent[parent.details.uri].orEmpty().filter { end == null || it.details.indexedAt >= end }
        return ok(ListSerializer(NexusPost.serializer()), later.take(query["limit"]?.toIntOrNull() ?: PAGE))
    }

    private fun find(compositeId: String): NexusPost? =
        postsById[compositeId] ?: currentFeed().firstOrNull { it.details.compositeId == compositeId }

    private fun AtomicInteger.failsNext(): Boolean = getAndUpdate { maxOf(0, it - 1) } > 0

    private fun stream(query: Map<String, String>): NexusHttpResponse {
        val limit = query["limit"]?.toIntOrNull() ?: PAGE
        val start = query["start"]?.toLongOrNull()
        val skip = query["skip"]?.toIntOrNull()
        val older = start != null || skip != null
        if (older) {
            if (script.olderPageRequests.incrementAndGet() in script.failOlderPages) throw IOException("synthetic page failure")
        } else if (script.firstPagesToFail.failsNext()) {
            throw IOException("synthetic first-page failure")
        } else {
            arrive()
        }
        val shown = currentFeed()
        val from = when {
            skip != null -> skip
            start != null -> {
                val next = shown.indexOfFirst { it.details.indexedAt <= start }.let { if (it < 0) shown.size else it }
                maxOf(0, next - OVERLAP)
            }
            else -> 0
        }
        return ok(ListSerializer(NexusPost.serializer()), shown.drop(from).take(limit))
    }

    @Synchronized
    private fun currentFeed(): List<NexusPost> = arrived + feed

    @Synchronized
    private fun arrive() {
        firstPageRequests += 1
        if (firstPageRequests == 1) return
        repeat(script.newPostsPerRefresh) {
            val number = arrived.size + 1
            arrived = listOf(
                post(
                    author = CY,
                    id = postId(ARRIVED_FROM + number),
                    indexedAt = base + number * ARRIVAL_STEP_MILLIS,
                    content = "Synthetic post $number that arrived with a refresh.",
                ),
            ) + arrived
        }
    }

    private fun users(ids: List<String>): NexusHttpResponse =
        ok(ListSerializer(NexusUser.serializer()), ids.distinct().mapNotNull { id -> AUTHORS.firstOrNull { it.id == id }?.let(::user) })

    private fun posts(ids: List<String>): NexusHttpResponse =
        ok(ListSerializer(NexusPost.serializer()), ids.mapNotNull { postsById[it] })

    private fun <T> ok(serializer: kotlinx.serialization.KSerializer<T>, value: T): NexusHttpResponse =
        NexusHttpResponse(200, NexusClient.json.encodeToString(serializer, value).encodeToByteArray())

    private fun query(url: URI): Map<String, String> =
        url.rawQuery.orEmpty().split('&').filter { '=' in it }.associate {
            val (name, value) = it.split('=', limit = 2)
            // Numbers and ids only: nothing here needs decoding.
            name to value
        }

    private fun ids(request: NexusHttpRequest, field: String): List<String> {
        val body = request.body?.decodeToString() ?: return emptyList()
        return NexusClient.json.parseToJsonElement(body).jsonObject[field]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
    }

    // The posts

    private fun buildFeed(): List<NexusPost> {
        val posts = mutableListOf<NexusPost>()
        fun add(
            author: Author,
            content: String,
            tags: List<Pair<String, Int>> = emptyList(),
            replies: Int = 0,
            reposts: Int = 0,
            reposted: String? = null,
            replied: String? = null,
            attachments: List<String>? = null,
            deleted: Boolean? = null,
        ) {
            val index = posts.size + 1
            posts += post(
                author = author,
                id = postId(index),
                indexedAt = base - index * STEP_MILLIS,
                content = content,
                tags = tags,
                replies = replies,
                reposts = reposts,
                reposted = reposted,
                replied = replied,
                attachments = attachments,
                deleted = deleted,
            )
        }
        add(
            ADA,
            "Welcome to the synthetic feed of the debug build. Every name, key and post on it is invented.",
            tags = listOf("synthetic" to 3, "pubky" to 2, "bitcoin" to 1),
            replies = 2,
            reposts = 1,
        )
        add(BO, "A reply to a post further down. Open it to see that post.", replied = postUri(ADA, 5))
        add(VIEWER, "", reposted = postUri(ADA, 5))
        add(CY, "Quoting a post with a few words of my own.", reposted = postUri(BO, 9), tags = listOf("quote" to 1))
        add(
            ADA,
            (1..14).joinToString("\n") { "Line $it of a long synthetic post, longer than a card shows in the feed." },
            tags = listOf("long-read" to 4),
            replies = LONG_THREAD,
            reposts = 3,
        )
        add(NAMELESS, "This author has a profile without a name.")
        add(UNINDEXED, "This author has no profile in this Nexus.")
        add(BO, "", deleted = true, replies = 1)
        add(
            BO,
            "Hello pk:${CY.id}, **bold** and `code #literal` for #synthetic readers: https://www.example.com/a/page?of=links",
            tags = listOf("links" to 1),
        )
        add(ADA, "Two attachments; their previews come in a later slice.", attachments = listOf(fileUri(ADA, "A"), fileUri(ADA, "B")))
        add(CY, "", reposted = postUri(BO, DELETED_ORIGINAL))
        add(BO, "", reposted = postUri(CY, MISSING_ORIGINAL))
        add(
            CY,
            "**Bold**, _italic_, ***both***, ~~struck~~ and `inline code`. An escaped \\*star\\* and 2 * 3 * 4 mark nothing.",
        )
        add(
            ADA,
            "Mentions: pk:${DEE.id} is looked up for this post, pubky${UNINDEXED.id} has no profile and keeps the short key.",
        )
        add(
            BO,
            "Two links to one host: https://example.com/first and https://example.com/second. A labelled one keeps its " +
                "address: [read this](https://labelled.example.com/x). Into Pubky: pubky://${ADA.id}/pub/pubky.app/posts/${postId(1)} " +
                "and https://pubky.app/search?tags=synthetic",
        )
        add(CY, "Never links: tel:+15550100, <pubkyauth://example.invalid?x=1>, javascript:alert(1) and intent://example.invalid#Intent;end")
        add(CY, "A reply to a post its author has deleted.", replied = postUri(BO, DELETED_ORIGINAL))
        add(ADA, "A reply to a post this Nexus does not have.", replied = postUri(CY, MISSING_ORIGINAL))
        while (posts.size < POST_COUNT) {
            val number = posts.size + 1
            val author = AUTHORS_WITH_NAMES[number % AUTHORS_WITH_NAMES.size]
            add(
                author,
                "Synthetic post $number of $POST_COUNT.",
                tags = if (number % 4 == 0) listOf("fixtures" to number % 5 + 1) else emptyList(),
                replies = number % 3,
                reposts = number % 2,
            )
        }
        return posts
    }

    private fun deletedOriginal(): NexusPost =
        post(BO, postId(DELETED_ORIGINAL), base - POST_COUNT * STEP_MILLIS * 2, "", deleted = true, replies = 1)

    /** [posts] and the replies they count but do not hold, a second apart right after the post they answer. */
    private fun withReplies(posts: List<NexusPost>): List<NexusPost> {
        val all = posts.toMutableList()
        var next = REPLIES_FROM
        var index = 0
        // The list grows as it is walked: a reply can have replies.
        while (index < all.size) {
            val parent = all[index++]
            val held = posts.count { it.relationships.replied == parent.details.uri }
            for (number in 1..(parent.counts.replies.toInt() - held)) {
                val answersTheLongThread = parent.details.id == postId(LONG_THREAD_POST)
                all += post(
                    author = AUTHORS_WITH_NAMES[number % AUTHORS_WITH_NAMES.size],
                    id = postId(next++),
                    indexedAt = parent.details.indexedAt + number * REPLY_STEP_MILLIS,
                    content = "Synthetic reply $number to ${parent.details.id}.",
                    replied = parent.details.uri,
                    replies = if (answersTheLongThread && number == 1) 2 else 0,
                )
            }
        }
        return all
    }

    private fun post(
        author: Author,
        id: String,
        indexedAt: Long,
        content: String,
        tags: List<Pair<String, Int>> = emptyList(),
        replies: Int = 0,
        reposts: Int = 0,
        reposted: String? = null,
        replied: String? = null,
        attachments: List<String>? = null,
        deleted: Boolean? = null,
    ): NexusPost = NexusPost(
        details = NexusPostDetails(
            id = id,
            content = content,
            indexedAt = indexedAt,
            author = author.id,
            kind = "short",
            uri = "pubky://${author.id}/pub/pubky.app/posts/$id",
            attachments = attachments,
            deleted = deleted,
        ),
        counts = NexusPostCounts(
            tags = tags.sumOf { it.second }.toLong(),
            uniqueTags = tags.size.toLong(),
            replies = replies.toLong(),
            reposts = reposts.toLong(),
        ),
        tags = tags.map { (label, count) ->
            NexusTag(label = label, taggers = AUTHORS.take(count).map { it.id }, taggersCount = count.toLong())
        },
        relationships = NexusPostRelationships(replied = replied, reposted = reposted, mentioned = emptyList()),
    )

    private fun user(author: Author): NexusUser = NexusUser(
        details = NexusUserDetails(id = author.id, name = author.name, indexedAt = base),
        counts = NexusUserCounts(
            tagged = 0,
            tags = 0,
            uniqueTags = 0,
            posts = 0,
            replies = 0,
            collections = 0,
            following = 0,
            followers = 0,
            friends = 0,
        ),
        tags = emptyList(),
        relationship = NexusUserRelationship(following = false, followedBy = false),
    )

    /** An invented account: [id] is shaped like a pubky (52 characters) and reads as made up even shortened. */
    class Author(val id: String, val name: String)

    companion object {
        /** Synthetic answers come from here only; `.invalid` never resolves (RFC 6761), so nothing can reach a host. */
        val CONFIGURATION = NexusConfiguration(
            nexusUrl = "https://synthetic-nexus.invalid",
            cdnUrl = "https://synthetic-nexus.invalid/static",
        )

        /** The cache directory of the synthetic feed, under the app's cache directory, apart from real accounts'. */
        const val CACHE_DIRECTORY_NAME = "nexus-cache-synthetic"

        const val POST_COUNT = 42
        const val PAGE = 10
        const val OVERLAP = 2

        /** How many replies post [LONG_THREAD_POST] of the feed has: a first page of 50 and a short second one. */
        const val LONG_THREAD = 62
        const val LONG_THREAD_POST = 5
        const val STEP_MILLIS = 7 * 60 * 1000L
        const val DEFAULT_LATENCY_MILLIS = 600L
        private const val DELETED_ORIGINAL = 900
        private const val MISSING_ORIGINAL = 901
        private const val ARRIVED_FROM = 1000
        private const val REPLIES_FROM = 5000
        private const val REPLY_STEP_MILLIS = 1000L
        private const val POST_PATH = "v1/post/"
        private val NOT_FOUND = NexusHttpResponse(404, ByteArray(0))
        private const val ARRIVAL_STEP_MILLIS = 1000L

        private fun pubky(tag: String): String = "synthetic" + "x".repeat(52 - 9 - tag.length) + tag

        val VIEWER = Author(pubky("view"), "Synthetic Viewer")
        val ADA = Author(pubky("ada1"), "Fixture Ada")
        val BO = Author(pubky("bo22"), "Sample Bo")
        val CY = Author(pubky("cy33"), "Placeholder Cy")

        /** Mentioned, never an author: the name is known only once it is looked up. */
        val DEE = Author(pubky("dee4"), "Mentioned Dee")
        val NAMELESS = Author(pubky("nona"), "")

        /** Has posts but no profile: users/by_ids leaves it out. */
        val UNINDEXED = Author(pubky("gone"), "")

        private val AUTHORS = listOf(VIEWER, ADA, BO, CY, NAMELESS, DEE)
        private val AUTHORS_WITH_NAMES = listOf(ADA, BO, CY)

        fun postId(index: Int): String = String.format(Locale.ROOT, "SYNTHETIC%04d", index)

        fun postUri(author: Author, index: Int): String = "pubky://${author.id}/pub/pubky.app/posts/${postId(index)}"

        fun compositeId(author: Author, index: Int): String = "${author.id}:${postId(index)}"

        private fun fileUri(author: Author, name: String): String = "pubky://${author.id}/pub/social/v1/files/SYNTHETIC$name.png"

        /**
         * The synthetic feed shows no media: every v1 URI is refused, so a post's attachments are counted, not built
         * into file rows. The crate's real rules come with media previews.
         */
        val NO_V1_MEDIA = object : V1MediaNames {
            override fun filename(uri: String): String? = null

            override fun mediaType(filename: String): String = "application/octet-stream"
        }
    }
}
