package app.pubky.preferences

import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.PublicReadException
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.SessionHolder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerPreferencesReaderTest {
    private val session = FakeSession()
    private val holder = SessionHolder()
    private val login = holder.install(session)
    private val publicReads = mutableListOf<String>()
    private var legacy: () -> String = { throw PublicReadException.NotFound() }
    private val reader = ViewerPreferencesReader(holder) {
        publicReads += it
        legacy()
    }

    @Test
    fun thePrivateSettingsComeFirst() = runTest {
        session.text = { """{"privacy":{"blurCensored":false,"showConfirm":false},"updatedAt":7,"version":2}""" }
        assertEquals(ViewerSettings(blursModerated = false, updatedAt = 7, version = 2, confirmsLinks = false), reader.settings(login))
        assertEquals(listOf("pubky://$PUBKY/priv/app.pubky/v1/settings.json"), session.reads)
        assertEquals(emptyList<String>(), publicReads)
    }

    @Test
    fun theLegacyFileIsReadOnlyWhenThePrivateOneIsMissing() = runTest {
        legacy = { """{"privacy":{"blurCensored":false}}""" }
        assertEquals(ViewerSettings(blursModerated = false), reader.settings(login))
        assertEquals(listOf("pubky://$PUBKY/pub/pubky.app/settings.json"), publicReads)

        session.text = { throw GrantException.Network() }
        assertTrue(runCatching { reader.settings(login) }.exceptionOrNull() is GrantException.Network)
        session.text = { """{"privacy":{"blurCensored":false},"other":garbage}""" }
        assertTrue(runCatching { reader.settings(login) }.exceptionOrNull() is MalformedSettingsException)
        assertEquals(1, publicReads.size)
    }

    @Test
    fun neitherFileIsNoSettingsButAFailedLegacyReadIsAFailure() = runTest {
        assertNull(reader.settings(login))
        legacy = { throw PublicReadException.Status(410) }
        assertNull(reader.settings(login))
        val failures = listOf(
            PublicReadException.Unreachable(), PublicReadException.RecordUnresolved(), PublicReadException.HomeserverUnreachable(),
            PublicReadException.Status(500),
        )
        for (failure in failures) {
            legacy = { throw failure }
            assertEquals(failure, runCatching { reader.settings(login) }.exceptionOrNull())
        }
    }

    @Test
    fun mutesAreTheNamesInTheirDirectory() = runTest {
        assertEquals(emptySet<String>(), reader.mutes(login))
        session.listing = { listOf("$it${key("someone")}.json", "$it${key("another")}.json") }
        assertEquals(setOf(key("someone"), key("another")), reader.mutes(login))
        assertEquals("pubky://$PUBKY/priv/social/v1/mutes/", session.reads.last())
        assertEquals("no 0.x fallback", emptyList<String>(), publicReads)
    }

    @Test
    fun missingAndUnusableFieldsHaveTheirDefaultsAndUnknownOnesAreIgnored() {
        val defaults = ViewerSettings(blursModerated = true, updatedAt = 0, version = 1, confirmsLinks = true)
        val documents = listOf(
            "{}",
            """{"privacy":{},"language":"en"}""",
            """{"privacy":null,"updatedAt":null,"version":null}""",
            """{"privacy":[],"updatedAt":"7","version":{}}""",
            """{"privacy":{"blurCensored":"false","showConfirm":0,"later":1}}""",
        )
        // What is unknown is kept to be written back, and says nothing: `ViewerSettingsTest`.
        for (text in documents) assertEquals(text, defaults, ViewerSettings.parse(text)?.copy(rest = defaults.rest))
        assertEquals(
            ViewerSettings(blursModerated = false, updatedAt = 1_790_000_000_000, version = 2),
            ViewerSettings.parse("""{"privacy":{"blurCensored":false},"updatedAt":1.79e12,"version":2.0}"""),
        )
    }

    @Test
    fun whatIsNotAJsonObjectIsMalformed() {
        for (text in listOf("", "{", "[]", "null", "\"{}\"", "base64:AAAA")) assertNull(text, ViewerSettings.parse(text))
        for (value in listOf("garbage", "TRUE", "NaN", "01", "+1", "1.", ".5", "0x1", "1e", "[1,{\"a\":nope}]")) {
            val text = """{"privacy":{"blurCensored":false},"other":$value}"""
            assertNull(text, ViewerSettings.parse(text))
        }
    }

    @Test
    fun everyKindOfJsonValueIsAllowedInUnknownFields() {
        for (value in listOf("null", "true", "false", "0", "-0", "-1.5E+3", "2e-7", "\"garbage\"", "[]", "{\"a\":[1,null]}")) {
            val text = """{"privacy":{"blurCensored":false},"other":$value}"""
            assertEquals(text, false, ViewerSettings.parse(text)?.blursModerated)
        }
    }

    @Test
    fun aHigherVersionOrANewerStampIsNewer() {
        val settings = ViewerSettings(updatedAt = 5, version = 2)
        assertTrue(settings.isNewerThan(ViewerSettings(updatedAt = 9, version = 1)))
        assertTrue(settings.isNewerThan(ViewerSettings(updatedAt = 4, version = 2)))
        assertFalse(settings.isNewerThan(settings))
        assertFalse(settings.isNewerThan(ViewerSettings(updatedAt = 0, version = 3)))
    }
}
