package app.pubky.attachments

import app.pubky.compose.WriteException
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.MediaFileDescriptor
import app.pubky.rustadapter.MediaFiles
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** iOS `MediaWriteServiceTests` and `SocialWriteServiceMediaTests`, up to the post. The clock is the test's. */
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentUploadServiceTest {
    /** Stands in for the crate: a file's address is made of its "content", the part of the path before a dash. */
    private class FakeMediaFiles : MediaFiles {
        val described = mutableListOf<String>()
        var failure: (path: String) -> Exception? = { null }

        override suspend fun describe(author: String, filePath: String, mimeType: String): MediaFileDescriptor {
            described += filePath
            failure(filePath)?.let { throw it }
            val id = filePath.substringBefore('-')
            return MediaFileDescriptor(id, "/$id", "fake://$author/file/$id", 1, "hash")
        }
    }

    private val files = FakeMediaFiles()
    private val session = FakeSession()
    private val holder = SessionHolder()
    private val login = holder.install(session)
    private val service = AttachmentUploadService(holder, login, files)

    private fun attachment(path: String) = PreparedAttachment(File(path), "$path.jpg", "image/jpeg", 1)
    private fun attachments(vararg paths: String) = paths.map(::attachment)
    private fun url(content: String) = "fake://$PUBKY/file/$content"
    private fun put(content: String, path: String = content) = SentWrite(url(content), path)
    private fun delete(content: String) = SentWrite(url(content), null)

    private suspend fun upload(vararg paths: String) = service.upload(service.describe(attachments(*paths)))

    private suspend inline fun <reified E : Exception> assertFails(call: () -> Unit): E {
        try {
            call()
        } catch (error: Exception) {
            return error as? E ?: throw AssertionError("another failure", error)
        }
        throw AssertionError("did not fail")
    }

    // Order

    @Test
    fun everyFileIsDescribedBeforeAnythingIsSent() = runTest {
        val described = service.describe(attachments("a", "b", "c"))
        assertEquals(listOf(url("a"), url("b"), url("c")), described.map { it.url })
        assertTrue(session.probes.isEmpty() && session.writes.isEmpty())

        files.failure = { path -> GrantException.NotFound().takeIf { path == "b" } }
        assertEquals(
            PreparationException.Reason.UNREADABLE,
            assertFails<PreparationException> { upload("a", "b", "c") }.reason,
        )
        files.failure = { GrantException.Invalid() }
        assertFails<WriteException.Rejected> { upload("a") }
        assertTrue(session.probes.isEmpty() && session.writes.isEmpty())
    }

    @Test
    fun eachUploadIsACheckAndThenAPut() = runTest {
        session.stored[url("b")] = "there already"
        val uploaded = upload("a", "b")
        assertEquals(listOf(url("a"), url("b")), session.probes)
        assertEquals(listOf(put("a"), put("b")), session.writes)
        assertEquals(
            listOf(UploadedAttachment(login, attachment("a"), url("a"), true), UploadedAttachment(login, attachment("b"), url("b"), false)),
            uploaded,
        )
        for (printed in uploaded + service.describe(attachments("a")) + uploaded.map { it.attachment }) {
            assertFalse("$printed", "fake:" in "$printed" || "jpg" in "$printed" || "jpeg" in "$printed")
        }
    }

    @Test
    fun atMostTwoAreUnderWayAtOnce() = runTest {
        val answers = listOf("a", "b", "c", "d").associate { url(it) to CompletableDeferred<Unit>() }
        session.afterWrite = { answers.getValue(it.url).await() }
        val uploaded = async { upload("a", "b", "c", "d") }
        runCurrent()
        assertEquals("the third waits, its check too", listOf(url("a"), url("b")), session.probes)
        assertEquals(2, session.writes.size)
        answers.getValue(url("b")).complete(Unit)
        runCurrent()
        assertEquals(listOf(put("a"), put("b"), put("c")), session.writes)
        answers.values.forEach { it.complete(Unit) }
        assertEquals("in the order of the attachments", listOf("a", "b", "c", "d").map(::url), uploaded.await().map { it.url })
    }

    // Failures

    @Test
    fun afterAFailureNoneStartsAndTheFirstInOrderIsTheResult() = runTest {
        val first = CompletableDeferred<Unit>()
        session.beforeWrite = {
            if (it.url == url("b")) throw GrantException.Server(507)
            first.await()
            throw GrantException.Server(500)
        }
        val outcome = async { runCatching { upload("a", "b", "c") } }
        runCurrent()
        assertTrue("the one under way is waited for", outcome.isActive)
        first.complete(Unit)
        assertEquals("the second failed first", 500, (outcome.await().exceptionOrNull() as WriteException.TryAgain).status)
        assertEquals("no third, and nothing is rolled back", listOf(put("a"), put("b")), session.writes)
        assertEquals(2, session.probes.size)
    }

    @Test
    fun aFailureSaysWhatTheUserCanDo() = runTest {
        session.beforeWrite = { throw GrantException.Server(507) }
        assertFails<WriteException.StorageFull> { upload("a") }
        session.beforeWrite = { throw GrantException.Network() }
        assertEquals(null, assertFails<WriteException.TryAgain> { upload("a") }.status)
        assertEquals("the crate retries, not the app", 2, session.writes.size)
        session.beforeWrite = { throw GrantException.AuthRejected() }
        assertFails<WriteException.NotSignedIn> { upload("a") }
        assertFalse(holder.isCurrent(login))
    }

    // Rollback

    @Test
    fun onlyAFileTheHomeserverSaidWasAbsentIsRolledBack() = runTest {
        val answers = listOf<suspend () -> Boolean>({ true }) + listOf(
            GrantException.Server(500), GrantException.Server(503), GrantException.Network(), GrantException.Unauthorized(),
            GrantException.Forbidden(), GrantException.RateLimited(), GrantException.NotFound(), GrantException.Invalid(),
            GrantException.Cancelled(), GrantException.RecordUnresolved(), GrantException.HomeserverUnreachable(),
        ).map { error -> { throw error } }
        for ((index, answer) in answers.withIndex()) {
            session.stored.clear()
            session.writes.clear()
            session.presence = { if (it == url("a")) answer() else false }
            assertEquals("answer $index", setOf(url("b")), service.rollback(upload("a", "b")))
            assertEquals("answer $index", listOf(put("a"), put("b"), delete("b")), session.writes)
            assertEquals("answer $index", setOf(url("a")), session.stored.keys)
        }
    }

    @Test
    fun aRollbackTriesThreeTimesWithLongerPauses() = runTest {
        val uploaded = upload("a")
        val times = mutableListOf<Long>()
        session.beforeWrite = { times += currentTime; throw GrantException.Server(500) }
        assertEquals(emptySet<String>(), service.rollback(uploaded))
        assertEquals(listOf(0L, 500L, 1_500L), times)
        assertEquals("and does not wait after the last", 1_500L, currentTime)

        session.beforeWrite = { times += currentTime; if (times.size < 6) throw GrantException.Network() }
        assertEquals(setOf(url("a")), service.rollback(uploaded))
    }

    @Test
    fun whatIsAlreadyGoneIsRolledBack() = runTest {
        val uploaded = upload("a")
        session.stored.clear()
        assertEquals(setOf(url("a")), service.rollback(uploaded))
        assertEquals(listOf(put("a"), delete("a")), session.writes)
        assertEquals(0L, currentTime)
    }

    // Retries

    @Test
    fun aRetryUploadsTheSameFilesToTheSameAddresses() = runTest {
        session.beforeWrite = { if (it.url == url("b")) throw GrantException.Server(503) }
        assertFails<WriteException.TryAgain> { upload("a", "b") }
        session.beforeWrite = {}
        val uploaded = upload("a", "b")
        assertEquals(listOf(put("a"), put("b"), put("a"), put("b")), session.writes)
        // The first attempt stored one, and nothing says that no other post has it by now.
        assertEquals(setOf(url("b")), service.rollback(uploaded))
    }

    @Test
    fun aFileWhoseAnswerWasLostIsNeverRolledBack() = runTest {
        session.afterWrite = { throw GrantException.Network() }
        assertFails<WriteException.TryAgain> { upload("a") }
        session.afterWrite = {}
        assertEquals(emptySet<String>(), service.rollback(upload("a")))
        assertEquals(setOf(url("a")), session.stored.keys)
    }

    // The same bytes twice

    @Test
    fun attachmentsWithOneAddressAreOneUploadAndOneRollback() = runTest {
        val uploaded = upload("a-1", "b", "a-2")
        assertEquals(listOf(url("a"), url("b")), session.probes)
        assertEquals(listOf(put("a", "a-1"), put("b")), session.writes)
        assertEquals("each keeps its own name", listOf("a-1.jpg", "b.jpg", "a-2.jpg"), uploaded.map { it.attachment.name })
        assertTrue(uploaded.all { it.wasAbsent })
        assertEquals(setOf(url("a"), url("b")), service.rollback(uploaded))
        assertEquals(listOf(delete("a"), delete("b")), session.writes.drop(2))
    }

    // Cancellation

    @Test
    fun aCancelledUploadSendsNothingMore() = runTest {
        session.beforeWrite = { CompletableDeferred<Unit>().await() }
        assertCancelled { upload("a", "b", "c") }
        assertEquals("the two under way", 2, session.writes.size)
    }

    @Test
    fun aCancellationDuringTheCheckSendsNoPut() = runTest {
        session.presence = { CompletableDeferred<Boolean>().await() }
        assertCancelled { upload("a") }
        assertTrue(session.writes.isEmpty())
    }

    @Test
    fun aCancelledRollbackSendsNothingMore() = runTest {
        val uploaded = upload("a", "b")
        session.beforeWrite = { throw GrantException.Network() }
        assertCancelled { service.rollback(uploaded) }
        assertEquals(listOf(delete("a")), session.writes.drop(2))
    }

    private suspend fun TestScope.assertCancelled(call: suspend () -> Unit) {
        val caller = async { call() }
        runCurrent()
        caller.cancel()
        assertFails<CancellationException> { caller.await() }
        testScheduler.advanceUntilIdle()
    }

    // The login

    @Test
    fun afterASignOutNothingIsSent() = runTest {
        val described = service.describe(attachments("a", "b"))
        val uploaded = service.upload(described)
        holder.drop()
        session.probes.clear()
        session.writes.clear()
        assertFails<WriteException.NotSignedIn> { service.describe(attachments("a")) }
        assertFails<WriteException.NotSignedIn> { service.upload(described) }
        assertEquals(emptySet<String>(), service.rollback(uploaded))
        assertTrue(session.probes.isEmpty() && session.writes.isEmpty())
    }

    @Test
    fun whatAnEarlierLoginMadeIsNotSentAsTheNextOfTheSamePubky() = runTest {
        val described = service.describe(attachments("a", "b"))
        val uploaded = service.upload(described)
        assertTrue(uploaded.all { it.wasAbsent })

        val next = FakeSession().apply { stored += session.stored }
        val nextService = AttachmentUploadService(holder, holder.install(next), files)
        val own = nextService.describe(attachments("c"))
        assertFails<WriteException.NotSignedIn> { nextService.upload(described) }
        assertFails<WriteException.NotSignedIn> { nextService.upload(own + described) }
        assertEquals(emptySet<String>(), nextService.rollback(uploaded))
        assertTrue(next.probes.isEmpty() && next.writes.isEmpty())

        // Described again, they are this login's, and were there before it.
        assertEquals(emptySet<String>(), nextService.rollback(nextService.upload(nextService.describe(attachments("a", "b")))))
        assertEquals(setOf(url("a"), url("b")), next.stored.keys)
    }

    @Test
    fun aLoginThatChangesDuringTheCheckSendsNoPut() = runTest {
        for (next in listOf(null, FakeSession(PUBKY), FakeSession("other-pubky"))) {
            val current = FakeSession()
            val service = AttachmentUploadService(holder, holder.install(current), files)
            val described = service.describe(attachments("a", "b", "c"))
            current.presence = {
                if (next == null) holder.drop() else holder.install(next)
                false
            }
            assertFails<WriteException.NotSignedIn> { service.upload(described) }
            assertTrue(current.writes.isEmpty())
            assertTrue("nor as the next login", next == null || next.writes.isEmpty() && next.probes.isEmpty())
        }
    }
}
