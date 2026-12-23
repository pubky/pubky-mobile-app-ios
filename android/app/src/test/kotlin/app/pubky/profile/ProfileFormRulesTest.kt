package app.pubky.profile

import app.pubky.R
import app.pubky.compose.VIEWER
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.NexusUserLink
import app.pubky.rustadapter.ProfileLinkValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** iOS `ProfileFormRulesTests`, less the random names, which are the onboarding's. */
class ProfileFormRulesTest {
    private val rules = ProfileFormRules(ProfileLimits())
    private val short = FieldError(R.string.edit_profile_name_short, 3)
    private val long = FieldError(R.string.edit_profile_name_long, 50)
    private val invalid = FieldError(R.string.edit_profile_link_invalid)
    private val letters = FieldError(R.string.edit_profile_label_invalid)

    @Test
    fun aNameIsThreeToFiftyCodePointsOnceTrimmed() {
        for (fine in listOf("abc", "  abc  ", "a".repeat(50), "ab😀", "😀".repeat(50), "👨‍👩‍👧")) assertNull(fine, rules.nameError(fine))
        for (few in listOf("", "ab", "  ab  ", "a😀")) assertEquals(few, short, rules.nameError(few))
        for (many in listOf("a".repeat(51), "😀".repeat(51))) assertEquals(many, long, rules.nameError(many))
    }

    @Test
    fun theNameOfADeletedUserIsReserved() {
        for (name in listOf("[DELETED]", " [DELETED] ")) assertEquals(FieldError(R.string.edit_profile_name_reserved), rules.nameError(name))
        assertNull(rules.nameError("[deleted]"))
    }

    @Test
    fun aBioIsAtMost160CodePointsAndMayBeEmpty() {
        for (fine in listOf("", "   ", "b".repeat(160), "😀".repeat(160))) assertNull(rules.bioError(fine))
        for (many in listOf("b".repeat(161), "😀".repeat(161))) assertEquals(FieldError(R.string.edit_profile_bio_long, 160), rules.bioError(many))
    }

    @Test
    fun theRowsAreTheStoredLinksOrTheTwoDefaults() {
        fun rows(links: List<NexusUserLink>?) = ProfileFormRules.rowsOf(NexusUserDetails(VIEWER, "Satoshi", "", null, links, null, 0))
        assertEquals(listOf(ProfileLinkValue("BITCOIN.ORG", "https://bitcoin.org")), rows(listOf(NexusUserLink("bitcoin.org", "https://bitcoin.org"))))
        val defaults = listOf(ProfileLinkValue("WEBSITE", ""), ProfileLinkValue("X (TWITTER)", ""))
        assertEquals(defaults, rows(null))
        assertEquals(defaults, rows(emptyList()))
    }

    @Test
    fun aBareHandleInAnXRowIsItsProfilesAddress() {
        for ((label, typed, saved) in listOf(
            Triple("X (TWITTER)", "@satoshi", "https://x.com/satoshi"),
            Triple("X (TWITTER)", "  satoshi  ", "https://x.com/satoshi"),
            Triple("TWITTER", "@sat_oshi1", "https://x.com/sat_oshi1"),
            Triple("X (TWITTER)", "@toolonghandle1234", "@toolonghandle1234"),
            Triple("X (TWITTER)", "https://x.com/satoshi", "https://x.com/satoshi"),
            Triple("WEBSITE", "@satoshi", "@satoshi"),
            Triple("X (TWITTER)", "", ""),
            Triple("X (TWITTER)", "s\u0332atoshi", "s\u0332atoshi"),
        )) assertEquals("$label $typed", saved, ProfileFormRules.savedUrl(ProfileLinkValue(label, typed)))
        assertNull("before it is checked", rules.linkError(ProfileLinkValue("X (TWITTER)", "@satoshi")))
        assertEquals(invalid, rules.linkError(ProfileLinkValue("X (TWITTER)", "@toolonghandle1234")))
        assertEquals(invalid, rules.linkError(ProfileLinkValue("WEBSITE", "@satoshi")))
    }

    @Test
    fun onlyWebMailAndPhoneAddressesAreAllowed() {
        val allowed = listOf("https://x.com", "HTTPS://X.COM", "http://example.com/a?b=c", "mailto:a@b.c", "tel:+1", "  https://x.com  ")
        for (url in allowed) assertNull(url, rules.linkError(ProfileLinkValue("WEBSITE", url)))
        for (url in listOf("ftp://x", "javascript:alert(1)", "example.com", "https://")) assertEquals(url, invalid, rules.linkError(ProfileLinkValue("WEBSITE", url)))
        for (empty in listOf("", "   ")) assertNull("an empty row is fine", rules.linkError(ProfileLinkValue("WEBSITE", empty)))
    }

