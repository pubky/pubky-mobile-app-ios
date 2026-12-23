package app.pubky.compose

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.rustadapter.RustSocialObjects
import app.pubky.search.searchLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What of [ComposeRules] runs on another engine here than in the JVM's `ComposeRulesTest`: Android's regular expressions and
 * its character boundaries are ICU's. Also with the crate's own labels and limits.
 */
@RunWith(AndroidJUnit4::class)
class ComposeRulesDeviceTest {
    @Test
    fun theFirstLinkAndTheKindAreAsOnTheJvm() {
        for ((content, link, kind) in listOf(
            Triple("go to example.com/x now", "example.com/x", PostKind.LINK),
            Triple("[a (b)](https://a.example/a_(b)) https://b.example", "https://b.example", PostKind.LINK),
            Triple("mail me@example.com, file.txt, 3.14 #foo.com", null, PostKind.NOTE),
            Triple("watch this: youtu.be/dQw4w9WgXcQ.", "youtu.be/dQw4w9WgXcQ", PostKind.VIDEO),
            Triple("https://vimeo.com/channels/staffpicks/123456789", "https://vimeo.com/channels/staffpicks/123456789", PostKind.VIDEO),
            Triple("https://example.com/clip.MP4?dl=1", "https://example.com/clip.MP4?dl=1", PostKind.VIDEO),
        )) {
            assertEquals(content, link, ComposeRules.firstLink(content))
            assertEquals(content, kind, ComposeRules.inferKind(content))
        }
    }

    @Test
    fun aCharacterIsNeverSplit() {
        fun fitting(replacement: String, room: Int) = ComposeRules.fittingReplacement(replacement, 0, "", room)
        assertEquals("b", fitting("b😀", 2))
        assertNull(fitting("👍🏽", 3))
        assertNull(fitting("e\u0301", 1))
        assertEquals("👨‍👩‍👧", fitting("👨‍👩‍👧👨‍👩‍👧", 15))
        // Nor is one that an emoji already there becomes a part of.
        assertEquals(ComposeRules.Edited("0123456👩", 9), ComposeRules.fittingEdit("0123456👩", "0123456👩‍👧", caret = 12, limit = 10))
    }

    @Test
    fun hashtagsAreStoredAsTheCrateStoresThem() = assertEquals(
        listOf("pubky", "aÉcole", "a👀"),
        ComposeRules.hashtagLabels("#Pubky `#code` #aÉCOLE #${"x".repeat(21)} **#a👀** #PUBKY", RustSocialObjects::tagLabel),
    )

    /** What Search looks for, which unlike the crate refuses no label: the start of one need not be one. */
    @Test
    fun aLabelIsSearchedForAsTheCrateStoresIt() {
        for (label in listOf("Pubky", " aÉCOLE ", "a👀", "WEB-3", "ẞ", "İstanbul")) {
            assertEquals(label, RustSocialObjects.tagLabel(label), searchLabel(label))
        }
    }

    @Test
    fun theLimitsAreTheCrates() =
        assertEquals(ComposeLimits(postLength = 2_000, tags = 5), ComposeLimits.from(RustSocialObjects.validationLimitsJson()))
}
