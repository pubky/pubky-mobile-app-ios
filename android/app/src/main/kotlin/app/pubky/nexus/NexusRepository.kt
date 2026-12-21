package app.pubky.nexus

/**
 * A post ready for rendering: the Nexus post plus the author and attachment details its card needs (iOS
 * `TimelinePost`). A null [author] means Nexus has not indexed that profile (yet).
 */
data class TimelinePost(
    val post: NexusPost,
    val author: NexusUserDetails?,
    val attachments: List<NexusFileDetails>,
    /** For a repost: the reposted post, one level deep. Null when this is no repost or the original is gone. */
    val original: EmbeddedPost? = null,
) {
    val id: String get() = post.details.compositeId
    val details: NexusPostDetails get() = post.details
    val isTombstone: Boolean get() = post.details.isTombstone

    /**
     * A repost with no text and no attachments of its own. `isBlank` (Kotlin's `Char.isWhitespace`) and iOS's
     * `.whitespacesAndNewlines` trimming differ on a few Unicode characters; text made only of those is rare enough to
     * leave as it is.
     */
    val isPlainRepost: Boolean
        get() = post.relationships.reposted != null && details.content.isBlank() && details.attachments.isNullOrEmpty()
}

/** A post nested in another (a repost's original): a [TimelinePost] without nesting, so previews never recurse. */
data class EmbeddedPost(
    val post: NexusPost,
    val author: NexusUserDetails?,
    val attachments: List<NexusFileDetails>,
) {
    val isTombstone: Boolean get() = post.details.isTombstone

    fun asTimelinePost(): TimelinePost = TimelinePost(post, author, attachments)
}

/**
 * One page of a stream (iOS `TimelinePage`). A list keys its rows by post id and Nexus does not promise unique ones,
 * so a repeated post keeps its first occurrence.
 */
class TimelinePage(posts: List<TimelinePost>) {
    val posts: List<TimelinePost> = posts.distinctBy { it.id }

    /** `indexed_at` of the oldest post: the cursor of the next page. */
    val oldestIndexedAt: Long? get() = posts.minOfOrNull { it.details.indexedAt }

    override fun equals(other: Any?): Boolean = other is TimelinePage && other.posts == posts

    override fun hashCode(): Int = posts.hashCode()

    override fun toString(): String = "TimelinePage(posts=$posts)"
}

/**
 * Reads from Nexus: the iPhone app's `NexusRepository` (`PubkyApp/Nexus/NexusRepository.swift`) for the reader's reads,
 * without its cache, bootstrap, bookmarks, moderation bookkeeping or the streams later milestones bring. Every method
 * is IO only; requests run one after another, as on iOS. Errors are [NexusException]s; cancellation stays a
 * `CancellationException`.
 */
