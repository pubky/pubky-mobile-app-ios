package app.pubky.moderation

import androidx.compose.runtime.mutableStateSetOf
import app.pubky.nexus.NexusTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What counts as moderated, and what is blurred because of it (the iPhone app's `ModerationTests`). */
class ProtectionsTest {
    private val rules = ModerationRules(moderatorId = "moderator", labels = setOf("nudity"))
    private val flagged = listOf(tag("art", "someone"), tag("nudity", "someone", "moderator"))

    private fun tag(label: String, vararg taggers: String) = NexusTag(label, taggers.toList(), taggers.size.toLong())

    private class Policy(override val blursModerated: Boolean = true, override val mutedAuthors: Set<String> = emptySet()) : ViewerPolicy

    @Test
    fun onlyAConfiguredLabelByTheModerationAccountModerates() {
        assertTrue(rules.isModerated(flagged))
        assertFalse("by anyone else", rules.isModerated(listOf(tag("nudity", "someone"))))
        assertFalse("another label", rules.isModerated(listOf(tag("art", "moderator"))))
        assertFalse("the label exactly", rules.isModerated(listOf(tag("Nudity", "moderator"), tag("nudity ", "moderator"))))
        assertFalse(rules.isModerated(emptyList()))
        assertFalse("never without a moderator", ModerationRules("", setOf("nudity")).isModerated(listOf(tag("nudity", ""))))
    }

    @Test
    fun theProductionValuesAreTheIphoneApps() {
        assertEquals("euarj183st16psbzusb44usk8i1k5foubnw7zt3n3j8h9zxg6hro", ModerationRules.PRODUCTION.moderatorId)
        assertEquals(setOf("nudity"), ModerationRules.PRODUCTION.labels)
    }

    @Test
    fun aModeratedPostIsBlurredUntilItIsRevealedAndOnlyThatOne() {
        val protections = Protections(rules, Policy())
        assertTrue(protections.isBlurred("a:1", flagged))
        assertFalse(protections.isBlurred("a:1", emptyList()))
        protections.reveal("a:1")
        assertFalse(protections.isBlurred("a:1", flagged))
        assertTrue(protections.isBlurred("a:2", flagged))
    }

    @Test
    fun theSettingTurnsTheBlurOffAndWithoutASettingItIsOn() {
        assertFalse(Protections(rules, Policy(blursModerated = false)).isBlurred("a:1", flagged))
        assertTrue(Protections(rules, policy = null).isBlurred("a:1", flagged))
        assertEquals(emptySet<String>(), Protections(rules, policy = null).mutedAuthors)
    }

    /** What a list is remembered by: the same set changed in place would compare equal to itself. */
    @Test
    fun theMutedAuthorsReadBeforeAChangeStayAsTheyWere() {
        val muted = mutableStateSetOf("ann")
        val protections = Protections(rules, Policy(mutedAuthors = muted))
        val before = protections.mutedAuthors
        muted += "ben"
        assertEquals(setOf("ann"), before)
        assertEquals(setOf("ann", "ben"), protections.mutedAuthors)
        muted -= "ann"
        assertEquals(setOf("ben"), protections.mutedAuthors)
    }

    @Test
    fun aFlaggedPersonsPictureIsBlurredUntilItIsRevealed() {
        val users = ModeratedUsers()
        val protections = Protections(rules, Policy(), users)
        assertFalse(protections.isAvatarBlurred("ann"))
        users.record(mapOf("ann" to true, "ben" to true, "cat" to false))
        assertTrue(protections.isAvatarBlurred("ann"))
        assertFalse(protections.isAvatarBlurred("cat"))
        assertFalse(Protections(rules, Policy(blursModerated = false), users).isAvatarBlurred("ann"))

        protections.reveal("ann")
        assertFalse(protections.isAvatarBlurred("ann"))
        assertTrue(protections.isAvatarBlurred("ben"))
        users.record(mapOf("ben" to false))
        assertFalse("the flag was taken back", protections.isAvatarBlurred("ben"))
    }
}
