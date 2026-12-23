package app.pubky.profile

import app.pubky.compose.FRIEND
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.VIEWER
import app.pubky.compose.embedded
import app.pubky.compose.nexusPost
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.NexusUserLink
import app.pubky.nexus.TimelinePost
import app.pubky.profile.SavedProfile.Picture
import app.pubky.rustadapter.ProfileLinkValue
import app.pubky.rustadapter.ProfileValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `LocalProfileModelTests` and `AvatarViewOverrideTests`: what this login saved, over what Nexus still says. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedProfileTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun test(body: suspend (OwnPostsRig) -> Unit) = runTest { body(OwnPostsRig(disk.newFolder(), StandardTestDispatcher(testScheduler))) }

    private fun details(id: String = VIEWER) =
        NexusUserDetails(id, "Nexus Name", "from Nexus", "pubky://nexus", listOf(NexusUserLink("old", "https://old.example/")), "vacationing", 1_757_000_000_000)

    private fun stored(name: String = "Saved", image: String? = null) =
        ProfileValue(name, "New bio", image, listOf(ProfileLinkValue("BLOG", "https://blog.example/")), "sick")

    @Test
    fun onlyTheViewerShowsWhatWasSavedAndTheStatusStaysNexuss() = test { rig ->
        val saved = rig.posts.profile
        val before = details()
        assertSame(before, saved.shown(before))
        saved.record(stored(image = "pubky://new"), Picture.Unchanged)
        assertEquals(
            before.copy(name = "Saved", bio = "New bio", image = "pubky://new", links = listOf(NexusUserLink("BLOG", "https://blog.example/"))),
            saved.shown(before),
        )
        val friend = details(FRIEND)
        assertSame(friend, saved.shown(friend))
        assertEquals(mapOf(VIEWER to "Saved", FRIEND to "Friend"), saved.shown(mapOf(VIEWER to "Nexus Name", FRIEND to "Friend")))
    }

    @Test
    fun aPostOfTheViewerShowsTheSavedNameAlsoInsideAnother() = test { rig ->
        fun TimelinePost.by(author: NexusUserDetails) = copy(author = author)
        val original = nexusPost("O1").by(details())
        val repost = nexusPost("R1", author = FRIEND, original = original).let { it.by(details(FRIEND)).copy(original = original.embedded()) }
        assertSame(repost, rig.posts.shown(repost))
        rig.posts.profile.record(stored(), Picture.Unchanged)
        assertEquals("Saved", rig.posts.shown(original).author?.name)
        val shown = rig.posts.shown(repost)
        assertEquals("Nexus Name", shown.author?.name)
        assertEquals("Saved", shown.original?.author?.name)
    }

    @Test
    fun aPictureIsKeptWhileTheProfileNamesItAndItsFileGoesWithIt() = test { rig ->
        val saved = rig.posts.profile
        val (first, second, third) = List(3) { disk.newFile() }
        saved.record(stored(image = "pubky://1"), Picture.Replaced(first))
        saved.record(stored(name = "Another", image = "pubky://1"), Picture.Unchanged)
        assertEquals("a save that left it alone", Picture.Replaced(first), saved.picture(VIEWER))
        assertTrue(first.exists())
        assertEquals(null, saved.picture(FRIEND))

        saved.record(stored(image = "pubky://2"), Picture.Replaced(second))
        assertEquals(Picture.Replaced(second), saved.picture(VIEWER))
        assertFalse(first.exists())

        saved.record(stored(image = "pubky://elsewhere"), Picture.Unchanged)
        assertEquals("another client's is Nexus's to show", Picture.Unchanged, saved.picture(VIEWER))
        assertFalse(second.exists())

        saved.record(stored(image = "pubky://3"), Picture.Replaced(third))
        saved.record(stored(), Picture.Removed)
        assertEquals(Picture.Removed, saved.picture(VIEWER))
        assertFalse(third.exists())
    }

    @Test
    fun theViewersTwoCachedPagesGoAndNoOthers() = test { rig ->
        val own = setOf(Key.user(VIEWER), Key.userView(VIEWER, VIEWER))
        val others = setOf(Key.user(FRIEND), Key.userView(FRIEND, VIEWER))
        rig.fill(own + others)
        rig.posts.profile.record(stored(), Picture.Unchanged)
        assertEquals(others, rig.left(own + others))
    }

    /** Its epoch is over: what is cached by then is the next login's, also when that is the same account. */
    @Test
    fun aLoginThatEndedShowsNothingAndTouchesNoCache() = test { rig ->
        val saved = rig.posts.profile
        val shown = disk.newFile()
        val late = disk.newFile()
        saved.record(stored(), Picture.Replaced(shown))
        rig.cache.endReads()
        rig.cache.activate(VIEWER)
        val own = setOf(Key.user(VIEWER), Key.userView(VIEWER, VIEWER))
        for (key in own) rig.cache.write(key, String.serializer(), key, rig.cache.epoch())
        saved.record(stored("Late"), Picture.Replaced(late))
        assertEquals(own, rig.left(own))
        assertTrue(saved.isEmpty)
        assertSame(details().name, saved.shown(details()).name)
        assertFalse(late.exists())
        saved.end()
        assertFalse(shown.exists())
    }

    @Test
    fun aPictureIsNotPrinted() = assertEquals("Replaced(<redacted>)", Picture.Replaced(disk.root).toString())
}
