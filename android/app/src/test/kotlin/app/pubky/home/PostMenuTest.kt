package app.pubky.home

import app.pubky.R
import app.pubky.compose.FRIEND
import app.pubky.compose.VIEWER
import app.pubky.compose.embedded
import app.pubky.compose.nexusPost
import app.pubky.nexus.NexusPostDetails.Companion.TOMBSTONE_CONTENT
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.InAppLinkResolver
import app.pubky.posttext.PostLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS's `PostMenuActionsTests` and `PostMenuEditTests`, for the entries Android has. */
class PostMenuTest {
    private val article = """{"title":"A title","body":"Its body"}"""
    private val collection = """{"name":"Things","items":[]}"""

    private fun entries(post: TimelinePost, viewer: String? = VIEWER, isDeleted: Boolean = post.isTombstone) = PostMenuEntries.of(post, viewer, isDeleted)

    private fun locked(post: TimelinePost) = post.copy(post = post.post.copy(details = post.details.copy(lock = "pubky://$FRIEND/pub/locks/abc")))

    /** The fixture's JSON takes no JSON as its content. */
    private fun envelope(content: String, kind: String) = nexusPost("1", kind = kind).let { it.copy(post = it.post.copy(details = it.details.copy(content = content))) }

    @Test
    fun theLinkIsTheWebsAndOpensThePostInTheApp() {
        val link = entries(nexusPost("0035Q4D3H1SF0", FRIEND)).link
        assertEquals("https://pubky.app/post/$FRIEND/0035Q4D3H1SF0", link)
        assertEquals(PostLink.Post(FRIEND, "0035Q4D3H1SF0"), InAppLinkResolver(setOf("pubky.app")).target(link))
    }

    @Test
    fun aPostOffersItsTextAndOnlyItsAuthorMayEditAndDeleteIt() {
        val mine = entries(nexusPost("1", content = "My words"))
        assertEquals("My words", mine.text)
        assertTrue(mine.canEdit && mine.canDelete)
        val reply = entries(nexusPost("2", parent = "$FRIEND:P"))
        assertTrue(reply.canEdit && reply.canDelete)

        val theirs = entries(nexusPost("3", FRIEND, content = "Their words"))
        assertEquals("Their words", theirs.text)
        assertFalse(theirs.canEdit || theirs.canDelete)
        for (viewer in listOf(null, FRIEND)) entries(nexusPost("1"), viewer).let { assertFalse("$viewer", it.canEdit || it.canDelete) }
    }

    @Test
    fun articlesAndCollectionsKeepTheirEnvelopeOffTheClipboard() {
        for (kind in listOf("long", "article")) {
            val own = entries(envelope(article, kind))
            assertNull(own.text)
            assertTrue("an article is a post like any other", own.canDelete)
        }
        val own = entries(envelope(collection, "collection"))
        assertNull(own.text)
        assertFalse(own.canDelete || own.canEdit)
        assertNull("one that is drawn as a post, too", entries(nexusPost("2", content = "no envelope", kind = "collection")).text)
        assertEquals("just text", entries(nexusPost("3", content = "just text", kind = "long")).text)
    }

    @Test
    fun aPostWithoutTextHasNothingToCopy() {
        for (content in listOf("", "   ")) assertNull(entries(nexusPost("1", content = content)).text)
    }

    @Test
    fun aDeletedPostOffersOnlyItsLink() {
        val nexusSaysSo = listOf(nexusPost("1", content = TOMBSTONE_CONTENT), nexusPost("1", content = "", isDeleted = true)).map { entries(it) }
        for (deleted in nexusSaysSo + entries(nexusPost("1"), isDeleted = true)) {
            assertNull(deleted.text)
            assertFalse(deleted.canEdit || deleted.canDelete)
        }
    }

    @Test
    fun onlySomebodyElsesLivePostCanBeReported() {
        val theirs = nexusPost("1", FRIEND)
        assertTrue(entries(theirs).canReport)
        assertFalse("the viewer's own", entries(nexusPost("1")).canReport)
        assertFalse("the viewer's own plain repost", entries(nexusPost("1", content = "", original = theirs)).canReport)
        assertFalse("no viewer, no report", entries(theirs, viewer = null).canReport)
        assertFalse("a deleted one", entries(theirs, isDeleted = true).canReport)
        for ((kind, content) in listOf("long" to article, "collection" to collection)) {
            val other = envelope(content, kind).let { it.copy(post = it.post.copy(details = it.details.copy(author = FRIEND))) }
            assertTrue("whatever its kind", entries(other).canReport)
        }
    }

    @Test
    fun onlyWhatTheComposerWritesCanBeEdited() {
        for (kind in listOf("short", "note", "link", "video", "image", "file", "long", "article")) assertTrue(kind, entries(nexusPost("1", kind = kind)).canEdit)
        for (kind in listOf("collection", "one of tomorrow's")) assertFalse(kind, entries(nexusPost("1", kind = kind)).canEdit)
    }

    @Test
    fun aLockedPostCanBeDeletedAndNotEdited() {
        val own = entries(locked(nexusPost("1")))
        assertFalse("the edit would drop its lock", own.canEdit)
        assertTrue(own.canDelete)
    }

    @Test
    fun itSaysWhatItOffers() {
        assertEquals(R.string.post_a11y_menu_edit_delete, entries(nexusPost("1")).spoken)
        assertEquals(R.string.post_a11y_menu_delete, entries(locked(nexusPost("1"))).spoken)
        assertEquals(R.string.post_a11y_menu_report, entries(nexusPost("1", FRIEND)).spoken)
        assertEquals(R.string.post_a11y_menu_copy, entries(nexusPost("1", FRIEND)).copy(canReport = false).spoken)
        assertEquals(R.string.post_a11y_menu_copy, entries(nexusPost("1", FRIEND), viewer = null).spoken)
    }

    @Test
    fun aRepostCanBeEditedOnlyWithItsOriginal() {
        val original = nexusPost("O", FRIEND)
        for (content in listOf("My quote", "")) {
            val repost = nexusPost("1", content = content, original = original)
            assertTrue(entries(repost).canEdit)
            assertFalse(entries(repost.copy(original = null)).canEdit)
            assertTrue(entries(repost.copy(original = null)).canDelete)
            assertTrue(entries(repost.copy(original = nexusPost("O", FRIEND, content = "", isDeleted = true).embedded())).canEdit)
        }
    }

    @Test
    fun theTextIsNotPrinted() = assertEquals("PostMenuEntries(<redacted>)", entries(nexusPost("1", content = "secret")).toString())
}
