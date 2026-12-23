package app.pubky.attachments

import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.Composers
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.PostWriteService
import app.pubky.compose.VIEWER
import app.pubky.compose.embedded
import app.pubky.compose.nexusPost
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import app.pubky.nexus.NexusTag
import app.pubky.nexus.TimelinePost
import app.pubky.profile.ProfileWriteService
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.LegacyFileAddresses
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.FakeSession
import app.pubky.session.SessionHolder
import app.pubky.social.SocialWriteService
import app.pubky.social.TagTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Stands in for the crate, whose own rules `LegacyFileAddressesContractTest` checks. */
internal object FakeLegacyFileAddresses : LegacyFileAddresses {
    override fun isRecord(url: String, owner: String) = Regex("pubky://$owner/pub/pubky\\.app/files/[A-Z0-9]+").matches(url)

    override fun isBlob(url: String, owner: String) = Regex("pubky://$owner/pub/pubky\\.app/blobs/[A-Z0-9]+").matches(url)
}

internal fun blobUri(id: String, owner: String = VIEWER) = "pubky://$owner/pub/pubky.app/blobs/$id"

/** A 0.x file as Nexus describes it, of the blob [src]. */
internal fun legacyFile(id: String, src: String, owner: String = VIEWER) =
    NexusFileDetails(id, "photo.jpg", src, "image/jpeg", 10, 1, 1, owner, Fixtures.legacyFileUri(owner, id), NexusFileUrls("$owner/$id/main"))

internal fun TimelinePost.withFiles(files: List<NexusFileDetails>, uris: List<String> = files.map { it.uri }) =
    copy(post = post.copy(details = post.details.copy(attachments = uris)), attachments = files)

/** iOS `DeletePostFilesTests`: which files go after a post, in which order, and which never do. */
@OptIn(ExperimentalCoroutinesApi::class)
class LegacyFileDeletionTest {
    @get:Rule
    val disk = TemporaryFolder()

    private val a = legacyFile("FA", blobUri("BA"))
    private val b = legacyFile("FB", blobUri("BB"))
    private val v1 = Fixtures.v1FileUri(VIEWER, "${Fixtures.HASH_1}.png")

    private inner class Rig(private val test: TestScope) {
        val own = OwnPostsRig(disk.root.resolve("nexus"), UnconfinedTestDispatcher(test.testScheduler))
        val session = FakeSession(VIEWER)
        val holder = SessionHolder()
        val login = holder.install(session)

        /** What the public reads were asked for, and what they answer. */
        val asked = mutableListOf<String>()
        var published: (url: String) -> String = { throw PublicReadException.NotFound() }

        /** The requests to delete something, in order. */
        val deletes get() = session.writes.map { check(it.text == null); it.url }

        fun service(addresses: LegacyFileAddresses = FakeLegacyFileAddresses) =
            LegacyFileDeletion(holder, login, own.reader, addresses) { url -> asked += url; published(url) }

        /** What another post's record names. */
        suspend fun record(vararg files: NexusFileDetails) = own.reader.read { repository, epoch -> repository.cache.recordFiles(files.toList(), VIEWER, epoch) }

        suspend fun blobOf(file: NexusFileDetails) = own.reader.read { repository, epoch -> repository.cache.blobOf(file.uri, epoch) }

        suspend fun deleteFiles(vararg files: NexusFileDetails) = service().deleteFiles(nexusPost("D").withFiles(files.toList()))

        /** Of a post whose files Nexus said nothing about. */
        suspend fun deleteUnknown(vararg uris: String) = service().deleteFiles(nexusPost("D").withFiles(emptyList(), uris.toList()))

        val composers by lazy {
            val objects = FakeSocialObjects()
            Composers(
                PostWriteService(holder, login, objects), own.reader, own.posts, ComposerDraftStore(disk.root.resolve("drafts")), test.backgroundScope,
                SocialWriteService(holder, login, objects), ProfileWriteService(holder, login, objects), files = service(),
            )
        }
    }

    private fun onRig(body: suspend TestScope.(Rig) -> Unit) = runTest { body(Rig(this)) }

    // The files

    @Test
    fun eachFileGoesBlobFirstThenItsRecordWhichIsForgotten() = onRig { rig ->
        rig.record(a, b)
        rig.deleteFiles(a, b)
        assertEquals(listOf(a.src, a.uri, b.src, b.uri), rig.deletes)
        assertEquals(listOf(null, null), listOf(a, b).map { rig.blobOf(it) })
    }

    @Test
    fun aBlobAnotherKnownRecordNamesStays() = onRig { rig ->
        val other = legacyFile("FC", a.src)
        rig.record(a, other)
        rig.deleteFiles(a)
        assertEquals(listOf(a.uri), rig.deletes)
        assertEquals(other.src, rig.blobOf(other))
        rig.deleteFiles(other)
        assertEquals("the last one takes it along", listOf(a.uri, other.src, other.uri), rig.deletes)
    }

