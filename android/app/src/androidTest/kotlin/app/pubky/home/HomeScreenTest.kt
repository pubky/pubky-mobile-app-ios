package app.pubky.home

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.MainActivity
import app.pubky.R
import app.pubky.ui.TestTags
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Launches the app and finds the app's name on the home screen. Runs on an emulator. */
@RunWith(AndroidJUnit4::class)
class HomeScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun launchShowsTheAppName() {
        val appName = compose.activity.getString(R.string.app_name)
        compose.onNodeWithTag(TestTags.HOME_APP_NAME).assertIsDisplayed().assertTextEquals(appName)
    }
}
