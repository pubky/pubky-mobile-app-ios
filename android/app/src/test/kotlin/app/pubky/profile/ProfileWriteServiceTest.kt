package app.pubky.profile

import app.pubky.compose.VIEWER
import app.pubky.compose.WriteException
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.ProfileValue
import app.pubky.session.FakeSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** One change of `profile.json`: read, changed and stored whole. What the crate builds is `SocialObjectsContractTest`'s. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileWriteServiceTest {
    @get:Rule
    val disk = TemporaryFolder()

    /** What [call] fails with. */
    private suspend fun failure(call: suspend () -> Unit): Exception {
        try {
            call()
        } catch (error: Exception) {
            return error
        }
        throw AssertionError("did not fail")
    }

    @Test
    fun onlyWhatIsChangedChangesAndUnknownMembersStay() = runTest {
        val rig = ProfileRig(this, disk.root)
        val written = rig.service.update { it.copy(bio = "Another") }
        assertEquals("Another", written.bio)
        assertEquals(json(PUBLISHED) + ("bio" to JsonPrimitive("Another")), rig.stored)
        assertEquals("one read and one write", 1 to 1, rig.session.reads.size to rig.session.writes.size)
    }

    /** The app keeps no copy that it would write back. */
    @Test
    fun whatAnotherClientStoredBetweenTwoChangesIsKept() = runTest {
        val rig = ProfileRig(this, disk.root)
        rig.service.update { it.copy(name = "First") }
        rig.session.stored[PROFILE_URL] = """{"name":"Elsewhere","status":"sick","new_ext":1}"""
        rig.service.update { it.copy(bio = "Here") }
        assertEquals(
            json("""{"name":"Elsewhere","status":"sick","new_ext":1,"bio":"Here","image":null,"links":null}"""),
            rig.stored,
        )
    }

    /** As some clients store it; the crate refuses it. */
    @Test
    fun anEmptyPictureAddressIsStoredAsNoPicture() = runTest {
        val rig = ProfileRig(this, disk.root, """{"name":"Satoshi","image":""}""")
        rig.service.update { it.copy(status = "away") }
        assertEquals(null, rig.stored.text("image"))
        assertEquals("away", rig.stored.text("status"))
    }

    @Test
    fun aProfileThatIsGoneIsNotMadeAgain() = runTest {
        val rig = ProfileRig(this, disk.root, published = null)
        assertTrue(failure { rig.service.update { it } } is ProfileGoneException)
        assertTrue(rig.session.writes.isEmpty())
    }

    @Test
    fun whatIsNoProfileOrCouldNotBeReadIsNotWrittenOver() = runTest {
        for ((index, stored) in listOf("not json", "[]", """{"bio":"no name"}""", """{"name":5}""", """{"name":"Sat","links":"none"}""").withIndex()) {
            val rig = ProfileRig(this, disk.root.resolve("$index"), stored)
            assertTrue(stored, failure { rig.service.update { it.copy(name = "New") } } is WriteException.Rejected)
            assertTrue(stored, rig.session.writes.isEmpty())
        }
        val rig = ProfileRig(this, disk.root.resolve("unread"))
        rig.session.text = { throw GrantException.Server(503) }
        assertEquals(503, (failure { rig.service.update { it } } as WriteException.TryAgain).status)
        assertTrue(rig.session.writes.isEmpty())
    }

    /** Else the second would be made to the profile without the first, and take it back. */
    @Test
    fun aChangeWaitsForTheWholeOneBeforeItAndKeepsIt() = runTest {
        val rig = ProfileRig(this, disk.root)
        val answer = CompletableDeferred<Unit>()
        rig.session.beforeWrite = { answer.await() }
        launch(UnconfinedTestDispatcher(testScheduler)) { rig.service.update { it.copy(name = "First") } }
        launch(UnconfinedTestDispatcher(testScheduler)) { rig.service.update { it.copy(bio = "Second") } }
        launch(UnconfinedTestDispatcher(testScheduler)) { rig.service.update { it.copy(status = "third") } }
        runCurrent()
        assertEquals("nothing is read before the first is stored", 1 to 1, rig.session.reads.size to rig.session.writes.size)
        answer.complete(Unit)
        runCurrent()
        assertEquals(listOf("First", "First", "First"), rig.sent("name"))
        assertEquals(listOf("A bio", "Second", "Second"), rig.sent("bio"))
        assertEquals(listOf("working", "working", "third"), rig.sent("status"))
    }

    /** It was stored: the same change again is the same profile. */
    @Test
    fun aLostAnswerIsAFailureThatCanBeRepeated() = runTest {
        val rig = ProfileRig(this, disk.root)
        rig.session.afterWrite = { throw GrantException.Network() }
        assertTrue(failure { rig.service.update { it.copy(name = "New") } } is WriteException.TryAgain)
        val stored = rig.stored
        rig.session.afterWrite = {}
        rig.service.update { it.copy(name = "New") }
        assertEquals(stored, rig.stored)
        assertEquals("New", stored.text("name"))
    }

    /** Also when the same account has signed in again by the time the profile has been read. */
    @Test
    fun nothingIsStoredOnceTheLoginHasEndedBetweenTheReadAndTheWrite() = runTest {
        val rig = ProfileRig(this, disk.root)
        val read = CompletableDeferred<Unit>()
        rig.session.text = { url -> read.await().let { rig.session.stored[url] } }
        val changes = listOf("first", "waiting").map { async(UnconfinedTestDispatcher(testScheduler)) { failure { rig.service.update { p -> p.copy(status = it) } } } }
        rig.holder.drop()
        val next = FakeSession(VIEWER).also(rig.holder::install)
        read.complete(Unit)
        for (change in changes) assertTrue(change.await() is WriteException.NotSignedIn)
        assertTrue(rig.session.writes.isEmpty() && next.writes.isEmpty())
        assertTrue("the one that waited read nothing", rig.session.reads.size == 1 && next.reads.isEmpty())
    }

    /** What the account's deletion goes by: whatever is asked for meanwhile is sent after it, or never when the login ended in it. */
    @Test
    fun everyKindOfWriteWaitsWhileSomethingElseHasTheTurn() = runTest {
        for (endsLogin in listOf(false, true)) {
            val rig = ProfileRig(this, disk.newFolder())
            val form = rig.form().apply { typeName("Hal") }
            val done = CompletableDeferred<Unit>()
            val unconfined = UnconfinedTestDispatcher(testScheduler)
            val exclusive = async(unconfined) {
                rig.service.oneAtATime.withLock {
                    done.await()
                    if (endsLogin) rig.holder.drop()
                }
            }
            rig.status.set("away", indexedAt = 1)
            form.save()
            val first = async(unconfined) { runCatching { rig.service.create(ProfileValue("First", null, null, null, null)) } }
            assertTrue(rig.session.writes.isEmpty() && rig.session.reads.isEmpty())

            done.complete(Unit)
            exclusive.await()
            assertEquals(endsLogin, first.await().isFailure)
            assertEquals(if (endsLogin) emptyList() else listOf("Satoshi", "Hal"), rig.sent("name"))
            assertEquals(endsLogin, rig.session.reads.isEmpty())
            rig.scope.cancel()
        }
    }

    @Test
    fun aLimitTheCrateDoesNotListIsTodays() {
        assertEquals(50, ProfileLimits.from("{}").statusLength)
        assertEquals(60, ProfileLimits.from("""{"userStatusMaxLength":60}""").statusLength)
    }

    @Test
    fun nothingOfAProfileIsPrinted() = runTest {
        val written = ProfileRig(this, disk.root).service.update { it }
        assertFalse(listOf("Satoshi", "A bio", "example.com", "working").any { it in "$written${written.links}" })
    }
}
