package app.pubky.profile

import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusUserLink
import app.pubky.posttext.PostLink
import app.pubky.posttext.WebUrl
import app.pubky.profile.ProfileLink.Target
import org.junit.Assert.assertEquals
import org.junit.Test

/** iOS `ProfileLinkRow.rows` and `ExternalLinkPolicy.appScreen`. */
class ProfileLinksTest {
    private fun links(vararg links: Pair<String, String>) = ProfileLink.of(links.map { (title, url) -> NexusUserLink(title, url) })

    private fun web(address: String) = Target.Web(checkNotNull(WebUrl.parse(address)))

    @Test
    fun webMailAndPhoneLinksAreShownInOrderAndNothingElse() {
        assertEquals(
            listOf(
                ProfileLink("Site", web("https://example.com/a")),
                ProfileLink("example.org", web("http://example.org/untitled")),
                ProfileLink("Mail", Target.Mail("mailto:a@example.com")),
                ProfileLink("tel:+15550100", Target.Phone("tel:+15550100")),
                ProfileLink("Site", web("https://example.com/a")),
            ),
            links(
                "Site" to " https://example.com/a\n",
                "" to "http://example.org/untitled",
                "Script" to "javascript:alert(1)",
                "Wallet" to "pubkyauth://example.com",
                "Intent" to "intent://example.com#Intent;end",
                "Bare" to "example.com",
                "Empty" to "",
                "Mail" to "mailto:a@example.com",
                "" to "tel:+15550100",
                "Site" to "https://example.com/a",
            ),
        )
        assertEquals(emptyList<ProfileLink>(), ProfileLink.of(null))
    }

    @Test
    fun pubkyAppProfilesAndPostsOpenInTheAppAndItsOtherPagesInTheBrowser() {
        val pubky = Fixtures.AUTHOR_A
        fun target(address: String) = links("x" to address).single().target
        val profile = Target.Screen(PostLink.Profile(pubky))
        for (key in listOf(pubky, "pubky$pubky", "pk:$pubky")) assertEquals(profile, target("https://pubky.app/profile/$key"))
        assertEquals(profile, target("https://www.pubky.app/profile/$pubky/"))
        assertEquals(Target.Screen(PostLink.Post(pubky, "P1")), target("https://pubky.app/post/$pubky/P1"))
        for (other in listOf("profile/short", "profile/$pubky/posts", "search?tags=a", "")) {
            assertEquals(web("https://pubky.app/$other"), target("https://pubky.app/$other"))
        }
        assertEquals(web("https://example.com/profile/$pubky"), target("https://example.com/profile/$pubky"))
    }
}
