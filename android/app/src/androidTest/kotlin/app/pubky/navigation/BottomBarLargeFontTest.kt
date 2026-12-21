package app.pubky.navigation

import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.AppContainer
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The bottom bar at twice the default font size: every item still a 48 dp target that switches destination. */
@RunWith(AndroidJUnit4::class)
class BottomBarLargeFontTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun everyItemStaysATouchTargetAtTwiceTheFontSize() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { PubkyApp(container = AppContainer()) }
            }
        }
        TopLevelDestination.entries.forEach { destination ->
            compose.onNodeWithTag(destination.tabTag)
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        }
        compose.onNodeWithTag(TestTags.TAB_COLLECTIONS).performClick()
        compose.onNodeWithTag(TestTags.SCREEN_COLLECTIONS).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.TAB_COLLECTIONS).assertIsSelected()
    }
}
