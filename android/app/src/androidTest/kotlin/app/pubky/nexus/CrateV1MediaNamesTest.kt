package app.pubky.nexus

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The production [V1MediaNames], [CrateV1MediaNames] (the crate through `rust-adapter`), agrees with the JVM tests'
 * stand-in, [CrateRulesV1MediaNames], on every input of [V1MediaNamesCorpus]. The JVM tests of `app.pubky.nexus` run
 * on the stand-in; this is what makes their v1 media results the app's. CI runs it on the emulator against the debug
 * build and against the minified (R8) build.
 */
@RunWith(AndroidJUnit4::class)
class CrateV1MediaNamesTest {
    @Test
    fun theCrateAndTheStandInNameTheSameMedia() {
        val disagreements = V1MediaNamesCorpus.uris.mapNotNull { uri ->
            val crate = CrateV1MediaNames.filename(uri)
            val standIn = CrateRulesV1MediaNames.filename(uri)
            "$uri: crate $crate, stand-in $standIn".takeIf { crate != standIn }
        }
        assertEquals(emptyList<String>(), disagreements)

        // Not a vacuous agreement: the corpus holds media both accept and names both refuse.
        val accepted = V1MediaNamesCorpus.uris.filter { CrateV1MediaNames.filename(it) != null }
        assertTrue("accepted ${accepted.size}", accepted.size in 1 until V1MediaNamesCorpus.uris.size)
        assertEquals("$HASH.png", CrateV1MediaNames.filename("pubky://$OWNER/pub/social/v1/files/$HASH.png"))
        assertNull(CrateV1MediaNames.filename("pubky://$OWNER/pub/social/v1/files/$HASH.png?x=1"))
    }

    @Test
    fun theCrateAcceptsTheFixturesPublicMediaAndRefusesThePrivateFile() {
        // The v1 media URIs of src/test/resources/nexus/ (mixed-feed.json, posts-by-ids.json).
        val public = listOf(
            "8871ZKDXXQYF62W49MYTGBKTVC.png",
            "K8M03SKMSPPEMKZCD1TNHVQ584.mp4",
            "H8P8GGZJV3DTG2GEDR6YMPZRTW.jpg",
        )
        for (name in public) {
            assertEquals(name, CrateV1MediaNames.filename("pubky://$FIXTURE_OWNER/pub/social/v1/files/$name"))
        }
        assertNull(
            CrateV1MediaNames.filename("pubky://$FIXTURE_OWNER/priv/social/v1/files/SVRW04D1KK45EM4CMHG6SBQ3NG.png"),
        )
    }

    @Test
    fun theCrateAndTheStandInGiveTheSameTypes() {
        val filenames = V1MediaNamesCorpus.filenames + V1MediaNamesCorpus.uris.mapNotNull(CrateV1MediaNames::filename)
        val disagreements = filenames.mapNotNull { filename ->
            val crate = CrateV1MediaNames.mediaType(filename)
            val standIn = CrateRulesV1MediaNames.mediaType(filename)
            "$filename: crate $crate, stand-in $standIn".takeIf { crate != standIn }
        }
        assertEquals(emptyList<String>(), disagreements)
        assertEquals("image/png", CrateV1MediaNames.mediaType("$HASH.png"))
        assertEquals("application/xml", CrateV1MediaNames.mediaType("$HASH.xml"))
    }

    @Test
    fun aStringThatIsNotUnicodeNamesNoMedia() {
        // A JSON `\ud800` escape decodes to a lone surrogate, which has no UTF-8 form: the bindings refuse it, and the
        // production names treat it as no media instead of throwing out of hydration.
        assertNull(CrateV1MediaNames.filename("pubky://$OWNER/pub/social/v1/files/$HASH.png\uD800"))
        assertEquals("application/octet-stream", CrateV1MediaNames.mediaType("$HASH.\uD800"))
    }

    private companion object {
        const val OWNER = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy"
        const val FIXTURE_OWNER = "cf7w976qet3stfe18jq6539gsisonzh1xi5ceq4ppgek5t1pgo7o"
        const val HASH = "AKSZ57W2RFKHV1EHK007FQQ8TW"
    }
}
