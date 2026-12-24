package app.pubky.debug

import app.pubky.feeds.CustomFeed
import app.pubky.moderation.ModerationRules
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.HotFilter
import app.pubky.nexus.HotTimeframe
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusPolicy
import app.pubky.nexus.NexusFilesByIdsBody
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTag
import app.pubky.nexus.SocialUri
import app.pubky.nexus.TimelinePost
import app.pubky.nexus.UserStreamSource
import app.pubky.pictures.PictureUrls
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.ArticleMarkdown
import app.pubky.posttext.InAppLinkResolver
import app.pubky.posttext.PostContentParser
import app.pubky.posttext.PostLink
import app.pubky.posttext.TextStyleMark
import app.pubky.profile.ProfileTab
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import kotlin.time.Duration.Companion.seconds

/**
 * The debug build's synthetic feed, through the real client, repository and cache: what Home's journeys rely on.
 * Debug-only (`src/testDebug/`), as the source is.
 */
class SyntheticNexusTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val now = 1_800_000_000_000L

    /** Home's reads over [nexus], as the debug build wires them, with the cache activated for the synthetic viewer. */
    private suspend fun repository(nexus: SyntheticNexus, root: File = folder.root, now: Long = this.now): NexusRepository {
        val source = syntheticHomeFeed(root, nexus, CrateRulesV1MediaNames)
        val repository = NexusRepository(
            client = NexusClient(source.transport),
            endpoints = NexusEndpoints(source.configuration),
            v1MediaNames = source.v1MediaNames,
            cache = NexusCache(source.cacheDirectory, now = { now }),
        )
        return NexusReader(source.viewer, repository).read { activated, _ -> activated }
    }

    private fun source(script: SyntheticNexus.Script = SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 0)) =
        SyntheticNexus(origin = now, latencyMillis = 0, script = script)

    @Test
    fun itsCacheIsNotTheOneRealAccountsUseAndItsHostNeverResolves() {
        val feed = syntheticHomeFeed(folder.root, source(), CrateRulesV1MediaNames)
        assertNotEquals(NexusCache.DIRECTORY_NAME, feed.cacheDirectory.name)
        assertEquals(folder.root, feed.cacheDirectory.parentFile)
        assertTrue(URI(SyntheticNexus.CONFIGURATION.nexusUrl).host.endsWith(".invalid"))
        assertTrue(URI(SyntheticNexus.CONFIGURATION.cdnUrl).host.endsWith(".invalid"))
    }

    /** What Home's tabs show in the debug build. */
    @Test
    fun theSavedFeedsOfTheScriptedHomeserverHavePosts() {
        val feeds = ScriptedWrites.FEEDS.map { (id, json) -> checkNotNull(CustomFeed.parse("$id.json", json)) }
        assertEquals(listOf("Bitcoin", "Pubky"), feeds.map { it.name })
        for (feed in feeds) assertTrue(feed.name, source().listedIds(feed.filter).isNotEmpty())
    }

    @Test
    fun pagesOverlapByTwoAndTheLastIsShort() = runTest(timeout = 10.seconds) {
        val nexus = source()
        val repository = repository(nexus)
        val viewer = SyntheticNexus.VIEWER.id
        var last = repository.fetchTimeline(FeedFilter(), viewer).posts
        assertEquals(nexus.compositeIds.take(10), last.map { it.id })

        val seen = last.map { it.id }.toMutableList()
        var pages = 0
        while (true) {
            val page = repository.fetchMoreTimeline(FeedFilter(), viewer, before = last.last().details.indexedAt, skip = seen.size).posts
            pages += 1
            assertEquals("each older page repeats the two posts before its cursor", seen.takeLast(2), page.take(2).map { it.id })
            seen += page.map { it.id }.filter { it !in seen }
            if (page.size < SyntheticNexus.PAGE) break
            last = page
        }
        assertEquals(nexus.compositeIds, seen)
        assertEquals(SyntheticNexus.POST_COUNT, seen.size)
        assertEquals(5, pages)
    }

    @Test
    fun theNotificationsHaveEveryTypeOneThatIsMalformedAndAPageThatFailsOnce() = runTest(timeout = 10.seconds) {
        val nexus = source(SyntheticNexus.Script(failNotifications = 1))
        val repository = repository(nexus)
        val viewer = SyntheticNexus.VIEWER.id
        assertTrue(runCatching { repository.fetchNotifications(viewer) }.exceptionOrNull() is NexusException.Network)
        val first = repository.fetchNotifications(viewer)
        assertEquals("one is malformed", first.returned - 1, first.items.size)
        assertEquals(SyntheticNotifications.FIRST_PAGE, first.items.size)
        assertEquals(SyntheticNotifications.NEW, first.items.count { it.timestamp > nexus.notifications.readUntil })

        val all = first.items.toMutableList()
        assertTrue(runCatching { repository.fetchNotifications(viewer, start = all.last().timestamp) }.exceptionOrNull() is NexusException.Network)
        do {
            val page = repository.fetchNotifications(viewer, start = all.last().timestamp)
            all += page.items
        } while (page.returned == NexusPolicy.NOTIFICATIONS_PER_PAGE)
        assertEquals(SyntheticNotifications.COUNT - 1, all.distinctBy { it.id }.size)
        val known = setOf(
            "follow", "unfollow", "lost_friend", "new_friend", "tag_post", "tag_profile", "untag_profile", "untag_post", "reply", "repost",
            "mention", "post_deleted", "post_edited",
        )
        assertEquals(known + "synthetic_type", all.mapTo(HashSet()) { it.body.type })
    }

    @Test
    fun scriptedFailuresAreNetworkFailuresAndNewPostsArriveOnTop() = runTest(timeout = 10.seconds) {
        val nexus = source(SyntheticNexus.Script(failFirstPages = 1, failOlderPages = setOf(1), newPostsPerRefresh = 1))
        val repository = repository(nexus)
        val viewer = SyntheticNexus.VIEWER.id

        assertTrue(runCatching { repository.fetchTimeline(FeedFilter(), viewer) }.exceptionOrNull() is NexusException.Network)
        val first = repository.fetchTimeline(FeedFilter(), viewer).posts
        assertEquals("a failed request finds nothing new", nexus.compositeIds.take(10), first.map { it.id })
        assertTrue(
            runCatching { repository.fetchMoreTimeline(FeedFilter(), viewer, before = first.last().details.indexedAt, skip = 10) }
                .exceptionOrNull() is NexusException.Network,
        )

        val refreshed = repository.fetchTimeline(FeedFilter(), viewer).posts.map { it.id }
        assertEquals(nexus.compositeIds.take(10), refreshed)
        assertEquals("one new post on top", first.map { it.id }.take(9), refreshed.drop(1))
    }

    @Test
    fun aProcessStartedAfterMidnightPagesOnFromTheCachedPageWithoutAGap() = runTest(timeout = 10.seconds) {
        val root = folder.newFolder("cache")
        val beforeMidnight = 1_798_675_140_000L // 2026-12-30T23:59:00Z
        val afterMidnight = beforeMidnight + 2 * 60_000
        val script = { SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 0) }
        val viewer = SyntheticNexus.VIEWER.id

        // The first process caches the first page just before midnight, then dies.
        val first = SyntheticNexus(origin = syntheticOrigin(root, beforeMidnight), latencyMillis = 0, script = script())
        val cached = repository(first, root, beforeMidnight).fetchTimeline(FeedFilter(), viewer).posts

        // The next one starts after midnight, shows that cached page and pages on from its cursor.
        val origin = syntheticOrigin(root, afterMidnight)
        assertEquals("the origin is kept while the cache exists", beforeMidnight, origin)
        val second = SyntheticNexus(origin = origin, latencyMillis = 0, script = script())
        val page = repository(second, root, afterMidnight)
            .fetchMoreTimeline(FeedFilter(), viewer, before = cached.last().details.indexedAt, skip = cached.size).posts

        assertEquals("the page repeats the cached page's last two posts: no gap", cached.takeLast(2).map { it.id }, page.take(2).map { it.id })
        assertEquals(second.compositeIds.subList(8, 18), page.map { it.id })
    }

    @Test
    fun withoutACacheTheFeedStartsAgainFromNow() {
        val root = folder.newFolder("fresh")
        assertEquals(1_000L, syntheticOrigin(root, 1_000L))
        assertEquals("no cache directory yet: the recorded origin does not apply", 2_000L, syntheticOrigin(root, 2_000L))
    }

    @Test
    fun itsPostsShowEveryKindOfTextAndLinkOnlyToReservedDomains() = runTest(timeout = 10.seconds) {
        val nexus = source()
        val texts = repository(nexus).fetchPosts(nexus.compositeIds, SyntheticNexus.VIEWER.id).posts
            .map { PostContentParser.parse(it.details.content) }
        val runs = texts.flatMap { it.runs }
        assertEquals("a note is an article's only", TextStyleMark.entries.toSet() - TextStyleMark.NOTE, runs.flatMap { it.marks }.toSet())
        val links = runs.mapNotNull { it.link }
        assertTrue(links.any { it is PostLink.Tag } && links.any { it is PostLink.Post })
        assertTrue(texts.flatMap { it.mentionedPubkys }.containsAll(listOf(SyntheticNexus.CY.id, SyntheticNexus.DEE.id, SyntheticNexus.UNINDEXED.id)))
        val hosts = links.filterIsInstance<PostLink.External>().map { it.url.host }
        assertTrue(hosts.isNotEmpty())
        assertEquals(emptyList<String>(), hosts.filterNot { ".$it".endsWith(".example.com") })
    }

    @Test
    fun everyPostHasTheRepliesItCountsAndTheLongThreadHasASecondPage() = runTest(timeout = 10.seconds) {
        val nexus = source(SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 0, failReplyPages = emptySet()))
        val repository = repository(nexus)
        val viewer = SyntheticNexus.VIEWER.id
        val deletedParent = SyntheticNexus.compositeId(SyntheticNexus.BO, 900)
        for (id in nexus.compositeIds + deletedParent) {
            val (author, postId) = id.split(':')
            val post = repository.fetchPost(author, postId, viewer)
            val replies = repository.fetchReplies(author, postId, viewer).posts.toMutableList()
            if (replies.size == 50) replies += repository.fetchMoreReplies(author, postId, viewer, after = replies.last().details.indexedAt).posts
            assertEquals(id, post.post.counts.replies.toInt(), replies.map { it.id }.distinct().size)
            assertTrue(id, replies.all { it.details.indexedAt > post.details.indexedAt })
            assertEquals(replies.sortedBy { it.details.indexedAt }, replies)
        }
        val (author, postId) = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.LONG_THREAD_POST).split(':')
        val first = repository.fetchReplies(author, postId, viewer).posts.first()
        assertEquals(2, repository.fetchReplies(first.details.author, first.details.id, viewer).posts.size)
    }

    @Test
    fun aDetailItsRepliesAndAPageOfRepliesFailOnceWhenTheScriptSaysSo() = runTest(timeout = 10.seconds) {
        val repository = repository(source(SyntheticNexus.Script(failPosts = 1, failReplies = 1, failReplyPages = setOf(1))))
        val (author, postId) = SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.LONG_THREAD_POST).split(':')
        val viewer = SyntheticNexus.VIEWER.id
        val reads = listOf<suspend () -> Unit>(
            { repository.fetchPost(author, postId, viewer) },
            { repository.fetchReplies(author, postId, viewer) },
            { repository.fetchMoreReplies(author, postId, viewer, after = 0) },
        )
        for (read in reads) {
            assertTrue(runCatching { read() }.exceptionOrNull() is NexusException.Network)
            read()
        }
    }

    @Test
    fun everyProfileHasTheListsItCounts() = runTest(timeout = 10.seconds) {
        val nexus = source(SyntheticNexus.Script(failListPages = emptySet(), failOlderPages = emptySet(), newPostsPerRefresh = 0))
        val repository = repository(nexus)
        val viewer = SyntheticNexus.VIEWER.id
        for (person in SyntheticNexus.PEOPLE) {
            val counts = repository.fetchUser(person.id, viewer).counts
            for (tab in ProfileTab.entries) {
                val listed = tab.userSource?.let { source ->
                    collect { skip -> repository.fetchMoreUsers(source, person.id, viewer, skip).let { it.items.map { user -> user.details.id } to it.returned } }
                } ?: tab.filter(person.id)?.takeIf { tab != ProfileTab.OVERVIEW }?.let { filter ->
                    var page = repository.fetchTimeline(filter, viewer)
                    val ids = page.posts.mapTo(LinkedHashSet()) { it.id }
                    while (page.returned == SyntheticNexus.PAGE) {
                        page = repository.fetchMoreTimeline(filter, viewer, page.posts.last().details.indexedAt, ids.size)
                        ids += page.posts.map { it.id }
                    }
                    ids.toList()
                } ?: if (tab == ProfileTab.TAGGED) {
                    collect { skip -> repository.fetchUserTags(person.id, viewer, skip).let { it.items.map { tag -> tag.label } to it.returned } }
                } else {
                    continue
                }
                assertEquals("${person.name} $tab", tab.count(counts), listed.distinct().size.toLong())
            }
        }
        val ada = repository.fetchUser(SyntheticNexus.ADA.id, viewer)
        assertEquals(SyntheticNexus.ADA_FOLLOWERS.toLong(), ada.counts.followers)
        assertEquals(SyntheticNexus.ADA_TAGS.toLong(), ada.counts.uniqueTags)
        assertEquals(SyntheticNexus.ADA_COLLECTIONS.toLong(), ada.counts.collections)
        assertEquals(0L, repository.fetchUser(SyntheticNexus.NAMELESS.id, viewer).counts.followers)
        assertTrue(
            runCatching { repository.fetchUser(SyntheticNexus.UNINDEXED.id, viewer) }.exceptionOrNull() is NexusException.NotFound,
        )
    }

    /** The crate builds a post only for, and in answer to, an author whose pubky could be a key's: z-base-32, with the last four bits empty. */
    @Test
    fun theViewerCanWriteAndEveryPostCanBeAnsweredAndReposted() {
        val key = Regex("[ybndrfg8ejkmcpqxot1uwisza345h769]{51}[yo]")
        val authors = SyntheticNexus(now, latencyMillis = 0, withProtected = true, withLongArticles = true).compositeIds.map { it.substringBefore(':') }.toSet()
        assertTrue(authors.containsAll(listOf(SyntheticNexus.NAMELESS.id, SyntheticNexus.UNINDEXED.id)))
        assertEquals(emptyList<String>(), (authors + SyntheticNexus.VIEWER.id + SyntheticNexus.OUTSIDER.id).filterNot(key::matches))
    }

    @Test
    fun everyoneItNamesHasAPubkyAProfileCanBeOpenedFor() {
        val named = SyntheticNexus.PEOPLE.map { it.id } + source().compositeIds.map { it.substringBefore(':') }
        assertTrue(SyntheticNexus.UNINDEXED.id in named)
        assertEquals(emptyList<String>(), named.filterNot(InAppLinkResolver::isPubky))
    }

    /** Every page of [page], which gives a page's items and how many Nexus returned for the offset it is given. */
    private suspend fun collect(page: suspend (Int) -> Pair<List<String>, Int>): List<String> {
        val all = mutableListOf<String>()
        while (true) {
            val (items, returned) = page(all.size)
            all += items
            if (returned == 0) return all
        }
    }

    @Test
    fun aProfileAndAPageOfPeopleFailOnceWhenTheScriptSaysSo() = runTest(timeout = 10.seconds) {
        val repository = repository(source(SyntheticNexus.Script(failProfiles = 1, failListPages = setOf(1))))
        val ada = SyntheticNexus.ADA.id
        val viewer = SyntheticNexus.VIEWER.id
        val reads = listOf<suspend () -> Unit>(
            { repository.fetchUser(ada, viewer) },
            { repository.fetchMoreUsers(UserStreamSource.FOLLOWERS, ada, viewer, skip = 10) },
        )
        for (read in reads) {
            assertTrue(runCatching { read() }.exceptionOrNull() is NexusException.Network)
            read()
        }
    }

    @Test
    fun aProfilesPostsNeitherUseUpHomesFailuresNorBringNewPosts() = runTest(timeout = 10.seconds) {
        val nexus = source(SyntheticNexus.Script(failFirstPages = 1, failOlderPages = setOf(1), newPostsPerRefresh = 1))
        val repository = repository(nexus)
        val filter = FeedFilter(author = SyntheticNexus.ADA.id)
        val before = nexus.compositeIds
        val page = repository.fetchTimeline(filter, SyntheticNexus.VIEWER.id).posts
        repository.fetchMoreTimeline(filter, SyntheticNexus.VIEWER.id, page.last().details.indexedAt, page.size)
        assertEquals(before, nexus.compositeIds)
        assertEquals(nexus.authorIds(SyntheticNexus.ADA).take(10), page.map { it.id })
        assertTrue(runCatching { repository.fetchTimeline(FeedFilter(), SyntheticNexus.VIEWER.id) }.exceptionOrNull() is NexusException.Network)
    }

    @Test
    fun everyChoiceOfTheFilterDrawerListsSomethingOfItsOwn() = runTest(timeout = 10.seconds) {
        val nexus = source()
        val repository = repository(nexus)
        val viewer = SyntheticNexus.VIEWER.id
        suspend fun answered(filter: FeedFilter): List<String> {
            var page = repository.fetchTimeline(filter, viewer)
            val ids = page.posts.mapTo(LinkedHashSet()) { it.id }
            var returned = page.posts.size
            while (page.returned == SyntheticNexus.PAGE) {
                page = repository.fetchMoreTimeline(filter, viewer, page.posts.last().details.indexedAt, returned)
                returned += page.posts.size
                ids += page.posts.map { it.id }
            }
            assertEquals("$filter", nexus.listedIds(filter), ids.toList())
            return ids.toList()
        }

        assertEquals("the default is the whole feed", nexus.compositeIds, answered(FeedFilter()))
        val byReach = FeedReach.entries.map { answered(FeedFilter(reach = it)) }
        val byKind = FeedKind.entries.map { answered(FeedFilter(kind = it)) }
        val popular = answered(FeedFilter(sort = FeedSort.POPULARITY))
        for (lists in listOf(byReach, byKind)) {
            assertTrue(lists.all { it.isNotEmpty() })
            assertEquals("no two list the same", lists.size, lists.map { it.toSet() }.toSet().size)
        }
        assertEquals("popularity orders the same posts another way", nexus.compositeIds.toSet(), popular.toSet())
        assertEquals(SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.LONG_THREAD_POST), popular.first())
        for (reach in listOf(FeedReach.FOLLOWING, FeedReach.FRIENDS, FeedReach.ALL)) {
            for (kind in FeedKind.entries) assertTrue("$reach $kind", answered(FeedFilter(reach = reach, kind = kind)).isNotEmpty())
        }
        assertEquals(emptyList<String>(), answered(FeedFilter(reach = FeedReach.ME, kind = FeedKind.IMAGES)))
    }

    @Test
    fun aChangeToAnotherFilterFailsOnceWhenTheScriptSaysSo() = runTest(timeout = 10.seconds) {
        val repository = repository(source(SyntheticNexus.Script(failFilters = 1, newPostsPerRefresh = 0)))
        val viewer = SyntheticNexus.VIEWER.id
        repository.fetchTimeline(FeedFilter(), viewer)
        val friends = FeedFilter(reach = FeedReach.FRIENDS)
        assertTrue(runCatching { repository.fetchTimeline(friends, viewer) }.exceptionOrNull() is NexusException.Network)
        assertTrue(repository.fetchTimeline(friends, viewer).posts.isNotEmpty())
    }

    @Test
    fun hotIsAnsweredForEveryReachAndTimeframeAndFailsWhenTheScriptSaysSo() = runTest(timeout = 10.seconds) {
        val repository = repository(source(SyntheticNexus.Script(failHot = 1)))
        val viewer = SyntheticNexus.VIEWER.id
        assertTrue(runCatching { repository.fetchHotTags(HotFilter(), viewer) }.exceptionOrNull() is NexusException.Network)
        val filters = HotFilter.REACHES.flatMap { reach -> HotTimeframe.entries.map { HotFilter(reach, it) } }
        val tags = filters.associateWith { repository.fetchHotTags(it, viewer) }
        val people = filters.associateWith { repository.fetchHotUsers(it, viewer).map { user -> user.details.id } }
        assertEquals(NexusPolicy.HOT_TAGS to NexusPolicy.HOT_USERS, tags.getValue(HotFilter()).size to people.getValue(HotFilter()).size)
        assertEquals("no two filters have the same tags", filters.size, tags.values.toSet().size)
        val nothing = HotFilter(FeedReach.FRIENDS, HotTimeframe.TODAY)
        assertEquals("only friends today have nothing", listOf(nothing) to listOf(nothing), filters.filter { tags.getValue(it).isEmpty() } to filters.filter { people.getValue(it).isEmpty() })
    }

    /** The feed mixes both file formats, in posts and in the posts they repost. */
    @Test
    fun searchFindsTagsPeopleAndPostsAndFailsWhenTheScriptSaysSo() = runTest(timeout = 10.seconds) {
        val nexus = source(SyntheticNexus.Script(failOlderPages = emptySet(), newPostsPerRefresh = 0, failSearch = 1))
        val repository = repository(nexus)
        val viewer = SyntheticNexus.VIEWER.id
        suspend fun <T> read(ask: suspend (epoch: Long) -> T): T = NexusReader(viewer, repository).read { _, epoch -> ask(epoch) }
        assertTrue(runCatching { repository.searchTags("synth") }.exceptionOrNull() is NexusException.Network)
        assertEquals(listOf("synthetic"), repository.searchTags("synth"))
        assertEquals(listOf(SyntheticNexus.ADA.id), read { repository.searchUsersByName("fixture", viewer, it) }.map { it.id })
        val posts = read { repository.searchPosts("SYNTHETIC POST 2", viewer, it) }
        assertEquals(nexus.foundIds("synthetic post 2").take(10), posts.map { it.details.compositeId })
        assertTrue(posts.isNotEmpty())
        assertEquals(emptyList<TimelinePost>(), read { repository.searchPosts("a+b, of nothing", viewer, it) })
        assertEquals(3, read { repository.fetchSearchHotTags(viewer, it) }.size)

        // One label, two, and one that every post carries, so that its list has a second page.
        for (tags in listOf(listOf("synthetic"), listOf("synthetic", "pubky"), listOf("topic-08"))) {
            val filter = FeedFilter(reach = FeedReach.ALL, tags = tags)
            val listed = nexus.listedIds(filter)
            assertEquals("$tags", listed.take(SyntheticNexus.PAGE), read { repository.fetchTimeline(filter, viewer, it) }.posts.map { it.details.compositeId })
            if (tags.first().startsWith("topic")) assertTrue(listed.size > SyntheticNexus.PAGE)
        }
        assertEquals(3, read { repository.searchUsersByTags(listOf("synthetic"), viewer, it) }.size)
    }

    @Test
    fun everyAttachmentIsResolvedAndOnlyLegacyOnesAreLookedUp() = runTest(timeout = 10.seconds) {
        val nexus = source()
        val posts = repository(nexus).fetchPosts(nexus.compositeIds, SyntheticNexus.VIEWER.id).posts
        for (post in posts) {
            assertEquals(post.id, nexus.filesOf(post.id).map { it.uri to it.name }, post.attachments.map { it.uri to it.name })
        }
        val quote = posts.first { it.original?.attachments.orEmpty().isNotEmpty() }
        assertEquals("a reposted post's too", nexus.filesOf(SyntheticNexus.compositeId(SyntheticNexus.ADA, 10)).map { it.uri }, quote.original?.attachments?.map { it.uri })

        val all = posts.flatMap { nexus.filesOf(it.id) }
        assertEquals(setOf(true, false), all.map { it.isLegacy }.toSet())
        val lookups = synchronized(nexus.requests) { nexus.requests.filter { "files/by_ids" in it.url } }
        val asked = lookups.flatMap { NexusClient.json.decodeFromString(NexusFilesByIdsBody.serializer(), checkNotNull(it.body).decodeToString()).uris }
        assertEquals(all.filter { it.isLegacy }.map { it.uri }.toSet(), asked.toSet())
        assertEquals("no v1 address is looked up", emptyList<String>(), asked.filter(SocialUri::isV1Address))
    }

    @Test
    fun itsPicturesAreAnsweredHereAtTheAddressesTheAppBuildsAndTheMissingAndCorruptOnesFail() = runTest(timeout = 10.seconds) {
        val nexus = source()
        val urls = PictureUrls(SyntheticNexus.CONFIGURATION)
        fun answer(url: String): ByteArray? = runCatching {
            nexus.pictures.client.newCall(Request.Builder().url(url).build()).execute().use { it.body.bytes() }
        }.getOrNull()
        val posts: List<TimelinePost> = repository(nexus).fetchPosts(nexus.compositeIds, SyntheticNexus.VIEWER.id).posts
        val seen = mutableSetOf<SyntheticPicture>()
        for (post in posts) {
            for ((file, details) in nexus.filesOf(post.id).zip(post.attachments)) {
                val picture = file.picture ?: continue
                seen += picture
                val url = urls.attachment(details)
                assertTrue(url, urls.allows(url))
                assertEquals(url, !file.isLegacy, "/v1/static/files/" in url)
                val body = answer(url)
                assertEquals(url, picture == SyntheticPicture.MISSING, body == null)
                val isPng = body?.take(4) == listOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
                assertEquals(url, picture != SyntheticPicture.MISSING && picture != SyntheticPicture.CORRUPT, isPng)
            }
        }
        assertEquals(SyntheticPicture.entries.toSet(), seen)
        val avatars = repository(nexus).fetchPosts(nexus.compositeIds, SyntheticNexus.VIEWER.id).posts.mapNotNull { it.author }.distinctBy { it.id }
        assertTrue(answer(checkNotNull(urls.avatar(avatars.first { it.id == SyntheticNexus.ADA.id }))) != null)
        assertTrue(answer(checkNotNull(urls.avatar(avatars.first { it.id == SyntheticNexus.CY.id }))) == null)
    }

    @Test
    fun peopleAreFoundByTheStartOfTheirNameOrPubky() = runTest(timeout = 10.seconds) {
        val repository = repository(source())
        val gil = SyntheticNexus.GIL
        assertEquals(listOf(gil.id), repository.searchUserIdsByName("flagged g", 10))
        assertEquals(listOf(gil.id), repository.searchUserIdsById(gil.id.take(51), 10))
        assertEquals(10, repository.searchUserIdsByName("synthetic", 10).size)
        assertEquals(emptyList<String>(), repository.searchUserIdsByName("nobody", 10))
    }

    @Test
    fun everyRequestIsAnsweredWithoutLeavingTheSource() = runTest(timeout = 10.seconds) {
        val nexus = source()
        repository(nexus).fetchTimeline(FeedFilter(), SyntheticNexus.VIEWER.id)
        assertTrue(nexus.requests.isNotEmpty())
        assertTrue(nexus.requests.all { URI(it.url).host == "synthetic-nexus.invalid" })
    }

    @Test
    fun theLongestArticlesAreAsLongAsOneMayBeAndEachIsReadAsOne() = runTest(timeout = 10.seconds) {
        val nexus = SyntheticNexus(origin = now, latencyMillis = 0, withLongArticles = true)
        val ids = SyntheticNexus.LONG_ARTICLES.keys.map { SyntheticNexus.compositeId(SyntheticNexus.BO, it) }
        assertEquals("after post 3, in Home's first page", ids, nexus.compositeIds.subList(3, 6))
        val bodies = repository(nexus).fetchPosts(ids, SyntheticNexus.VIEWER.id).posts.map { checkNotNull(ArticleContent.parse(it.details.content)).body }
        assertEquals(SyntheticNexus.LONG_ARTICLES.values.toList(), bodies)
        assertEquals(SyntheticNexus.LONG_ARTICLE_LENGTH, bodies.maxOf { it.length })
        assertEquals(ArticleMarkdown.MAX_BODY_CODE_POINTS, SyntheticNexus.LONG_ARTICLE_LENGTH)
    }

    /** What the debug app adds for the blur and the mutes, judged by the app's own rules. */
    @Test
    fun theProtectedPostsAreFlaggedByTheRealRulesAndTheMutedOnesFillMoreThanAPage() = runTest(timeout = 10.seconds) {
        val nexus = SyntheticNexus(origin = now, latencyMillis = 0, script = SyntheticNexus.Script(newPostsPerRefresh = 0), withProtected = true)
        val repository = repository(nexus)
        val ids = nexus.compositeIds
        assertEquals(SyntheticNexus.POST_COUNT + SyntheticNexus.PROTECTED_POSTS, ids.size)
        val posts = repository.fetchPosts(ids, SyntheticNexus.VIEWER.id).posts
        fun flagged(tags: List<NexusTag>) = ModerationRules.PRODUCTION.isModerated(tags)
        assertEquals(
            listOf(
                SyntheticNexus.compositeId(SyntheticNexus.ADA, SyntheticNexus.MODERATED),
                SyntheticNexus.compositeId(SyntheticNexus.GIL, SyntheticNexus.MODERATED_MEDIA),
                SyntheticNexus.compositeId(SyntheticNexus.GIL, SyntheticNexus.MODERATED_ARTICLE),
            ),
            posts.filter { flagged(it.post.tags) }.map { it.id },
        )
        assertEquals("every hidden text is behind a flag", posts.filter { flagged(it.post.tags) }, posts.filter { SyntheticNexus.HIDDEN_TEXT in it.details.content })
        assertEquals(listOf("note", "collection"), posts.mapNotNull { it.original }.filter { flagged(it.post.tags) }.map { it.post.details.kind })
        assertEquals(setOf(SyntheticNexus.GIL.id), repository.moderatedUsers.flagged)

        val muted = ids.indices.filter { ids[it].startsWith(SyntheticNexus.MO.id) }
        assertEquals("in a row", (muted.first()..muted.last()).toList(), muted)
        assertTrue(muted.size > SyntheticNexus.PAGE)
        assertEquals(setOf(SyntheticNexus.MO.id), SyntheticViewerPolicy.mutedAuthors)
    }
}
