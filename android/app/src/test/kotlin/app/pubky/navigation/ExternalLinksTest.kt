package app.pubky.navigation

import app.pubky.posttext.WebUrl
import org.junit.Assert.assertEquals
import org.junit.Test

class ExternalLinksTest {
    private val asked = mutableListOf<String>()
    private val opened = mutableListOf<String>()
    private var asks = true
    private val links = ExternalLinks(asks = { asks }, ask = { asked += it.address }, browse = { opened += it.address })

    private fun url(address: String) = checkNotNull(WebUrl.parse(address))

    @Test
    fun aWebLinkAsksUnlessTheViewerTurnedThatOffSinceTheScreenWasDrawn() {
        links.open(url("https://example.com/a"))
        links.open(url("https://pubky.app/hot"))
        assertEquals("the web app's own pages too", listOf("https://example.com/a", "https://pubky.app/hot"), asked)
        assertEquals(emptyList<String>(), opened)

        asks = false
        links.open(url("https://example.com/b"))
        assertEquals(listOf("https://example.com/b"), opened)
    }

    @Test
    fun aProfileLinkToTheWebAppsOwnPagesDoesNotAskAndALookalikeDoes() {
        val own = listOf("https://pubky.app/hot", "http://WWW.pubky.app/")
        val others = listOf("https://pubky.app.example.com/", "https://notpubky.app/", "https://dev.pubky.app/", "https://pubky.app@example.com/")
        for (address in own + others) links.openFromProfile(url(address))
        assertEquals(own.size, opened.size)
        assertEquals(others, asked)
    }
}
