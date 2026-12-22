package app.pubky.pictures

import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import app.pubky.nexus.NexusUserDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureUrlsTest {
    private val urls = PictureUrls(NexusConfiguration(nexusUrl = "https://nexus.example", cdnUrl = "https://cdn.example/static"))
    private val owner = "synthetic" + "x".repeat(42) + "y"

    @Test
    fun onlyHttpsAddressesOnTheCdnsOwnHostAndPortAreAllowed() {
        for (url in listOf("https://cdn.example/static/avatar/a?v=1", "https://cdn.example/v1/static/files/a/b.png/feed", "https://CDN.example:443/x")) {
            assertTrue(url, urls.allows(url))
        }
        val refused = listOf(
            "http://cdn.example/static/a", // not encrypted
            "https://nexus.example/static/a", // another host, though the app's own
            "https://images.cdn.example/a",
            "https://cdn.example.attacker.example/a",
            "https://cdn.example:8443/a",
            "https://user@cdn.example/a",
            "https://user:password@cdn.example/a",
            "https://cdn.example@attacker.example/a",
            "file:///data/data/app.pubky.mobile/files/a",
            "content://media/external/images/1",
            "data:image/png;base64,AAAA",
            "//cdn.example/a",
            "",
        )
        for (url in refused) assertFalse(url, urls.allows(url))
    }

    @Test
    fun aCdnThatIsNotHttpsServesNoPictures() {
        assertFalse(PictureUrls(NexusConfiguration("http://cdn.example", "http://cdn.example/static")).allows("http://cdn.example/static/a"))
    }

    @Test
    fun everyAddressBuiltFromWhatNexusSaysIsAllowed() {
        val hostile = listOf("https://attacker.example/x.png", "../../../x", "//attacker.example/a/b", "a@attacker.example/b.png/feed", "a/b?c#d")
        for (path in hostile) assertTrue(path, urls.allows(urls.attachment(file("image/png", path))))
        for (path in hostile) {
            val file = file("application/pdf", path).run { copy(urls = urls.copy(main = path)) }
            assertEquals(path, "cdn.example", urls.download(file)?.host)
        }
        assertTrue(urls.allows(checkNotNull(urls.avatar(user("../x@attacker.example", image = "yes")))))
    }

    @Test
    fun anAvatarHasAnAddressOnlyWhenTheProfileHasAPicture() {
        assertEquals("https://cdn.example/static/avatar/$owner?v=7", urls.avatar(user(owner, image = "pubky://$owner/pub/pubky.app/files/1")))
        assertNull(urls.avatar(user(owner, image = null)))
        assertNull(urls.avatar(null))
    }

    @Test
    fun aV1PictureIsAskedForAtTheV1RouteAndALegacyOneAtItsOwn() {
        val name = "0123456789ABCDEFGHJKMNPQR0.png"
        val v1 = checkNotNull(NexusFileDetails.v1Media("pubky://$owner/pub/social/v1/files/$name", CrateRulesV1MediaNames))
        assertEquals("https://cdn.example/v1/static/files/$owner/$name/feed", urls.attachment(v1))
        assertEquals("https://cdn.example/static/files/$owner/0032FILE/feed", urls.attachment(file("image/png", "$owner/0032FILE/feed")))
        assertEquals("as it was uploaded", "https://cdn.example/v1/static/files/$owner/$name/main", urls.full(v1))
    }

    private fun user(id: String, image: String?) = NexusUserDetails(id = id, name = "Someone", image = image, indexedAt = 7)

    private fun file(type: String, path: String) = NexusFileDetails(
        id = "1", name = "a", src = "", contentType = type, size = 1, createdAt = 0, indexedAt = 0, ownerId = owner, uri = "pubky://a",
        urls = NexusFileUrls(main = "main", feed = path, small = null),
    )
}