    @Test
    fun aBlobSharedOnlyWithinThePostGoes() = onRig { rig ->
        val same = legacyFile("FC", a.src)
        rig.record(a, same)
        rig.deleteFiles(a, same)
        assertEquals("the second time it is gone already", listOf(a.src, a.uri, a.src, same.uri), rig.deletes)
    }

    @Test
    fun aRecordStaysWhenItsBlobCannotBeDeletedAndTheNextFileGoes() = onRig { rig ->
        rig.record(a, b)
        rig.session.beforeWrite = { if (it.url == a.src) throw GrantException.Server(500) }
        rig.deleteFiles(a, b)
        assertEquals(listOf(a.src, a.src, a.src, b.src, b.uri), rig.deletes)
        assertEquals("500 ms, then a second", 1_500L, currentTime)
        assertEquals("it still leads to its blob", a.src, rig.blobOf(a))
    }

    @Test
    fun aFileListedTwiceIsDeletedOnce() = onRig { rig ->
        rig.deleteFiles(a, a)
        assertEquals(listOf(a.src, a.uri), rig.deletes)
    }

    @Test
    fun aBlobNobodyToldOfIsReadFromItsRecord() = onRig { rig ->
        rig.published = { """{"name":"photo.jpg","created_at":1,"src":"${a.src}","content_type":"image/jpeg","size":10}""" }
        rig.deleteUnknown(a.uri)
        assertEquals(listOf(a.uri), rig.asked)
        assertEquals(listOf(a.src, a.uri), rig.deletes)
    }

    @Test
    fun aRecordThatIsGoneOrCannotBeReadIsLeftAlone() = onRig { rig ->
        val answers = listOf<() -> String>(
            { throw PublicReadException.NotFound() }, { throw PublicReadException.Status(503) }, { "base64:AAEC" }, { "{}" }, { """{"src":null}""" },
        )
        for (answer in answers) {
            rig.published = { answer() }
            rig.deleteUnknown(a.uri, b.uri)
        }
        assertEquals("each was read", answers.flatMap { listOf(a.uri, b.uri) }, rig.asked)
        assertEquals(emptyList<String>(), rig.deletes)
    }

    @Test
    fun whatIsNotTheViewersOwnRecordOrBlobIsNeverAskedFor() = onRig { rig ->
        val friend = Fixtures.AUTHOR_A
        val notRecords = listOf(
            Fixtures.legacyFileUri(friend, "FA"), "pubky://$VIEWER/pub/pubky.app/profile.json", "${a.uri}/extra", "https://example.com/pub/pubky.app/files/FA",
        )
        for (uri in notRecords) rig.deleteFiles(a.copy(uri = uri))
        val notBlobs = listOf(blobUri("BA", friend), "https://example.com/pub/pubky.app/blobs/BA", b.uri, "${a.src}/extra")
        for (src in notBlobs) rig.deleteFiles(a.copy(src = src))
        assertEquals(emptyList<String>(), rig.deletes)
        assertEquals(emptyList<String>(), rig.asked)
    }

    /** Whatever the crate would say of its address: it can be another post's, a cover or the avatar. */
    @Test
    fun aV1FileIsNeverDeleted() = onRig { rig ->
        val lenient = object : LegacyFileAddresses {
            override fun isRecord(url: String, owner: String) = true

            override fun isBlob(url: String, owner: String) = true
        }
        val v1File = a.copy(uri = v1, src = v1)
        val oldRecordOfIt = a.copy(src = v1)
        for (addresses in listOf(FakeLegacyFileAddresses, lenient)) {
            rig.service(addresses).deleteFiles(nexusPost("D").withFiles(listOf(v1File, oldRecordOfIt)))
            rig.service(addresses).deleteFiles(nexusPost("D").withFiles(emptyList(), listOf(v1)))
        }
        assertEquals(emptyList<String>(), rig.deletes)
        assertEquals("nor read", emptyList<String>(), rig.asked)
    }

