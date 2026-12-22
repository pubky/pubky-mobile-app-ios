package app.pubky.nexus

import app.pubky.moderation.ModerationRules
import app.pubky.nexus.Fixtures.AUTHOR_A
import app.pubky.nexus.Fixtures.AUTHOR_B
import app.pubky.nexus.Fixtures.AUTHOR_C
import app.pubky.nexus.Fixtures.MODERATOR
import app.pubky.nexus.Fixtures.VIEWER
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/** Whom the repository notes as flagged, and how that lasts with the account's cache. */
class ModeratedUsersTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val directory: File by lazy { folder.newFolder("nexus-cache") }
    private val filter = FeedFilter()

    /** Whom the fake Nexus answers with the moderation account's tag. */
    private var flagged = setOf(AUTHOR_A)

    private val transport = RecordingTransport { request ->
        when {
            request.path == "/v1/stream/posts" -> ok("[${Fixtures.postJson(AUTHOR_A, "P1", 2)},${Fixtures.postJson(AUTHOR_B, "P2", 1)}]")
            request.path == "/v1/stream/users/by_ids" -> ok(request.bodyStrings("user_ids").joinToString(",", "[", "]", transform = ::user))
            request.path == "/v1/stream/users" -> ok("[${user(AUTHOR_B)},${user(AUTHOR_C)}]")
            request.path.startsWith("/v1/user/") -> ok(user(request.path.removePrefix("/v1/user/")))
            else -> notFound
        }
    }

    private fun user(id: String): String {
        val json = Fixtures.userJson(id, "Someone")
        if (id !in flagged) return json
        return json.replace("\"tags\":[]", "\"tags\":[{\"label\":\"nudity\",\"taggers\":[\"$MODERATOR\"],\"taggers_count\":1}]")
    }

    /** The app as a new process opens it, for [viewer], over the one directory. */
    private fun reader(viewer: String = VIEWER) = NexusReader(
        viewer,
        NexusRepository(
            NexusClient(transport),
            NexusEndpoints(NexusConfiguration.PRODUCTION),
            CrateRulesV1MediaNames,
            NexusCache(directory),
            ModerationRules(MODERATOR, setOf("nudity")),
        ),
    )

    /** The file they are saved in. */
    private val record: File by lazy {
        val name = MessageDigest.getInstance("SHA-256").digest(NexusRepository.Key.MODERATED_USERS.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        File(directory, "$name.json")
    }

    /**
     * Runs [block] while [record] can be neither replaced nor deleted, then leaves it as it was: a directory with something
     * in it stands in its place, which the file system refuses both for.
     */
    private suspend fun whileTheRecordIsStuck(block: suspend () -> Unit) {
        val old = record.readBytes()
        assertTrue(record.delete() && record.mkdir() && File(record, "stuck").createNewFile())
        block()
        assertTrue(File(record, "stuck").exists() && record.deleteRecursively())
        record.writeBytes(old)
    }

    private suspend fun NexusReader.cached() = read { repository, _ -> repository.cachedTimeline(filter, VIEWER) }

    private val NexusReader.flaggedUsers: Set<String> get() = repository.moderatedUsers.flagged

    private suspend fun NexusReader.fetch() = read { repository, epoch -> repository.fetchTimeline(filter, viewer, epoch) }

    @Test
    fun everyUserAFetchDecodesIsNotedWhereverItCameFrom() = runBlocking {
        flagged = setOf(AUTHOR_A, AUTHOR_C)
        val reader = reader()
        reader.fetch()
        assertEquals("a post's author", setOf(AUTHOR_A), reader.flaggedUsers)
        reader.read { repository, epoch -> repository.fetchUsers(UserStreamSource.FOLLOWERS, AUTHOR_A, VIEWER, epoch) }
        assertEquals("someone in a list", setOf(AUTHOR_A, AUTHOR_C), reader.flaggedUsers)
        flagged = setOf(AUTHOR_B)
        reader.read { repository, epoch -> repository.fetchUser(AUTHOR_A, VIEWER, epoch) }
        assertEquals("the flag was taken back", setOf(AUTHOR_C), reader.flaggedUsers)
        reader.read { repository, epoch -> repository.fetchUser(AUTHOR_B, VIEWER, epoch) }
        assertEquals("a profile", setOf(AUTHOR_B, AUTHOR_C), reader.flaggedUsers)
    }

    @Test
    fun aRelaunchThatShowsCachedPagesKnowsThemBeforeThePageIsRead() = runBlocking {
        reader().fetch()
        val asked = transport.requests.size
        val relaunched = reader()
        relaunched.read { repository, _ ->
            assertEquals(setOf(AUTHOR_A), repository.moderatedUsers.flagged)
            assertTrue(repository.cachedTimeline(filter, VIEWER) is LocalFirstRead.Fresh)
        }
        assertEquals("without a request", asked, transport.requests.size)
    }

    @Test
    fun theyGoWithTheAccountsData() = runBlocking {
        val first = reader()
        first.fetch()
        first.repository.cache.removeAll()
        assertEquals("nothing is left on disk", emptyList<String>(), directory.list().orEmpty().toList())
        val again = reader()
        again.read { _, _ -> }
        assertEquals(emptySet<String>(), again.flaggedUsers)

        again.fetch()
        val other = reader(viewer = AUTHOR_B)
        other.read { _, _ -> }
        assertEquals("another account starts with none", emptySet<String>(), other.flaggedUsers)
    }

    @Test
    fun anAnswerForTheAccountBeforeNotesNobody() = runBlocking {
        val reader = reader()
        val dropped = runCatching {
            reader.read { repository, epoch ->
                repository.cache.activate(AUTHOR_C)
                repository.fetchTimeline(filter, VIEWER, epoch)
            }
        }
        assertTrue(dropped.exceptionOrNull() is NexusException.Cancelled)
        assertEquals(emptySet<String>(), reader.flaggedUsers)
    }

    /** The system may delete single files of a cache directory. Pages without the flags would show flagged pictures. */
    @Test
    fun aCacheThatHasLostThemShowsNoPage() = runBlocking {
        reader().fetch()
        assertTrue(record.delete())

        val relaunched = reader()
        assertNull(relaunched.read { repository, _ -> repository.cachedTimeline(filter, VIEWER) }.valueOrNull)
        relaunched.fetch()
        assertEquals(setOf(AUTHOR_A), relaunched.flaggedUsers)
        assertTrue("and the cache works again", reader().read { repository, _ -> repository.cachedTimeline(filter, VIEWER) } is LocalFirstRead.Fresh)
    }

    /** Otherwise the older record would answer for the newer pages, and show the flagged pictures in them. */
    @Test
    fun pagesAreNotSavedBesideAnOlderRecordThatCannotBeReplacedOrDeleted() = runBlocking {
        val reader = reader()
        reader.read { _, _ -> }
        whileTheRecordIsStuck { reader.fetch() }
        assertEquals("held in memory", setOf(AUTHOR_A), reader.flaggedUsers)
        assertTrue("and so is the page", reader.cached() is LocalFirstRead.Fresh)

        val relaunched = reader()
        assertNull(relaunched.cached().valueOrNull)
        assertEquals(emptySet<String>(), relaunched.flaggedUsers)
        relaunched.fetch()
        assertEquals(setOf(AUTHOR_A), relaunched.flaggedUsers)
    }

    @Test
    fun aRecordThatCouldNotBeSavedIsSavedByALaterFetchThatChangesNobodysFlag() = runBlocking {
        val reader = reader()
        reader.read { _, _ -> }
        whileTheRecordIsStuck { reader.fetch() }
        reader.fetch()

        val relaunched = reader()
        assertTrue(relaunched.cached() is LocalFirstRead.Fresh)
        assertEquals(setOf(AUTHOR_A), relaunched.flaggedUsers)
    }

    /** The app may activate the same account again, with a new reader, while it runs. */
    @Test
    fun activatingTheAccountAgainKeepsThoseNotSavedYet() = runBlocking {
        val reader = reader()
        reader.read { _, _ -> }
        whileTheRecordIsStuck { reader.fetch() }
        reader.repository.cache.trimMemory()
        reader.repository.activate(VIEWER)
        assertEquals("not the older ones in the file", setOf(AUTHOR_A), reader.flaggedUsers)
    }
}
