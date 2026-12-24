package app.pubky.onboarding

import app.pubky.compose.VIEWER
import app.pubky.home.queryValue
import app.pubky.nexus.bodyJson
import app.pubky.nexus.path
import app.pubky.nexus.query
import app.pubky.onboarding.OnboardingRig.Companion.isFollowOf
import app.pubky.onboarding.SuggestionsModel.Phase
import app.pubky.onboarding.SuggestionsModel.Progress
import app.pubky.onboarding.SuggestionsModel.Summary
import app.pubky.rustadapter.GrantException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS's `SuggestionsModelTests`. */
@OptIn(ExperimentalCoroutinesApi::class)
class SuggestionsModelTest {
    @get:Rule
    val disk = TemporaryFolder()

    private fun onRig(body: suspend TestScope.(OnboardingRig, SuggestionsModel) -> Unit) = runTest {
        val rig = OnboardingRig(this, disk.root)
        try {
            body(rig, rig.suggestions)
        } finally {
            rig.scope.cancel()
        }
    }

    private val SuggestionsModel.pubkys get() = suggestions.map { it.pubky }

    @Test
    fun interestsAskForTheStarterPackAndKeepItsOrder() = onRig { rig, model ->
        rig.nexus.ids = listOf(ANA, BEN, ANA, CAT)
        rig.nexus.unknown = setOf(BEN)
        rig.nexus.tags = mapOf(ANA to listOf("pubky", "Bitcoin", "music", "bitcoin", "art"))
        assertEquals(Phase.IDLE, model.phase)
        model.load(listOf("art", "music", "bitcoin"))
        assertEquals(listOf("/v1/stream/users/ids", "/v1/stream/users/by_ids"), rig.nexus.requests.map { it.path })
        assertEquals("source=starter_pack&tags=art,music,bitcoin&viewer_id=$VIEWER&limit=10", rig.nexus.requests[0].query)
        assertEquals(Json.parseToJsonElement("""{"user_ids":["$ANA","$BEN","$CAT"],"viewer_id":"$VIEWER","depth":0}"""), rig.nexus.requests[1].bodyJson())
        assertEquals(Phase.LOADED, model.phase)
        assertEquals("without the one it has no profile for", listOf(ANA, CAT), model.pubkys)
        assertEquals("two at most, in the person's order", listOf(listOf("bitcoin", "music"), emptyList()), model.suggestions.map { it.matchingTags })
    }

    @Test
    fun withoutInterestsTheyAreTheMostActiveThisMonth() = onRig { rig, model ->
        model.load(emptyList())
        assertEquals(listOf("source=influencers&timeframe=this_month&viewer_id=$VIEWER&limit=10"), rig.nexus.requests.map { it.query })
        assertEquals(listOf(ANA, BEN), model.pubkys)
    }

    @Test
    fun theViewerAndWhomTheyFollowAreLeftOut() = onRig { rig, model ->
        rig.nexus.ids = listOf(VIEWER, ANA, BEN, CAT)
        rig.nexus.followed = setOf(BEN)
        for (interests in listOf(listOf("bitcoin"), emptyList())) {
            model.load(interests)
            assertEquals(listOf(ANA, CAT), model.pubkys)
        }
    }

    @Test
    fun onlyOtherInterestsAnotherOrderOrAFailureLoadAgain() = onRig { rig, model ->
        val loads = listOf(listOf("bitcoin"), listOf("bitcoin"), listOf("bitcoin", "music"), listOf("music", "bitcoin"))
        loads.forEach(model::load)
        assertEquals(listOf("bitcoin", "bitcoin,music", "music,bitcoin"), rig.nexus.requestsTo("/v1/stream/users/ids").map { it.queryValue("tags") })
        rig.nexus.before = OnboardingNexus.OFFLINE
        model.load(listOf("art"))
        assertTrue("unavailable, not nobody", model.phase == Phase.FAILED && model.suggestions.isEmpty())
        rig.nexus.before = {}
        model.load(listOf("art"))
        assertEquals(Phase.LOADED to 2, model.phase to model.suggestions.size)
    }

    @Test
    fun aLateAnswerForOtherInterestsIsDropped() = onRig { rig, model ->
        val late = CompletableDeferred<Unit>()
        rig.nexus.before = { if (it.queryValue("tags") == "slow") late.await() }
        model.load(listOf("slow"))
        assertEquals(Phase.LOADING, model.phase)
        rig.nexus.ids = listOf(CAT)
        model.load(listOf("quick"))
        rig.nexus.ids = listOf(ANA)
        late.complete(Unit)
        assertEquals(listOf(CAT), model.pubkys)
    }

    // Follow all.

    @Test
    fun followAllFollowsOneAfterTheOther() = onRig { rig, model ->
        assertNull("nobody is there yet", model.followAll())
        model.load(emptyList())
        val answers = rig.holdFollows(ANA)
        val all = async { model.followAll() }
        runCurrent()
        assertEquals(listOf(ANA), rig.followWrites)
        assertEquals(Progress(0, 2), model.progress)
        assertNull("it runs already", model.followAll())
        answers.complete(Unit)
        assertEquals(Summary(followed = 2, failed = 0), all.await())
        assertEquals(listOf(ANA, BEN), rig.followWrites)
        assertTrue(model.unfollowed.isEmpty() && !model.isFollowingAll)
        assertEquals("who is followed stays listed", listOf(ANA, BEN), model.pubkys)
        assertNull("nobody is left", model.followAll())
    }

    @Test
    fun followAllCountsWhoWasRefusedAndTellsItOnce() = onRig { rig, model ->
        model.load(emptyList())
        rig.session.beforeWrite = { if (it.isFollowOf(BEN)) throw GrantException.Server(503) }
        assertEquals(Summary(followed = 1, failed = 1), model.followAll())
        assertNull(rig.follows.lastError)
        assertEquals(listOf(BEN), model.unfollowed.map { it.pubky })
        assertEquals("only who is left", Summary(followed = 0, failed = 1), model.followAll())
        assertEquals(listOf(ANA, BEN, BEN), rig.followWrites)
    }

    @Test
    fun followAllLeavesOutWhomACardHasFollowed() = onRig { rig, model ->
        model.load(emptyList())
        rig.follows.toggle(ANA, nexus = false)
        assertEquals(Summary(followed = 1, failed = 0), model.followAll())
        assertEquals(listOf(ANA, BEN), rig.followWrites)
    }

    @Test
    fun followAllStopsWithTheLogin() = onRig { rig, model ->
        model.load(emptyList())
        val answers = rig.holdFollows(ANA)
        val all = async { model.followAll() }
        runCurrent()
        rig.holder.drop()
        rig.own.reader.close()
        answers.complete(Unit)
        assertNull(all.await())
        assertEquals(listOf(ANA), rig.followWrites)
        assertFalse(model.isFollowingAll)
    }
}