    @Test
    fun nothingMoreIsSentOnceTheLoginHasEndedOrTheCacheWasCleared() {
        val ends = mapOf<String, suspend (Rig) -> Unit>(
            "a sign-out" to { it.holder.drop() },
            "a refused grant" to { throw GrantException.AuthRejected() },
            "the same account again" to { it.holder.install(FakeSession(VIEWER)) },
            "a cleared cache" to { it.own.cache.removeAll() },
            "a closed feed" to { it.own.reader.close() },
        )
        for ((what, end) in ends) {
            // The second file's blob is known from the post, or would have to be read from its record.
            for (known in listOf(listOf(a, b), listOf(a))) {
                onRig { rig ->
                    // Were it to go on, it would no longer know that this one is shared.
                    rig.record(legacyFile("FC", b.src))
                    rig.published = { """{"src":"${b.src}"}""" }
                    rig.session.beforeWrite = { end(rig) }
                    rig.service().deleteFiles(nexusPost("D").withFiles(known, listOf(a.uri, b.uri)))
                    assertEquals("$what: only what was under way", listOf(a.src), rig.deletes)
                    assertEquals("$what: and nothing is read", emptyList<String>(), rig.asked)
                }
            }
        }
    }

    // After which deletion

    /** Long enough for every retry. `advanceUntilIdle` does not wait for what runs in the login's scope, a background one here. */
    private fun TestScope.settle() {
        advanceTimeBy(60_000)
        runCurrent()
    }

    private val oldPost = "fake://$VIEWER/old/D"

    @Test
    fun theFilesOfAPostNothingPointsAtGoAfterItAndHoldNothingUp() = onRig { rig ->
        val post = nexusPost("D").withFiles(listOf(a, b))
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { if (it.url == a.src) answer.await() }
        assertTrue(rig.composers.delete(post))
        runCurrent()
        assertEquals(listOf(oldPost, a.src), rig.deletes)
        assertNotNull("told as done while the first blob is still on its way", rig.composers.deletion)
        assertTrue(rig.own.deleted.hides(post) && !rig.own.deleted.isPending(post.id))

        answer.complete(Unit)
        runCurrent()
        assertEquals(listOf(oldPost, a.src, a.uri, b.src, b.uri), rig.deletes)
    }

    @Test
    fun aRefusedDeletionOrALostAnswerDeletesNoFile() = onRig { rig ->
        val post = nexusPost("D").withFiles(listOf(a))
        val failures = listOf<() -> Unit>(
            { rig.session.beforeWrite = { throw GrantException.Forbidden() } },
            { rig.session.beforeWrite = { throw GrantException.Network() } },
            { rig.session.afterWrite = { throw GrantException.Network() } },
        )
        for (fail in failures) {
            rig.session.writes.clear()
            rig.session.beforeWrite = {}
            rig.session.stored[oldPost] = "{}"
            fail()
            rig.composers.delete(post)
            settle()
            assertEquals(listOf(oldPost), rig.deletes)
            assertNotNull(rig.own.deleted.lastError)
        }
    }

    @Test
    fun aPostThatStaysAsAPlaceholderKeepsItsFiles() = onRig { rig ->
        val own = rig.own
        own.published.record(own.prepared("7", parent = "$VIEWER:4"), emptyList(), null, parentReplyCount = 0)
        own.published.record(own.prepared("8", "", reposted = "$VIEWER:5"), emptyList(), null, original = nexusPost("5").embedded())
        own.posts.tags.showWritten(listOf("mine"), TagTarget(VIEWER, "6"))
        val linked = listOf(
            nexusPost("1", replies = 1), nexusPost("2", reposts = 1), nexusPost("3", tags = listOf(NexusTag("a", listOf(Fixtures.AUTHOR_A), 1))),
            // The viewer's own that Nexus has not indexed.
            nexusPost("4"), nexusPost("5"), nexusPost("6"),
        )
        for (post in linked) rig.composers.delete(post.withFiles(listOf(a)))
        settle()
        assertEquals((1..6).map { "fake://$VIEWER/old/$it" }, rig.deletes)
    }

    @Test
    fun aCleanUpThatFailsIsNotToldAndThePostStaysDeleted() = onRig { rig ->
        val post = nexusPost("D").withFiles(listOf(a))
        rig.session.beforeWrite = { if (it.url == a.src) throw GrantException.Server(500) }
        rig.composers.delete(post)
        settle()
        assertEquals(listOf(oldPost, a.src, a.src, a.src), rig.deletes)
        assertNull(rig.own.deleted.lastError)
        assertTrue(rig.own.deleted.hides(post))
    }

    @Test
    fun aLoginThatEndsDuringTheDeletionStartsNoCleanUp() {
        for (end in listOf<suspend (Rig) -> Unit>({ it.own.cache.removeAll() }, { it.own.reader.close() }, { it.holder.drop() })) {
            onRig { rig ->
                // The feed has read the post it shows, so its reader is tied to the cache as it was.
                rig.record(a)
                rig.session.afterWrite = { end(rig) }
                rig.session.stored[oldPost] = "{}"
                rig.composers.delete(nexusPost("D").withFiles(listOf(a)))
                settle()
                assertEquals(listOf(oldPost), rig.deletes)
            }
        }
    }
}
