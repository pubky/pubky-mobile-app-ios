package app.pubky.navigation

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.MainActivity
import app.pubky.R
import app.pubky.ui.TestTags
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The app's shell: launch on Home, switch destinations, recreate the activity, go back. Runs on an emulator. */
@RunWith(AndroidJUnit4::class)
class AppNavigationTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun switchingDestinationsSurvivesRecreationAndBackReturnsHome() {
        val appName = compose.activity.getString(R.string.app_name)
        compose.onNodeWithTag(TestTags.HOME_APP_NAME).assertIsDisplayed().assertTextEquals(appName)
        compose.onNodeWithTag(TestTags.TAB_HOME).assertIsSelected()

        compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
        compose.onNodeWithTag(TestTags.SCREEN_SEARCH).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_SEARCH).assertIsSelected()
        compose.onNodeWithTag(TestTags.TAB_HOME).assertIsNotSelected()

        // Rotation and a restore after process death both rebuild the activity from its saved state.
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag(TestTags.SCREEN_SEARCH).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_SEARCH).assertIsSelected()

        // System back, as the platform delivers it to the activity (button, gesture and predictive back alike).
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag(TestTags.HOME_APP_NAME).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_HOME).assertIsSelected()
        compose.onNodeWithTag(TestTags.TAB_SEARCH).assertIsNotSelected()
    }
}
