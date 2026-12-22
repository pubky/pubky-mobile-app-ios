package app.pubky.home

import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PostMediaLayoutTest {
    private fun file(name: String, type: String) = NexusFileDetails(
        id = name, name = name, src = "", contentType = type, size = 0, createdAt = 0, indexedAt = 0, ownerId = "owner", uri = "pubky://owner/$name",
        urls = NexusFileUrls(main = "owner/$name/main", feed = null, small = null),
    )

    private fun pictures(count: Int) = (1..count).map { file("$it", "image/png") }

    private fun rows(count: Int, showsAll: Boolean = false) =
        PostMediaLayout(pictures(count), showsAll).rows.map { row -> row.map { it.name.toInt() } }

    @Test
    fun severalAreInPairsWithAnOddLastOneOnARowOfItsOwn() {
        assertEquals(listOf(listOf(1, 2)), rows(2))
        assertEquals(listOf(listOf(1, 2), listOf(3)), rows(3))
        assertEquals(listOf(listOf(1, 2), listOf(3, 4)), rows(4))
        assertEquals(emptyList<List<Int>>(), rows(0))
    }

    @Test
    fun aCardShowsFourAndCountsTheRestAndThePostsOwnScreenShowsAll() {
        assertEquals(listOf(listOf(1, 2), listOf(3, 4)), rows(6))
        assertEquals(listOf(0, 0, 1, 2), listOf(1, 4, 5, 6).map { PostMediaLayout(pictures(it), showsAll = false).hidden })
        assertEquals(listOf(listOf(1, 2), listOf(3, 4), listOf(5)), rows(5, showsAll = true))
        assertEquals(0, PostMediaLayout(pictures(6), showsAll = true).hidden)
    }

    @Test
    fun oneAloneIsNotAGridHoweverManyOtherFilesThereAre() {
        assertEquals("1", PostMediaLayout(pictures(1) + file("song", "audio/mpeg"), showsAll = false).single?.name)
        assertNull(PostMediaLayout(pictures(2), showsAll = false).single)
        assertNull(PostMediaLayout(listOf(file("song", "audio/mpeg")), showsAll = false).single)
    }

    @Test
    fun picturesAndVideosShareTheGridInTheirOrderAndTheRestIsListedByKind() {
        val files = listOf(
            file("notes", "application/pdf"),
            file("film", "video/mp4"),
            file("song", "audio/mpeg"),
            file("photo", "image/jpeg"),
            file("unknown", "application/octet-stream"),
        ) + pictures(4)
        val layout = PostMediaLayout(files, showsAll = false)
        assertEquals(listOf("film", "photo", "1", "2"), layout.shown.map { it.name })
        assertEquals(2, layout.hidden)
        assertEquals("those left out are counted", 5, layout.pictureCount)
        assertEquals(1, layout.videoCount)
        assertEquals(listOf("song"), layout.audios.map { it.name })
        assertEquals(listOf("notes", "unknown"), layout.others.map { it.name })
    }
}
