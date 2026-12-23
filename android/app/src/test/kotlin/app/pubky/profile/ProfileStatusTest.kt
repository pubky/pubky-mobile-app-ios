package app.pubky.profile

import app.pubky.R
import app.pubky.profile.ProfileStatus.Line
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** iOS `ProfileStatusTests`: what a status says, and what the picker offers and takes. */
class ProfileStatusTest {
    @Test
    fun noStatusShowsNothing() {
        for (status in listOf(null, "", "noStatus")) assertNull(ProfileStatus.line(status))
    }

    @Test
    fun aPredefinedStatusHasItsEmojiAndLabel() {
        assertEquals(Line("\uD83D\uDC4B", label = R.string.profile_status_available), ProfileStatus.line("available"))
        assertEquals("another case is the person's own words", Line("", text = "Away"), ProfileStatus.line("Away"))
    }

    @Test
    fun aCustomStatusShowsItsFirstEmojiAheadOfItsText() {
        assertEquals(Line("", text = "Reading #1"), ProfileStatus.line("Reading #1"))
        assertEquals(Line("\uD83C\uDF89", text = "Launch day"), ProfileStatus.line("Launch day \uD83C\uDF89"))
        // A flag, a joined family with a skin tone, and an emoji with its variation selector are one emoji each.
        assertEquals(Line("\uD83C\uDDF5\uD83C\uDDF9", text = "Lisbon"), ProfileStatus.line("\uD83C\uDDF5\uD83C\uDDF9 Lisbon"))
        val coder = "\uD83D\uDC69\uD83C\uDFFD\u200D\uD83D\uDCBB"
        assertEquals(Line(coder, text = "at it"), ProfileStatus.line("$coder at it"))
        assertEquals(Line("\u2764\uFE0F", label = R.string.profile_status_none), ProfileStatus.line("\u2764\uFE0F"))
    }

    @Test
    fun theViewerIsToldThatThereIsNoStatus() {
        for (status in listOf("", "noStatus")) assertEquals(Line("", label = R.string.profile_status_none), ProfileStatus.ownLine(status))
        assertEquals(ProfileStatus.line("away"), ProfileStatus.ownLine("away"))
    }

    @Test
    fun thePickerOffersTheWebsStatusesInOrder() {
        val values = listOf("available", "away", "vacationing", "working", "traveling", "celebrating", "sick", "noStatus")
        assertEquals("loading is read, but not offered", values, ProfileStatus.OPTIONS.map { it.value })
        assertEquals(values.map(ProfileStatus::ownLine), ProfileStatus.OPTIONS.map { it.line })
    }

    @Test
    fun onlyAPredefinedStatusIsSelected() {
        fun selected(current: String) = ProfileStatus.OPTIONS.filter { ProfileStatus.isSelected(it, current) }.map { it.value }
        assertEquals(listOf("away"), selected("away"))
        assertEquals(listOf("noStatus"), selected("noStatus"))
        for (status in listOf("", "\uD83D\uDD53 Away", "loading")) assertEquals(emptyList<String>(), selected(status))
    }

    @Test
    fun theFieldStartsWithTheViewersOwnWordsOnly() {
        for (status in listOf("", "noStatus", "away", "loading")) assertEquals("", ProfileStatus.customText(status))
        assertEquals("the emoji too", "\uD83C\uDF34 Vacationing", ProfileStatus.customText("\uD83C\uDF34 Vacationing"))
        assertEquals("Launch day", ProfileStatus.customText("  Launch day \n"))
    }

    @Test
    fun blankWordsAreNoStatus() {
        for (typed in listOf("", "  \n\t ")) assertNull(ProfileStatus.submission(typed))
        assertEquals("Launch day", ProfileStatus.submission("  Launch day  "))
    }
}
