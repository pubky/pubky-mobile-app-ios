package app.pubky.social

import app.pubky.compose.FRIEND
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.VIEWER
import app.pubky.compose.WriteException
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedReach
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.UserStreamSource
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `FollowTests`, over the write service, a made-up homeserver and the real cache. What the crate builds is `SocialObjectsContractTest`'s. */
@OptIn(ExperimentalCoroutinesApi::class)
class FollowsTest {
    @get:Rule
    val disk = TemporaryFolder()

    private val v1 = "fake://$VIEWER/follow/$FRIEND"
    private val old = "fake://$VIEWER/old/follow/$FRIEND"

    private inner class Rig(test: TestScope) {
        val own = OwnPostsRig(disk.root, UnconfinedTestDispatcher(test.testScheduler))
        val session = FakeSession(VIEWER)
        val holder = SessionHolder()
        val login: SessionLogin = holder.install(session)
        val service = SocialWriteService(holder, login, FakeSocialObjects())
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(test.testScheduler))
        val follows = Follows(service, own.reader, scope)

        /** What Nexus says unless told otherwise: the viewer does not follow them. */
        val isFollowing get() = follows.isFollowing(FRIEND, nexus = false)
        val sent get() = session.writes.map { it.url }

        fun press(nexus: Boolean = false) = follows.toggle(FRIEND, nexus)
    }

    private fun onRig(body: suspend TestScope.(Rig) -> Unit) = runTest {
        val rig = Rig(this)
        try {
            body(rig)
        } finally {
            rig.scope.cancel()
        }
    }

    private suspend inline fun <reified E : WriteException> assertFails(crossinline call: suspend () -> Unit) {
        try {
            call()
        } catch (error: WriteException) {
            if (error is E) return
            throw AssertionError("another failure", error)
        }
        throw AssertionError("did not fail")
    }

    // What is sent

    @Test
    fun aFollowIsOnePutAndItsEndDeletesTheOldFileFirst() = onRig { rig ->
        rig.service.follow(FRIEND)
        val put = rig.session.writes.single()
        assertEquals(v1, put.url)
        assertTrue("the crate's object", checkNotNull(put.text).startsWith("""{"made":"""))
        rig.service.unfollow(FRIEND)
        assertEquals("the old file was never there", listOf(SentWrite(old, null), SentWrite(v1, null)), rig.session.writes.drop(1))
        assertTrue(rig.session.stored.isEmpty())
        rig.service.unfollow(FRIEND)
        assertEquals("nothing left to delete is no failure", 5, rig.session.writes.size)
    }

    @Test
    fun nothingIsSentForWhatIsNoPubkyOrOnceTheLoginHasEnded() = onRig { rig ->
        assertFails<WriteException.Rejected> { rig.service.follow(FakeSocialObjects.NO_PUBKY) }
        assertFails<WriteException.Rejected> { rig.service.unfollow(FakeSocialObjects.NO_PUBKY) }
        rig.holder.drop()
        assertFails<WriteException.NotSignedIn> { rig.service.follow(FRIEND) }
        val next = FakeSession(VIEWER).also(rig.holder::install)
        assertFails<WriteException.NotSignedIn> { rig.service.unfollow(FRIEND) }
        assertTrue(rig.sent.isEmpty() && next.writes.isEmpty())
    }

    // What is shown

    @Test
    fun aPressShowsAtOnceHoldsAgainstNexusAndDropsWhatIsCachedOfIt() = onRig { rig ->
        val dropped = listOf(Key.userView(FRIEND, VIEWER), Key.userView(VIEWER, VIEWER)) +
            listOf(FeedReach.FOLLOWING, FeedReach.FRIENDS, FeedReach.NETWORK).map { Key.timeline(FeedFilter(it), VIEWER) } +
            listOf(UserStreamSource.FOLLOWING, UserStreamSource.FRIENDS).map { Key.users(it, VIEWER, VIEWER) } +
            Key.users(UserStreamSource.FOLLOWERS, FRIEND, VIEWER)
        val kept = listOf(
            Key.timeline(FeedFilter(FeedReach.ALL), VIEWER),
            Key.users(UserStreamSource.FOLLOWERS, VIEWER, VIEWER),
            Key.users(UserStreamSource.FOLLOWING, FRIEND, VIEWER),
        )
        rig.own.fill(dropped + kept)
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }

        assertFalse(rig.isFollowing)
        rig.press()
        assertTrue("before the answer", rig.isFollowing && rig.follows.isPending(FRIEND))
        assertEquals("not before it is accepted", (dropped + kept).toSet(), rig.own.left(dropped + kept))
        answer.complete(Unit)
        runCurrent()
        assertTrue("Nexus lags behind", rig.isFollowing && !rig.follows.isPending(FRIEND))
        assertNull(rig.follows.lastError)
        assertEquals(kept.toSet(), rig.own.left(dropped + kept))

        rig.press(nexus = true)
        assertFalse("after Nexus caught up", rig.follows.isFollowing(FRIEND, nexus = true))
        assertEquals(listOf(v1, old, v1), rig.sent)
    }

    @Test
    fun aRefusedWriteIsTakenBackSaysWhyOnceAndSucceedsWhenRepeated() = onRig { rig ->
        rig.own.fill(followKeys(FRIEND, VIEWER))
        rig.session.beforeWrite = { throw GrantException.Server(500) }
        rig.press()
        assertFalse("taken back", rig.isFollowing || rig.follows.isPending(FRIEND))
        assertEquals(500, (rig.follows.lastError as WriteException.TryAgain).status)
        assertEquals("nothing changed", followKeys(FRIEND, VIEWER).toSet(), rig.own.left(followKeys(FRIEND, VIEWER)))
        assertTrue("Nexus's word counts again", rig.follows.isFollowing(FRIEND, nexus = true))
        rig.follows.dismissError()
        assertNull(rig.follows.lastError)

        rig.press()
        assertTrue(rig.follows.lastError is WriteException.TryAgain)
        rig.session.beforeWrite = {}
        rig.press()
        assertTrue(rig.isFollowing)
        assertNull("the next press clears it", rig.follows.lastError)

        // Refused now, it goes back to what this login wrote, not to what Nexus still says.
        rig.session.beforeWrite = { throw GrantException.Network() }
        rig.press()
        assertTrue(rig.isFollowing)
    }

    /** The follow was stored: pressed again it is one file still, and an unfollow broken off half way goes on. */
    @Test
    fun aLostAnswerIsAFailureThatCanBeRepeated() = onRig { rig ->
        rig.session.afterWrite = { throw GrantException.Network() }
        rig.press()
        assertFalse(rig.isFollowing)
        rig.session.afterWrite = {}
        rig.press()
        assertTrue(rig.isFollowing)
        assertEquals(setOf(v1), rig.session.stored.keys)

        rig.session.stored[old] = "{}"
        rig.session.afterWrite = { throw GrantException.Network() }
        rig.press()
        assertTrue(rig.isFollowing)
        assertEquals("the old one is gone", setOf(v1), rig.session.stored.keys)
        rig.session.afterWrite = {}
        rig.press()
        assertFalse(rig.isFollowing)
        assertTrue(rig.session.stored.isEmpty())
    }

    @Test
    fun oneWriteAtATimeForEachPersonAndNoneForTheViewer() = onRig { rig ->
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        rig.press()
        rig.press()
        rig.press(nexus = true)
        assertTrue("the second press is not the opposite", rig.isFollowing)
        rig.follows.toggle("someone-else", nexus = false)
        rig.follows.toggle(VIEWER, nexus = false)
        assertEquals("the other person does not wait", listOf(v1, "fake://$VIEWER/follow/someone-else"), rig.sent)
        answer.complete(Unit)
        runCurrent()
        assertFalse(rig.follows.canFollow(VIEWER) || rig.follows.isFollowing(VIEWER, nexus = false))
        assertEquals(2, rig.sent.size)
        assertNull(rig.follows.lastError)
    }

    // The end of the login

    @Test
    fun aLateAnswerOfAnEndedLoginShowsNothingAndLeavesTheNextOnesCacheAlone() = onRig { rig ->
        for (fails in listOf(false, true)) {
            val answer = CompletableDeferred<Unit>()
            val own = OwnPostsRig(disk.root.resolve("$fails"), UnconfinedTestDispatcher(testScheduler))
            val follows = Follows(rig.service, own.reader, rig.scope)
            rig.session.beforeWrite = {
                answer.await()
                if (fails) throw GrantException.Network()
            }
            own.fill(listOf("activated"))
            follows.toggle(FRIEND, nexus = false)
            assertTrue(follows.isFollowing(FRIEND, nexus = false))

            // As a login's end does, and the next login of the same account then reads into the cache.
            own.reader.close()
            own.cache.endReads()
            assertFalse("nothing of it is shown", follows.isFollowing(FRIEND, nexus = false))
            val next = NexusReader(VIEWER, own.repository)
            val keys = followKeys(FRIEND, VIEWER)
            next.read { _, epoch -> for (key in keys) own.cache.write(key, String.serializer(), key, epoch) }

            answer.complete(Unit)
            runCurrent()
            assertNull(follows.lastError)
            assertFalse(follows.isFollowing(FRIEND, nexus = false))
            assertEquals("the next login's pages", keys.toSet(), own.left(keys))
            val sent = rig.sent.size
            follows.toggle(FRIEND, nexus = false)
            assertEquals(sent, rig.sent.size)
        }
    }

    /** The end of the process's scope: nobody knows the answer, so what Nexus says is shown. */
    @Test
    fun aCancelledWriteIsTakenBackWithoutAnError() = onRig { rig ->
        rig.session.beforeWrite = { CompletableDeferred<Unit>().await() }
        rig.press()
        rig.scope.cancel()
        runCurrent()
        assertFalse(rig.isFollowing || rig.follows.isPending(FRIEND))
        assertNull(rig.follows.lastError)
    }
}
