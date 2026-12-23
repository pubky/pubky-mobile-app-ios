package app.pubky.social

import app.pubky.compose.FRIEND
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.VIEWER
import app.pubky.compose.WriteException
import app.pubky.compose.nexusPost
import app.pubky.moderation.ModerationRules
import app.pubky.moderation.Protections
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusTag
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS's `TagModelTests` and `TagWriteServiceTests`, over the write service, a made-up homeserver and the real cache. */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnTagsTest {
    @get:Rule
    val disk = TemporaryFolder()

    private val post = TagTarget(FRIEND, "1")
    private val profile = TagTarget(FRIEND)
    private val others = NexusTag("bitcoin", listOf("a"), 21)
    private val mine = NexusTag("mine", listOf("a", "b", VIEWER), 3)
    private val nexus = listOf(others, mine)

    private inner class Rig(test: TestScope) {
        val own = OwnPostsRig(disk.root, UnconfinedTestDispatcher(test.testScheduler))
        val session = FakeSession(VIEWER)
        val holder = SessionHolder()
        val objects = FakeSocialObjects()
        val service = SocialWriteService(holder, holder.install(session), objects)
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(test.testScheduler))
        val tags = own.posts.tags
        val tagging = Tagging(tags, own.reader, service, scope, objects::tagLabel)
        val sent get() = session.writes.map { it.url }

        fun shown(target: TagTarget = post) = tags.shown(target, nexus)

        fun shown(label: String, target: TagTarget = post) = shown(target).firstOrNull { it.label == label }

        fun press(label: String, target: TagTarget = post) = tagging.toggle(target, label, nexus)

        fun add(typed: String, target: TagTarget = post) = tagging.add(target, typed, nexus)

        fun url(label: String, target: String = "fake://$FRIEND/post/1") = objects.tagUrl(VIEWER, target, label)
    }

    private fun onRig(body: suspend TestScope.(Rig) -> Unit) = runTest {
        val rig = Rig(this)
        try {
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private val NexusTag?.isOwn get() = checkNotNull(this).isTaggedBy(VIEWER)

    // What is sent

    @Test
    fun aTagIsOnePutOnThePostOrProfileAndItsEndDeletesTheOldFilesFirst() = onRig { rig ->
        for ((target, url) in listOf(post to "fake://$FRIEND/post/1", profile to "fake://$FRIEND/profile")) {
            rig.session.writes.clear()
            rig.service.tag(target, "x")
            val put = rig.session.writes.single()
            assertEquals(rig.url("x", url), put.url)
            assertTrue("the crate's object", checkNotNull(put.text).startsWith("""{"made":"""))
            rig.service.untag(target, "x")
            assertEquals("the old file was never there", listOf(SentWrite(rig.url("x", "old/$url"), null), SentWrite(rig.url("x", url), null)), rig.session.writes.drop(1))
            assertTrue(rig.session.stored.isEmpty())
        }
    }

    // What is shown

    @Test
    fun aPressChangesTheCountAndWhoseItIsAtOnceOnThatTargetAlone() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        assertSame("nothing to add", nexus, rig.shown())
        rig.press("bitcoin")
        rig.press("mine")
        assertTrue("before the answer", rig.shown("bitcoin").isOwn && rig.tags.isPending(post, "bitcoin"))
        assertEquals(22L, rig.shown("bitcoin")?.taggersCount)
        assertEquals(listOf("a", VIEWER), rig.shown("bitcoin")?.taggers)
        assertFalse(rig.shown("mine").isOwn)
        assertEquals(2L, rig.shown("mine")?.taggersCount)
        assertEquals("another target", nexus, rig.shown(profile))
        answer.complete(Unit)
        runCurrent()
        assertFalse(rig.tags.isPending(post, "bitcoin"))
        assertEquals("Nexus has caught up: counted once", listOf(others.copy(taggers = listOf("a", VIEWER), taggersCount = 22)), rig.tags.shown(post, listOf(others.copy(taggers = listOf("a", VIEWER), taggersCount = 22))))
        rig.press("bitcoin")
        assertEquals("back to Nexus's", 21L, rig.shown("bitcoin")?.taggersCount)
    }

    @Test
    fun aNewLabelIsAChipAsItIsStoredAndCanBeRemovedAndAddedAgain() = onRig { rig ->
        rig.add(" New-Tag ")
        assertEquals(NexusTag("new-tag", listOf(VIEWER), 1, relationship = true), rig.shown().last())
        assertEquals(listOf("bitcoin", "mine", "new-tag"), rig.shown().map { it.label })
        rig.add("NEW-TAG")
        rig.add("mine")
        assertEquals("what is there is not sent again", 1, rig.sent.size)
        rig.press("new-tag")
        assertEquals(nexus, rig.shown())
        rig.add("new-tag")
        assertEquals("new-tag", rig.shown().last().label)
        assertTrue(rig.session.stored.keys.single() == rig.url("new-tag"))

        rig.add("bitcoin")
        assertEquals("a label that is there already", 22L, rig.shown("bitcoin")?.taggersCount)
    }

    @Test
    fun whatIsNoLabelIsNotSentAndSaidEachTime() = onRig { rig ->
        rig.add("   ")
        assertNull("nothing typed", rig.tags.lastError)
        rig.add("two words")
        val first = rig.tags.lastError
        assertTrue(first is TagFailure.NotAllowed)
        rig.add("x".repeat(21))
        assertNotSame(first, rig.tags.lastError)
        assertTrue(rig.sent.isEmpty() && rig.shown() == nexus)
        rig.add("fine")
        assertNull("the next one clears it", rig.tags.lastError)
    }

    @Test
    fun aRefusedChangeIsTakenBackSaysWhyAndSucceedsWhenRepeated() = onRig { rig ->
        rig.session.beforeWrite = { throw GrantException.Server(500) }
        rig.add("alpha")
        assertEquals(500, ((rig.tags.lastError as TagFailure.Refused).error as WriteException.TryAgain).status)
        rig.press("bitcoin")
        rig.press("mine")
        assertEquals("all as before", nexus, rig.shown())
        assertFalse(rig.tags.isPending(post, "alpha") || rig.tags.isPending(post, "mine"))
        rig.tags.dismissError()
        assertNull(rig.tags.lastError)

        rig.session.beforeWrite = {}
        rig.add("alpha")
        rig.press("mine")
        assertTrue(rig.shown("alpha").isOwn && !rig.shown("mine").isOwn)
        assertNull(rig.tags.lastError)

        // Refused now, they go back to what this login wrote, not to what Nexus still says.
        rig.session.beforeWrite = { throw GrantException.Network() }
        rig.press("alpha")
        rig.add("mine")
        assertTrue(rig.shown("alpha").isOwn && !rig.shown("mine").isOwn)
    }

    @Test
    fun aLostAnswerIsAFailureThatCanBeRepeated() = onRig { rig ->
        rig.session.afterWrite = { throw GrantException.Network() }
        rig.add("alpha")
        assertNull(rig.shown("alpha"))
        rig.session.afterWrite = {}
        rig.add("alpha")
        assertTrue(rig.shown("alpha").isOwn)
        assertEquals("one file", setOf(rig.url("alpha")), rig.session.stored.keys)
    }

    @Test
    fun oneWriteAtATimeForEachLabelOnEachTargetAndTheFailureOfOneIsNotTheOthers() = onRig { rig ->
        val answers = mapOf("beta" to CompletableDeferred<Unit>(), "alpha" to CompletableDeferred())
        rig.session.beforeWrite = { write -> answers.entries.first { "/tag/${it.key}/" in write.url }.value.await() }
        rig.add("beta")
        rig.add("beta")
        rig.press("beta")
        rig.add("alpha")
        rig.add("beta", profile)
        assertEquals(listOf(rig.url("beta"), rig.url("alpha"), rig.url("beta", "fake://$FRIEND/profile")), rig.sent)
        checkNotNull(answers["beta"]).completeExceptionally(GrantException.Network())
        runCurrent()
        assertTrue(rig.tags.lastError is TagFailure.Refused)
        assertNull(rig.shown("beta"))
        checkNotNull(answers["alpha"]).complete(Unit)
        runCurrent()
        assertTrue(rig.shown("alpha").isOwn)
        assertEquals(3, rig.sent.size)
    }

    @Test
    fun anAcceptedChangeDropsTheCachedViewOfItsTargetAndARefusedOneDoesNot() = onRig { rig ->
        val ofPost = Key.post("$FRIEND:1", VIEWER)
        val ofProfile = Key.userView(FRIEND, VIEWER)
        rig.own.fill(listOf(ofPost, ofProfile))
        rig.session.beforeWrite = { throw GrantException.Network() }
        rig.add("alpha")
        assertEquals(setOf(ofPost, ofProfile), rig.own.left(listOf(ofPost, ofProfile)))
        rig.session.beforeWrite = {}
        rig.add("alpha")
        assertEquals(setOf(ofProfile), rig.own.left(listOf(ofPost, ofProfile)))
        rig.add("alpha", profile)
        assertTrue(rig.own.left(listOf(ofPost, ofProfile)).isEmpty())
    }

    /** What a card is blurred by is what Nexus gave: the overlay is asked for apart ([app.pubky.compose.OwnPosts.shown] leaves tags alone). */
    @Test
    fun theViewersOwnTagNeitherBlursAPostNorUncoversOne() = onRig { rig ->
        val rules = ModerationRules.PRODUCTION
        val label = rules.labels.first()
        val protections = Protections(rules)
        val plain = nexusPost("1", FRIEND)
        rig.tags.showWritten(listOf(label), post)
        assertFalse(protections.isBlurred(plain.id, rig.own.posts.shown(plain).post.tags))
        val flagged = nexusPost("2", FRIEND, tags = listOf(NexusTag(label, listOf(rules.moderatorId), 1)))
        rig.tagging.toggle(TagTarget.of(flagged), label, flagged.post.tags)
        assertTrue(protections.isBlurred(flagged.id, rig.own.posts.shown(flagged).post.tags))
    }

    // The end of the login

    @Test
    fun aLateAnswerOfAnEndedLoginShowsNothingAndLeavesTheNextOnesCacheAlone() = onRig { rig ->
        for (fails in listOf(false, true)) {
            val answer = CompletableDeferred<Unit>()
            val own = OwnPostsRig(disk.root.resolve("$fails"), UnconfinedTestDispatcher(testScheduler))
            val tags = own.posts.tags
            val tagging = Tagging(tags, own.reader, rig.service, rig.scope, rig.objects::tagLabel)
            rig.session.beforeWrite = {
                answer.await()
                if (fails) throw GrantException.Network()
            }
            val key = Key.post("$FRIEND:1", VIEWER)
            own.fill(listOf(key))
            tagging.add(post, "alpha", nexus)
            assertEquals(3, tags.shown(post, nexus).size)

            // As a login's end does, and the next login of the same account then reads into the cache.
            own.reader.close()
            own.cache.endReads()
            assertEquals("nothing of it is shown", nexus, tags.shown(post, nexus))
            NexusReader(VIEWER, own.repository).read { _, epoch -> own.cache.write(key, String.serializer(), key, epoch) }

            answer.complete(Unit)
            runCurrent()
            val sent = rig.sent.size
            tagging.add(post, "two words", nexus)
            tagging.add(post, "beta", nexus)
            tags.showWritten(listOf("gamma"), post)
            assertNull(tags.lastError)
            assertEquals(nexus, tags.shown(post, nexus))
            assertEquals("the next login's page", setOf(key), own.left(listOf(key)))
            assertEquals(sent, rig.sent.size)
        }
    }

    @Test
    fun aCancelledWriteIsTakenBackWithoutAnError() = onRig { rig ->
        rig.session.beforeWrite = { CompletableDeferred<Unit>().await() }
        rig.add("alpha")
        rig.scope.cancel()
        runCurrent()
        assertEquals(nexus, rig.shown())
        assertNull(rig.tags.lastError)
    }

    @Test
    fun nothingIsPrintedOfWhoOrWhat() = assertFalse(FRIEND in post.toString())
}
