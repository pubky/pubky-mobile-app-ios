package app.pubky.debug

import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.UserStreamSource
import app.pubky.posttext.InAppLinkResolver
import app.pubky.posttext.PostContentParser
import app.pubky.posttext.PostLink
import app.pubky.posttext.TextStyleMark
import app.pubky.profile.ProfileTab
import kotlinx.coroutines.test.runTest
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
        val source = syntheticHomeFeed(root, nexus)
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
        val feed = syntheticHomeFeed(folder.root, source())
        assertNotEquals(NexusCache.DIRECTORY_NAME, feed.cacheDirectory.name)
        assertEquals(folder.root, feed.cacheDirectory.parentFile)
        assertTrue(URI(SyntheticNexus.CONFIGURATION.nexusUrl).host.endsWith(".invalid"))
        assertTrue(URI(SyntheticNexus.CONFIGURATION.cdnUrl).host.endsWith(".invalid"))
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
        assertEquals(TextStyleMark.entries.toSet(), runs.flatMap { it.marks }.toSet())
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
    fun everyRequestIsAnsweredWithoutLeavingTheSource() = runTest(timeout = 10.seconds) {
        val nexus = source()
        repository(nexus).fetchTimeline(FeedFilter(), SyntheticNexus.VIEWER.id)
        assertTrue(nexus.requests.isNotEmpty())
        assertTrue(nexus.requests.all { URI(it.url).host == "synthetic-nexus.invalid" })
    }
}
