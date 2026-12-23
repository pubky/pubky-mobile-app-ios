package app.pubky.onboarding

import app.pubky.nexus.query
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS's `InterestsModelTests`. */
class InterestsModelTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun onRig(body: suspend TestScope.(OnboardingRig, InterestsModel) -> Unit) = runTest {
        val rig = OnboardingRig(this, disk.root)
        try {
            body(rig, rig.interests)
        } finally {
            rig.scope.cancel()
        }
    }

    // The popular ones.

    @Test
    fun theyAreTheMonths21InNexussOrderWithoutReservedOrRepeatedOnes() = onRig { rig, model ->
        rig.nexus.labels = listOf("bitcoin", "Violence", "pubky", "bitcoin", "il_adult_nu_sex_act", "music", "hatespeech")
        assertTrue(model.isLoadingPopular && model.popular.isEmpty())
        model.loadPopular()
        model.loadPopular()
        assertEquals(listOf("bitcoin", "pubky", "music"), model.popular)
        assertFalse(model.isLoadingPopular)
        assertEquals("asked for once", listOf("limit=21&timeframe=this_month"), rig.nexus.requests.map { it.query })
    }

    @Test
    fun aFailureLeavesTheUsersOwnAndIsTriedAgainWhenTheStepIsShownAgain() = onRig { rig, model ->
        rig.nexus.before = OnboardingNexus.OFFLINE
        model.draft = "music"
        model.addDraft()
        model.loadPopular()
        assertTrue(model.popular.isEmpty() && !model.isLoadingPopular)
        assertEquals(listOf("music"), model.customTags)
        rig.nexus.before = {}
        model.loadPopular()
        assertEquals(2 to 3, rig.nexus.requests.size to model.popular.size)
    }

    // The selection.

    @Test
    fun theSelectionIsCanonicalInTheOrderPickedAndStopsAtFive() = onRig { _, model ->
        model.loadPopular()
        model.toggle(" Zebra ")
        model.toggle("apple")
        model.draft = "  MUSIC "
        assertTrue(model.addDraft())
        model.toggle("pubky")
        model.draft = "mus"
        assertFalse(model.isAtLimit)
        model.toggle("bitcoin")
        assertEquals(listOf("zebra", "apple", "music", "pubky", "bitcoin"), model.selected)
        assertEquals("a chip that fills it empties the field", "", model.draft)
        model.toggle("keys")
        model.draft = "sixth"
        assertFalse(model.addDraft())
        assertEquals(5 to "", model.selected.size to model.draft)
        model.toggle("music")
        assertEquals("one can still be given up", listOf("zebra", "apple", "pubky", "bitcoin"), model.selected)
        model.remove("ZEBRA")
        assertFalse(model.isSelected("zebra"))
    }

    @Test
    fun whatIsNoInterestIsDroppedAndTheFieldCleared() = onRig { _, model ->
        model.toggle("bitcoin")
        for (typed in listOf(" BITCOIN ", "Violence", "il_adult_nu_sex_act", "TERRORISM")) {
            model.draft = typed
            assertFalse(typed, model.addDraft())
            assertEquals(typed, "", model.draft)
        }
        for (label in listOf("Violence", "a".repeat(21), "a:b", "a,b", "two words", "", "   ")) {
            assertNull(label, model.interest(label))
            model.toggle(label)
        }
        assertEquals(listOf("bitcoin"), model.selected)
        assertEquals("a".repeat(20), model.interest("a".repeat(20)))
    }

    @Test
    fun theFieldIsCleanedAsItIsTyped() = onRig { _, model ->
        for ((typed, kept) in listOf("Machine Learning" to "machinelearning", "a:b,c d\te" to "abcde", "x".repeat(25) to "x".repeat(20), " ,: " to "")) {
            model.draft = typed
            assertEquals(kept, model.draft)
        }
        assertFalse("nothing was typed", model.addDraft())
    }

    @Test
    fun theUsersOwnAreTheOnesThatAreNotPopularOnceThatIsKnown() = onRig { _, model ->
        for (label in listOf("bitcoin", "music", "pubky", "art")) model.toggle(label)
        assertTrue("a popular one would show twice", model.customTags.isEmpty())
        model.loadPopular()
        assertEquals(listOf("music", "art"), model.customTags)
        assertEquals(2, model.selectedPopularCount)
    }
}
