package app.pubky.navigation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.AppContainer
import app.pubky.ui.PubkyBottomBar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The bottom bar on a 320 dp wide screen (a small phone, or display size turned up) and at twice the default font size:
 * every item is still a 48 dp target that switches destination, under its whole label.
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

    @Test
    fun everyLabelIsWholeAndNoSmallerThanByDefault() {
        var width by mutableStateOf(320.dp)
        var fontScale by mutableStateOf(1f)
        compose.setContent {
            val sized = DeviceConfigurationOverride.ForcedSize(DpSize(width, 640.dp)) then DeviceConfigurationOverride.FontScale(fontScale)
            DeviceConfigurationOverride(sized) {
                PubkyTheme { PubkyBottomBar(selected = TopLevelDestination.Home, onSelect = {}) }
            }
        }
        val cut = mutableListOf<String>()
        // 304 dp: what insets of 8 dp at each side leave of 320.
        for ((atWidth, atScale) in listOf(304.dp to 1f, 304.dp to 2f, 320.dp to 1f, 320.dp to 2f, 360.dp to 1.3f, 411.dp to 2f)) {
            compose.runOnIdle {
                width = atWidth
                fontScale = atScale
            }
            TopLevelDestination.entries.forEach { destination ->
                val at = "${destination.name} at $atWidth and $atScale times the font size"
                val item = compose.onNodeWithTag(destination.tabTag).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                val config = item.fetchSemanticsNode().config
                val layouts = mutableListOf<TextLayoutResult>()
                compose.runOnUiThread { config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
                val label = layouts.single()
                assertEquals(at, 1, label.lineCount)
                if (label.isLineEllipsized(0)) cut += at
                // What a screen reader says is what is drawn.
                assertEquals(at, config[SemanticsProperties.Text].single().text, label.layoutInput.text.text)
                val size = with(label.layoutInput.density) { label.layoutInput.style.fontSize.toPx() / 1.dp.toPx() }
                assertTrue("$at is $size dp high", size >= 11.99f)
            }
        }
        assertEquals("cut", emptyList<String>(), cut)
    }
}
