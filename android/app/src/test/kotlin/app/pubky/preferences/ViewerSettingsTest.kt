package app.pubky.preferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS `SettingsDocumentTests`: the file's bytes, and what of another client's file is kept. What is read of one is `ViewerPreferencesReaderTest`'s. */
class ViewerSettingsTest {
    private val unshown = """"signOutInactive":false,"requirePin":false,"hideWhoToFollow":false,"hideActiveFriends":false,"hideSearch":false,"neverShowPosts":false"""

    @Test
    fun theWholeFileIsWrittenUnderWebsNames() {
        val settings = ViewerSettings(updatedAt = 42).with(mapOf(ViewerSetting.MENTION to false, ViewerSetting.BLURS_MODERATED to false))
        val file = """{"notifications":{"follow":true,"newFriend":true,"tagPost":true,"tagProfile":true,"mention":false,"reply":true,""" +
            """"repost":true,"postDeleted":true,"postEdited":true},"privacy":{"showConfirm":true,"blurCensored":false,$unshown},"updatedAt":42,"version":1}"""
        assertEquals(file, settings.encode())
        assertEquals(settings.encode(), ViewerSettings.parse(file)?.encode())
    }

    @Test
    fun whatThisAppDoesNotKnowIsWrittenBack() {
        val text = """{"notifications":{"follow":false,"later":[1]},"privacy":{"moderationBot":"bot","requirePin":true},"language":"en","updatedAt":10,"version":2}"""
        val settings = checkNotNull(ViewerSettings.parse(text))
        assertFalse(settings[ViewerSetting.NEW_FOLLOWER])
        assertTrue("missing ones have their default", settings[ViewerSetting.REPLY])
        val file = """{"notifications":{"follow":false,"newFriend":true,"tagPost":true,"tagProfile":true,"mention":true,"reply":true,"repost":true,""" +
            """"postDeleted":true,"postEdited":true,"later":[1]},"privacy":{"showConfirm":true,"blurCensored":true,"signOutInactive":false,"requirePin":true,""" +
            """"hideWhoToFollow":false,"hideActiveFriends":false,"hideSearch":false,"neverShowPosts":false,"moderationBot":"bot"},"updatedAt":10,"version":2,"language":"en"}"""
        assertEquals(file, settings.encode())
    }

    @Test
    fun anotherFilesOwnMembersAreCarriedAndItsOthersAreNot() {
        val ours = checkNotNull(ViewerSettings.parse("""{"privacy":{"requirePin":true},"updatedAt":5}"""))
        val other = checkNotNull(ViewerSettings.parse("""{"privacy":{"moderationBot":"bot","requirePin":false,"blurCensored":false},"updatedAt":4}"""))
        val expected = checkNotNull(ViewerSettings.parse("""{"privacy":{"moderationBot":"bot","requirePin":true},"updatedAt":5}"""))
        assertEquals(expected, ours.carrying(other))
    }

    @Test
    fun nothingOfThemIsPrinted() {
        val saved = SavedPreferences(ViewerSettings.parse("""{"privacy":{"moderationBot":"bot"}}"""), setOf("someone"), mapOf(ViewerSetting.REPLY to false))
        val known = ViewerPreferencesState.Known("me", true, setOf("someone"), true)
        for (text in listOf("$saved", "${saved.settings}", "$known")) assertFalse(text, listOf("bot", "someone", "me,", "REPLY").any { it in text })
    }
}
