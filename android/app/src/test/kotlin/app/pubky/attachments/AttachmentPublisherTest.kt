package app.pubky.attachments

import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.PostKind
import app.pubky.compose.PostWriteService
import app.pubky.compose.PreparedPost
import app.pubky.compose.TagOutcome
import app.pubky.compose.WriteException
import app.pubky.posttext.ArticleContent
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** iOS `MediaWriteServiceTests`, from the files to the tags. The clock is the test's. */
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentPublisherTest {
    private val objects = FakeSocialObjects()
    private val files = FakeMediaFiles()
    private val session = FakeSession()
    private val holder = SessionHolder()
    private val login = holder.install(session)
    private val posts = PostWriteService(holder, login, objects)
    private val sanitized = mutableListOf<String>()
    private var preparationFailure: PreparationException? = null
    private val publisher = AttachmentPublisher(posts, AttachmentUploadService(holder, login, files)) { original ->
        preparationFailure?.let { throw it }
        sanitized += original.file.path
        file("clean", "image/jpeg")
    }

    private fun file(path: String, mimeType: String = "application/pdf") = PreparedAttachment(File(path), "$path.name", mimeType, 1)
    private fun url(content: String) = "fake://$PUBKY/file/$content"
    private fun isPost(url: String) = url.startsWith("fake://$PUBKY/post/")
    private fun SentWrite.isPost() = isPost(url)
    private fun FakeSession.puts() = writes.filter { it.text != null }.map { it.url }
    private fun FakeSession.deletes() = writes.filter { it.text == null }.map { it.url }

    private suspend fun publish(vararg attachments: Attachment, text: String = "Hello #tag", publisher: AttachmentPublisher = this.publisher) =
        publisher.publish(attachments.toList()) { posts.prepare(text, attachments = it) }

    private suspend inline fun <reified E : Exception> assertFails(call: () -> Unit): E {
        try {
            call()
        } catch (error: Exception) {
            return error as? E ?: throw AssertionError("another failure", error)
        }
        throw AssertionError("did not fail")
    }

    /** The homeserver answers the post, and nothing else, with [error]; [isStored] says whether it had stored it. */
    private fun answerPostsWith(error: GrantException, isStored: Boolean = false) {
        session.beforeWrite = { if (it.isPost() && !isStored) throw error }
        session.afterWrite = { if (it.isPost()) throw error }
    }

    private fun answerAgain() {
        session.beforeWrite = {}
        session.afterWrite = {}
    }

    // Order

    @Test
    fun theFilesGoFirstThenThePostThatNamesThemThenItsTags() = runTest {
        var acceptedAfter = -1
        val prepared = mutableListOf<Pair<Int, PreparedAttachment>>()
        val published = publisher.publish(
            listOf(file("a"), OriginalPicture(File("raw"))),
            onPrepared = { index, picture -> prepared += index to picture },
            onAccepted = { acceptedAfter = session.writes.size },
        ) { posts.prepare("#tag", attachments = it) }

        val post = published.post
        assertEquals(listOf(url("a"), url("clean"), post.version.versionUrl, objects.tagUrl(PUBKY, post.version.url, "tag")), session.puts())
        assertEquals("in the order picked", listOf(url("a"), url("clean")), post.attachments)
        assertTrue("under their names", """{"uri":"${url("a")}","name":"a.name"}""" in post.version.json)
        assertEquals(PostKind.IMAGE, post.kind)
        assertEquals(TagOutcome(listOf("tag"), emptyList()), published.tags)
        assertEquals(post.attachments, published.uploads.map { it.url })
        assertEquals("the original is never uploaded", listOf("raw"), sanitized)
        assertEquals(listOf(1 to file("clean", "image/jpeg")), prepared)
        assertEquals("before the tags", 3, acceptedAfter)
    }

    @Test
    fun whatCannotBePreparedOrMadeSendsNothing() = runTest {
        preparationFailure = PreparationException(PreparationException.Reason.GIF_TOO_LARGE)
        assertFails<PreparationException> { publish(file("a"), OriginalPicture(File("raw"))) }
        assertFails<WriteException.Rejected> { publish(file("a"), text = "a".repeat(2_001)) }
        assertTrue(session.probes.isEmpty() && session.writes.isEmpty())
    }

    @Test
    fun aFailedUploadSendsNoPostAndDeletesNothing() = runTest {
        session.beforeWrite = { if (it.url == url("b")) throw GrantException.Server(503) }
        assertFails<WriteException.TryAgain> { publish(file("a"), file("b")) }
        assertEquals(listOf(url("a"), url("b")), session.writes.map { it.url })
        assertEquals("what was stored stays", setOf(url("a")), session.stored.keys)
    }

    // Rollback

    @Test
    fun aRefusedPostTakesBackOnlyTheFilesTheHomeserverDidNotHave() = runTest {
        val refusals = listOf(
            GrantException.Forbidden(), GrantException.NotFound(), GrantException.RateLimited(), GrantException.Server(400),
            GrantException.Server(413), GrantException.Server(507), GrantException.Invalid(),
        )
        for (refusal in refusals) {
            session.stored.clear()
            session.writes.clear()
            session.stored[url("old")] = "another post's"
            answerPostsWith(refusal)
            assertFails<WriteException> { publish(file("old"), file("new")) }
            assertEquals("$refusal", listOf(url("new")), session.deletes())
            assertEquals("$refusal", setOf(url("old")), session.stored.keys)

            answerAgain()
            publish(file("old"), file("new"))
            assertTrue("the next try uploads again", url("new") in session.stored)
        }
    }

    @Test
    fun aPostThatMayBeStoredKeepsItsFilesAndIsSentAgainWithoutAnUpload() = runTest {
        val answers = listOf(
            GrantException.Network(), GrantException.Server(408), GrantException.Server(500), GrantException.Server(502),
            GrantException.Server(504), GrantException.Unauthorized(), GrantException.Cancelled(),
        )
        for (answer in answers) {
            session.stored.clear()
            session.writes.clear()
            session.probes.clear()
            answerPostsWith(answer, isStored = true)
            val kept = assertFails<PostOutcomeUnknownException> { publish(file("a")) }
            answerAgain()
            val published = publisher.resend(kept)

            val post = kept.post
            assertEquals(
                "$answer",
                listOf(url("a"), post.version.versionUrl, post.version.versionUrl, objects.tagUrl(PUBKY, post.version.url, "tag")),
                session.writes.map { it.url },
            )
            assertEquals("$answer: one check", 1, session.probes.size)
            assertEquals("$answer: one post", 1, session.stored.keys.count(::isPost))
            assertEquals(post, published.post)
            assertEquals(kept.uploads, published.uploads)
        }
    }

    @Test
    fun aPostSentAgainIsNeverRolledBack() = runTest {
        answerPostsWith(GrantException.Network(), isStored = true)
        val kept = assertFails<PostOutcomeUnknownException> { publish(file("a")) }
        answerPostsWith(GrantException.Forbidden())
        val again = assertFails<PostOutcomeUnknownException> { publisher.resend(kept) }
        assertEquals("the same post", kept.post, again.post)
        assertEquals(kept.uploads, again.uploads)
        assertEquals(403, (again.failure as WriteException.TryAgain).status)
        assertEquals(emptyList<String>(), session.deletes())
        assertTrue(url("a") in session.stored)
    }

    // An article's cover

    private suspend fun publishArticle(cover: Attachment = file("cover", "image/jpeg")) =
        publisher.publish(listOf(cover)) { posts.prepareArticle("Title", "Body #tag", it.single()) }

    private fun coverOf(post: PreparedPost) = ArticleContent.parse(post.content)?.coverImage

    @Test
    fun aCoverIsPreparedAndUploadedBeforeTheArticleThatNamesIt() = runTest {
        val published = publishArticle(OriginalPicture(File("raw")))
        val post = published.post
        assertEquals(listOf(url("clean"), post.version.versionUrl, objects.tagUrl(PUBKY, post.version.url, "tag")), session.puts())
        assertEquals(url("clean"), coverOf(post))
        assertEquals("the original is never uploaded", listOf("raw"), sanitized)
        assertEquals(emptyList<String>(), post.attachments)
        assertEquals(PostKind.ARTICLE, post.kind)
    }

    @Test
    fun aRefusedArticleTakesItsCoverBack() = runTest {
        answerPostsWith(GrantException.Server(400))
        assertFails<WriteException.TryAgain> { publishArticle() }
        assertEquals(listOf(url("cover")), session.deletes())
        assertTrue(session.stored.isEmpty())
        answerAgain()
        val post = publishArticle().post
        assertEquals(setOf(url("cover"), post.version.versionUrl, objects.tagUrl(PUBKY, post.version.url, "tag")), session.stored.keys)
    }

    @Test
    fun anArticleWhoseAnswerIsLostIsSentAgainAndItsCoverIsNot() = runTest {
        answerPostsWith(GrantException.Network(), isStored = true)
        val kept = assertFails<PostOutcomeUnknownException> { publishArticle() }
        answerAgain()
        assertEquals(kept.post, publisher.resend(kept).post)
        assertEquals("one upload", 1, session.puts().count { it == url("cover") })
        assertEquals("one article", 1, session.stored.keys.count(::isPost))
        assertEquals(emptyList<String>(), session.deletes())
    }

    @Test
    fun aLoginThatEndsWhileACoverIsUploadedSendsNoArticle() = runTest {
        val next = FakeSession(PUBKY)
        session.afterWrite = { holder.install(next) }
        assertFails<WriteException.NotSignedIn> { publishArticle() }
        assertEquals(listOf(url("cover")), session.writes.map { it.url })
        assertTrue(next.writes.isEmpty() && next.probes.isEmpty())
    }

    @Test
    fun anArticleThatCannotBePublishedUploadsNoCover() = runTest {
        assertFails<WriteException.Rejected> { publisher.publish(listOf(file("cover"))) { posts.prepareArticle("Title", " ", it.single()) } }
        assertTrue(session.probes.isEmpty() && session.writes.isEmpty())
    }

    // Two posts with one file

    @Test
    fun theRollbackOfOnePostLeavesTheFileOfTheOther() = runTest {
        val answer = CompletableDeferred<Unit>()
        var first: PreparedPost? = null
        session.beforeWrite = {
            if (it.url == first?.version?.versionUrl) {
                answer.await()
                throw GrantException.Forbidden()
            }
        }
        val refused = async {
            runCatching { publisher.publish(listOf(file("same-1"))) { posts.prepare("one", attachments = it).also { post -> first = post } } }
        }
        runCurrent()
        val accepted = async { publish(file("same-2"), text = "two") }
        runCurrent()
        answer.complete(Unit)
        assertTrue(refused.await().exceptionOrNull() is WriteException.TryAgain)

        val post = accepted.await().post
        assertEquals("the refused one's was taken back", listOf(url("same")), session.deletes())
        assertEquals("and the accepted one has its own", setOf(url("same"), post.version.versionUrl), session.stored.keys)
    }

    @Test
    fun theRollbackOfAPostLeavesAnAvatarWithTheSameFile() = runTest {
        val answer = CompletableDeferred<Unit>()
        session.beforeWrite = {
            if (it.isPost()) {
                answer.await()
                throw GrantException.Forbidden()
            }
        }
        val refused = async { runCatching { publish(file("same-1")) } }
        runCurrent()
        val avatar = async { publisher.uploadAlone(file("same-2")) }
        runCurrent()
        answer.complete(Unit)
        assertTrue(refused.await().exceptionOrNull() is WriteException.TryAgain)
        assertEquals(url("same"), avatar.await())
        assertEquals("the post's was taken back, and the avatar's stored after it", setOf(url("same")), session.stored.keys)
    }

    @Test
    fun aFileOfAPostThatMayBeStoredIsNotTakenBackByTheNext() = runTest {
        answerPostsWith(GrantException.Network(), isStored = true)
        assertFails<PostOutcomeUnknownException> { publish(file("same-1")) }
        answerPostsWith(GrantException.Forbidden())
        assertFails<WriteException.TryAgain> { publish(file("same-2")) }
        assertEquals(emptyList<String>(), session.deletes())
    }

    // Cancellation and the login

    @Test
    fun aCancelRollsNothingBackAndLetsTheNextOneIn() = runTest {
        for (step in listOf<(SentWrite) -> Boolean>({ !it.isPost() }, { it.isPost() })) {
            session.stored.clear()
            session.writes.clear()
            session.afterWrite = { if (step(it)) CompletableDeferred<Unit>().await() }
            val publish = async { publish(file("a")) }
            runCurrent()
            val sent = session.writes.toList()
            publish.cancel()
            assertFails<CancellationException> { publish.await() }
            testScheduler.advanceUntilIdle()
            assertEquals("nothing more is sent", sent, session.writes)
            assertTrue(url("a") in session.stored)

            answerAgain()
            publish(file("b"))
        }
    }

    @Test
    fun aLoginThatEndsDuringAnUploadSendsNothingMoreNotEvenAsTheNext() = runTest {
        val next = FakeSession(PUBKY)
        session.afterWrite = { holder.install(next) }
        assertFails<WriteException.NotSignedIn> { publish(file("a"), text = "Hello") }
        assertEquals("the upload under way, and neither the post nor a deletion", listOf(url("a")), session.writes.map { it.url })
        assertTrue(next.writes.isEmpty() && next.probes.isEmpty())
    }

    @Test
    fun aPostKeptFromAnEarlierLoginIsNotSentAsTheNext() = runTest {
        answerPostsWith(GrantException.Network())
        val kept = assertFails<PostOutcomeUnknownException> { publish(file("a")) }
        val next = FakeSession(PUBKY)
        val nextLogin = holder.install(next)
        val nextPublisher = AttachmentPublisher(PostWriteService(holder, nextLogin, objects), AttachmentUploadService(holder, nextLogin, files)) { error("none") }
        assertTrue(assertFails<PostOutcomeUnknownException> { nextPublisher.resend(kept) }.failure is WriteException.NotSignedIn)
        assertTrue(next.writes.isEmpty())
    }

    @Test
    fun everyTryIsAnotherPostUnlessItIsKept() = runTest {
        answerPostsWith(GrantException.Forbidden())
        val made = mutableListOf<PreparedPost>()
        repeat(2) {
            assertFails<WriteException.TryAgain> { publisher.publish(listOf(file("a"))) { posts.prepare("Hello", attachments = it).also(made::add) } }
        }
        assertNotEquals(made[0].version.url, made[1].version.url)
        assertFalse("nothing of a post is printed", "fake:" in "${PostOutcomeUnknownException(WriteException.Rejected(), made[0], emptyList())}")
    }
}