class NexusRepository(
    private val client: NexusClient,
    val endpoints: NexusEndpoints,
    private val v1MediaNames: V1MediaNames,
) {
    // Home and author timelines

    /** The first page of [filter]'s stream as [viewer] sees it. */
    suspend fun fetchTimeline(filter: FeedFilter, viewer: String): TimelinePage {
        val posts = client.getLossy(NexusSerializers.post, endpoints.postStream(filter.query(viewer)))
        return TimelinePage(hydrate(posts, viewer))
    }

    /** The next page: `start = before - 1` for timeline sorts, the [skip] offset for popularity. */
    suspend fun fetchMoreTimeline(filter: FeedFilter, viewer: String, before: Long?, skip: Int): List<TimelinePost> {
        var query = filter.query(viewer)
        if (filter.pagesByOffset) {
            query = query.copy(skip = skip)
        } else if (before != null) {
            query = query.copy(start = before - 1)
        }
        return hydrate(client.getLossy(NexusSerializers.post, endpoints.postStream(query)), viewer)
    }

    // Posts

    suspend fun fetchPost(author: String, postId: String, viewer: String?): TimelinePost {
        val post = client.get(NexusSerializers.post, endpoints.postView(author, postId, viewer))
        return hydrate(listOf(post), viewer).firstOrNull() ?: throw NexusException.Decoding("empty hydration")
    }

    /** A post's replies, oldest first, up to [NexusPolicy.STREAM_MAX_LIMIT]. */
    suspend fun fetchReplies(author: String, postId: String, viewer: String?): TimelinePage {
        val query = PostStreamQuery(
            source = StreamSource.POST_REPLIES,
            authorId = author,
            postId = postId,
            viewerId = viewer,
            limit = NexusPolicy.STREAM_MAX_LIMIT,
            order = StreamOrder.ASCENDING,
        )
        return TimelinePage(hydrate(client.getLossy(NexusSerializers.post, endpoints.postStream(query)), viewer))
    }

    /**
     * Posts by composite id, in the order of [compositeIds], from `v1/stream/posts/by_ids` in chunks of
     * [NexusPolicy.BY_IDS_CHUNK] (iOS `fetchCollectionItems`, without the collection). Ids Nexus does not know are
     * dropped.
     */
    suspend fun fetchPosts(compositeIds: List<String>, viewer: String?): TimelinePage {
        val ids = compositeIds.distinct()
        // The first of a repeated post wins, as on iOS; associateBy alone would keep the last.
        val found = postsByIds(ids, viewer).distinctBy { it.details.compositeId }.associateBy { it.details.compositeId }
        return TimelinePage(hydrate(ids.mapNotNull { found[it] }, viewer))
    }

    // Users

    suspend fun fetchUser(pubky: String, viewer: String?): NexusUser =
        client.get(NexusSerializers.user, endpoints.userView(pubky, viewer))

    /** `v1/user/{id}/details`: the profile alone, the same for every viewer. */
    suspend fun fetchUserDetails(pubky: String): NexusUserDetails =
        client.get(NexusSerializers.userDetails, endpoints.userDetails(pubky))

    /** Details for a set of users in one `users/by_ids` request, keyed by pubky; unknown ones are left out. */
    suspend fun fetchUserDetails(pubkys: Collection<String>, viewer: String?): Map<String, NexusUserDetails> {
        val missing = pubkys.toSortedSet().toList()
        if (missing.isEmpty()) return emptyMap()
        // The first of a repeated user wins, as on iOS: associate alone would keep the last.
        return usersByIds(missing, viewer).distinctBy { it.details.id }.associate { it.details.id to it.details }
    }

    /** Details in the order of [ids]; ids Nexus has no profile for are dropped. */
    suspend fun userDetails(ids: List<String>, viewer: String?): List<NexusUserDetails> {
        val unique = ids.distinct()
        if (unique.isEmpty()) return emptyList()
        val found = fetchUserDetails(unique, viewer)
        return unique.mapNotNull { found[it] }
    }

    // Hydration

    /**
     * Adds author details, attachment details and repost originals (iOS `hydrate`). The first of a repeated post wins
     * and the order is kept. Entries in [knownUsers], [knownFiles] or [knownPosts] are used without a request; missing
     * authors come from one `users/by_ids` request, missing 0.x files from one `files/by_ids` request, and missing
     * originals from `posts/by_ids` in chunks of [NexusPolicy.BY_IDS_CHUNK]. Originals are hydrated the same way, one
     * level deep.
     */
    suspend fun hydrate(
        posts: List<NexusPost>,
        viewer: String?,
        knownUsers: Map<String, NexusUserDetails> = emptyMap(),
        knownFiles: Map<String, NexusFileDetails> = emptyMap(),
        knownPosts: Map<String, NexusPost> = emptyMap(),
    ): List<TimelinePost> {
        val unique = posts.distinctBy { it.details.compositeId }
        val hydrated = hydrateShallow(unique, viewer, knownUsers, knownFiles)
        val originalIds = compositeIds(unique.mapNotNull { it.relationships.reposted })
        if (originalIds.isEmpty()) return hydrated

        val originalPosts = mutableListOf<NexusPost>()
        val missingOriginalIds = mutableListOf<String>()
        for (id in originalIds) {
            val known = knownPosts[id]
            if (known != null) originalPosts += known else missingOriginalIds += id
        }
        originalPosts += postsByIds(missingOriginalIds, viewer)
        val originals = hydrateShallow(originalPosts.distinctBy { it.details.compositeId }, viewer, knownUsers, knownFiles)
            .associate { it.id to EmbeddedPost(it.post, it.author, it.attachments) }
        return hydrated.map { item ->
            val uri = item.post.relationships.reposted ?: return@map item
            val id = compositeIds(listOf(uri)).firstOrNull() ?: return@map item
            item.copy(original = originals[id])
        }
    }

    /** Authors and attachments only; no originals. */
    private suspend fun hydrateShallow(
        posts: List<NexusPost>,
        viewer: String?,
        knownUsers: Map<String, NexusUserDetails>,
        knownFiles: Map<String, NexusFileDetails>,
    ): List<TimelinePost> {
        if (posts.isEmpty()) return emptyList()

        val authors = HashMap<String, NexusUserDetails>()
        val missingAuthors = mutableListOf<String>()
        for (pubky in posts.map { it.details.author }.toSet()) {
            val known = knownUsers[pubky]
            if (known != null) authors[pubky] = known else missingAuthors += pubky
        }
        if (missingAuthors.isNotEmpty()) {
            for (user in usersByIds(missingAuthors.sorted(), viewer)) authors[user.details.id] = user.details
        }

        // v1 media has no metadata in Nexus (`files/by_ids` answers nothing for it): attachmentsOf builds its row from
        // the URI, so only the 0.x URIs not already known are asked for.
        val uris = posts.flatMap { it.details.attachments.orEmpty() }.toSet()
            .filter { !SocialUri.isV1Address(it) && it !in knownFiles }
            .sorted()
        val files = HashMap(knownFiles)
        if (uris.isNotEmpty()) {
            val fetched = client.postLossy(
                NexusSerializers.file,
                endpoints.filesByIds,
                NexusFilesByIdsBody.serializer(),
                NexusFilesByIdsBody(uris),
            ).distinctBy { it.uri }
            for (file in fetched) files[file.uri] = file
        }

        return posts.map { TimelinePost(it, authors[it.details.author], attachmentsOf(it, files)) }
    }

    /**
     * The post's files in order, one per URI (an author can list a file twice). A v1 URI Nexus gave no details for is
     * built from the URI ([NexusFileDetails.v1Media]); one the data model refuses is dropped, like any URI without
     * details.
     */
    private fun attachmentsOf(post: NexusPost, files: Map<String, NexusFileDetails>): List<NexusFileDetails> =
        post.details.attachments.orEmpty().distinct().mapNotNull { uri ->
            files[uri] ?: if (SocialUri.isV1Address(uri)) NexusFileDetails.v1Media(uri, v1MediaNames) else null
        }

    private suspend fun usersByIds(ids: List<String>, viewer: String?): List<NexusUser> =
        client.postLossy(
            NexusSerializers.user,
            endpoints.usersByIds,
            NexusUsersByIdsBody.serializer(),
            NexusUsersByIdsBody(userIds = ids, viewerId = viewer, depth = 0),
        ).distinctBy { it.details.id }

    /** `posts/by_ids` in chunks; within the result the first of a repeated post wins. */
    private suspend fun postsByIds(ids: List<String>, viewer: String?): List<NexusPost> {
        val posts = mutableListOf<NexusPost>()
        for (chunk in ids.chunked(NexusPolicy.BY_IDS_CHUNK)) {
            posts += client.postLossy(
                NexusSerializers.post,
                endpoints.postsByIds,
                NexusPostsByIdsBody.serializer(),
                NexusPostsByIdsBody(postIds = chunk, viewerId = viewer, includeAttachmentMetadata = false),
            )
        }
        return posts
    }

    companion object {
        /**
         * Post URIs of either layout to `author:id`, dropping malformed URIs and repeats and keeping the order (iOS
         * `compositeIDs(fromPostURIs:)`, web `collectionItemsToPostIds`).
         */
        fun compositeIds(uris: List<String>): List<String> =
            uris.mapNotNull { SocialUri.compositeId(it, SocialUri.Domain.POSTS) }.distinct()
    }
}
