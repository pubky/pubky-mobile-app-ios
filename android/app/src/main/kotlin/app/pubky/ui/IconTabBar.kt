package app.pubky.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.pubky.ui.theme.PubkyColors

/** One tab of an [IconTabBar]; [spoken] is all TalkBack has to go by. */
internal class IconTab(@param:DrawableRes val icon: Int, val spoken: String, val tag: String)

/**
 * iOS `IconTabsBar`: an icon for each tab and a line under it, bright for the open one, which each says of itself. A tab is at
 * least 48 dp wide, so on a narrow phone a long row scrolls, where iOS's tabs shrink.
 */
@Composable
internal fun IconTabBar(tabs: List<IconTab>, selected: Int, select: (Int) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxOf(MIN_TAB, maxWidth / tabs.size)
        Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup()) {
            tabs.forEachIndexed { index, tab ->
                val isSelected = index == selected
                val view = remember { BringIntoViewRequester() }
                if (isSelected) LaunchedEffect(view) { view.bringIntoView() }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .width(width)
                        .bringIntoViewRequester(view)
                        .testTag(tab.tag)
                        .selectable(selected = isSelected, role = Role.Tab) { select(index) }
                        .semantics { contentDescription = tab.spoken },
                ) {
                    Icon(
                        painter = painterResource(tab.icon),
                        contentDescription = null,
                        tint = if (isSelected) PubkyColors.Foreground else PubkyColors.MutedForeground,
                        modifier = Modifier.padding(vertical = 14.dp).size(20.dp),
                    )
                    Box(Modifier.fillMaxWidth().height(1.dp).background(if (isSelected) PubkyColors.Foreground else PubkyColors.Border))
                }
            }
        }
    }
}

private val MIN_TAB = 48.dp
