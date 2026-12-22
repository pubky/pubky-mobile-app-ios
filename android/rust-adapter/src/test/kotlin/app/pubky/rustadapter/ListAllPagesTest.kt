package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.AppException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ListAllPagesTest {
    private val cursors = mutableListOf<String?>()
    private val full = List(LIST_PAGE_LIMIT) { "a$it" }

    private fun list(vararg pages: () -> List<String>): Result<List<String>> = runBlocking {
        runCatching {
            grantCall {
                listAllPages { cursor ->
                    cursors += cursor
                    pages[cursors.size - 1]()
                }
            }
        }
    }

    @Test
    fun aShortPageIsTheLast() {
        assertEquals(listOf("a", "b"), list({ listOf("a", "b") }).getOrThrow())
        assertEquals(listOf(null), cursors)
    }

    @Test
    fun aFullPageIsFollowedFromItsLastEntry() {
        val second = List(LIST_PAGE_LIMIT) { "b$it" }
        assertEquals(full + second + "c", list({ full }, { second }, { listOf("c") }).getOrThrow())
        assertEquals(listOf(null, full.last(), second.last()), cursors)
    }

    @Test
    fun anEmptyPageAfterAFullOneIsTheEnd() = assertEquals(full, list({ full }, { emptyList() }).getOrThrow())

    @Test
    fun aMissingDirectoryIsEmpty() =
        assertEquals(emptyList<String>(), list({ throw AppException.NotFound() }).getOrThrow())

    @Test
    fun aFailureOnALaterPageFailsTheListing() {
        assertTrue(list({ full }, { throw AppException.Server(500u) }).exceptionOrNull() is GrantException.Server)
        cursors.clear()
        val vanished = list({ full }, { throw AppException.NotFound() })
        assertTrue("got $vanished", vanished.exceptionOrNull() is GrantException.NotFound)
    }

    @Test
    fun aCursorThatComesBackFailsTheListing() {
        val repeated = list({ full }, { full })
        assertTrue("got $repeated", repeated.exceptionOrNull() is GrantException.Network)
    }
}
