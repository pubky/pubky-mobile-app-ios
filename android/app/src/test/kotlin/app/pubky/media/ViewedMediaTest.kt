package app.pubky.media

import androidx.compose.ui.unit.dp
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ViewedMediaTest {
    private fun file(name: String, type: String) = NexusFileDetails(
        id = name, name = name, src = "", contentType = type, size = 0, createdAt = 0, indexedAt = 0, ownerId = "owner", uri = "pubky://owner/$name",
        urls = NexusFileUrls(main = "owner/$name/main", feed = null, small = null),
    )

    private val pictures = (1..5).map { file("$it", "image/png") }
    private val film = file("film", "video/mp4")
    private val notes = file("notes", "application/pdf")
    private val all = listOf(notes, pictures[0], film, file("song", "audio/mpeg")) + pictures.drop(1)

    @Test
    fun theViewerHoldsEveryPictureAndVideoOfThePostAndOpensOnTheOneTapped() {
        val media = checkNotNull(ViewedMedia.of(POST, all, pictures[2]))
        assertEquals(listOf("1", "film", "2", "3", "4", "5"), media.files.map { it.name })
        assertEquals(3, media.start)
        assertEquals("a video too, from its badge", 1, ViewedMedia.of(POST, all, film)?.start)
        assertNull("no file, audio or anything else", ViewedMedia.of(POST, all, notes))
        assertNull("nor what is not the post's", ViewedMedia.of(POST, all, file("other", "image/png")))
    }

    @Test
    fun onlyTheFirstOfTwoQuickTapsOpensAndCoveringThePostCloses() {
        val holder = MediaViewerHolder()
        val first = checkNotNull(ViewedMedia.of(POST, all, pictures[0]))
        holder.open(first)
        holder.open(checkNotNull(ViewedMedia.of("other:2", pictures, pictures[1])))
        assertEquals(first, holder.shown)
        holder.update("other:2", emptyList())
        assertEquals("another post's", first, holder.shown)
        holder.update(POST, emptyList())
        assertNull(holder.shown)
    }

    @Test
    fun theViewerGoesOnWithWhatItsPostHasNowWhileThePictureOnScreenIsAmongIt() {
        val holder = MediaViewerHolder()
        holder.open(checkNotNull(ViewedMedia.of(POST, all, pictures[0])))
        holder.turnedTo(pictures[2])
        val opened = holder.shown
        holder.update(POST, all.toList())
        assertSame("nothing changed", opened, holder.shown)
        val replaced = pictures[2].copy(name = "renamed")
        holder.update(POST, listOf(replaced, pictures[4], notes))
        assertEquals(listOf(replaced, pictures[4]), holder.shown?.files)
        assertEquals(0, holder.shown?.start)
        holder.update(POST, listOf(pictures[4], notes))
        assertNull("the one on screen is gone", holder.shown)
    }

    /** A page of 800 x 360 dp is a phone on its side: the video is as high as the page. On one of 411 x 914 dp it ends far above its foot. */
    @Test
    fun aVideosControlsStayOverTheSystemsBarAndTheCounterOnlyWhereItReachesThem() {
        assertEquals(68.dp, controlsInset(width = 800.dp, height = 360.dp, taken = 68.dp))
        assertEquals(0.dp, controlsInset(width = 411.dp, height = 914.dp, taken = 68.dp))
        // 320 dp high on a page of 400: 40 dp are free under it.
        assertEquals(28.dp, controlsInset(width = 512.dp, height = 400.dp, taken = 68.dp))
    }

    private companion object {
        const val POST = "author:1"
    }
}
