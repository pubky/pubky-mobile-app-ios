package app.pubky.bookmarks

import app.pubky.compose.FRIEND
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.VIEWER
import app.pubky.compose.nexusPost
import app.pubky.compose.uri
import app.pubky.home.FakeNexus
import app.pubky.nexus.FeedKind
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusBookmark
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.NexusUser
import app.pubky.nexus.TimelinePost
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.File

/** One login's [Bookmarks] over the service, a made-up homeserver that lists what it stores, and the real cache in [directory]. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class BookmarksRig(directory: File, test: TestScope, transport: NexusTransport = FakeNexus()) {
    val own = OwnPostsRig(directory, UnconfinedTestDispatcher(test.testScheduler), transport)
    val objects = FakeSocialObjects()
    val session = FakeSession(VIEWER).apply {
        listing = { prefix -> stored.keys.filter { it.startsWith(prefix) } }
        text = { stored[it] }
    }
    val holder = SessionHolder()
    val login: SessionLogin = holder.install(session)
    val service = BookmarkService(holder, login, objects)
    val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(test.testScheduler))
    val bookmarks = Bookmarks(service, own.reader, scope) { own.time }
    val sent get() = session.writes.map { it.url }

    /** The file that saves [post]. */
    fun urlOf(post: TimelinePost) = objects.bookmarkUrl(VIEWER, objects.postUrl(post.details.author, post.details.id))

    /** The homeserver has [compositeId] saved, as another client left it. */
    fun store(compositeId: String) {
        session.stored[objects.bookmarkUrl(VIEWER, uri(compositeId))] = "{}"
    }

    /** The viewer's profile is cached, with this many bookmarks. */
    suspend fun cacheProfile(bookmarks: Long) {
        val user = NexusClient.json.decodeFromString(NexusUser.serializer(), Fixtures.userJson(VIEWER, "Viewer"))
        val counted = user.copy(counts = user.counts.copy(bookmarks = bookmarks))
        own.reader.read { _, epoch -> own.cache.write(Key.userView(VIEWER, VIEWER), NexusUser.serializer(), counted, epoch) }
    }

    fun onTop(kind: FeedKind = FeedKind.ALL, loaded: List<TimelinePost> = emptyList()): List<String> =
        bookmarks.onTop(Bookmarks.bookmarksFilter(kind), loaded).map { it.details.id }
}

internal fun TimelinePost.savedAccordingToNexus() = copy(post = post.copy(bookmark = NexusBookmark("legacy", indexedAt = 1)))

internal fun friendsPost(id: String, kind: String = "short") = nexusPost(id, author = FRIEND, kind = kind)

internal fun bookmarksTest(directory: File, transport: NexusTransport = FakeNexus(), body: suspend TestScope.(BookmarksRig) -> Unit) = runTest {
    val rig = BookmarksRig(directory, this, transport)
    try {
        body(rig)
    } finally {
        rig.scope.cancel()
    }
}
