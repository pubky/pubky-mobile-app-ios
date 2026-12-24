package app.pubky.debug

import app.pubky.moderation.ModerationRules
import app.pubky.moderation.ViewerPolicy
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.HotTimeframe
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusHotTag
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostKeys
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.NexusUser
import app.pubky.nexus.NexusUserCounts
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.NexusUserLink
import app.pubky.nexus.NexusUserRelationship
import app.pubky.nexus.StreamSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A made-up Nexus inside the debug build: it answers the requests the app's repository sends (`v1/stream/posts`, `v1/stream/posts/keys`,
 * `v1/post/…`, `v1/user/…`, `v1/stream/users`, `v1/stream/users/ids`, `v1/stream/users/by_ids`, `v1/stream/posts/by_ids`, `v1/tags/hot`, `v1/search/…`, `v0/files/by_ids`) from synthetic posts and users, through the same [NexusTransport]
 * the real client uses, so the repository, the cache and Home run exactly as they will on real data. It never opens a
 * connection: every request is answered here, and [CONFIGURATION]'s host is under `.invalid`, which never resolves.
 *
 * The feed: [POST_COUNT] posts, newest first, [STEP_MILLIS] apart counting back from [origin]. The debug app keeps one
 * origin for as long as its synthetic cache exists ([syntheticOrigin]), so a process started later (after process death,
 * on another day) answers with the posts the cached page holds and pages on from its cursor without a gap.
 * Each older page asked for by time starts [OVERLAP] posts before its cursor, so consecutive pages overlap as Nexus's can;
 * one asked for by offset (popularity) starts at that offset. The last page is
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
 * The attachments ([SyntheticFile]): one to six pictures on a post, wide, tall, with transparent parts, missing, corrupt and slow
 * ones among them, and videos, audio files and documents, of both file formats: v1 files, which are only an address, and
 * 0.x files, which `v0/files/by_ids` knows. Post 10 has one picture of each format and post 19 reposts it. The pictures of posts and
 * people are [pictures]'; Ada and Bo have one, Cy's is missing and Fay's is slow.
 *
 * The profiles: everyone in [PEOPLE] has one, whose counts are those of the lists behind them. Fixture Ada has
 * [ADA_FOLLOWERS] followers, three pages of them, [ADA_TAGS] tags, two pages, a bio, a status, links of every kind and
 * [ADA_COLLECTIONS] collections, which are in no feed but hers. The nameless author has no name, bio, links, tags, followers or anything else but
 * a post. The author without a profile is the pubky this Nexus does not know: 404.
 *
 * The articles: post 24 is a v1 one with a cover of its own, every kind of markdown and pictures in its body; post 31 a 0.x one, of kind `long`, with a long
 * title, whose first attachment is its cover, and which post 22 quotes; post 38 is malformed; the outsider's says it has no cover. The collections, all
 * Ada's: a 0.x one with a description and a cover, reposted by post 40; a v1 one with a cover; one whose cover is on another host; and a malformed one.
 *
 * The filters: reach picks from the people [VIEWER] follows (Ada and Bo) and is friends with (Ada), or adds
 * [OUTSIDE_POSTS] posts of an author nobody follows; popularity orders by tags, replies and reposts together, so post 5 comes first,
 * and pages by offset; and the feed's plain posts from [KINDS_FROM] on take turns at being an image, a video, a link, a
 * file, an article or a note, their text saying which. The collections are listed only when they are asked for. The
 * viewer's own posts are one repost, so Me with any content but posts is empty.
 *
 * With [withProtected] (the debug app) the feed also holds what is blurred and hidden, [PROTECTED_POSTS] posts between the others: after the
 * first post, a post the moderation account flagged, a repost of it, a flagged post with pictures and a file by an author who is flagged too
 * ([GIL]), another post of theirs that is not flagged, a repost of a collection of theirs that is, and a flagged article; and after post 12, [MUTED_POSTS] posts
 * in a row by an author the viewer muted ([MO], [SyntheticViewerPolicy]), more than a page, then a repost of one of them.
 *
 * With [withLongArticles] (the debug app) three articles as long as an article may be follow post 3: one of [LONG_ARTICLE_LENGTH] characters of
 * text, one of [LONG_ARTICLE_ITEMS] short list items, and one that shows its [LONG_ARTICLE_FILES] pictures [LONG_ARTICLE_PICTURES] times.
 *
 * What is known of web links, and their pictures, is [links]'. With [withLinks] (the debug app) three posts follow post 15: a link to a page
 * with a title and a picture, a link to a picture, and one that nothing is known of.
 *
 * Hot: [SyntheticHot] has the tags and people of every reach and timeframe, and the posts are the feed's most popular ones. What is hot of all
 * time takes [SLOW] times as long as anything else, so that another choice can overtake it.
 *
 * Search finds the feed's posts by their text, people by the start of their name and labels by theirs; tags are carried as the posts say, and the
 * hot topics of [SyntheticHot] by all. A search for [SLOW_SEARCH] takes [SLOW] times as long.
 *
 * The viewer's notifications are [SyntheticNotifications]'.
 * People to follow, for tags, are those Search finds with any of them. Whom somebody follows is what it knew at first, so nobody but [VIEWER]
 * and the people of the feed follows anyone; a pubky it does not know, as a new account's, it goes on not knowing when asked to index it.
 *
 * What fails and what changes is [script]'s: by default the third older-page request fails once, so the page error and
 * its retry can be seen, and every first-page request after the first finds one new post on top, so a refresh shows what
 * it brought and that the post being read stays in place, and the first request for a later page of replies, and the first for a later page of
 * people or of a profile's tags, fails. Tests and the debug launch extras (`DebugPubkyApplication`)
 * change it.
 */
