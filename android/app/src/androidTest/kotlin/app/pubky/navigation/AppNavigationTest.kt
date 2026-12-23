package app.pubky.navigation

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.MainActivity
import app.pubky.ui.TestTags
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The app's shell: launch on Home, switch destinations, recreate the activity, go back. Runs on an emulator. */
@RunWith(AndroidJUnit4::class)
class AppNavigationTest {
    @get:Rule(order = 0)
    val compose = createEmptyComposeRule()

    /** Asks the debug build for its synthetic feed, whatever account the device remembers (`AccountLaunches`). The other builds read no extra. */
    @get:Rule(order = 1)
    val activity = ActivityScenarioRule<MainActivity>(
        Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java).putExtra("pubky.account", "feed"),
    )

    @Test
    fun switchingDestinationsSurvivesRecreationAndBackReturnsHome() {
        // Home is the feed in debug builds and the app's name in the others; either way it is Home's first screen.
        compose.onNodeWithTag(TestTags.SCREEN_HOME).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_HOME).assertIsSelected()

        compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
        compose.onNodeWithTag(TestTags.SCREEN_SEARCH).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_SEARCH).assertIsSelected()
        compose.onNodeWithTag(TestTags.TAB_HOME).assertIsNotSelected()

        // Rotation and a restore after process death both rebuild the activity from its saved state.
        activity.scenario.recreate()
        compose.onNodeWithTag(TestTags.SCREEN_SEARCH).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_SEARCH).assertIsSelected()

        // System back, as the platform delivers it to the activity (button, gesture and predictive back alike).
        activity.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag(TestTags.SCREEN_HOME).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_HOME).assertIsSelected()
        compose.onNodeWithTag(TestTags.TAB_SEARCH).assertIsNotSelected()
    }
}
