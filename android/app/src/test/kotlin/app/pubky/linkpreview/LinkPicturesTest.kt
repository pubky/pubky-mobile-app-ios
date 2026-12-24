package app.pubky.linkpreview

import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusConfiguration
import app.pubky.pictures.PictureRequest
import app.pubky.pictures.PictureUrls
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Where the pictures of link previews may come from, and that this changes nothing for any other picture. */
class LinkPicturesTest {
    private val asked = mutableListOf<Request>()

    /** The app's own client, whose network redirects from each address in [redirects] and has a picture everywhere else. */
    private fun client(redirects: Map<String, String> = emptyMap()): OkHttpClient = LinkPreviewHttp.pictures().newBuilder().addInterceptor { chain ->
        asked += chain.request()
        val to = redirects[chain.request().url.toString()]
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (to == null) 200 else 302).message("test")
            .apply { if (to != null) header("Location", to) }
            .body("picture".toResponseBody()).build()
    }.build()

    private fun OkHttpClient.get(address: String): String =
        newCall(Request.Builder().url(address).header("Cookie", "id=1").header("Referer", "https://pubky.example").build()).execute().use { it.body.string() }

    @Test
    fun onlyThePictureOfALinkMayComeFromAnyHostAndOnlyOverHttps() {
        val urls = PictureUrls(NexusConfiguration("https://nexus.example", "https://cdn.example/static"), CrateRulesV1MediaNames)
        val elsewhere = "https://pictures.example/a.png"
        assertTrue(PictureRequest(elsewhere, 64, isOfLink = true).isAllowed(urls))
        assertFalse("an avatar, a cover, an attachment", PictureRequest(elsewhere, 64).isAllowed(urls))
        assertFalse(urls.allows(elsewhere))
        assertTrue(PictureRequest("https://cdn.example/static/a", 64).isAllowed(urls))
        for (address in listOf(
            "http://pictures.example/a.png",
            "https://user@pictures.example/a.png",
            "https://user:password@pictures.example/a.png",
            "file:///data/data/app.pubky.mobile/files/a",
            "content://media/external/images/1",
            "data:image/png;base64,AAAA",
            "//pictures.example/a",
            "",
        )) {
            assertFalse(address, PictureRequest(address, 64, isOfLink = true).isAllowed(urls))
        }
    }

    /** What was fetched for a link, by way of any redirect, is never shown as an avatar or attachment of the same address. */
    @Test
    fun thePictureOfALinkSharesNoEntryWithAnotherOfItsAddress() {
        val address = "https://cdn.example/static/a"
        assertNotEquals(PictureRequest(address, 64).memoryKey, PictureRequest(address, 64, isOfLink = true).memoryKey)
        assertNotEquals(PictureRequest(address, 64).key, PictureRequest(address, 64, isOfLink = true).key)
        assertEquals("others are kept as before", address, PictureRequest(address, 64).key)
    }

    @Test
    fun aRedirectIsFollowedOverHttpsWithoutIdentity() {
        val from = "https://pictures.example/a.png"
        assertEquals("picture", client(mapOf(from to "/b.png", "https://pictures.example/b.png" to "https://cdn.other.example/c.png")).get(from))
        assertEquals(listOf(from, "https://pictures.example/b.png", "https://cdn.other.example/c.png"), asked.map { it.url.toString() })
        for (request in asked) for (name in listOf("Cookie", "Authorization", "Referer")) assertNull(name, request.header(name))
    }

    @Test
    fun aRedirectToAnythingElseIsAFailureAndNothingIsAskedThere() {
        val from = "https://pictures.example/a.png"
        for (to in listOf("http://pictures.example/b.png", "https://user:password@pictures.example/b.png", "file:///etc/hosts")) {
            asked.clear()
            assertTrue(to, runCatching { client(mapOf(from to to)).get(from) }.exceptionOrNull() is IOException)
            assertEquals(listOf(from), asked.map { it.url.toString() })
        }
        asked.clear()
        assertTrue("a circle ends", runCatching { client(mapOf(from to from)).get(from) }.exceptionOrNull() is IOException)
        assertEquals(LinkPreviewHttp.MAX_REDIRECTS + 1, asked.size)
    }
}
