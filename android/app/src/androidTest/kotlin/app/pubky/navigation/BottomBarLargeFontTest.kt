package app.pubky.navigation

import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalView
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
import androidx.compose.ui.test.captureToImage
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
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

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

    /** What is drawn, as Material gives the pill no semantics: it ends where its item does, or is 56 dp wide where that fits. */
    @Test
    fun theSelectedPillIsWholeInTheFirstAndTheLastItem() {
        var width by mutableStateOf(320.dp)
        var fontScale by mutableStateOf(1f)
        var selected by mutableStateOf(TopLevelDestination.Home)
        compose.setContent {
            val sized = DeviceConfigurationOverride.ForcedSize(DpSize(width, 640.dp)) then DeviceConfigurationOverride.FontScale(fontScale)
            DeviceConfigurationOverride(sized) { PubkyTheme { PubkyBottomBar(selected = selected, onSelect = {}) } }
        }
        for ((atWidth, atScale) in listOf(320.dp to 1f, 320.dp to 2f, 411.dp to 1f)) {
            for (destination in listOf(TopLevelDestination.entries.first(), TopLevelDestination.entries.last())) {
                compose.runOnIdle {
                    width = atWidth
                    fontScale = atScale
                    selected = destination
                }
                compose.waitForIdle()
                val bar = compose.onNodeWithTag(TestTags.BOTTOM_BAR)
                val item = compose.onNodeWithTag(destination.tabTag).assertIsSelected().fetchSemanticsNode()
                val dp = item.layoutInfo.density.density
                val bounds = item.boundsInRoot.translate(-bar.fetchSemanticsNode().boundsInRoot.topLeft)
                val pixels = bar.captureToImage().toPixelMap()
                fun isPill(x: Int, y: Int) = pixels[x, y].isClose(PubkyColors.Secondary)
                // Its middle row, found beside the 24 dp icon; then its ends, short of the icons of the items next to it.
                val beside = (bounds.center.x + 14 * dp).toInt()
                val top = (0 until pixels.height).first { isPill(beside, it) }
                val height = (top until pixels.height).takeWhile { isPill(beside, it) }.size
                val near = (bounds.left - 6 * dp).toInt().coerceAtLeast(0)..(bounds.right + 6 * dp).toInt().coerceAtMost(pixels.width - 1)
                val pill = near.filter { isPill(it, top + height / 2) }
                val at = "${destination.name} at $atWidth and $atScale times the font size: ${pill.first()}..${pill.last()} in $bounds"
                assertTrue(at, pill.first() >= bounds.left - 1 && pill.last() <= bounds.right)
                assertEquals(at, minOf(56 * dp, bounds.width), pill.last() - pill.first() + 1f, 2f)
            }
        }
    }

    /** What an accessibility service is given, from which TalkBack says "1 of 6". */
    @Test
    fun everyItemSaysItsOwnPlaceAmongTheSix() {
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            PubkyTheme { PubkyBottomBar(selected = TopLevelDestination.Home, onSelect = {}) }
        }
        val items = TopLevelDestination.entries.map { compose.onNodeWithTag(it.tabTag).fetchSemanticsNode() }
        fun described(id: Int) = checkNotNull(compose.runOnUiThread { view.accessibilityNodeProvider.createAccessibilityNodeInfo(id) })
        val places = items.map { described(it.id).collectionItemInfo }
        assertEquals(items.indices.toList(), places.map { it.columnIndex })
        assertEquals(setOf(0), places.map { it.rowIndex }.toSet())
        val bar = described(checkNotNull(items.first().parent).id).collectionInfo
        assertEquals(1 to items.size, bar.rowCount to bar.columnCount)
    }

    private fun Color.isClose(other: Color) =
        abs(red - other.red) < 0.02f && abs(green - other.green) < 0.02f && abs(blue - other.blue) < 0.02f
}
