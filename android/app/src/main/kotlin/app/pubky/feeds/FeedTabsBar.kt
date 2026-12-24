package app.pubky.feeds

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.home.iconRes
import app.pubky.home.titleRes
import app.pubky.nexus.FeedReach
import app.pubky.ui.TestTags
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * Home's tabs (iOS `FeedTabsBar`): the drawer's own list, named after its [reach], then the viewer's [feeds]. It scrolls sideways when they
 * are wider than the screen, so that no name is cut, and brings the chosen one into view. [selectedId] is the chosen feed's; one that is
 * not listed leaves the drawer's tab chosen. [select] is given the feed pressed, or null for the drawer's.
 *
 * With [edit], which only who can write has, "Create Feed" is after the tabs and a pencil beside the chosen feed's; [edit] is given that
 * feed, or null for a new one. The pencil is a sibling of its tab and not in a row with it: Compose counts a tab's place among its siblings.
 */
@Composable
internal fun FeedTabsBar(reach: FeedReach, feeds: List<CustomFeed>, selectedId: String?, edit: ((CustomFeed?) -> Unit)? = null, select: (CustomFeed?) -> Unit) {
    val selected = selectedFeed(feeds, selectedId)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Spacing.s4)) {
        val share = if (edit == null) maxWidth else maxWidth / 2
        Row(
            Modifier
                .testTag(TestTags.HOME_FEEDS)
                .horizontalScroll(rememberScrollState())
                .widthIn(min = maxWidth)
                // All as high as the highest, for the line under the pencil.
                .height(IntrinsicSize.Min)
                .underline(PubkyColors.Border)
                .selectableGroup(),
        ) {
            FeedTab(
                title = stringResource(reach.titleRes),
                icon = reach.iconRes,
                isSelected = selected == null,
                tag = TestTags.HOME_DRAWER_TAB,
                // Alone it has the whole width, or half of it beside "Create Feed".
                minWidth = if (feeds.isEmpty()) share else MIN_TAB,
            ) { select(null) }
            for (feed in feeds) {
                key(feed.id) {
                    FeedTab(feed.name, feed.iconRes, isSelected = feed == selected, TestTags.homeFeedTab(feed.id), MIN_TAB) { select(feed) }
                    if (edit != null && feed == selected) Pencil(feed.name) { edit(feed) }
                }
            }
            if (edit != null) CreateTab(isNamed = feeds.isEmpty(), minWidth = if (feeds.isEmpty()) share else MIN_TAB) { edit(null) }
        }
    }
}

/** Whose tab is chosen; null for the drawer's. It goes by the id alone: two feeds can list the same, and one what the drawer does. */
internal fun selectedFeed(feeds: List<CustomFeed>, selectedId: String?): CustomFeed? = feeds.firstOrNull { it.id == selectedId }

@Composable
private fun FeedTab(title: String, @DrawableRes icon: Int, isSelected: Boolean, tag: String, minWidth: Dp, select: () -> Unit) {
    val colour = if (isSelected) PubkyColors.Foreground else PubkyColors.MutedForeground
    val view = remember { BringIntoViewRequester() }
    if (isSelected) LaunchedEffect(view) { view.bringIntoView() }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2, Alignment.CenterHorizontally),
        modifier = Modifier
            .bringIntoViewRequester(view)
            .testTag(tag)
            .selectable(selected = isSelected, role = Role.Tab, onClick = select)
            .widthIn(min = minWidth)
            .heightIn(min = MIN_TAB)
            .then(if (isSelected) Modifier.underline(PubkyColors.Foreground) else Modifier)
            .padding(horizontal = 10.dp, vertical = 14.dp),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = colour, modifier = Modifier.size(20.dp))
        Text(title, style = CaptionStyle, color = colour, maxLines = 1, softWrap = false)
    }
}

/** Under the same line as the tab before it, and brought into view after it. */
@Composable
private fun Pencil(name: String, edit: () -> Unit) {
    val label = stringResource(R.string.feed_a11y_edit, name)
    val view = remember { BringIntoViewRequester() }
    LaunchedEffect(view) { view.bringIntoView() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .bringIntoViewRequester(view)
            .testTag(TestTags.HOME_FEED_EDIT)
            .clickable(role = Role.Button, onClick = edit)
            .semantics { contentDescription = label }
            .width(MIN_TAB)
            .heightIn(min = MIN_TAB)
            .fillMaxHeight()
            .underline(PubkyColors.Foreground),
    ) { Icon(painterResource(R.drawable.ic_pencil), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(12.dp)) }
}

/** It has its words only while there is no feed, as on iOS. */
@Composable
private fun CreateTab(isNamed: Boolean, minWidth: Dp, create: () -> Unit) {
    val label = stringResource(R.string.feed_a11y_create)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2, Alignment.CenterHorizontally),
        modifier = Modifier
            .testTag(TestTags.HOME_FEED_CREATE)
            .clickable(role = Role.Button, onClick = create)
            .semantics { contentDescription = label }
            .widthIn(min = minWidth)
            .heightIn(min = MIN_TAB)
            .fillMaxHeight()
            .padding(horizontal = 10.dp, vertical = 14.dp),
    ) {
        Icon(painterResource(R.drawable.ic_circle_plus), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(20.dp))
        if (isNamed) {
            Text(
                stringResource(R.string.feed_create),
                style = CaptionStyle, color = PubkyColors.MutedForeground, maxLines = 1, softWrap = false,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

/** A line of 1 dp along the bottom edge. */
private fun Modifier.underline(colour: Color): Modifier = drawBehind {
    val height = 1.dp.toPx()
    drawRect(colour, topLeft = Offset(0f, size.height - height), size = Size(size.width, height))
}

private val MIN_TAB = 48.dp