    /** What iOS's `URLComponents` takes and refuses. The Links section, which has a rule of its own, opens none of the refused either. */
    @Test
    fun aWebAddressNeedsAHostAndIfAnyAPortOfDigits() {
        val wellFormed = listOf(
            "https://example.com:8080/a", "https://example.com:/", "https://example.com?a:b", "https://example.com/a:b@c d", "https://sub_domain.example.",
            "https://user:pass@example.com:443", "https://user@home@example.com", "https://ex%41mple.com", "https://m%C3%BCnchen.example", "https://münchen.example/ü", "https://例え.テスト",
            "https://127.0.0.1", "https://[::1]", "https://[2001:db8::1]:8443/a", "https://user@[fe80::1%25en0]/",
        )
        for (url in wellFormed) assertTrue(url, ProfileFormRules.isAllowed(url))
        val malformed = listOf(
            // The port.
            "https://example.com:abc/", "https://example.com:80a", "https://example.com:-1/", "https://example.com:80:80/", "https://example.com:٨٠/", "https://[::1]:abc/",
            // No host, or none but credentials.
            "https:", "https:example.com", "https:/example.com", "https:///a", "https://?a", "https://#a", "https://:80/", "https://user@", "https://user:pass@/a", "https://user@:80",
            // The brackets.
            "https://[::1", "https://[::1/a", "https://::1]/", "https://[::1]a/", "https://a[::1]/", "https://[::1]]/", "https://[a/b]", "https://[: :1]/", "https://[abc",
            // The name.
            "https://exa mple.com", "https://example.com /", "https://exa<mple.com", "https://exa\\mple.com", "https://example%zz.com", "https://mün chen.example", "httpſ://example.com",
            // Escapes that are no UTF-8: a byte that never occurs, a lone start, a lone continuation, an overlong slash, half of a pair.
            "https://%FF.example/", "https://a%C3.example/", "https://%A9.example/", "https://%C0%AF.example/", "https://%ED%A0%80.example/",
        )
        for (url in malformed) {
            assertFalse(url, ProfileFormRules.isAllowed(url))
            assertEquals(url, emptyList<ProfileLink>(), ProfileLink.of(listOf(NexusUserLink("site", url))))
        }
    }

    @Test
    fun aSaveWritesTheLinksWithoutTheEmptyRows() = assertEquals(
        listOf(ProfileLinkValue("X (TWITTER)", "https://x.com/satoshi"), ProfileLinkValue("Blog", "https://blog.example")),
        ProfileFormRules.saved(
            listOf(ProfileLinkValue("WEBSITE", ""), ProfileLinkValue("X (TWITTER)", " @satoshi "), ProfileLinkValue("Blog", " https://blog.example ")),
        ),
    )

    @Test
    fun aNewLinksLabelIsUpToAHundredAsciiLettersAndDigits() {
        for (fine in listOf("Twitter", " Twitter ", "a".repeat(100))) assertNull(rules.newLabelError(fine))
        for (empty in listOf("", "   ")) assertEquals(FieldError(R.string.edit_profile_label_missing), rules.newLabelError(empty))
        for (other in listOf("My Site", "Café", "a\u0332", "😀".repeat(60))) assertEquals(other, letters, rules.newLabelError(other))
        for (many in listOf("a".repeat(101), "😀".repeat(101))) assertEquals(FieldError(R.string.edit_profile_too_long, 100), rules.newLabelError(many))
    }

    @Test
    fun aNewLinksAddressIsAllowedAndUpTo300Utf16Units() {
        val base = "https://example.com/"
        val tooLong = FieldError(R.string.edit_profile_too_long, 300)
        assertNull(rules.newUrlError(base + "a".repeat(280)))
        assertEquals(tooLong, rules.newUrlError(base + "a".repeat(281)))
        assertNull("160 code points", rules.newUrlError(base + "😀".repeat(140)))
        assertEquals("161 code points", tooLong, rules.newUrlError(base + "😀".repeat(141)))
        for (url in listOf("example.com", "", "@satoshi", "ftp://" + "a".repeat(400))) assertEquals(url, invalid, rules.newUrlError(url))
    }

    @Test
    fun aFieldIsCutToItsLimitBetweenCharactersAndNotTrimmed() {
        assertEquals("a".repeat(100), ProfileFormRules.capped("a".repeat(101), 100))
        assertEquals("a".repeat(99), ProfileFormRules.capped("a".repeat(99) + "😀", 100))
        assertEquals("a".repeat(98) + "😀", ProfileFormRules.capped("a".repeat(98) + "😀", 100))
        assertEquals("  spaced  ", ProfileFormRules.capped("  spaced  ", 100))
        assertEquals("  sp", ProfileFormRules.capped("  spaced  ", 4))
    }

    @Test
    fun aRandomNameIsAnAdjectiveAndTwoNounsAndFitsTheRules() {
        for (seed in 0..200) {
            val name = ProfileFormRules.randomName(Random(seed))
            val (adjective, first, second) = name.split('-').also { assertEquals(name, 3, it.size) }
            assertTrue(name, adjective in ProfileFormRules.NAME_ADJECTIVES && first in ProfileFormRules.NAME_NOUNS && second in ProfileFormRules.NAME_NOUNS)
            assertNotEquals(name, first, second)
            assertNull(name, rules.nameError(name))
        }
    }
}
