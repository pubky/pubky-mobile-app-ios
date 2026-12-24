package app.pubky.nexus

import app.pubky.moderation.ModeratedUsers
import app.pubky.moderation.ModerationRules
import app.pubky.notifications.NexusNotification
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A post ready for rendering: the Nexus post plus the author and attachment details its card needs (iOS
 * `TimelinePost`). A null [author] means Nexus has not indexed that profile (yet). Cached as JSON ([NexusCache]).
 */
@Serializable
data class TimelinePost(
    val post: NexusPost,
    val author: NexusUserDetails? = null,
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
@Serializable
data class EmbeddedPost(
    val post: NexusPost,
    val author: NexusUserDetails? = null,
    val attachments: List<NexusFileDetails>,
) {
    val isTombstone: Boolean get() = post.details.isTombstone

    fun asTimelinePost(): TimelinePost = TimelinePost(post, author, attachments)
}

/**
 * One page of a stream (iOS `TimelinePage`). A list keys its rows by post id and Nexus does not promise unique ones,
 * so a repeated post keeps its first occurrence. Cached as `{"posts": [...]}`, as on iOS, and read back through the same
 * rule, with `"returned"` beside them.
 */
@Serializable(with = TimelinePageSerializer::class)
class TimelinePage(
    posts: List<TimelinePost>,
    /**
     * How many entries Nexus answered with, malformed and repeated ones included, which [posts] leaves out: what says
     * whether the page was full. Null where it was not counted: posts by id, and pages cached before it was.
     */
    val returned: Int? = null,
) {
    val posts: List<TimelinePost> = posts.distinctBy { it.id }

    /** `indexed_at` of the oldest post: the cursor of the next page. */
    val oldestIndexedAt: Long? get() = posts.minOfOrNull { it.details.indexedAt }

    override fun equals(other: Any?): Boolean = other is TimelinePage && other.posts == posts && other.returned == returned

    override fun hashCode(): Int = posts.hashCode()

    override fun toString(): String = "TimelinePage(<redacted>)"
}

@Serializable
private class TimelinePageSurrogate(val posts: List<TimelinePost>, val returned: Int? = null)

/**
 * One page of people ([NexusRepository.fetchUsers]) or of a profile's or post's tags ([NexusRepository.fetchUserTags]), each once.
 * [returned] is how many entries Nexus answered with, malformed and repeated ones included: whether the page was full, and
 * how far the next one skips. iOS counts what it kept, so one bad entry in a full page ends its list.
 */
@Serializable
data class OffsetPage<T>(val items: List<T>, val returned: Int)

/** Writes a page as its posts and reads it back through [TimelinePage]'s constructor, so repeats are dropped. */
internal object TimelinePageSerializer : KSerializer<TimelinePage> {
    private val surrogate = TimelinePageSurrogate.serializer()

    override val descriptor: SerialDescriptor = surrogate.descriptor

    override fun serialize(encoder: Encoder, value: TimelinePage) =
        encoder.encodeSerializableValue(surrogate, TimelinePageSurrogate(value.posts, value.returned))

    override fun deserialize(decoder: Decoder): TimelinePage =
        decoder.decodeSerializableValue(surrogate).let { TimelinePage(it.posts, it.returned) }
}

/**
 * Reads from Nexus with a local-first cache in front: the iPhone app's `NexusRepository`
 * (`PubkyApp/Nexus/NexusRepository.swift`) for the reader's reads, without its bootstrap
 * or the streams later milestones bring. Every method is IO plus cache bookkeeping; requests run
 * one after another, as on iOS. Errors are [NexusException]s; cancellation stays a `CancellationException`.
 *
 * Each `cached…` read answers from [cache] alone (fresh, stale or miss, with iOS's lifetimes in [NexusPolicy]); its
 * `fetch…` counterpart asks Nexus and stores what iOS stores under the same [Key]. Every user a fetch decodes has its
 * details stored under [Key.user], and fresh ones are reused by hydration without a request. Unlike iOS, a fetch stores
 * nothing until it has succeeded, and then everything at once, so the users it decoded are stamped with the moment of
 * that commit, not of their arrival: a fetch that fails, or is cancelled before its commit starts, writes nothing; one
 * whose commit has started writes everything, never a part; and one that finishes after the cache changed owner or was
 * wiped is dropped ([NexusCache.epoch]). Within one fetch, a user already decoded is not asked for again.
 *
 * Every read of posts, cached or fetched, also tells [cache] which blobs their 0.x files name ([NexusCache.recordFiles]), at once.
 *
 * There must be exactly one live instance per [cache] in the process: [moderatedUsers] holds the flags that could not be
 * saved yet, and activating the account again does not read the older ones on disk. A second instance would start without
 * them and could save its own set over them. Whoever builds the cache builds the repository with it.
 */
class NexusRepository(
    private val client: NexusClient,
    val endpoints: NexusEndpoints,
    private val v1MediaNames: V1MediaNames,
    val cache: NexusCache,
    private val moderationRules: ModerationRules = ModerationRules.PRODUCTION,
) {
    /** Whom the moderation account flagged, from every user a fetch decodes and stores ([Pending.rememberUsers]). */
    val moderatedUsers = ModeratedUsers()

    /**
     * Ties [cache] to [viewer] ([NexusCache.activate]) and reads whom its pages have flagged before any of them can be
     * read. A cache that has lost that record is wiped: its pages would show flagged pictures.
     */
    suspend fun activate(viewer: String): Long =
        cache.activate(viewer, RequiredRecord(Key.MODERATED_USERS, flaggedSet, emptySet(), moderatedUsers::restore))

    /**
     * Cache keys, character for character iOS's `NexusRepository.Key`. Every endpoint that takes `viewer_id` answers
     * viewer-specific fields (a user's `relationship`, a post's `bookmark`, the tags' taggers), so its key carries the
     * viewer and one account never reads another's entry; `-` stands for a request without a viewer. [user] holds a
     * profile's public details only and is shared by every viewer.
     */
    object Key {
        /** The people the moderation account flagged. iOS keeps them outside its cache, in the account's defaults. */
        const val MODERATED_USERS: String = "moderated_users"

        private fun scope(viewer: String?): String = viewer ?: "-"

        fun timeline(filter: FeedFilter, viewer: String): String = "timeline:${filter.cacheKeyComponent}:$viewer"

        fun post(compositeId: String, viewer: String?): String = "post:$compositeId:${scope(viewer)}"

        fun replies(compositeId: String, viewer: String?): String = "replies:$compositeId:${scope(viewer)}"

        /** What the collection [compositeId] holds. */
        fun collectionItems(compositeId: String, viewer: String?): String = "collection:$compositeId:${scope(viewer)}"

        fun user(pubky: String): String = "user:$pubky"

        fun userView(pubky: String, viewer: String?): String = "userview:$pubky:${scope(viewer)}"

        fun users(source: UserStreamSource, pubky: String, viewer: String): String = "users:${source.wire}:$pubky:$viewer"

        fun hotTags(filter: HotFilter, viewer: String): String = "hot:tags:${filter.cacheKeyComponent}:$viewer"

        /** Search's own: iOS reads them from its discovery page, with the suggestions of people. */
        fun searchHotTags(viewer: String): String = "search:hotTags:$viewer"

        fun hotUsers(filter: HotFilter, viewer: String): String = "hot:users:${filter.cacheKeyComponent}:$viewer"

        fun notifications(viewer: String): String = "notifications:$viewer"
    }

    /**
     * What one fetch will store, held back until it has succeeded. [epoch] is the cache's when the fetch started, or the
     * one its caller's ownership was checked at ([NexusReader]); a commit after the cache moved on from it (another
     * owner, a wipe) is dropped. [users] are the details this fetch has decoded so
     * far: iOS stores them on arrival and its next hydration pass finds them fresh in the cache, so a later pass here
     * looks in [users] before asking Nexus again. With [isPrivate], what the fetch asks for says what only the viewer may
     * know, and it asks for nothing more once the cache has moved on ([beforeRequest]); any other fetch goes on to its end.
     */
    private inner class Pending(val epoch: Long = cache.epoch(), private val isPrivate: Boolean = false) {
        private val writes = mutableListOf<CacheWrite<*>>()
        val users = HashMap<String, NexusUserDetails>()
        private val flags = HashMap<String, Boolean>()

        fun <T> store(key: String, serializer: KSerializer<T>, value: T) {
            writes += CacheWrite(key, serializer, value)
        }

        /** Each user's details under [Key.user], and whether the moderation account flagged them (iOS `remember`). */
        fun rememberUsers(users: List<NexusUser>) {
            for (user in users) {
                store(Key.user(user.details.id), NexusSerializers.userDetails, user.details)
                // The first of a repeated user wins, as in the request's answer.
                this.users.putIfAbsent(user.details.id, user.details)
                flags.putIfAbsent(user.details.id, moderationRules.isModerated(user.tags))
            }
        }

        /** Right before each request of the fetch: ends one that [isPrivate] once the cache has moved on from [epoch]. */
        fun beforeRequest() {
            if (isPrivate && cache.epoch() != epoch) throw NexusException.Cancelled()
        }

        /**
         * Stores everything in one step of the cache ([NexusCache.writeAll]). A fetch cancelled before this starts
         * stores nothing; once it has started, it stores everything, never a part, even if the caller is cancelled
         * meanwhile and gets a `CancellationException`: every answer had arrived and the epoch was checked.
         */
        suspend fun commit() {
            if (writes.isEmpty()) return
            cache.writeAll(writes, epoch) { isUnsaved ->
                if (moderatedUsers.record(flags) || isUnsaved) CacheWrite(Key.MODERATED_USERS, flaggedSet, moderatedUsers.flagged) else null
            }
        }
    }

    // Home and author timelines

    /** The cached first page of [filter]'s stream as [viewer] sees it. */
    suspend fun cachedTimeline(filter: FeedFilter, viewer: String): LocalFirstRead<TimelinePage> =
        cachedPosts(Key.timeline(filter, viewer), TimelinePage.serializer(), viewer) { it.posts }

    /** The entry under [key], whose files are recorded. */
    private suspend fun <T> cachedPosts(key: String, serializer: KSerializer<T>, viewer: String?, posts: (T) -> List<TimelinePost>): LocalFirstRead<T> {
        val epoch = cache.epoch()
        val read = cache.localFirst(key, serializer, NexusPolicy.POST_TTL)
        val files = read.valueOrNull?.let(posts).orEmpty().flatMap { it.attachments + it.original?.attachments.orEmpty() }
        cache.recordFiles(files, viewer, epoch)
        return read
    }

    /**
     * The first page of [filter]'s stream as [viewer] sees it; stored as the resumable unit. With [epoch] (the caller's
     * ownership of the cache, [NexusReader]) nothing is stored once the cache has moved on from it, even when the change
     * came before this fetch started.
     */
    suspend fun fetchTimeline(filter: FeedFilter, viewer: String, epoch: Long? = null): TimelinePage {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val page = streamPage(filter.query(viewer), viewer, pending)
        pending.store(Key.timeline(filter, viewer), TimelinePage.serializer(), page)
        pending.commit()
        return page
    }

    /**
     * The next page: `start = before - 1` for timeline sorts, the [skip] offset for popularity. Not stored, as on iOS:
     * the first page is the resumable unit. Its authors' details are, under [epoch] as [fetchTimeline] stores.
     */
    suspend fun fetchMoreTimeline(
        filter: FeedFilter,
        viewer: String,
        before: Long?,
        skip: Int,
        epoch: Long? = null,
    ): TimelinePage {
        val query = if (filter.pagesByOffset) filter.query(viewer).copy(skip = skip) else timelineQuery(filter, viewer, before)
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val page = streamPage(query, viewer, pending)
        pending.commit()
        return page
    }

    /** Where Nexus has the last post of the page [fetchMoreTimeline] answers with for [before], by time ([NexusPostKeys]). */
    suspend fun lastPlaceInTimeline(filter: FeedFilter, viewer: String, before: Long): Long? =
        client.get(NexusPostKeys.serializer(), endpoints.postKeys(timelineQuery(filter, viewer, before))).lastPostScore

    private fun timelineQuery(filter: FeedFilter, viewer: String, before: Long?) = filter.query(viewer).copy(start = before?.let { it - 1 })

    /**
     * The posts at [uris], the viewer's own list of what they saved, newest first, from the [skip]th on (iOS `fetchBookmarkedTimeline`):
     * the collections among them for [FeedKind.COLLECTIONS], else the rest, as a collection is followed and not saved.
     *
     * Nexus is asked for the posts alone, by id, and for all of them each time, as only they say when they were indexed. The first page is
     * stored under [epoch] as [fetchTimeline] stores. [TimelinePage.returned] is counted after what Nexus does not know, answers malformed
     * or repeats is out, so none of that makes a page short, which would end the list.
     *
     * The ids say what the viewer saved, and so do the authors, files and originals of those posts: once the login has ended ([epoch]),
     * nothing more is asked for, and it ends with [NexusException.Cancelled].
     */
    suspend fun fetchBookmarked(filter: FeedFilter, uris: List<String>, viewer: String, skip: Int = 0, epoch: Long? = null): TimelinePage {
        val pending = Pending(epoch ?: cache.epoch(), isPrivate = true)
        val listed = postsByIds(compositeIds(uris), viewer, pending)
            .distinctBy { it.details.compositeId }
            .filter { (it.details.kind == FeedKind.COLLECTIONS.kind) == (filter.kind == FeedKind.COLLECTIONS) }
            .sortedByDescending { it.details.indexedAt }
            .drop(skip).take(NexusPolicy.POSTS_PER_PAGE)
        val page = TimelinePage(hydrate(listed, viewer, pending), returned = listed.size)
        if (skip == 0) pending.store(Key.timeline(filter, viewer), TimelinePage.serializer(), page)
        pending.commit()
        return page
    }

    /** One hydrated page of a post stream, with the count of what Nexus answered. */
    private suspend fun streamPage(query: PostStreamQuery, viewer: String?, pending: Pending): TimelinePage {
        val entries = client.getLossyEntries(NexusSerializers.post, endpoints.postStream(query))
        return TimelinePage(hydrate(entries.filterNotNull(), viewer, pending), returned = entries.size)
    }

    // Hot

    suspend fun cachedHotTags(filter: HotFilter, viewer: String): LocalFirstRead<List<NexusHotTag>> =
        cache.localFirst(Key.hotTags(filter, viewer), hotTags, NexusPolicy.HOT_TTL)

    /** The tags most used within [filter], each once, stored under [epoch] as [fetchTimeline] stores. */
    suspend fun fetchHotTags(filter: HotFilter, viewer: String, epoch: Long? = null): List<NexusHotTag> {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val url = endpoints.hotTags(filter, viewer, NexusPolicy.HOT_TAGS, NexusPolicy.HOT_TAGGERS_PER_TAG)
        val tags = client.getLossyEntries(NexusHotTag.serializer(), url).filterNotNull().distinctBy { it.label }
        pending.store(Key.hotTags(filter, viewer), hotTags, tags)
        pending.commit()
        return tags
    }

    suspend fun cachedHotUsers(filter: HotFilter, viewer: String): LocalFirstRead<List<NexusUser>> =
        cache.localFirst(Key.hotUsers(filter, viewer), userList, NexusPolicy.HOT_TTL)

    /** The people most active within [filter], stored under [epoch] as [fetchTimeline] stores. */
    suspend fun fetchHotUsers(filter: HotFilter, viewer: String, epoch: Long? = null): List<NexusUser> {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val url = endpoints.activeUsers(filter, viewer, NexusPolicy.HOT_USERS)
        val users = client.getLossyEntries(NexusSerializers.user, url).filterNotNull().distinctBy { it.details.id }
        pending.store(Key.hotUsers(filter, viewer), userList, users)
        pending.rememberUsers(users)
        pending.commit()
        return users
    }

    // The onboarding (iOS `OnboardingNexus`). Its lists are not cached, as on iOS; whom the moderation account flagged is remembered.

    /** The month's most used tags, in Nexus's order. */
    suspend fun interestTags(limit: Int): List<NexusHotTag> =
        client.getLossyEntries(NexusHotTag.serializer(), endpoints.interestTags(limit)).filterNotNull()

    /** The people to follow for [tags], in the starter pack's order. Those Nexus has no profile for are left out. */
    suspend fun starterPack(tags: List<String>, viewer: String, limit: Int, epoch: Long): List<NexusUser> {
        val ids = client.get(userIds, endpoints.starterPackIds(tags, viewer, limit)).distinct()
        if (ids.isEmpty()) return emptyList()
        val users = usersByIds(ids, viewer).also { remember(it, epoch) }.associateBy { it.details.id }
        return ids.mapNotNull { users[it] }
    }

    /** The people most active this month. */
    suspend fun mostActiveUsers(viewer: String, limit: Int, epoch: Long): List<NexusUser> =
        client.getLossy(NexusSerializers.user, endpoints.mostActiveUsers(viewer, limit)).distinctBy { it.details.id }.also { remember(it, epoch) }

    private suspend fun remember(users: List<NexusUser>, epoch: Long) = Pending(epoch).run {
        rememberUsers(users)
        commit()
    }

    /** Asks Nexus to index [pubky]. Whatever comes of it, it is not told. */
    suspend fun ingest(pubky: String) = client.put(endpoints.ingest(pubky))

    // Posts

    suspend fun cachedPost(compositeId: String, viewer: String?): LocalFirstRead<TimelinePost> =
        cachedPosts(Key.post(compositeId, viewer), TimelinePost.serializer(), viewer, ::listOf)

    /** The post, stored under [epoch] as [fetchTimeline] stores. */
    suspend fun fetchPost(author: String, postId: String, viewer: String?, epoch: Long? = null): TimelinePost {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val post = client.get(NexusSerializers.post, endpoints.postView(author, postId, viewer))
        val hydrated = hydrate(listOf(post), viewer, pending).firstOrNull() ?: throw NexusException.Decoding("empty hydration")
        // Keyed by the id Nexus answered with, as on iOS.
        pending.store(Key.post(hydrated.id, viewer), TimelinePost.serializer(), hydrated)
        pending.commit()
        return hydrated
    }

    suspend fun cachedReplies(compositeId: String, viewer: String?): LocalFirstRead<TimelinePage> =
        cachedPosts(Key.replies(compositeId, viewer), TimelinePage.serializer(), viewer) { it.posts }

    /**
     * A post's replies, oldest first, up to [NexusPolicy.STREAM_MAX_LIMIT]: the first page, stored as the resumable unit
     * under [epoch] as [fetchTimeline] stores.
     */
    suspend fun fetchReplies(author: String, postId: String, viewer: String?, epoch: Long? = null): TimelinePage {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val page = streamPage(repliesQuery(author, postId, viewer), viewer, pending)
        pending.store(Key.replies("$author:$postId", viewer), TimelinePage.serializer(), page)
        pending.commit()
        return page
    }

    /**
     * The replies from [after] on, the place of the last one loaded ([lastPlaceInReplies]). iOS stops at the first page. `end` is inclusive,
     * so the page starts with replies the caller has, by which none that shares their time is skipped; the web sends one
     * more (`setStreamPagination`) and skips those. A full page that holds nothing new, a page or more of replies in one
     * millisecond, cannot be paged past: the caller treats it as the end. Not stored; its authors' details are, under
     * [epoch] as [fetchTimeline] stores.
     */
    suspend fun fetchMoreReplies(
        author: String,
        postId: String,
        viewer: String?,
        after: Long,
        epoch: Long? = null,
    ): TimelinePage {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val page = streamPage(repliesQuery(author, postId, viewer).copy(end = after), viewer, pending)
        pending.commit()
        return page
    }

    /**
     * Where Nexus has the last reply of the page that starts at [after], of the first page for null ([NexusPostKeys]). The time that reply
     * reports is later once it was edited, and a page from there on would skip the replies in between.
     */
    suspend fun lastPlaceInReplies(author: String, postId: String, viewer: String?, after: Long?): Long? =
        client.get(NexusPostKeys.serializer(), endpoints.postKeys(repliesQuery(author, postId, viewer).copy(end = after))).lastPostScore

    private fun repliesQuery(author: String, postId: String, viewer: String?) = PostStreamQuery(
        source = StreamSource.POST_REPLIES,
        authorId = author,
        postId = postId,
        viewerId = viewer,
        limit = NexusPolicy.STREAM_MAX_LIMIT,
        order = StreamOrder.ASCENDING,
    )

    /**
     * Posts by composite id, in the order of [compositeIds], from `v1/stream/posts/by_ids` in chunks of
     * [NexusPolicy.BY_IDS_CHUNK] (iOS `fetchCollectionItems`, without the collection, so the page itself is not stored).
     * Ids Nexus does not know are dropped.
     */
    suspend fun fetchPosts(compositeIds: List<String>, viewer: String?, epoch: Long? = null): TimelinePage = fetchPosts(compositeIds, viewer, epoch, key = null)

    private suspend fun fetchPosts(compositeIds: List<String>, viewer: String?, epoch: Long?, key: String?): TimelinePage {
        val ids = compositeIds.distinct()
        val pending = epoch?.let { Pending(it) } ?: Pending()
        // The first of a repeated post wins, as on iOS; associateBy alone would keep the last.
        val found = postsByIds(ids, viewer, pending).distinctBy { it.details.compositeId }.associateBy { it.details.compositeId }
        val page = TimelinePage(hydrate(ids.mapNotNull { found[it] }, viewer, pending))
        if (key != null) pending.store(key, TimelinePage.serializer(), page)
        pending.commit()
        return page
    }

    // Collections

    suspend fun cachedCollectionItems(compositeId: String, viewer: String?): LocalFirstRead<TimelinePage> =
        cache.localFirst(Key.collectionItems(compositeId, viewer), TimelinePage.serializer(), NexusPolicy.POST_TTL)

    /**
     * The posts the collection [compositeId] names at [uris], all of them and in its order; what is no post's address, a repeat, or
     * unknown to Nexus is left out. Stored under [epoch] as [fetchTimeline] stores.
     */
    suspend fun fetchCollectionItems(compositeId: String, uris: List<String>, viewer: String?, epoch: Long? = null): TimelinePage =
        fetchPosts(compositeIds(uris), viewer, epoch, Key.collectionItems(compositeId, viewer))

    // Users

    suspend fun cachedUser(pubky: String, viewer: String?): LocalFirstRead<NexusUser> =
        cache.localFirst(Key.userView(pubky, viewer), NexusSerializers.user, NexusPolicy.USER_TTL)

    /** The profile as [viewer] sees it, stored under [epoch] as [fetchTimeline] stores. */
    suspend fun fetchUser(pubky: String, viewer: String?, epoch: Long? = null): NexusUser {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val user = client.get(NexusSerializers.user, endpoints.userView(pubky, viewer))
        pending.store(Key.userView(pubky, viewer), NexusSerializers.user, user)
        pending.rememberUsers(listOf(user))
        pending.commit()
        return user
    }

    /** The cached first page of the people [source] names around [pubky]. */
    suspend fun cachedUsers(source: UserStreamSource, pubky: String, viewer: String): LocalFirstRead<OffsetPage<NexusUser>> =
        cache.localFirst(Key.users(source, pubky, viewer), usersPage, NexusPolicy.USER_TTL)

    /** The first page of [source] around [pubky], stored as the resumable unit under [epoch] as [fetchTimeline] stores. */
    suspend fun fetchUsers(source: UserStreamSource, pubky: String, viewer: String, epoch: Long? = null): OffsetPage<NexusUser> {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val page = usersPage(source, pubky, viewer, skip = null, pending)
        pending.store(Key.users(source, pubky, viewer), usersPage, page)
        pending.commit()
        return page
    }

    /** The page after the first [skip] people. Not stored; their details are, under [epoch] as [fetchTimeline] stores. */
    suspend fun fetchMoreUsers(
        source: UserStreamSource,
        pubky: String,
        viewer: String,
        skip: Int,
        epoch: Long? = null,
    ): OffsetPage<NexusUser> {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val page = usersPage(source, pubky, viewer, skip, pending)
        pending.commit()
        return page
    }

    private suspend fun usersPage(
        source: UserStreamSource,
        pubky: String,
        viewer: String,
        skip: Int?,
        pending: Pending,
    ): OffsetPage<NexusUser> {
        val url = endpoints.userStream(source, pubky, viewer, NexusPolicy.USERS_PER_PAGE, skip)
        val entries = client.getLossyEntries(NexusSerializers.user, url)
        val users = entries.filterNotNull().distinctBy { it.details.id }
        pending.rememberUsers(users)
        return OffsetPage(users, returned = entries.size)
    }

    /** The page of the profile's tags after the first [skip]. Not cached, as on iOS. */
    suspend fun fetchUserTags(pubky: String, viewer: String?, skip: Int): OffsetPage<NexusTag> {
        val entries = client.getLossyEntries(NexusSerializers.tag, endpoints.userTags(pubky, viewer, skip, NexusPolicy.USER_TAGS_PER_PAGE))
        return OffsetPage(entries.filterNotNull().distinctBy { it.label }, returned = entries.size)
    }

    /** The same for the post [id] of [author]. Not cached, as on iOS. */
    suspend fun fetchPostTags(author: String, id: String, viewer: String?, skip: Int): OffsetPage<NexusTag> {
        val entries = client.getLossyEntries(NexusSerializers.tag, endpoints.postTags(author, id, viewer, skip, NexusPolicy.POST_TAGS_PER_PAGE))
        return OffsetPage(entries.filterNotNull().distinctBy { it.label }, returned = entries.size)
    }

    // Notifications

    suspend fun cachedNotifications(viewer: String): LocalFirstRead<OffsetPage<NexusNotification>> =
        cache.localFirst(Key.notifications(viewer), notificationsPage, NexusPolicy.HOT_TTL)

    /**
     * [viewer]'s newest notifications, stored under [epoch] as [fetchTimeline] stores, or, not stored, the page from [start] back: the newest
     * `timestamp` to answer with, itself included. As in the other lists the page has what Nexus returned, so that one malformed entry does not make a full page look like the last, as it does on iOS.
     */
    suspend fun fetchNotifications(viewer: String, start: Long? = null, epoch: Long? = null): OffsetPage<NexusNotification> {
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val url = endpoints.notifications(viewer, NexusPolicy.NOTIFICATIONS_PER_PAGE, start)
        val entries = client.getLossyEntries(NexusNotification.serializer(), url)
        val page = OffsetPage(entries.filterNotNull().distinctBy { it.id }, returned = entries.size)
        if (start == null) pending.store(Key.notifications(viewer), notificationsPage, page)
        pending.commit()
        return page
    }

    /**
     * `v1/user/{id}/details`: the profile alone, the same for every viewer. Not cached: iOS reads it only for the
     * signed-in profile (`ProfileService`), uncached.
     */
    suspend fun fetchUserDetails(pubky: String): NexusUserDetails =
        client.get(NexusSerializers.userDetails, endpoints.userDetails(pubky))

    /**
     * Details for a set of users, keyed by pubky: fresh cached details first, then one `users/by_ids` request for the
     * rest. Unknown ones are left out. The answer is stored under [epoch] as [fetchTimeline] stores.
     */
    suspend fun fetchUserDetails(pubkys: Collection<String>, viewer: String?, epoch: Long? = null): Map<String, NexusUserDetails> {
        val found = HashMap<String, NexusUserDetails>()
        val missing = mutableListOf<String>()
        for (pubky in pubkys.toSortedSet()) {
            val fresh = freshUserDetails(pubky)
            if (fresh != null) found[pubky] = fresh else missing += pubky
        }
        if (missing.isEmpty()) return found
        val pending = epoch?.let { Pending(it) } ?: Pending()
        val users = usersByIds(missing, viewer)
        // The first of a repeated user wins, as on iOS (usersByIds drops the repeats).
        for (user in users) found[user.details.id] = user.details
        pending.rememberUsers(users)
        pending.commit()
        return found
    }

    /** Details in the order of [ids]; ids Nexus has no profile for are dropped. */
    suspend fun userDetails(ids: List<String>, viewer: String?, epoch: Long? = null): List<NexusUserDetails> {
        val unique = ids.distinct()
        if (unique.isEmpty()) return emptyList()
        val found = fetchUserDetails(unique, viewer, epoch)
        return unique.mapNotNull { found[it] }
    }

    /** The ids of at most [limit] people whose name starts with [prefix]. Not cached, as on iOS. */
    suspend fun searchUserIdsByName(prefix: String, limit: Int): List<String> = client.get(userIds, endpoints.searchUsersByName(prefix, limit))

    /** The same for a pubky that starts with [prefix]. */
    suspend fun searchUserIdsById(prefix: String, limit: Int): List<String> = client.get(userIds, endpoints.searchUsersById(prefix, limit))

    // Search. What is found is not cached, as on iOS; the people it brings are.

    suspend fun cachedSearchHotTags(viewer: String): LocalFirstRead<List<NexusHotTag>> =
        cache.localFirst(Key.searchHotTags(viewer), hotTags, NexusPolicy.USER_TTL)

    /** The hot tags Search offers, stored under [epoch] as [fetchTimeline] stores. */
    suspend fun fetchSearchHotTags(viewer: String, epoch: Long): List<NexusHotTag> {
        val pending = Pending(epoch)
        val tags = client.getLossyEntries(NexusHotTag.serializer(), endpoints.hotTags(NexusPolicy.SEARCH_HOT_TAGS)).filterNotNull().distinctBy { it.label }
        pending.store(Key.searchHotTags(viewer), hotTags, tags)
        pending.commit()
        return tags
    }

    suspend fun searchTags(prefix: String): List<String> =
        client.get(strings, endpoints.searchTags(prefix, NexusPolicy.SEARCH_RESULTS_PER_SECTION)).distinct()

    /** The people whose name starts with [prefix]. */
    suspend fun searchUsersByName(prefix: String, viewer: String, epoch: Long): List<NexusUserDetails> =
        userDetails(searchUserIdsByName(prefix, NexusPolicy.SEARCH_RESULTS_PER_SECTION), viewer, epoch)

    /** The people tagged with all of [tags], the best match first. */
    suspend fun searchUsersByTags(tags: List<String>, viewer: String, epoch: Long): List<NexusUserDetails> {
        val hits = client.getLossyEntries(UserHit.serializer(), endpoints.searchUsersByTags(tags, NexusPolicy.SEARCH_RESULTS_PER_SECTION))
        return userDetails(hits.mapNotNull { it?.userId }, viewer, epoch)
    }

    /** The posts whose text has [query], the best match first. */
    suspend fun searchPosts(query: String, viewer: String, epoch: Long): List<TimelinePost> {
        val hits = client.getLossyEntries(PostHit.serializer(), endpoints.searchPosts(query, NexusPolicy.SEARCH_RESULTS_PER_SECTION))
        val ids = hits.mapNotNull { it?.postKey }
        return if (ids.isEmpty()) emptyList() else fetchPosts(ids, viewer, epoch).posts
    }

    @Serializable
    private class UserHit(@SerialName("user_id") val userId: String)

    @Serializable
    private class PostHit(@SerialName("post_key") val postKey: String)

    // Hydration

    /**
     * Adds author details, attachment details and repost originals (iOS `hydrate`). The first of a repeated post wins
     * and the order is kept. Entries in [knownUsers], [knownFiles] or [knownPosts] are used without a request; missing
     * authors come from the cache when fresh, else one `users/by_ids` request, missing 0.x files from one `files/by_ids`
     * request, and missing originals from `posts/by_ids` in chunks of [NexusPolicy.BY_IDS_CHUNK]. Originals are
     * hydrated the same way, one level deep. The authors it fetched are stored once it has succeeded.
     */
    suspend fun hydrate(
        posts: List<NexusPost>,
        viewer: String?,
        knownUsers: Map<String, NexusUserDetails> = emptyMap(),
        knownFiles: Map<String, NexusFileDetails> = emptyMap(),
        knownPosts: Map<String, NexusPost> = emptyMap(),
    ): List<TimelinePost> {
        val pending = Pending()
        val hydrated = hydrate(posts, viewer, pending, knownUsers, knownFiles, knownPosts)
        pending.commit()
        return hydrated
    }

    private suspend fun hydrate(
        posts: List<NexusPost>,
        viewer: String?,
        pending: Pending,
        knownUsers: Map<String, NexusUserDetails> = emptyMap(),
        knownFiles: Map<String, NexusFileDetails> = emptyMap(),
        knownPosts: Map<String, NexusPost> = emptyMap(),
    ): List<TimelinePost> {
        val unique = posts.distinctBy { it.details.compositeId }
        val hydrated = hydrateShallow(unique, viewer, pending, knownUsers, knownFiles)
        val originalIds = compositeIds(unique.mapNotNull { it.relationships.reposted })
        if (originalIds.isEmpty()) return hydrated

        val originalPosts = mutableListOf<NexusPost>()
        val missingOriginalIds = mutableListOf<String>()
        for (id in originalIds) {
            val known = knownPosts[id]
            if (known != null) originalPosts += known else missingOriginalIds += id
        }
        originalPosts += postsByIds(missingOriginalIds, viewer, pending)
        val originals = hydrateShallow(originalPosts.distinctBy { it.details.compositeId }, viewer, pending, knownUsers, knownFiles)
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
        pending: Pending,
        knownUsers: Map<String, NexusUserDetails>,
        knownFiles: Map<String, NexusFileDetails>,
    ): List<TimelinePost> {
        if (posts.isEmpty()) return emptyList()

        val authors = HashMap<String, NexusUserDetails>()
        val missingAuthors = mutableListOf<String>()
        for (pubky in posts.map { it.details.author }.toSet()) {
            // Given, then decoded earlier in this fetch, then fresh in the cache; else asked for.
            val known = knownUsers[pubky] ?: pending.users[pubky] ?: freshUserDetails(pubky)
            if (known != null) authors[pubky] = known else missingAuthors += pubky
        }
        if (missingAuthors.isNotEmpty()) {
            pending.beforeRequest()
            val users = usersByIds(missingAuthors.sorted(), viewer)
            for (user in users) authors[user.details.id] = user.details
            pending.rememberUsers(users)
        }

        // v1 media has no metadata in Nexus (`files/by_ids` answers nothing for it): attachmentsOf builds its row from
        // the URI, so only the 0.x URIs not already known are asked for.
        val uris = posts.flatMap { it.details.attachments.orEmpty() }.toSet()
            .filter { !SocialUri.isV1Address(it) && it !in knownFiles }
            .sorted()
        val files = HashMap(knownFiles)
        if (uris.isNotEmpty()) {
            pending.beforeRequest()
            val fetched = client.postLossy(
                NexusSerializers.file,
                endpoints.filesByIds,
                NexusFilesByIdsBody.serializer(),
                NexusFilesByIdsBody(uris),
            ).distinctBy { it.uri }
            for (file in fetched) files[file.uri] = file
        }
        cache.recordFiles(files.values, viewer, pending.epoch)

        return posts.map { TimelinePost(it, authors[it.details.author], attachmentsOf(it, files)) }
    }

    /** A user's cached details while they are fresh; stale or missing ones are asked for again, as on iOS. */
    private suspend fun freshUserDetails(pubky: String): NexusUserDetails? =
        when (val read = cache.localFirst(Key.user(pubky), NexusSerializers.userDetails, NexusPolicy.USER_TTL)) {
            is LocalFirstRead.Fresh -> read.value
            is LocalFirstRead.Stale, LocalFirstRead.Miss -> null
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

    /** `posts/by_ids` in chunks, each a request of [fetch]; within the result the first of a repeated post wins. */
    private suspend fun postsByIds(ids: List<String>, viewer: String?, fetch: Pending): List<NexusPost> {
        val posts = mutableListOf<NexusPost>()
        for (chunk in ids.chunked(NexusPolicy.BY_IDS_CHUNK)) {
            fetch.beforeRequest()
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
        private val strings = ListSerializer(String.serializer())
        private val userIds = strings
        private val flaggedSet = SetSerializer(String.serializer())
        private val hotTags = ListSerializer(NexusHotTag.serializer())
        private val userList = ListSerializer(NexusSerializers.user)
        private val usersPage = OffsetPage.serializer(NexusSerializers.user)
        private val notificationsPage = OffsetPage.serializer(NexusNotification.serializer())

        /**
         * Post URIs of either layout to `author:id`, dropping malformed URIs and repeats and keeping the order (iOS
         * `compositeIDs(fromPostURIs:)`, web `collectionItemsToPostIds`).
         */
        fun compositeIds(uris: List<String>): List<String> =
            uris.mapNotNull { SocialUri.compositeId(it, SocialUri.Domain.POSTS) }.distinct()
    }
}
