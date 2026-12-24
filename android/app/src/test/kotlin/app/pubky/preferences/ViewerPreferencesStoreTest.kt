package app.pubky.preferences

import app.pubky.session.PUBKY
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ViewerPreferencesStoreTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val directory get() = disk.root.resolve("viewer-preferences")
    private val full = SavedPreferences(ViewerSettings(false, 7, 2, confirmsLinks = false), setOf("someone", "another"))

    @Test
    fun whatIsWrittenBackAndWhatWasNotSentSurviveToo() = runTest {
        val settings = checkNotNull(ViewerSettings.parse("""{"notifications":{"reply":false},"privacy":{"moderationBot":"bot"},"later":[1],"updatedAt":3}"""))
        val changed = SavedPreferences(settings, emptySet(), unsent = mapOf(ViewerSetting.REPLY to false, ViewerSetting.BLURS_MODERATED to true))
        store().write(PUBKY, changed)
        assertEquals(changed, store().read(PUBKY))
    }

    private fun TestScope.store() = ViewerPreferencesStore(directory, UnconfinedTestDispatcher(testScheduler))

    @Test
    fun aCopySurvivesInItsOwnFilePerAccountWithTheHalvesItHas() = runTest {
        store().write(PUBKY, full)
        store().write("mutes-only", SavedPreferences(mutes = emptySet()))
        store().write("settings-only", SavedPreferences(settings = ViewerSettings()))
        assertEquals(full, store().read(PUBKY))
        assertEquals(SavedPreferences(mutes = emptySet()), store().read("mutes-only"))
        assertEquals(SavedPreferences(settings = ViewerSettings()), store().read("settings-only"))
        assertNull(store().read("nobody"))
        assertEquals(setOf("$PUBKY.json", "mutes-only.json", "settings-only.json"), directory.list()?.toSet())
    }

    @Test
    fun aDamagedOrForeignCopyIsNoneAndCanBeReplaced() = runTest {
        store().write("someone-else", full)
        val file = directory.resolve("$PUBKY.json")
        directory.resolve("someone-else.json").copyTo(file)
        assertNull("another account's", store().read(PUBKY))

        val damaged = listOf(
            "", "{", "[]", "{}",
            """{"pubky":"$PUBKY","mutes":{}}""",
            """{"pubky":"$PUBKY","mutes":["someone",1]}""",
            """{"pubky":"$PUBKY","settings":[]}""",
            """{"pubky":"$PUBKY","settings":{"updatedAt":1,"version":1}}""",
            """{"pubky":"$PUBKY","settings":{"blursModerated":true,"updatedAt":1,"version":1,"confirmsLinks":"no"}}""",
            """{"pubky":"$PUBKY","settings":{"blursModerated":true,"updatedAt":1,"version":1,"notificationsOff":{}}}""",
            """{"pubky":"$PUBKY","settings":{"blursModerated":true,"updatedAt":1,"version":1,"notificationsOff":["later",1]}}""",
            """{"pubky":"$PUBKY","unsent":["later"]}""",
            """{"pubky":"$PUBKY","unsent":{"reply":"no"}}""",
            """{"pubky":"$PUBKY","isWhole":"no"}""",
        )
        for (text in damaged) {
            file.writeText(text)
            assertNull(text, store().read(PUBKY))
        }
        store().write(PUBKY, full)
        assertEquals(full, store().read(PUBKY))
    }

    /** What a build that did not read the link setting yet left behind. */
    @Test
    fun aCopyWithoutTheLinkSettingAsksBeforeLinks() = runTest {
        directory.mkdirs()
        directory.resolve("$PUBKY.json").writeText("""{"pubky":"$PUBKY","settings":{"blursModerated":false,"updatedAt":7,"version":2},"mutes":["someone"]}""")
        assertEquals(SavedPreferences(ViewerSettings(false, 7, 2, confirmsLinks = true), setOf("someone"), isWhole = false), store().read(PUBKY))
    }

    @Test
    fun aFieldAddedByALaterBuildIsIgnored() = runTest {
        val unsent = full.copy(unsent = mapOf(ViewerSetting.REPLY to false))
        store().write(PUBKY, unsent)
        val file = directory.resolve("$PUBKY.json")
        file.writeText(file.readText().replaceFirst("{", "{\"later\":[1],").replaceFirst("\"settings\":{", "\"settings\":{\"later\":{},"))
        assertEquals(unsent, store().read(PUBKY))
    }

    /** The rest is kept, but it is no longer all of a file the homeserver had. The later build's own change that was not sent is lost. */
    @Test
    fun aSwitchOnlyALaterBuildHasIsSkippedAndTheCopyIsNotWhole() = runTest {
        val written = SavedPreferences(ViewerSettings().with(ViewerSetting.REPLY, false), setOf("someone"), mapOf(ViewerSetting.REPLY to false))
        for (place in listOf("[\"reply\"" to "[\"reply\",\"later\"", "{\"reply\":false" to "{\"reply\":false,\"later\":true", "{\"reply\":false" to "{\"reply\":false,\"later\":[1]")) {
            store().write(PUBKY, written)
            val file = directory.resolve("$PUBKY.json")
            val changed = file.readText().replaceFirst(place.first, place.second)
            assertTrue(changed, "later" in changed)
            file.writeText(changed)
            val read = store().read(PUBKY)
            assertEquals(changed, written.copy(isWhole = false), read)
            store().write(PUBKY, checkNotNull(read))
            assertEquals("also once this build has saved it", read, store().read(PUBKY))
        }
    }

    @Test
    fun removingOthersKeepsOneAndRemovingAllKeepsNone() = runTest {
        store().removeAll()
        store().write(PUBKY, full)
        store().write("someone-else", full)
        directory.resolve("someone-else.tmp").writeText("left by a killed process")
        store().removeOthers(PUBKY)
        assertEquals(listOf("$PUBKY.json"), directory.list()?.toList())
        store().removeAll()
        assertEquals(0, directory.list()?.size)
    }

    @Test
    fun aWriteThatFailsIsDropped() = runTest {
        directory.writeText("a file where the directory should be")
        store().write(PUBKY, full)
        assertNull(store().read(PUBKY))
        store().removeAll()
    }
}
