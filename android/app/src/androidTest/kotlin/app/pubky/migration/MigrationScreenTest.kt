package app.pubky.migration

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.R
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationStep
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The migration screen alone, over each stage it can be given. */
@RunWith(AndroidJUnit4::class)
class MigrationScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var stage by mutableStateOf<MigrationStage>(MigrationStage.Checking)
    private val done = mutableListOf<String>()

    private fun show(override: DeviceConfigurationOverride? = null) = compose.setContent {
        val screen = @Composable {
            PubkyTheme {
                MigrationScreen(
                    stage = stage,
                    start = { done += "start" },
                    retry = { done += "retry" },
                    acknowledge = { done += "acknowledge" },
                    signOut = { done += "sign out" },
                )
            }
        }
        if (override == null) screen() else DeviceConfigurationOverride(override, screen)
    }

    private fun go(to: MigrationStage) {
        compose.runOnIdle { stage = to }
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg arguments: Any): String = compose.activity.getString(id, *arguments)

    private fun assertSays(title: Int, body: String) {
        compose.onNodeWithTag(TestTags.MIGRATION_TITLE).assertTextEquals(text(title))
        compose.onNodeWithTag(TestTags.MIGRATION_BODY).assertTextEquals(body)
    }

    private fun assertAbsent(vararg tags: String) = tags.forEach { compose.onNodeWithTag(it).assertDoesNotExist() }

    private fun press(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun running(step: MigrationStep, count: Long = 0, total: Long = 0, resumed: Boolean = false) =
        MigrationStage.Running(MigrationProgress(step, count, total), resumed)

    @Test
    fun checkingAndRunningOfferNothingToPress() {
        show()
        assertSays(R.string.migration_checking_title, text(R.string.migration_checking_body))
        // The stages after the first are said by their title, a live region, and not by the pane too.
        val pane = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, text(R.string.migration_checking_title))
        compose.onNodeWithTag(TestTags.SCREEN_MIGRATION).assert(pane)
        val buttons = arrayOf(
            TestTags.MIGRATION_START, TestTags.MIGRATION_RETRY, TestTags.MIGRATION_CONTINUE, TestTags.MIGRATION_SIGN_OUT,
        )
        assertAbsent(*buttons)
        go(running(MigrationStep.POSTS, 1, 3))
        assertSays(R.string.migration_running_title, text(R.string.migration_running_body))
        assertAbsent(*buttons)
        compose.onNodeWithTag(TestTags.SCREEN_MIGRATION).assert(pane)
    }

    @Test
    fun confirmStartsTheUpdateOrSignsOut() {
        show()
        go(MigrationStage.Confirm)
        assertSays(R.string.migration_confirm_title, text(R.string.migration_confirm_body))
        press(TestTags.MIGRATION_START)
        press(TestTags.MIGRATION_SIGN_OUT)
        assertEquals(listOf("start", "sign out"), done)
    }

    @Test
    fun runningShowsTheStepTheCountAndWhetherItGoesOnFromBefore() {
        show()
        go(running(MigrationStep.LISTING))
        compose.onNodeWithTag(TestTags.MIGRATION_STEP).assertTextEquals(text(R.string.migration_step_listing))
        assertAbsent(TestTags.MIGRATION_COUNT, TestTags.MIGRATION_RESUMED)
        go(running(MigrationStep.MUTED_USERS, 2, 3, resumed = true))
        compose.onNodeWithTag(TestTags.MIGRATION_STEP).assertTextEquals(text(R.string.migration_step_muted_users))
        compose.onNodeWithTag(TestTags.MIGRATION_COUNT).assertTextEquals(text(R.string.migration_count, 2L, 3L))
        compose.onNodeWithTag(TestTags.MIGRATION_RESUMED).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun everyBlockedReasonSaysWhatToDoAndCanBeRetriedOrLeft() {
        show()
        val cases = mapOf(
            MigrationBlock.Incomplete to
                (R.string.migration_incomplete_title to text(R.string.migration_incomplete_body)),
            MigrationBlock.Quota(1_410_000) to
                (R.string.migration_quota_title to text(R.string.migration_quota_body, "1.5")),
            MigrationBlock.HomeserverUnsupported to
                (R.string.migration_unsupported_title to text(R.string.migration_unsupported_body)),
            MigrationBlock.Unexpected to
                (R.string.migration_unexpected_title to text(R.string.migration_unexpected_body)),
        )
        for ((reason, says) in cases) {
            done.clear()
            go(MigrationStage.Blocked(reason))
            assertSays(says.first, says.second)
            press(TestTags.MIGRATION_RETRY)
            press(TestTags.MIGRATION_SIGN_OUT)
            assertEquals(listOf("retry", "sign out"), done)
        }
    }

    @Test
    fun theSummarySaysWhatWasLeftOutAndOnlyGoesOn() {
        show()
        fun count(plural: Int, count: Int) = compose.activity.resources.getQuantityString(plural, count, count)
        val skipped = count(R.plurals.migration_summary_skipped, 2)
        val cases = mapOf(
            MigrationSummary(2, 0, 0) to skipped,
            MigrationSummary(0, 1, 0) to text(R.string.migration_summary_picture),
            MigrationSummary(0, 0, 1) to count(R.plurals.migration_summary_links, 1),
            MigrationSummary(2, 1, 3) to "$skipped ${count(R.plurals.migration_summary_picture_and_links, 3)}",
        )
        for ((summary, says) in cases) {
            go(MigrationStage.Summary(summary))
            assertSays(R.string.migration_summary_title, says)
        }
        assertAbsent(TestTags.MIGRATION_SIGN_OUT)
        press(TestTags.MIGRATION_CONTINUE)
        assertEquals(listOf("acknowledge"), done)
    }

    @Test
    fun stagesAndStepsAreAnnouncedAndCountsAreNot() {
        show()
        go(running(MigrationStep.POSTS, 1, 3))
        val announced = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        for (tag in listOf(TestTags.MIGRATION_TITLE, TestTags.MIGRATION_BODY, TestTags.MIGRATION_STEP)) {
            compose.onNodeWithTag(tag).assert(announced)
        }
        compose.onNodeWithTag(TestTags.MIGRATION_COUNT)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
    }

    @Test
    fun systemBackNeitherLeavesTheScreenNorAnswersIt() {
        show()
        val stages = listOf(
            MigrationStage.Confirm, running(MigrationStep.POSTS, 1, 3), MigrationStage.Blocked(MigrationBlock.Incomplete),
        )
        for (at in stages) {
            go(at)
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()
            compose.onNodeWithTag(TestTags.SCREEN_MIGRATION).assertIsDisplayed()
            assertFalse(compose.activity.isFinishing)
        }
        assertEquals(emptyList<String>(), done)
    }

    @Test
    fun theLogoKeepsItsDistanceFromAStageThatScrolls() {
        show(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(2f))
        for (at in listOf(MigrationStage.Confirm, MigrationStage.Blocked(MigrationBlock.Incomplete))) {
            go(at)
            val logo = compose.onNodeWithTag(TestTags.MIGRATION_LOGO).getUnclippedBoundsInRoot().bottom
            val title = compose.onNodeWithTag(TestTags.MIGRATION_TITLE).getUnclippedBoundsInRoot().top
            assertTrue("$at: ${title - logo} between them", (title - logo).value >= 23.5f)
        }
    }

    @Test
    fun everythingCanBeReachedOnASmallScreenAtTwiceTheFontSize() {
        show(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(2f))
        go(MigrationStage.Confirm)
        for (tag in listOf(TestTags.MIGRATION_TITLE, TestTags.MIGRATION_BODY, TestTags.MIGRATION_START, TestTags.MIGRATION_SIGN_OUT)) {
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        }
        go(MigrationStage.Blocked(MigrationBlock.Quota(null)))
        press(TestTags.MIGRATION_RETRY)
        press(TestTags.MIGRATION_SIGN_OUT)
        go(running(MigrationStep.CHECKING, 100_000, 200_000, resumed = true))
        for (tag in listOf(TestTags.MIGRATION_STEP, TestTags.MIGRATION_COUNT, TestTags.MIGRATION_RESUMED)) {
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        }
        // The longest summary: every part of it.
        go(MigrationStage.Summary(MigrationSummary(skippedCount = 1_200, droppedProfileImage = 1, droppedProfileLinks = 12)))
        press(TestTags.MIGRATION_CONTINUE)
        assertEquals(listOf("retry", "sign out", "acknowledge"), done)
    }
}
