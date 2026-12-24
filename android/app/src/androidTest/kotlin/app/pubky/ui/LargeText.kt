package app.pubky.ui

import android.content.res.Configuration
import android.view.ContextThemeWrapper
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.pubky.home.assertShownWhole
import org.junit.Assert.assertTrue

// The narrowest phone at the largest text of Android's settings.

/** For what is drawn in the window of the test. A dialog or a sheet ignores it: [NarrowPhoneWithLargeText]. */
internal val NARROW_WITH_LARGE_TEXT: DeviceConfigurationOverride
    get() = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)

/** [content] as on such a phone, the windows it opens too: they take the size and the text from the context of the view that opens them. */
@Composable
internal fun NarrowPhoneWithLargeText(content: @Composable () -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val screen = constraints
    AndroidView(
        factory = { context ->
            val density = screen.maxWidth / 320f
            val phone = Configuration().apply {
                fontScale = 2f
                densityDpi = (density * 160).toInt()
                screenWidthDp = 320
                smallestScreenWidthDp = 320
                screenHeightDp = (screen.maxHeight / density).toInt()
            }
            ComposeView(ContextThemeWrapper(context, 0).apply { applyOverrideConfiguration(phone) }).apply { setContent(content) }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

/** Every text of what is tagged [tag] is drawn whole, but what is typed in a field, which scrolls, and [except]. How many there are. */
internal fun ComposeTestRule.assertTextsAreWhole(tag: String, vararg except: String): Int {
    val texts = onAllNodes(hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNodes()
        .filter { node -> SemanticsProperties.EditableText !in node.config && node.config.getOrNull(SemanticsProperties.Text).orEmpty().none { it.text in except } }
        .mapNotNull { it.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action }
    for (layoutOf in texts) {
        val layouts = mutableListOf<TextLayoutResult>()
        runOnUiThread { layoutOf(layouts) }
        assertShownWhole(layouts.single())
    }
    return texts.size
}

/** 48 dp either way, in the measure of the window it is in. */
internal fun SemanticsNodeInteraction.assertTouchable(): SemanticsNodeInteraction = apply {
    val node = fetchSemanticsNode()
    val least = with(node.layoutInfo.density) { 48.dp.toPx() } - 1
    val area = node.touchBoundsInRoot
    assertTrue("$area, at least $least", area.width >= least && area.height >= least)
}
