package app.pubky.navigation

import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.then
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.AppContainer
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The bottom bar on a 320 dp wide screen (a small phone, or display size turned up) at twice the default font size:
 * every item is still a 48 dp target that switches destination.
 */
@RunWith(AndroidJUnit4::class)
class BottomBarLargeFontTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun everyItemStaysATouchTargetAt320DpAndTwiceTheFontSize() {
        compose.setContent {
            val narrowAndLarge = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then
                DeviceConfigurationOverride.FontScale(2f)
            DeviceConfigurationOverride(narrowAndLarge) {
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
