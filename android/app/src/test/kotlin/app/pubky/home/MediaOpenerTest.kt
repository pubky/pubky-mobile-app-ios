package app.pubky.home

import app.pubky.media.MediaViewerHolder
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import app.pubky.pictures.PictureUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaOpenerTest {
    private val opened = mutableListOf<String>()
    private val viewer = MediaViewerHolder()

    private fun file(id: String, type: String, name: String = id) = NexusFileDetails(
        id = id, name = name, src = "", contentType = type, size = 0, createdAt = 0, indexedAt = 0, ownerId = "owner", uri = "pubky://owner/$id",
        urls = NexusFileUrls(main = "owner/$id/main", feed = null, small = null),
    )

    private fun opener(vararg files: NexusFileDetails, cdn: String = "https://cdn.example/static") =
        MediaOpener("author:1", files.toList(), viewer, PictureUrls(NexusConfiguration("https://nexus.example", cdn))) { opened += it.address }

    @Test
    fun aFileOpensItsMainAddressAndOnlyOneOfTheCdns() {
        val notes = file("notes", "application/pdf")
        checkNotNull(opener(notes).download(notes)).invoke()
        assertEquals(listOf("https://cdn.example/static/files/owner/notes/main"), opened)
        assertNull("not encrypted", opener(notes, cdn = "http://cdn.example/static").download(notes))
    }

    @Test
    fun filesOfOneNameAreToldApartAndAudioIsNotOffered() {
        val own = opener(file("1", "application/pdf", "a.pdf"), file("2", "audio/mpeg"), file("3", "application/zip"))
        val original = opener(file("4", "application/pdf", "a.pdf"))
        val actions = fileActions(listOf(own, original))
        assertEquals(listOf("a.pdf, 1", "3", "a.pdf, 2"), actions.map { it.name })
        actions.last().open()
        assertEquals(listOf("https://cdn.example/static/files/owner/4/main"), opened)
    }

    @Test
    fun filesTakeAtMostTheirShareOfTheCardsActions() {
        val many = opener(*Array(40) { file("f$it", "application/pdf") })
        assertEquals((0 until MAX_FILE_ACTIONS).map { "f$it" }, fileActions(listOf(many)).map { it.name })
    }

    /** A video alone is opened by nothing, as a tap on it is a tap on the card; five have a "+1" that opens them. */
    @Test
    fun aListenerIsOfferedWhatATapCanOpen() {
        val films = Array(5) { file("film$it", "video/mp4") }
        val picture = file("picture", "image/png")
        assertNull(opener(films[0]).viewAll(isExpanded = false))
        assertNull("all are shown", opener(*films).viewAll(isExpanded = true))
        assertNull(opener(file("notes", "application/pdf")).viewAll(isExpanded = false))
        checkNotNull(opener(*films).viewAll(isExpanded = false)).invoke()
        assertEquals(3, viewer.shown?.start)
        viewer.close()
        checkNotNull(opener(films[0], picture).viewAll(isExpanded = false)).invoke()
        assertEquals("on the first picture", 1, viewer.shown?.start)
    }
}