class SyntheticNexus(
    /** When the newest post was indexed, in epoch milliseconds; every timestamp of the feed counts from it. */
    origin: Long = System.currentTimeMillis(),
    /** How long each answer takes, so loading states can be seen; 0 in tests. */
    private val latencyMillis: Long = DEFAULT_LATENCY_MILLIS,
    val script: Script = Script(),
    /** Whether the feed holds moderated posts and posts by a muted author. */
    private val withProtected: Boolean = false,
    /** Whether the feed holds the three longest articles ([LONG_ARTICLES]). */
    private val withLongArticles: Boolean = false,
    /** Whether the feed holds a post for each kind of link preview. */
    private val withLinks: Boolean = false,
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
        /** The next this-many requests for a profile fail. */
        failProfiles: Int = 0,
        /** The ordinals (1 is the first) of the requests for later pages of people or of a profile's tags that fail. */
        val failListPages: Set<Int> = setOf(1),
        /**
         * The next this-many first-page requests for another filter than the default fail; not for Me, which asks for what
         * the viewer's profile does.
         */
        failFilters: Int = 0,
        /** The next this-many requests for hot tags or active people fail. */
        failHot: Int = 0,
        /** The next this-many requests of a search fail; a search for a text makes three. */
        failSearch: Int = 0,
        /** The next this-many requests for the newest notifications fail. */
        failNotifications: Int = 0,
        /** The ordinals (1 is the first) of the requests for older notifications that fail. */
        val failNotificationPages: Set<Int> = setOf(1),
        /** The next this-many requests for people to follow fail, for tags or without. */
        failSuggestions: Int = 0,
    ) {
        val notificationsToFail = AtomicInteger(failNotifications)
        val notificationPageRequests = AtomicInteger(0)

        /** While set, older notifications are answered once it is over; the request is counted at once. */
        @Volatile
        var holdNotificationPages: Job? = null

        val suggestionsToFail = AtomicInteger(failSuggestions)
        val searchesToFail = AtomicInteger(failSearch)
        val hotToFail = AtomicInteger(failHot)
        val filtersToFail = AtomicInteger(failFilters)
        val firstPagesToFail = AtomicInteger(failFirstPages)
        val olderPageRequests = AtomicInteger(0)
        val postsToFail = AtomicInteger(failPosts)
        val repliesToFail = AtomicInteger(failReplies)
        val replyPageRequests = AtomicInteger(0)
        val profilesToFail = AtomicInteger(failProfiles)
        val listPageRequests = AtomicInteger(0)
    }

    private val base: Long = origin

    /** What the others did that concerns the viewer. */
    val notifications = SyntheticNotifications(origin)

    /** Every attachment of every post by its URI, filled as the posts below are built. */
    private val files = LinkedHashMap<String, SyntheticFile>()

    /** Where the pictures of posts and people come from. */
    val pictures = SyntheticPictures(latencyMillis, ::pictureAt)

    /** Where the videos and audio files of posts come from. */
    val media = SyntheticMedia(latencyMillis, { isOffline }) { path -> fileAt(path)?.extension }

    /** Where the previews of web links come from. */
    val links = SyntheticLinks(latencyMillis) { isOffline }

    private val feed: List<NexusPost> = buildFeed().let { posts ->
        val more = (if (withProtected) protectedPosts() else emptyList()) + (if (withLongArticles) longArticles() else emptyList()) +
            if (withLinks) linkPosts() else emptyList()
        if (more.isEmpty()) posts else (posts + more).sortedByDescending { it.details.indexedAt }
    }

    private val outside: List<NexusPost> = outsidePosts()

    /** Posts that arrived after the first first-page request, newest first. */
    private var arrived: List<NexusPost> = emptyList()
    private var firstPageRequests = 0

    /** How many replies and reposts of a post were [index]ed, by its composite id. */
    private val newReplies = HashMap<String, Long>()
    private val newReposts = HashMap<String, Long>()
    private val postsById: Map<String, NexusPost> = withReplies(feed + deletedOriginal() + collections() + outside + flaggedCollections()).associateBy { it.details.compositeId }

    /** Replies by the URI of the post they answer, oldest first. */
    private val repliesByParent: Map<String, List<NexusPost>> = postsById.values
        .filter { it.relationships.replied != null }
        .sortedBy { it.details.indexedAt }
        .groupBy { checkNotNull(it.relationships.replied) }

    private val people: Map<String, Author> = PEOPLE.associateBy { it.id }

    /** What a profile has said since it was [indexProfile]d, by its id, and how often it was. */
    private val newProfiles = ConcurrentHashMap<String, Pair<Author, Long>>()

    /** The composite ids of the whole feed as it stands, newest first: posts that arrived with refreshes, then the rest. */
    val compositeIds: List<String>
        get() = currentFeed().map { it.details.compositeId }

    /** The composite ids [filter] lists for the viewer, in order. */
    fun listedIds(filter: FeedFilter): List<String> = filter.query(VIEWER.id).let { query ->
        val posts = if (query.source == StreamSource.AUTHOR) {
            sorted(authored(query.authorId.orEmpty(), query.source.wire, query.kind), query.sorting.wire)
        } else {
            tagged(listed(query.source.wire, query.kind, query.sorting.wire), query.tags)
        }
        posts.map { it.details.compositeId }
    }

    /** The composite ids of the replies to the post [compositeId], oldest first. */
    fun replyIds(compositeId: String): List<String> =
        repliesTo(find(compositeId)?.details?.uri).map { it.details.compositeId }

    /** The composite ids an author's [source] stream holds, newest first: the Posts, Replies or Collections tab. */
    fun authorIds(author: Author, source: String = "author", kind: String? = null): List<String> =
        authored(author.id, source, kind).map { it.details.compositeId }

    /** The pubkys of the people [source] (`followers`, `following`, `friends`) names around [author], in order. */
    fun peopleIds(author: Author, source: String): List<String> = related(author, source).map { it.id }

    /** The attachments of the post [compositeId], in order. */
    fun filesOf(compositeId: String): List<SyntheticFile> = find(compositeId)?.details?.attachments.orEmpty().map(files::getValue)

    /** Every request answered, in order. Read it under its own lock: requests are added from other threads. */
    val requests: MutableList<NexusHttpRequest> = java.util.Collections.synchronizedList(mutableListOf())

    /** Without a network: every request fails, those for pictures, videos and audio files too, and none is counted as answered. */
    var isOffline: Boolean
        get() = pictures.isOffline
        set(value) {
            pictures.isOffline = value
        }

    override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
        if (isOffline) throw IOException("synthetic: offline")
        requests += request
        if (latencyMillis > 0) delay(latencyMillis)
        val url = URI(request.url)
        val path = url.rawPath.removePrefix("/")
        return when (path) {
            "v1/stream/posts" -> query(url).let {
                when (it["source"]) {
                    "post_replies" -> replies(it)
                    "author", "author_replies" -> authorStream(it)
                    else -> stream(it)
                }
            }
            "v1/stream/posts/keys" -> keys(query(url))
            "v1/stream/users" -> query(url).let { if (it["source"] == "influencers") activePeople(it) else userStream(it) }
            "v1/tags/hot" -> hotTags(query(url))
            "v1/search/users/by_tags" -> peopleTagged(query(url))
            "v1/search/posts/by_content" -> postsWith(query(url))
            "v1/stream/users/ids" -> starterPack(query(url))
            "v1/stream/users/by_ids" -> users(ids(request, "user_ids"), viewerIn(request))
            "v1/stream/posts/by_ids" -> posts(ids(request, "post_ids"))
            // Like Nexus, it knows nothing of v1 files.
            "v0/files/by_ids" -> ok(ListSerializer(NexusFileDetails.serializer()), ids(request, "uris").mapNotNull { files[it]?.details })
            else -> when {
                path.startsWith(POST_PATH) && path.endsWith("/tags") -> postTags(path.removePrefix(POST_PATH).removeSuffix("/tags").replace('/', ':'), query(url))
                path.startsWith(POST_PATH) -> view(path.removePrefix(POST_PATH).replace('/', ':'))
                path == "$USER_PATH${VIEWER.id}/notifications" -> notifications(query(url))
                path.startsWith(USER_PATH) -> profile(path.removePrefix(USER_PATH), query(url))
                path.startsWith(NAME_SEARCH_PATH) -> search(path.removePrefix(NAME_SEARCH_PATH), query(url)) { it.name.orEmpty() }
                path.startsWith(TAG_SEARCH_PATH) -> labels(URLDecoder.decode(path.removePrefix(TAG_SEARCH_PATH), "UTF-8"), query(url))
                path.startsWith(ID_SEARCH_PATH) -> search(path.removePrefix(ID_SEARCH_PATH), query(url)) { it.id }
                else -> NOT_FOUND
            }
        }
    }

    /** The picture at a path of the CDN: `static/avatar/…`, and `files/…` under the route of its format. */
    private fun pictureAt(path: String): SyntheticPicture? {
        val avatar = path.removePrefix("/static/avatar/")
        if (avatar != path) return (newProfiles[avatar]?.first ?: people[avatar])?.avatar
        return fileAt(path)?.picture
    }

    /** The attachment at a path of the CDN, whatever the variant. */
    private fun fileAt(path: String): SyntheticFile? {
        val isLegacy = path.startsWith("/static/files/")
        val file = path.substringAfter("/static/files/").substringBeforeLast('/')
        return files.values.firstOrNull { it.isLegacy == isLegacy && it.path == file }
    }

    private fun view(compositeId: String): NexusHttpResponse {
        if (script.postsToFail.failsNext()) throw IOException("synthetic post failure")
        return find(compositeId)?.let { ok(NexusPost.serializer(), it) } ?: NOT_FOUND
    }

    private fun postTags(compositeId: String, query: Map<String, String>): NexusHttpResponse {
        val post = find(compositeId) ?: return NOT_FOUND
        val tags = if (compositeId == compositeId(CY, MANY_TAGS_POST)) MANY_TAGS else post.tags
        return tagPage(tags, query)
    }

    private fun tagPage(tags: List<NexusTag>, query: Map<String, String>): NexusHttpResponse {
        val skip = query["skip_tags"]?.toIntOrNull() ?: 0
        if (skip > 0) failListPage()
        return ok(ListSerializer(NexusTag.serializer()), tags.drop(skip).take(query["limit_tags"]?.toIntOrNull() ?: PAGE))
    }

    private fun replies(query: Map<String, String>): NexusHttpResponse {
        val end = query["end"]?.toLongOrNull()
        if (end != null) {
            if (script.replyPageRequests.incrementAndGet() in script.failReplyPages) throw IOException("synthetic reply page failure")
        } else if (script.repliesToFail.failsNext()) {
            throw IOException("synthetic replies failure")
        }
        return replyPage(query)?.let { ok(ListSerializer(NexusPost.serializer()), it) } ?: NOT_FOUND
    }

    /** The page of replies [query] asks for; null when there is no such post. */
    private fun replyPage(query: Map<String, String>): List<NexusPost>? {
        val end = query["end"]?.toLongOrNull()
        val parent = find("${query["author_id"]}:${query["post_id"]}") ?: return null
        return repliesTo(parent.details.uri).filter { end == null || it.details.indexedAt >= end }.take(query["limit"]?.toIntOrNull() ?: PAGE)
    }

    /** Where the last reply of a page is. No post here reports another time than its place, so a feed never asks. */
    private fun keys(query: Map<String, String>): NexusHttpResponse {
        if (query["source"] != "post_replies") return NOT_FOUND
        return ok(NexusPostKeys.serializer(), NexusPostKeys(replyPage(query)?.lastOrNull()?.details?.indexedAt))
    }

    /** The replies to the post at [uri], oldest first: those of the feed, then those that were [index]ed. */
    private fun repliesTo(uri: String?): List<NexusPost> = repliesByParent[uri].orEmpty().map(::counted) +
        indexed().filter { uri != null && compositeIdAt(it.relationships.replied) == compositeIdAt(uri) }.sortedBy { it.details.indexedAt }

    private suspend fun notifications(query: Map<String, String>): NexusHttpResponse {
        val start = query["start"]?.toLongOrNull()
        val fails = if (start == null) script.notificationsToFail.failsNext() else script.notificationPageRequests.incrementAndGet() in script.failNotificationPages
        if (start != null) script.holdNotificationPages?.join()
        if (fails) throw IOException("synthetic notifications failure")
        return NexusHttpResponse(200, notifications.page(start, query["limit"]?.toIntOrNull() ?: PAGE).encodeToByteArray())
    }

    private fun profile(path: String, query: Map<String, String>): NexusHttpResponse {
        val person = people[path.substringBefore('/')]
        if (path.endsWith("/tags")) {
            return tagPage(person?.let(::tagsOf).orEmpty(), query)
        }
        if (script.profilesToFail.failsNext()) throw IOException("synthetic profile failure")
        return person?.let { ok(NexusUser.serializer(), user(it, query["viewer_id"])) } ?: NOT_FOUND
    }

    /** The ids of the people whose [key] starts with what was typed, in any case, in the order of [key]. */
    private fun search(typed: String, query: Map<String, String>, key: (Author) -> String): NexusHttpResponse {
        if (script.searchesToFail.failsNext()) throw IOException("synthetic search failure")
        val prefix = URLDecoder.decode(typed, "UTF-8")
        val found = people.values.filter { key(it).startsWith(prefix, ignoreCase = true) }.sortedBy { key(it).lowercase(Locale.ROOT) }
        return ok(ListSerializer(String.serializer()), found.take(query["limit"]?.toIntOrNull() ?: PAGE).map { it.id })
    }

    private fun userStream(query: Map<String, String>): NexusHttpResponse {
        val skip = query["skip"]?.toIntOrNull() ?: 0
        if (skip > 0) failListPage()
        val listed = people[query["user_id"]]?.let { related(it, query["source"].orEmpty()) }.orEmpty()
        return ok(ListSerializer(NexusUser.serializer()), listed.drop(skip).take(query["limit"]?.toIntOrNull() ?: PAGE).map { user(it, query["viewer_id"]) })
    }

    private suspend fun labels(prefix: String, query: Map<String, String>): NexusHttpResponse {
        startSearch(prefix)
        val known = SyntheticHot.LABELS + MANY_TAGS.map { it.label } + postsById.values.flatMap { post -> post.tags.map { it.label } }
        val found = known.distinct().filter { it.startsWith(prefix) }.sorted()
        return ok(ListSerializer(String.serializer()), found.take(query["limit"]?.toIntOrNull() ?: PAGE))
    }

    /** The people with all of the tags; those who apply the hot ones also carry them. */
    private suspend fun peopleTagged(query: Map<String, String>): NexusHttpResponse {
        startSearch()
        val labels = query["tags"].orEmpty().split(',')
        val found = people.values.filter { person -> labels.all { person.carries(it) } }
        return hits("user_id", found.map { it.id }, query)
    }

    private fun Author.carries(label: String) = tagsOf(this).any { it.label == label } || (label in SyntheticHot.LABELS && this in SyntheticHot.TAGGERS)

    /** The ids of the people with any of the tags whom the viewer does not follow. */
    private fun starterPack(query: Map<String, String>): NexusHttpResponse {
        if (script.suggestionsToFail.failsNext()) throw IOException("synthetic suggestions failure")
        val labels = query["tags"].orEmpty().split(',')
        val found = people.values.filter { person -> person.id != query["viewer_id"] && !isFollowed(person, query["viewer_id"]) && labels.any { person.carries(it) } }
        return ok(ListSerializer(String.serializer()), found.take(query["limit"]?.toIntOrNull() ?: PAGE).map { it.id })
    }

    private fun isFollowed(person: Author, viewer: String?) = person in (if (viewer == null) VIEWER else people[viewer])?.let(FOLLOWS::get).orEmpty()

    private suspend fun postsWith(query: Map<String, String>): NexusHttpResponse {
        val text = query["q"].orEmpty()
        startSearch(text)
        return hits("post_key", foundIds(text), query)
    }

    /** The composite ids of the feed's posts whose text has [text], newest first. */
    fun foundIds(text: String): List<String> =
        currentFeed().filter { it.details.deleted != true && text.lowercase(Locale.ROOT) in it.details.content.lowercase(Locale.ROOT) }.map { it.details.compositeId }

    /** Answers after its time, which for [SLOW_SEARCH] is [SLOW] times as long, or fails. */
    private suspend fun startSearch(text: String? = null) {
        if (text.equals(SLOW_SEARCH, ignoreCase = true)) delay(latencyMillis * (SLOW - 1))
        if (script.searchesToFail.failsNext()) throw IOException("synthetic search failure")
    }

    private fun hits(name: String, ids: List<String>, query: Map<String, String>): NexusHttpResponse {
        val hits = buildJsonArray {
            ids.take(query["limit"]?.toIntOrNull() ?: PAGE).forEachIndexed { index, id ->
                addJsonObject {
                    put(name, id)
                    put("score", 1.0 / (index + 1))
                }
            }
        }
        return NexusHttpResponse(200, hits.toString().encodeToByteArray())
    }

    private suspend fun hotTags(query: Map<String, String>): NexusHttpResponse {
        // Search asks without one: the tags of all time, at once and out of the script's reach.
        val timeframe = if ("timeframe" in query) hot(query) else HotTimeframe.ALL_TIME
        return ok(ListSerializer(NexusHotTag.serializer()), SyntheticHot.tags(query["reach"], timeframe).take(query["limit"]?.toIntOrNull() ?: PAGE))
    }

    private suspend fun activePeople(query: Map<String, String>): NexusHttpResponse {
        // Hot asks for those around somebody, whatever the reach.
        if ("user_id" !in query && script.suggestionsToFail.failsNext()) throw IOException("synthetic suggestions failure")
        val timeframe = hot(query)
        return ok(ListSerializer(NexusUser.serializer()), SyntheticHot.people(query["reach"], timeframe).take(query["limit"]?.toIntOrNull() ?: PAGE).map { user(it, query["viewer_id"]) })
    }

    /** The timeframe [query] is about, once its time is up; or its failure. */
    private suspend fun hot(query: Map<String, String>): HotTimeframe {
        val timeframe = SyntheticHot.timeframe(query["timeframe"])
        if (timeframe == HotTimeframe.ALL_TIME) delay(latencyMillis * (SLOW - 1))
        if (script.hotToFail.failsNext()) throw IOException("synthetic hot failure")
        return timeframe
    }

    private fun failListPage() {
        if (script.listPageRequests.incrementAndGet() in script.failListPages) throw IOException("synthetic list page failure")
    }

    /** A page of what one author wrote. It neither fails nor finds new posts: Home's stream alone is scripted. */
    private fun authorStream(query: Map<String, String>): NexusHttpResponse {
        val posts = sorted(authored(query["author_id"].orEmpty(), query["source"].orEmpty(), query["kind"]), query["sorting"])
        return ok(ListSerializer(NexusPost.serializer()), posts.drop(startOf(query, posts)).take(query["limit"]?.toIntOrNull() ?: PAGE))
    }

    private fun authored(author: String, source: String, kind: String?): List<NexusPost> {
        val all = if (source == "author_replies" || kind == COLLECTION) postsById.values else currentFeed() + outside
        return all.filter { post ->
            post.details.author == author && post.details.deleted != true &&
                (post.relationships.replied != null) == (source == "author_replies") &&
                post.isOf(kind)
        }.sortedByDescending { it.details.indexedAt }
    }

    /** What a stream of [source] (`wot`, `following`, `friends`, `all`) holds of [kind], in the order [sorting] asks for. */
    private fun listed(source: String, kind: String?, sorting: String?): List<NexusPost> {
        val all = currentFeed() + postsById.values.filter { it.details.kind == COLLECTION } + if (source == "all") outside else emptyList()
        val authors = if (source == "following" || source == "friends") related(VIEWER, source).map { it.id } else null
        return sorted(all.filter { it.isOf(kind) && (authors == null || it.details.author in authors) }, sorting)
    }

    /** Those of [posts] with all of [labels]. A hot topic is on every one, so that there is a list long enough to page. */
    private fun tagged(posts: List<NexusPost>, labels: List<String>): List<NexusPost> =
        posts.filter { post -> labels.all { label -> label.startsWith(SyntheticHot.TOPIC) || post.tags.any { it.label == label } } }

    /** Without a [kind], everything but collections. */
    private fun NexusPost.isOf(kind: String?): Boolean = if (kind == null) details.kind != COLLECTION else details.kind == kind || (kind == ARTICLE && details.kind == "long")

    private fun sorted(posts: List<NexusPost>, sorting: String?): List<NexusPost> {
        val newestFirst = posts.sortedByDescending { it.details.indexedAt }
        return if (sorting == "total_engagement") newestFirst.sortedByDescending { with(it.counts) { tags + replies + reposts } } else newestFirst
    }

    private fun related(person: Author, source: String): List<Author> {
        val following = FOLLOWS[person].orEmpty()
        val followers = PEOPLE.filter { person in FOLLOWS[it].orEmpty() }
        return when (source) {
            "followers" -> followers
            "following" -> following
            "friends" -> following.filter { it in followers }
            else -> emptyList()
        }
    }

    private fun find(compositeId: String): NexusPost? =
        postsById[compositeId]?.let(::counted) ?: currentFeed().firstOrNull { it.details.compositeId == compositeId }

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
        } else if ((query["source"] != "wot" || query["sorting"] != "timeline" || "kind" in query) && script.filtersToFail.failsNext()) {
            throw IOException("synthetic filter failure")
        } else if ("tags" !in query) {
            arrive()
        }
        val shown = tagged(listed(query["source"].orEmpty(), query["kind"], query["sorting"]), query["tags"]?.split(',').orEmpty())
        return ok(ListSerializer(NexusPost.serializer()), shown.drop(startOf(query, shown)).take(limit))
    }

    /** Where in [posts], newest first, the page [query] asks for starts: at its offset, or [OVERLAP] posts before its cursor. */
    private fun startOf(query: Map<String, String>, posts: List<NexusPost>): Int {
        query["skip"]?.toIntOrNull()?.let { return it }
        val start = query["start"]?.toLongOrNull() ?: return 0
        val next = posts.indexOfFirst { it.details.indexedAt <= start }.let { if (it < 0) posts.size else it }
        return maxOf(0, next - OVERLAP)
    }

    @Synchronized
    private fun currentFeed(): List<NexusPost> = (arrived + feed).map(::counted)

    @Synchronized
    private fun indexed(): List<NexusPost> = arrived.map(::counted)

    /** [post] with the replies and reposts that were [index]ed after it. */
    @Synchronized
    private fun counted(post: NexusPost): NexusPost {
        val id = post.details.compositeId
        if (id !in newReplies && id !in newReposts) return post
        val counts = post.counts
        return post.copy(counts = counts.copy(replies = counts.replies + (newReplies[id] ?: 0), reposts = counts.reposts + (newReposts[id] ?: 0)))
    }

    /**
     * Nexus has indexed [post], which is in the feed from now on, or in the thread of the post it answers, and counted on that one and on the
     * post it reposts: for tests, as nothing in the app sends it any.
     */
    @Synchronized
    fun index(post: NexusPost) {
        compositeIdAt(post.relationships.replied)?.takeIf { find(it) != null }?.let { newReplies.merge(it, 1L, Long::plus) }
        compositeIdAt(post.relationships.reposted)?.takeIf { find(it) != null }?.let { newReposts.merge(it, 1L, Long::plus) }
        arrived = listOf(post) + arrived
    }

    /** Nexus has indexed [person]'s profile anew, as it is here: for tests and in the place of what the app or another client stored. */
    fun indexProfile(person: Author) {
        newProfiles.compute(person.id) { _, before -> person to (before?.second ?: 0) + 1 }
    }

    /** The post at an address of either layout: the app writes the v1 one. */
    private fun compositeIdAt(uri: String?): String? = uri?.let { NexusRepository.compositeIds(listOf(it)).firstOrNull() }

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

    private fun users(ids: List<String>, viewer: String?): NexusHttpResponse =
        ok(ListSerializer(NexusUser.serializer()), ids.distinct().mapNotNull { people[it]?.let { person -> user(person, viewer) } })

    private fun posts(ids: List<String>): NexusHttpResponse =
        ok(ListSerializer(NexusPost.serializer()), ids.mapNotNull(::find))

    private fun <T> ok(serializer: kotlinx.serialization.KSerializer<T>, value: T): NexusHttpResponse =
        NexusHttpResponse(200, NexusClient.json.encodeToString(serializer, value).encodeToByteArray())

    private fun query(url: URI): Map<String, String> =
        url.rawQuery.orEmpty().split('&').filter { '=' in it }.associate {
            val (name, value) = it.split('=', limit = 2)
            // The app sends a plus sign as it is; a form's decoder would take it for a space.
            name to URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        }

    private fun ids(request: NexusHttpRequest, field: String): List<String> {
        val body = request.body?.decodeToString() ?: return emptyList()
        return NexusClient.json.parseToJsonElement(body).jsonObject[field]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
    }

    private fun viewerIn(request: NexusHttpRequest): String? =
        request.body?.decodeToString()?.let { NexusClient.json.parseToJsonElement(it).jsonObject["viewer_id"]?.jsonPrimitive?.contentOrNull }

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
            kind: String = NOTE,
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
                kind = kind,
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
            // In paragraphs, so that at any width the words that are not links stand clear of those that are.
            "Hello pk:${CY.id}, in **bold**.\n\nSome `code #literal` for #synthetic readers.\n\nhttps://www.example.com/a/page?of=links",
            tags = listOf("links" to 1),
        )
        add(
            ADA,
            "Two pictures, one of each file format.",
            attachments = listOf(picture(ADA), picture(ADA, legacy = true)),
            reposts = 1,
        )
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
            val kind = if (number < KINDS_FROM) NOTE else KINDS[(number - KINDS_FROM) % KINDS.size]
            // The first of them reposts the post with two pictures, in words of its own.
            add(
                author,
                articleOf(number, author)
                    ?: if (number == 40) "" else if (kind == NOTE) "Synthetic post $number of $POST_COUNT." else "Synthetic $kind post $number of $POST_COUNT.",
                kind = if (number == 31) "long" else kind,
                attachments = attachmentsOf(number, author),
                reposted = when {
                    number < KINDS_FROM -> postUri(ADA, 10)
                    number == 22 -> postUri(BO, 31)
                    number == 40 -> postUri(ADA, COLLECTIONS_FROM + 1)
                    else -> null
                },
                tags = if (number % 4 == 0) listOf("fixtures" to number % 5 + 1) else emptyList(),
                replies = number % 3,
                reposts = number % 2,
            )
        }
        // As a post view does, it carries the first tags and counts all.
        posts[MANY_TAGS_POST - 1] = posts[MANY_TAGS_POST - 1].let { post ->
            val counts = post.counts.copy(tags = MANY_TAGS.sumOf { it.taggersCount }, uniqueTags = MANY_TAGS.size.toLong())
            post.copy(tags = MANY_TAGS.take(TAGS_IN_USER_VIEW), counts = counts)
        }
        return posts
    }

    /** The content of the feed's three article posts; null for the others. */
    private fun articleOf(number: Int, author: Author): String? = when (number) {
        24 -> article("A synthetic article in the v1 layout", ARTICLE_BODY, cover = picture(author, SyntheticPicture.WIDE))
        31 -> article(
            "A synthetic article of the 0.x layout with a title far too long for one line of a card, so that it wraps",
            "# Skipped by the excerpt\n\nThe first paragraph of a 0.x article. Its cover is its first attachment.\n\nThe second paragraph.",
        )
        38 -> """{"title":"A synthetic article without a body"}"""
        else -> null
    }

    /** An article's envelope; without [cover] it says nothing about one, as 0.x ones do. */
    private fun article(title: String, body: String, cover: String? = null): String = buildJsonObject {
        put("title", title)
        put("body", body)
        if (cover != null) put("cover_image", cover)
    }.toString()

    /** The attachments of the posts from [KINDS_FROM] on: every image, video and file post has some, and some notes. */
    private fun attachmentsOf(number: Int, author: Author): List<String>? = when (number) {
        20 -> listOf(picture(author, SyntheticPicture.WIDE))
        21 -> listOf(file(author, "mp4"))
        // Shown in its body, as slots 0 and 1.
        24 -> listOf(picture(author), picture(author, SyntheticPicture.TALL, legacy = true))
        31 -> listOf(picture(author, legacy = true))
        23 -> listOf(file(author, "pdf"), file(author, "pdf", legacy = true))
        25 -> listOf(picture(author, SyntheticPicture.SLOW))
        26 -> listOf(picture(author, SyntheticPicture.MISSING))
        27 -> listOf(picture(author, SyntheticPicture.TALL, legacy = true))
        28 -> listOf(file(author, "mp4", legacy = true), picture(author))
        30 -> listOf(file(author, "mp3"), file(author, "mp3", legacy = true))
        32 -> listOf(picture(author, SyntheticPicture.CORRUPT))
        33 -> listOf(picture(author, SyntheticPicture.TRANSPARENT), picture(author, legacy = true), picture(author, SyntheticPicture.MISSING))
        34 -> List(5) { picture(author) }
        35 -> listOf(file(author, "mp4"), picture(author, SyntheticPicture.TALL), picture(author, SyntheticPicture.WIDE), picture(author))
        37 -> listOf(file(author, "pdf", legacy = true))
        39 -> listOf(picture(author, SyntheticPicture.TRANSPARENT, legacy = true))
        41 -> List(6) { picture(author, legacy = it % 2 == 1) }
        42 -> listOf(file(author, "mp4", legacy = true))
        else -> null
    }

    private fun picture(owner: Author, picture: SyntheticPicture = SyntheticPicture.PLAIN, legacy: Boolean = false): String =
        file(owner, "png", legacy, picture)

    /** A new attachment; its URI. */
    private fun file(owner: Author, extension: String, legacy: Boolean = false, picture: SyntheticPicture? = null): String {
        val file = SyntheticFile(owner, files.size + 1, extension, picture, legacy)
        files[file.uri] = file
        return file.uri
    }

    private fun deletedOriginal(): NexusPost =
        post(BO, postId(DELETED_ORIGINAL), base - POST_COUNT * STEP_MILLIS * 2, "", deleted = true, replies = 1)

    /** Ada's collections, older than every post of the feed. */
    private fun collections(): List<NexusPost> = listOf(
        """{"name":"Synthetic collection 1","description":"Two invented posts, in the 0.x layout.",""" +
            """"items":["${postUri(ADA, 1)}","${postUri(BO, 9)}"],"cover_image":"${picture(ADA, legacy = true)}"}""",
        """{"name":"Synthetic collection 2, in the v1 layout and with a name too long for its line",""" +
            """"items":[{"uri":"${postUri(ADA, 1)}","note":"Not shown."}],"cover_image":"${picture(ADA, SyntheticPicture.WIDE)}"}""",
        """{"name":"Synthetic collection 3","items":[],"cover_image":"https://pictures.example.com/cover.png"}""",
        """{"description":"A synthetic collection without a name."}""",
    ).mapIndexed { index, content ->
        post(
            author = ADA,
            id = postId(COLLECTIONS_FROM + index + 1),
            indexedAt = base - (POST_COUNT * 3 + index + 1) * STEP_MILLIS,
            content = content,
            tags = if (index == 0) listOf("gathered" to 2) else emptyList(),
            kind = COLLECTION,
        )
    }

    private fun protectedPosts(): List<NexusPost> {
        val flagged = listOf(
            post(
                author = ADA,
                id = postId(MODERATED),
                indexedAt = 0,
                content = "$HIDDEN_TEXT, by pk:${DEE.id}: https://hidden.example.com/page",
            ).flagged(),
            post(BO, postId(MODERATED_REPOST), 0, "My words about a post that is moderated.", reposted = postUri(ADA, MODERATED)),
            post(
                author = GIL,
                id = postId(MODERATED_MEDIA),
                indexedAt = 0,
                content = HIDDEN_TEXT,
                attachments = listOf(picture(GIL), picture(GIL, SyntheticPicture.WIDE), file(GIL, "pdf")),
            ).flagged(),
            post(GIL, postId(UNFLAGGED), 0, "A post that is not moderated, by an author whose picture is."),
            post(CY, postId(MODERATED_COLLECTION_REPOST), 0, "", reposted = postUri(GIL, MODERATED_COLLECTION)),
            post(
                author = GIL,
                id = postId(MODERATED_ARTICLE),
                indexedAt = 0,
                content = article("$HIDDEN_TEXT in a title", "$HIDDEN_TEXT at https://hidden.example.com/article", cover = picture(GIL)),
                kind = "article",
            ).flagged(),
        )
        val muted = (1..MUTED_POSTS).map { post(MO, postId(MUTED_FROM + it), 0, "Synthetic post $it by a muted author.") } +
            post(BO, postId(MUTED_REPOST), 0, "", reposted = postUri(MO, MUTED_FROM + 1))
        return after(1, flagged) + after(12, muted)
    }

    private fun longArticles(): List<NexusPost> = after(
        3,
        LONG_ARTICLES.map { (number, body) ->
            post(
                author = BO,
                id = postId(number),
                indexedAt = 0,
                content = article("A synthetic article that is as long as one may be, number ${number - LONG_TEXT + 1}", body, cover = picture(BO, SyntheticPicture.WIDE)),
                tags = listOf("long-read" to 1),
                attachments = if (number == LONG_PICTURES) List(LONG_ARTICLE_FILES) { picture(BO) } else null,
                kind = ARTICLE,
            )
        },
    )

    private fun linkPosts(): List<NexusPost> = after(
        15,
        listOf(
            post(ADA, postId(LINK_TO_PAGE), 0, "An invented page: ${SyntheticLinks.PAGE}"),
            post(BO, postId(LINK_TO_PICTURE), 0, "An invented picture: ${SyntheticLinks.PICTURE}"),
            post(CY, postId(LINK_TO_NOTHING), 0, "A page nothing is known of: ${SyntheticLinks.UNKNOWN}"),
        ),
    )

    /** [posts] in order between post [number] of the feed and the next one. */
    private fun after(number: Int, posts: List<NexusPost>): List<NexusPost> = posts.mapIndexed { index, post ->
        post.copy(details = post.details.copy(indexedAt = base - number * STEP_MILLIS - (index + 1) * STEP_MILLIS / (posts.size + 1)))
    }

    private fun flaggedCollections(): List<NexusPost> = if (!withProtected) {
        emptyList()
    } else {
        listOf(
            post(
                author = GIL,
                id = postId(MODERATED_COLLECTION),
                indexedAt = base - POST_COUNT * 3 * STEP_MILLIS,
                content = """{"name":"$HIDDEN_TEXT","description":"$HIDDEN_TEXT","items":["${postUri(ADA, 1)}"],"cover_image":"${picture(GIL)}"}""",
                kind = COLLECTION,
            ).flagged(),
        )
    }

    private fun NexusPost.flagged(): NexusPost = copy(tags = listOf(MODERATION_TAG), counts = counts.copy(tags = 1, uniqueTags = 1))

    /** What only the reach All lists: one post of each kind but collections, between the feed's newest posts. */
    private fun outsidePosts(): List<NexusPost> = KINDS.distinct().mapIndexed { index, kind ->
        post(
            author = OUTSIDER,
            id = postId(OUTSIDE_FROM + index + 1),
            indexedAt = base - STEP_MILLIS / 2 - index * STEP_MILLIS,
            content = if (kind == ARTICLE) {
                """{"title":"A synthetic article from outside your network","body":"It says it has no cover.","cover_image":null}"""
            } else {
                "A synthetic $kind from outside your network."
            },
            attachments = when (kind) {
                "image" -> listOf(picture(OUTSIDER))
                "video" -> listOf(file(OUTSIDER, "mp4"))
                "file" -> listOf(file(OUTSIDER, "pdf"))
                ARTICLE -> listOf(picture(OUTSIDER))
                else -> null
            },
            kind = kind,
        )
    }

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
        kind: String = NOTE,
    ): NexusPost = NexusPost(
        details = NexusPostDetails(
            id = id,
            content = content,
            indexedAt = indexedAt,
            author = author.id,
            kind = kind,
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

    /** As [viewer] sees them; [VIEWER] when nobody asks. */
    private fun user(person: Author, viewer: String?): NexusUser {
        val tags = tagsOf(person)
        val (profile, times) = newProfiles[person.id] ?: (person to 0L)
        return NexusUser(
            details = NexusUserDetails(
                id = person.id,
                name = profile.name,
                bio = profile.bio,
                links = profile.links.map { (title, url) -> NexusUserLink(title, url) },
                status = profile.status,
                image = profile.avatar?.let { "pubky://${person.id}/pub/pubky.app/files/SYNTHETICAVA" },
                indexedAt = base + times,
            ),
            counts = NexusUserCounts(
                tagged = PEOPLE.sumOf { other -> tagsOf(other).count { person.id in it.taggers } }.toLong(),
                tags = tags.sumOf { it.taggersCount },
                uniqueTags = tags.size.toLong(),
                posts = authored(person.id, "author", null).size.toLong(),
                replies = authored(person.id, "author_replies", null).size.toLong(),
                collections = authored(person.id, "author", COLLECTION).size.toLong(),
                following = related(person, "following").size.toLong(),
                followers = related(person, "followers").size.toLong(),
                friends = related(person, "friends").size.toLong(),
            ),
            tags = tags.take(TAGS_IN_USER_VIEW),
            relationship = NexusUserRelationship(
                following = isFollowed(person, viewer),
                followedBy = (viewer ?: VIEWER.id) in FOLLOWS[person].orEmpty().map { it.id },
            ),
        )
    }

    /** Most tagged first, as Nexus orders them. */
    private fun tagsOf(person: Author): List<NexusTag> = when (person) {
        ADA -> (1..ADA_TAGS).map { number ->
            val taggers = maxOf(1, 8 - number)
            tag(String.format(Locale.ROOT, "trait-%02d", number), FANS.take(taggers))
        }
        BO -> listOf(tag("sample", listOf(ADA, UNINDEXED)))
        GIL -> listOf(MODERATION_TAG)
        else -> emptyList()
    }

    private fun tag(label: String, taggers: List<Author>) =
        NexusTag(label = label, taggers = taggers.map { it.id }, taggersCount = taggers.size.toLong())

    /**
     * An invented account: [id] reads as made up even shortened, and is one the data model accepts as a key's text form, so that it
     * can be followed: 52 characters of z-base32, the last one `y` or `o`.
     */
    class Author(
        val id: String,
        val name: String,
        val bio: String = "",
        /** Titles and addresses. */
        val links: List<Pair<String, String>> = emptyList(),
        val status: String? = null,
        /** Null for a profile without a picture. */
        val avatar: SyntheticPicture? = null,
    )

    companion object {
        /** Synthetic answers come from here only; `.invalid` never resolves (RFC 6761), so nothing can reach a host. */
        val CONFIGURATION = NexusConfiguration(
            nexusUrl = "https://synthetic-nexus.invalid",
            cdnUrl = "https://synthetic-nexus.invalid/static",
        )

        /** The cache directory of the synthetic feed, under the app's cache directory, apart from real accounts'. */
        const val CACHE_DIRECTORY_NAME = "nexus-cache-synthetic"

        /** The disk cache of its pictures, beside it. */
        const val PICTURE_DIRECTORY_NAME = "pictures-synthetic"

        const val POST_COUNT = 42
        const val PAGE = 10
        const val OVERLAP = 2

        /** How many replies post [LONG_THREAD_POST] of the feed has: a first page of 50 and a short second one. */
        const val LONG_THREAD = 62
        const val LONG_THREAD_POST = 5
        const val STEP_MILLIS = 7 * 60 * 1000L
        const val DEFAULT_LATENCY_MILLIS = 600L
        const val SLOW = 5

        /** The text whose search is slow. */
        const val SLOW_SEARCH = "fixture"
        private const val DELETED_ORIGINAL = 900
        private const val MISSING_ORIGINAL = 901
        private const val ARRIVED_FROM = 1000
        private const val REPLIES_FROM = 5000
        private const val REPLY_STEP_MILLIS = 1000L
        private const val POST_PATH = "v1/post/"
        private const val USER_PATH = "v1/user/"
        private const val NAME_SEARCH_PATH = "v1/search/users/by_name/"
        private const val TAG_SEARCH_PATH = "v1/search/tags/by_prefix/"
        private const val ID_SEARCH_PATH = "v1/search/users/by_id/"
        private const val NOTE = "note"
        private const val COLLECTION = "collection"
        private const val ARTICLE = "article"

        /** The kinds the feed's posts take in turn from [KINDS_FROM] on: seven, so that each of the three authors has every one. */
        private val KINDS = listOf("image", "video", "link", "file", ARTICLE, NOTE, NOTE)
        const val KINDS_FROM = 20
        private const val OUTSIDE_FROM = 700
        const val OUTSIDE_POSTS = 6

        // The posts of [withProtected], for [postId].
        const val MODERATED = 601
        const val MODERATED_REPOST = 602
        const val MODERATED_MEDIA = 603
        const val UNFLAGGED = 604
        const val MODERATED_COLLECTION_REPOST = 605
        const val MODERATED_COLLECTION = 606
        const val MODERATED_ARTICLE = 607
        const val MUTED_FROM = 620
        const val MUTED_POSTS = 14
        const val MUTED_REPOST = 640
        const val PROTECTED_POSTS = 6 + MUTED_POSTS + 1

        /** Starts the text of every moderated post: nothing may show or say it before the reader asks. */
        const val HIDDEN_TEXT = "Hidden synthetic words"

        /** The real moderation account's tag, so the app's own rules decide. */
        private val MODERATION_TAG = with(ModerationRules.PRODUCTION) { NexusTag(label = labels.first(), taggers = listOf(moderatorId), taggersCount = 1) }
        const val COLLECTIONS_FROM = 800
        private const val TAGS_IN_USER_VIEW = 5

        /** Ada's followers: the three others who follow her and [FANS]. Three pages of ten, the last one short. */
        const val ADA_FOLLOWERS = 23

        /** Ada's tags: a page of 20 and a short second one. */
        const val ADA_TAGS = 23
        const val ADA_COLLECTIONS = 4

        /** The post of Cy's with more tags than a page has: a page of 20 and a short second one. The first is the viewer's too. */
        const val MANY_TAGS_POST = 13
        private val MANY_TAGS by lazy {
            (1..23).map { number ->
                val taggers = if (number == 1) AUTHORS.take(3) else (AUTHORS - VIEWER).take(maxOf(1, 4 - number))
                NexusTag(label = String.format(Locale.ROOT, "theme-%02d", number), taggers = taggers.map { it.id }, taggersCount = taggers.size.toLong())
            }
        }
        private val NOT_FOUND = NexusHttpResponse(404, ByteArray(0))
        private const val ARRIVAL_STEP_MILLIS = 1000L

        /** Every kind of block, links that say where they lead and one that does not, and pictures: the post's own, and one on another host. */
        val ARTICLE_BODY = """
            The first paragraph of an *invented* article, by **nobody**,
            on two lines of its source. More at [the docs](https://docs.example.com/start).

            ## A list, a quote and code

            - A bullet
              - One inside it
            1. A first step
            2. A second, see [example.com](https://other.example.com/x)

            > Words that are somebody else's.

            ```
            val answer = 42 // #notatag
            ```

            ![A synthetic picture](attachment:0)

            ---

            ### The end

            ![](attachment:1)

            ![Elsewhere](https://pictures.example.com/a.png)

            Thanks for reading, #synthetic readers.
        """.trimIndent()

        // The posts of [withLinks], for [postId].
        const val LINK_TO_PAGE = 661
        const val LINK_TO_PICTURE = 662
        const val LINK_TO_NOTHING = 663

        // The posts of [withLongArticles], for [postId].
        const val LONG_TEXT = 651
        const val LONG_LIST = 652
        const val LONG_PICTURES = 653

        /** The most an article may hold ([app.pubky.posttext.ArticleMarkdown.MAX_BODY_CODE_POINTS]). */
        const val LONG_ARTICLE_LENGTH = 50_000
        const val LONG_ARTICLE_ITEMS = 10_000
        const val LONG_ARTICLE_PICTURES = 2_000
        const val LONG_ARTICLE_FILES = 40

        /** Their bodies, by the number of their post. */
        val LONG_ARTICLES: Map<Int, String> by lazy {
            mapOf(
                LONG_TEXT to generateSequence(1) { it + 1 }.map { number ->
                    if (number % 8 == 1) {
                        "## Part ${number / 8 + 1}"
                    } else {
                        "Paragraph $number of an **invented** article, with [a link](https://docs.example.com/$number) and " +
                            "a few more words, so that it takes several lines of a phone's screen. ".repeat(4).trim()
                    }
                }.runningFold(StringBuilder()) { text, part -> text.append(part).append("\n\n") }
                    .first { it.length >= LONG_ARTICLE_LENGTH }.substring(0, LONG_ARTICLE_LENGTH),
                LONG_LIST to "- a\n".repeat(LONG_ARTICLE_ITEMS),
                LONG_PICTURES to (0 until LONG_ARTICLE_PICTURES).joinToString("\n\n") { "![](attachment:${it % LONG_ARTICLE_FILES})" },
            )
        }

        private fun pubky(tag: String): String = "synthetic" + "x".repeat(52 - 9 - tag.length) + tag

        val VIEWER = Author(pubky("sefy"), "Synthetic Viewer")
        val ADA = Author(
            pubky("aday"),
            "Fixture Ada",
            bio = "An **invented** profile. Friends with pk:${pubky("cycy")}; more at https://ada.example.com/about",
            links = listOf(
                "Website" to "https://ada.example.com/",
                "" to "https://untitled.example.com/page",
                "A friend here" to "https://pubky.app/profile/${pubky("bobo")}",
                "Mail" to "mailto:ada@example.com",
                "Never shown" to "javascript:alert(1)",
            ),
            status = "working",
            avatar = SyntheticPicture.PLAIN,
        )
        val BO = Author(pubky("bobo"), "Sample Bo", avatar = SyntheticPicture.PLAIN)
        val CY = Author(pubky("cycy"), "Placeholder Cy", avatar = SyntheticPicture.MISSING)

        /** Mentioned, never an author: the name is known only once it is looked up. */
        val DEE = Author(pubky("deey"), "Mentioned Dee")

        /** Nobody follows them: their posts are in the reach All only. */
        val OUTSIDER = Author(pubky("fayo"), "Outsider Fay", avatar = SyntheticPicture.SLOW)
        /** Flagged by the moderation account, so their picture is blurred. */
        val GIL = Author(pubky("gigy"), "Flagged Gil", avatar = SyntheticPicture.PLAIN)

        /** Muted by the viewer ([SyntheticViewerPolicy]). */
        val MO = Author(pubky("momo"), "Muted Mo", avatar = SyntheticPicture.PLAIN)
        val NAMELESS = Author(pubky("nony"), "")

        /** Has posts but no profile: users/by_ids leaves it out. */
        val UNINDEXED = Author(pubky("gony"), "")

        private val AUTHORS = listOf(VIEWER, ADA, BO, CY, NAMELESS, DEE)
        /** They follow and tag Ada, and nothing else. */
        private val FANS = "abcdefghijkmnopqrstu".mapIndexed { index, letter -> Author(pubky("fa${letter}y"), "Synthetic Follower ${index + 1}") }

        /** Everyone with a profile. */
        val PEOPLE = AUTHORS + OUTSIDER + GIL + MO + FANS

        /** Whom each person follows. */
        private val FOLLOWS: Map<Author, List<Author>> =
            mapOf(VIEWER to listOf(ADA, BO), ADA to listOf(BO, CY, VIEWER), BO to listOf(ADA), CY to listOf(ADA, BO)) +
                FANS.associateWith { listOf(ADA) }

        private val AUTHORS_WITH_NAMES = listOf(ADA, BO, CY)

        /** Every post's id starts with it; no homeserver would give a post such an id. */
        const val ID_PREFIX = "SYNTHETIC"

        fun postId(index: Int): String = String.format(Locale.ROOT, "$ID_PREFIX%04d", index)

        fun postUri(author: Author, index: Int): String = "pubky://${author.id}/pub/pubky.app/posts/${postId(index)}"

        fun compositeId(author: Author, index: Int): String = "${author.id}:${postId(index)}"
    }
}

/** The synthetic viewer's settings, fixed: the blur is on, as it is for everyone at first, and [SyntheticNexus.MO] is muted. */
object SyntheticViewerPolicy : ViewerPolicy {
    override val blursModerated: Boolean = true
    override val mutedAuthors: Set<String> = setOf(SyntheticNexus.MO.id)
}
