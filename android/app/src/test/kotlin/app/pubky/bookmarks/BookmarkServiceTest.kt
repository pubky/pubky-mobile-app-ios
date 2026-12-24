package app.pubky.bookmarks

import app.pubky.compose.FRIEND
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.VIEWER
import app.pubky.compose.WriteException
import app.pubky.compose.uri
import app.pubky.rustadapter.GrantException
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What is sent for a bookmark and how the private list is read. What the crate builds and decodes is `SocialObjectsContractTest`'s. */
class BookmarkServiceTest {
    @get:Rule
    val disk = TemporaryFolder()

    private val directory = "pubky://$VIEWER/priv/social/v1/bookmarks/"

    private fun test(body: suspend TestScope.(BookmarksRig) -> Unit) = bookmarksTest(disk.root, body = body)

    private suspend inline fun <reified E : WriteException> assertFails(crossinline call: suspend () -> Unit) {
        try {
            call()
        } catch (error: WriteException) {
            if (error is E) return
            throw AssertionError("another failure", error)
        }
        throw AssertionError("did not fail")
    }

    @Test
    fun savingPutsTheCratesObjectAndRemovingDeletesTheSameFile() = test { rig ->
        val url = rig.urlOf(friendsPost("P1"))
        rig.service.save(FRIEND, "P1")
        val put = rig.session.writes.single()
        assertEquals(url, put.url)
        assertTrue("the crate's object", checkNotNull(put.text).startsWith("""{"made":"""))
        rig.service.remove(FRIEND, "P1")
        assertEquals(SentWrite(url, null), rig.session.writes.last())
        assertTrue(rig.session.stored.isEmpty())
        rig.service.remove(FRIEND, "P1")
        assertEquals("nothing left to delete is no failure", 3, rig.session.writes.size)
    }

    @Test
    fun nothingIsSentForWhatTheCrateRefusesOrOnceTheLoginHasEnded() = test { rig ->
        assertFails<WriteException.Rejected> { rig.service.save(FakeSocialObjects.NO_PUBKY, "P1") }
        assertFails<WriteException.Rejected> { rig.service.remove(FakeSocialObjects.NO_PUBKY, "P1") }
        rig.holder.drop()
        val next = FakeSession(VIEWER).also(rig.holder::install)
        assertFails<WriteException.NotSignedIn> { rig.service.save(FRIEND, "P1") }
        assertFails<WriteException.NotSignedIn> { rig.service.remove(FRIEND, "P1") }
        assertFails<WriteException.NotSignedIn> { rig.service.saved() }
        assertTrue(rig.sent.isEmpty() && next.writes.isEmpty() && next.reads.isEmpty())
    }

    /** A hash's file says in its content what it saves; any other is not even read. */
    @Test
    fun theListIsReadFromTheNamesAndForAHashFromItsFile() = test { rig ->
        rig.store("$FRIEND:P1")
        rig.session.stored["$directory~hash.json"] = "target=${uri("$FRIEND:P2")}"
        assertEquals(setOf(uri("$FRIEND:P1"), uri("$FRIEND:P2")), rig.service.saved().toSet())
        assertEquals(listOf(directory, "$directory~hash.json"), rig.session.reads)
    }

    @Test
    fun anEntryThatCannotBeReadHidesNoOther() = test { rig ->
        rig.session.stored += mapOf(
            "$directory~unreachable.json" to "",
            "$directory~empty.json" to "nothing",
            "${directory}nonsense.json" to "{}",
            "${directory}no-json" to "{}",
        )
        rig.store("$FRIEND:P1")
        rig.session.text = { url -> if ("unreachable" in url) throw GrantException.Network() else rig.session.stored[url] }
        assertEquals(listOf(uri("$FRIEND:P1")), rig.service.saved())
        rig.session.listing = { throw GrantException.Network() }
        assertFails<WriteException.TryAgain> { rig.service.saved() }
    }
}
