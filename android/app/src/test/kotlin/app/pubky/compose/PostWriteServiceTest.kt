package app.pubky.compose

import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.SocialUri.PostRef
import app.pubky.posttext.ArticleContent
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS `PostWriteServiceTests` and `PostEditWriteTests`, over a homeserver that answers, refuses, is slow or loses its answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class PostWriteServiceTest {
    private val objects = FakeSocialObjects()
    private val session = homeserver()
    private val holder = SessionHolder()
    private val login = holder.install(session)
    private val service = PostWriteService(holder, login, objects)
    private val other = PostRef("other-pubky", "7")

    /** A session that reads what was written to it. */
    private fun homeserver(pubky: String = PUBKY) = FakeSession(pubky).apply {
        text = { stored[it] }
        listing = { directory -> stored.keys.filter { it.startsWith(directory) } }
    }

    private inline fun <reified E : WriteException> assertFails(call: () -> Unit): E {
        try {
            call()
        } catch (error: WriteException) {
            return error as? E ?: throw AssertionError("another failure", error)
        }
        throw AssertionError("did not fail")
    }

    private fun PreparedPost.sent() = SentWrite(version.versionUrl, version.json)
    private fun tagUrl(label: String, target: String) = objects.tagUrl(PUBKY, target, label)
    private fun written() = session.writes.map { it.url }

    // Preparing

    @Test
    fun preparingWritesNothingAndReadsTheObjectBack() {
        val post = service.prepare("  Olá #Bitcoin #nostr\n", parent = other, explicitTags = listOf(" Art ", "BITCOIN"))
        assertEquals("Olá #Bitcoin #nostr", post.content)
        assertEquals(PostKind.NOTE, post.kind)
        assertEquals(objects.postUrl(other.author, other.id), post.parentUrl)
        assertEquals(listOf("art", "bitcoin", "nostr"), post.tagLabels)
        assertEquals("a reply's tags are its own", post.version.url, post.tagTarget)
        assertEquals(PostKind.LINK, service.prepare(" example.com ").kind)
        assertFalse("its text is not printed", "Olá" in post.toString())
        assertFalse("nor are its tags", "art" in TagOutcome(listOf("art"), listOf("art")).toString())
        assertTrue(session.writes.isEmpty() && session.reads.isEmpty())
    }

    @Test
    fun onlyARepostNeedsNoText() {
        assertFails<WriteException.Rejected> { service.prepare(" \n") }
        assertFails<WriteException.Rejected> { service.prepare("", parent = other) }
        assertTrue(service.prepare(" ", original = other).isPlainRepost)
        assertFalse(service.prepare("look", original = other).isPlainRepost)
    }

    @Test
    fun whatTheSpecsWouldRefuseIsRefusedFirst() {
        service.prepare("👍".repeat(2_000))
        assertFails<WriteException.Rejected> { service.prepare("a".repeat(2_001)) }
        assertFails<WriteException.Rejected> { service.prepare("a", explicitTags = listOf("two words")) }
        assertFails<WriteException.Rejected> { service.prepare("a", explicitTags = "a b c d e f".split(" ")) }
        assertEquals(5, service.prepare("a", explicitTags = "a b c d e A".split(" ")).tagLabels.size)
    }

    // Publishing

    @Test
    fun aLostAnswerIsRetriedWithTheSameObject() = runTest {
        val post = service.prepare("Hello")
        session.afterWrite = { throw GrantException.Network() }
        assertFails<WriteException.TryAgain> { service.publish(post) }
        session.afterWrite = {}
        service.publish(post)
        assertEquals("the same URL and the same bytes", listOf(post.sent(), post.sent()), session.writes)
        assertEquals("one post", mapOf(post.version.versionUrl to post.version.json), session.stored)
        assertNotEquals("preparing again is another post", post.version.url, service.prepare("Hello").version.url)
    }

    @Test
    fun aRefusedPostIsNotStoredAndWritesNoTag() = runTest {
        val post = service.prepare("Hello #tag")
        session.beforeWrite = { throw GrantException.Server(502) }
        assertEquals(502, assertFails<WriteException.TryAgain> { service.publishAndTag(post) }.status)
        assertEquals(listOf(post.sent()), session.writes)
        assertTrue(session.stored.isEmpty())

        session.beforeWrite = {}
        assertEquals(TagOutcome(listOf("tag"), emptyList()), service.publishAndTag(post))
        assertEquals(listOf(post.version.versionUrl, post.version.versionUrl, tagUrl("tag", post.version.url)), written())
    }

    @Test
    fun failuresSayWhatTheUserCanDo() {
        for (error in listOf(GrantException.AuthRejected(), GrantException.Closed())) {
            assertTrue("$error", writeException(error) is WriteException.NotSignedIn)
        }
        assertTrue(writeException(GrantException.Invalid()) is WriteException.Rejected)
        assertTrue(writeException(GrantException.Server(507)) is WriteException.StorageFull)
        for ((error, status) in listOf(
            GrantException.Unauthorized() to null,
            GrantException.Network() to null,
            GrantException.RecordUnresolved() to null,
            GrantException.HomeserverUnreachable() to null,
            GrantException.Cancelled() to null,
            GrantException.Forbidden() to 403,
            GrantException.NotFound() to 404,
            GrantException.RateLimited() to 429,
            GrantException.Server(500) to 500,
        )) assertEquals("$error", status, (writeException(error) as WriteException.TryAgain).status)
    }

    @Test
    fun tagsAreWrittenOnceASlowPostIsAccepted() = runTest {
        val post = service.prepare("Hello", explicitTags = listOf("a", "b"))
        val answer = CompletableDeferred<Unit>()
        session.afterWrite = { if (it == post.sent()) answer.await() }
        val outcome = async { service.publishAndTag(post) }
        runCurrent()
        assertEquals(listOf(post.sent()), session.writes)
        answer.complete(Unit)
        assertEquals(TagOutcome(listOf("a", "b"), emptyList()), outcome.await())
        assertEquals(listOf(post.version.versionUrl) + listOf("a", "b").map { tagUrl(it, post.version.url) }, written())
    }

    @Test
    fun aFailedTagFailsNeitherThePostNorTheOtherTags() = runTest {
        val post = service.prepare("Hello", explicitTags = listOf("a", "b", "c"))
        session.beforeWrite = { if (it.url == tagUrl("b", post.version.url)) throw GrantException.Network() }
        assertEquals(TagOutcome(listOf("a", "c"), listOf("b")), service.publishAndTag(post))
    }

    @Test
    fun aPlainRepostsTagsGoOnTheOriginalAndAQuotesOnTheQuote() = runTest {
        val repost = service.prepare("", original = other, explicitTags = listOf("a"))
        val quote = service.prepare("look", original = other, explicitTags = listOf("a"))
        service.publishAndTag(repost)
        service.publishAndTag(quote)
        val original = objects.postUrl(other.author, other.id)
        assertEquals(original, repost.repostedUrl)
        assertEquals(
            listOf(repost.version.versionUrl, tagUrl("a", original), quote.version.versionUrl, tagUrl("a", quote.version.url)),
            written(),
        )
    }

    // The login

    @Test
    fun nothingIsWrittenAfterASignOut() = runTest {
        val post = service.prepare("Hello #tag")
        holder.drop()
        assertFails<WriteException.NotSignedIn> { service.publishAndTag(post) }
        assertFails<WriteException.NotSignedIn> { service.delete("1") }
        assertFails<WriteException.NotSignedIn> { service.prepareEdit(PostRef(PUBKY, "1"), "x") }
        assertTrue(session.writes.isEmpty() && session.reads.isEmpty())
    }

    @Test
    fun aLoginThatEndsHalfWayWritesNoMoreNotEvenAsTheSamePubkyAgain() = runTest {
        for (next in listOf(homeserver("other-pubky"), homeserver())) {
            val current = homeserver()
            val service = PostWriteService(holder, holder.install(current), objects)
            val post = service.prepare("Hello", explicitTags = listOf("a", "b"))
            // The user signs out and in again while the first tag is on its way.
            current.afterWrite = { if (it.url != post.version.versionUrl) holder.install(next) }
            assertEquals(TagOutcome(listOf("a"), listOf("b")), service.publishAndTag(post))
            assertEquals(2, current.writes.size)
            assertFails<WriteException.NotSignedIn> { service.publish(post) }
            assertTrue("the next login wrote ${next.writes.size}", next.writes.isEmpty())
        }
    }

    @Test
    fun aDeletionStopsWhenTheLoginEnds() = runTest {
        val directory = objects.postUrl(PUBKY, "1") + "/"
        session.stored += mapOf("${directory}1" to "{}", "${directory}2" to "{}")
        val next = homeserver().apply { stored += session.stored }
        session.afterWrite = { holder.install(next) }
        assertFails<WriteException.NotSignedIn> { service.delete("1") }
        assertEquals(listOf("${directory}2"), session.stored.keys.toList())
        assertTrue(next.writes.isEmpty())
    }

    @Test
    fun aRefusedGrantEndsTheLogin() = runTest {
        session.beforeWrite = { throw GrantException.AuthRejected() }
        val post = service.prepare("Hello")
        assertFails<WriteException.NotSignedIn> { service.publish(post) }
        assertFalse(holder.isCurrent(login))
    }

    @Test
    fun aPostIsNotPublishedByTheServiceOfALaterLogin() = runTest {
        val post = service.prepare("Hello", explicitTags = listOf("a"))
        forEachLaterLogin { later -> later.publish(post) }
    }

    @Test
    fun aPostsTagsAreNotWrittenByTheServiceOfALaterLogin() = runTest {
        val post = service.prepare("Hello", explicitTags = listOf("a"))
        service.publish(post)
        forEachLaterLogin { later -> later.writeTags(post) }
    }

    /** [write] is refused, and nothing sent, by a new service after a sign-in of the same pubky and after one of another. */
    private suspend fun forEachLaterLogin(write: suspend (PostWriteService) -> Unit) {
        for (pubky in listOf(PUBKY, "other-pubky")) {
            val next = homeserver(pubky)
            val later = PostWriteService(holder, holder.install(next), objects)
            assertFails<WriteException.NotSignedIn> { write(later) }
            assertTrue("$pubky sent something", next.writes.isEmpty() && next.reads.isEmpty())
        }
    }

    @Test
    fun cancellingStopsTheTagsNotYetSent() = runTest {
        val post = service.prepare("Hello", explicitTags = listOf("a", "b"))
        session.beforeWrite = { if (it.url != post.version.versionUrl) CompletableDeferred<Unit>().await() }
        var ended = false
        val job = launch {
            service.publishAndTag(post)
            ended = true
        }
        runCurrent()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse("a cancellation is no outcome", ended)
        assertEquals(listOf(post.version.versionUrl, tagUrl("a", post.version.url)), written())
    }

    // Editing

    private val mine = PostRef(PUBKY, "1")
    private fun stored(content: String, kind: String = "image", attachments: String = """[{"uri":"file","alt":"é"}]""") =
        """{"content":"$content","kind":"$kind","parent":"parent","embed":"embed","attachments":$attachments,"extra":[1]}"""

    private fun store(json: String, editId: String = "1") {
        session.stored["${objects.postUrl(PUBKY, mine.id)}/$editId"] = json
    }

    @Test
    fun anEditIsTheNewestVersionWithAnotherText() = runTest {
        store(stored("First"))
        store(stored("Third"), "3")
        store(stored("Second"), "2")
        val edit = service.prepareEdit(mine, " See example.com #tag ")
        assertEquals(stored("See example.com #tag"), edit.version.json)
        assertEquals(objects.postUrl(PUBKY, "1"), edit.version.url)
        assertTrue(edit.version.editId, edit.version.editId.startsWith("3+"))
        assertEquals("a link does not change it", PostKind.IMAGE, edit.kind)
        assertEquals(listOf("file"), edit.attachments)
        assertEquals("parent" to "embed", edit.parentUrl to edit.repostedUrl)
        assertTrue(session.writes.isEmpty())

        session.afterWrite = { throw GrantException.Network() }
        assertFails<WriteException.TryAgain> { service.publishAndTag(edit) }
        session.afterWrite = {}
        assertEquals("an edit writes no tags", TagOutcome(emptyList(), emptyList()), service.publishAndTag(edit))
        assertEquals(listOf(edit.sent(), edit.sent()), session.writes)
        assertEquals("the versions before it stay", 4, session.stored.size)
    }

    @Test
    fun onlyAPostWithFilesCanLoseItsText() = runTest {
        store(stored("Caption"))
        assertEquals("", service.prepareEdit(mine, " ").content)
        store(stored("Quote", kind = "note", attachments = "[]"))
        assertFails<WriteException.Rejected> { service.prepareEdit(mine, " ") }
        assertFails<WriteException.Rejected> { service.prepareEdit(mine, "a".repeat(2_001)) }
    }

    @Test
    fun whatIsNoPlainPostOfTheUsersIsNotEdited() = runTest {
        assertFails<WriteException.Rejected> { service.prepareEdit(other, "x") }
        assertEquals("never stored", 404, assertFails<WriteException.TryAgain> { service.prepareEdit(mine, "x") }.status)
        for (json in listOf(stored("x", kind = "article"), stored("x", kind = "collection"), stored("x", kind = "new"), "{", "[]")) {
            store(json)
            assertFails<WriteException.Rejected> { service.prepareEdit(mine, "x") }
        }
    }

    // Articles

    private val cover = PostAttachment("cover", "cover.jpg", "image/jpeg")

    /** An article as it is stored, with members of both objects that the app does not know. */
    private fun storedArticle(title: String = "Old", body: String = "Old body", cover: String = ""","cover_image":"cover"""", kind: String = "article"): String {
        val envelope = """{"title":"$title","body":"$body"$cover,"later":{"a":[1]}}"""
        return stored(envelope.replace("\"", "\\\""), kind = kind)
    }

    private fun PreparedPost.article() = checkNotNull(ArticleContent.parse(content))

    @Test
    fun anArticleHasItsCoverInItsEnvelopeAndTheTagsOfItsBody() = runTest {
        val post = service.prepareArticle("  About #titletag ", "\n Intro #swift and #Bitcoin\n\n# Heading #nope\n\n- #listed \n", cover, listOf("Explicit", "bitcoin"))
        val article = post.article()
        assertEquals("About #titletag", article.title)
        assertEquals("the body stays as typed", "\n Intro #swift and #Bitcoin\n\n# Heading #nope\n\n- #listed \n", article.body)
        assertEquals("cover", article.coverImage)
        assertEquals(PostKind.ARTICLE, post.kind)
        assertEquals("the cover is none of its files", emptyList<String>(), post.attachments)
        assertEquals(null to null, post.parentUrl to post.repostedUrl)
        assertEquals(listOf("explicit", "bitcoin", "swift", "listed"), post.tagLabels)
        assertEquals("its tags are its own", post.version.url, post.tagTarget)
        assertFalse("nothing of it is printed", "swift" in post.toString())
        assertEquals(listOf("a", "b", "c", "d", "e"), service.prepareArticle("T", "#c #d #e #f", explicitTags = listOf("a", "b", "c")).tagLabels)
        assertFalse(service.prepareArticle("T", "B").article().hasCoverImageField)
        assertTrue("nothing is sent", session.writes.isEmpty() && session.reads.isEmpty())
    }

    @Test
    fun anArticleThatCannotBePublishedIsNotMade() = runTest {
        for ((title, body) in listOf("" to "B", " \n " to "B", "T" to "", "T" to "  ", "t".repeat(101) to "B", "T" to "b".repeat(50_001))) {
            assertFails<WriteException.Rejected> { service.prepareArticle(title, body) }
            assertFails<WriteException.Rejected> { service.prepareArticleEdit(mine, title, body) }
        }
        assertFails<WriteException.Rejected> { service.prepareArticle("T", "B", explicitTags = listOf("two words")) }
        assertFails<WriteException.Rejected> { service.prepareArticle("T", "B", explicitTags = "a b c d e f".split(" ")) }
        assertTrue(session.reads.isEmpty())
    }

    @Test
    fun anArticlesEditKeepsItsCoverItsFilesAndWhatTheAppDoesNotKnow() = runTest {
        store(storedArticle("First", cover = ""))
        store(storedArticle("Second"), "2")
        val edit = service.prepareArticleEdit(mine, " New ", "New body\n")
        assertTrue("over the newest", edit.version.editId.startsWith("2+"))
        assertEquals("New" to "New body\n", edit.article().let { it.title to it.body })
        assertEquals("the cover", "cover", edit.article().coverImage)
        assertTrue("the envelope's own", """"later":{"a":[1]}""" in edit.content)
        assertTrue("the post's own", """"extra":[1]""" in edit.version.json)
        assertEquals(listOf("file"), edit.attachments)
        assertEquals(PostKind.ARTICLE, edit.kind)
        assertEquals("an edit writes no tags", emptyList<String>(), service.prepareArticleEdit(mine, "T", "#tag").tagLabels)

        store(storedArticle(cover = ""), "3")
        assertFalse("none stays none", service.prepareArticleEdit(mine, "T", "B").article().hasCoverImageField)
        assertTrue(session.writes.isEmpty())
    }

    @Test
    fun onlyAWholeArticleOfTheUsersIsEditedAsOne() = runTest {
        assertFails<WriteException.Rejected> { service.prepareArticleEdit(other, "T", "B") }
        assertEquals("never stored", 404, assertFails<WriteException.TryAgain> { service.prepareArticleEdit(mine, "T", "B") }.status)
        for (json in listOf(storedArticle(kind = "note"), storedArticle(kind = "collection"), stored("words", kind = "article"), "{")) {
            store(json)
            assertFails<WriteException.Rejected> { service.prepareArticleEdit(mine, "T", "B") }
        }
    }

    /** As on iOS, whose editor opens a malformed article as text: the specs then take nothing but an envelope. */
    @Test
    fun aMalformedArticleIsEditedAsTextOfAnyLengthThatTheSpecsTake() = runTest {
        store(stored("words", kind = "article"))
        val envelope = """{"title":"T","body":"${"b".repeat(3_000)}"}"""
        assertEquals(envelope, service.prepareEdit(mine, envelope).content)
        assertFails<WriteException.Rejected> { service.prepareEdit(mine, "other words") }
    }

    @Test
    fun whatABodyShowsIsCheckedForItsAuthor() = runTest {
        val names = PostWriteService(holder, login, objects, CrateRulesV1MediaNames)
        assertEquals(ArticleRules.Blocker.FOREIGN_FILE, names.articleBlocker("![](pubky://$PUBKY/pub/pubky.app/files/1)"))
        assertEquals(null, names.articleBlocker("![](pubky://someone/pub/pubky.app/files/1) ![](attachment:0)", keptSlots = 1))
    }

    // Deleting

    @Test
    fun aDeletionFollowsThePlanAndPassesWhatIsGone() = runTest {
        val public = objects.postUrl(PUBKY, "1")
        val hidden = objects.privatePostUrl(PUBKY, "1")
        val kept = "${objects.postUrl(PUBKY, "2")}/2"
        session.stored += listOf("$public/2", "$hidden/3", "$public/1", kept).associateWith { "{}" }
        service.delete("1")
        assertEquals(listOf("fake://$PUBKY/old/1", "$public/1", "$public/2", "$hidden/3").map { SentWrite(it, null) }, session.writes)
        assertEquals(setOf(kept), session.stored.keys)
    }

    @Test
    fun aDeletionThatFailedGoesOnFromThere() = runTest {
        val public = objects.postUrl(PUBKY, "1")
        session.stored += listOf("$public/1", "$public/2").associateWith { "{}" }
        session.afterWrite = { throw GrantException.Network() }
        assertFails<WriteException.TryAgain> { service.delete("1") }
        assertEquals("the rest waits", setOf("$public/2"), session.stored.keys)
        session.afterWrite = {}
        service.delete("1")
        assertTrue(session.stored.isEmpty())
        service.delete("1")
    }

    @Test
    fun aListingThatFailsDeletesNothing() = runTest {
        session.listing = { throw GrantException.Network() }
        assertFails<WriteException.TryAgain> { service.delete("1") }
        assertTrue(session.writes.isEmpty())
    }
}
