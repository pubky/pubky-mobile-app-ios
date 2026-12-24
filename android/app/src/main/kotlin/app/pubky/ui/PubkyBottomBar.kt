package app.pubky.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.navigation.TopLevelDestination
import app.pubky.nexus.NexusUserDetails
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import app.pubky.ui.theme.Spacing
import kotlin.math.ceil

/**
 * Android's bottom navigation for the iPhone app's bottom bar: Material 3's navigation bar in the Pubky colours. The
 * selected item takes the secondary fill behind its icon, as the active round button does on iOS. Profile's icon is the
 * viewer's picture ([ProfileTabAvatar]), at the icons' size where iOS's is 48 pt. Each item is a tab
 * with its label as its name and its selected state announced, at least 48 dp in both directions; the bar pads itself
 * above the system navigation bar.
 *
 * Six items is one more than Material recommends, so the labels decide how the width is shared ([itemWidths]): a long one
 * takes some of what the short ones leave. They grow with the system font size only as far as all six still fit whole;
 * Material's own bar for views does not let them grow at all.
 */
@Composable
fun PubkyBottomBar(
    selected: TopLevelDestination?,
    onSelect: (TopLevelDestination) -> Unit,
    modifier: Modifier = Modifier,
    /** iOS's badge on the viewer's profile; 0 shows none. */
    newNotifications: Int = 0,
    /** Whose picture Profile shows; null, where there is no account, shows its icon. */
    viewer: NexusUserDetails? = null,
) {
    // Material's NavigationBar, without the 8 dp it puts between items: with six items that gap left each one under
    // 48 dp wide on a 320 dp screen. The same row for every width; the items keep Material's tab role, selected state
    // and indicator, and the bar its system navigation bar inset.
    Surface(
        modifier = modifier.testTag(TestTags.BOTTOM_BAR),
        color = PubkyColors.Background,
        contentColor = PubkyColors.Foreground,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets)) {
            val labels = fittingLabels(TopLevelDestination.entries.map { stringResource(it.labelRes) }, constraints.maxWidth)
            Row(
                // Said outright: `selectableGroup` counts an item's place among its layout siblings, and in a row of its own each is the first.
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = BAR_MIN_HEIGHT)
                    .semantics { collectionInfo = CollectionInfo(rowCount = 1, columnCount = TopLevelDestination.entries.size) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = PubkyColors.Foreground,
                    selectedTextColor = PubkyColors.Foreground,
                    indicatorColor = PubkyColors.Secondary,
                    unselectedIconColor = PubkyColors.MutedForeground,
                    unselectedTextColor = PubkyColors.MutedForeground,
                )
                TopLevelDestination.entries.forEachIndexed { index, destination ->
                    val badge = if (destination == TopLevelDestination.Profile) newNotifications else 0
                    // Material says only the label of an item, not what is on its icon.
                    val spoken = if (badge > 0) pluralStringResource(R.plurals.notifications_badge, badge, badge) else null
                    // The item takes an equal weight of whatever row it is in, so each has one of its own, of its width.
                    Row(Modifier.weight(labels.widths[index].toFloat())) {
                        NavigationBarItem(
                            selected = destination == selected,
                            onClick = { onSelect(destination) },
                            icon = { DestinationIcon(destination, badge, viewer, isSelected = destination == selected) },
                            label = {
                                Text(
                                    text = stringResource(destination.labelRes),
                                    style = labels.style,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            colors = colors,
                            modifier = Modifier.testTag(destination.tabTag).semantics {
                                collectionItemInfo = CollectionItemInfo(rowIndex = 0, rowSpan = 1, columnIndex = index, columnSpan = 1)
                                if (spoken != null) contentDescription = spoken
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DestinationIcon(destination: TopLevelDestination, badge: Int, viewer: NexusUserDetails?, isSelected: Boolean) = BadgedBox(
    modifier = Modifier.leavingRoomForThePill(),
    badge = {
        if (badge > 0) {
            Badge(containerColor = PubkyColors.Brand, contentColor = PubkyColors.Background) {
                // No larger than by default, as the picture under it does not grow either: at twice that it would cover the item. TalkBack says it in words.
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, minOf(density.fontScale, 1f))) {
                    Text(
                        text = if (badge > MOST_IN_BADGE) stringResource(R.string.notifications_badge_many) else badge.toString(),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    },
) {
    if (destination == TopLevelDestination.Profile && viewer != null) {
        ProfileTabAvatar(viewer, isSelected)
    } else {
        Icon(painter = painterResource(destination.iconRes), contentDescription = null)
    }
}

/**
 * Material makes the selected item's pill [PILL_PADDING] wider than its icon at each side, also in an item narrower than that, and the
 * first and the last item's then goes past the edge of the screen. There the icon takes less width than it is drawn with, still in the
 * middle, so the pill is as wide as the item. Where the pill fits, nothing changes.
 */
private fun Modifier.leavingRoomForThePill(): Modifier = layout { measurable, constraints ->
    val icon = measurable.measure(constraints)
    val room = if (constraints.hasBoundedWidth) constraints.maxWidth - (PILL_PADDING * 2).roundToPx() else icon.width
    val width = icon.width.coerceAtMost(room).coerceAtLeast(0)
    layout(width, icon.height) { icon.placeRelative((width - icon.width) / 2, 0) }
}

private const val MOST_IN_BADGE = 99

/** The labels' style and each item's width in pixels. */
private class FittingLabels(val style: TextStyle, val widths: List<Int>)

/**
 * The largest size, up to the system font size's, at which every one of [labels] fits whole in a bar [barWidth] pixels
 * wide. Never below the default font size's (or the system's, if smaller), where a label that is too long is shortened.
 */
@Composable
private fun fittingLabels(labels: List<String>, barWidth: Int): FittingLabels {
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val density = LocalDensity.current
    val style = MaterialTheme.typography.labelMedium
    return remember(labels, barWidth, density, style, measurer) {
        with(density) {
            val asked = style.fontSize.toPx()
            val least = minOf(asked, style.fontSize.value.dp.toPx())
            val target = ceil(TOUCH_TARGET.toPx()).toInt()
            val gap = LABEL_GAP.roundToPx()
            fun at(size: Float): Pair<TextStyle, List<Int>> {
                val sized = style.copy(fontSize = size.toSp(), lineHeight = (size * (style.lineHeight.value / style.fontSize.value)).toSp())
                return sized to labels.map { label ->
                    measurer.measure(label, sized, softWrap = false, maxLines = 1).size.width
                }
            }
            val step = 0.5.dp.toPx()
            val fitting = generateSequence(asked) { it - step }.takeWhile { it > least }.map(::at)
                .firstOrNull { (_, widths) -> widths.sumOf { maxOf(target, it + gap) } <= barWidth } ?: at(least)
            FittingLabels(fitting.first, itemWidths(fitting.second, barWidth, target, gap))
        }
    }
}

/**
 * [total] shared between items under [labels] of these widths: equally, except that an item whose label needs more than that,
 * with [gap] to the next, has what it needs. Where there is too little for all of them, the gaps go first and the labels'
 * own width next, so an item is narrower than [target] only where not even that fits for each. Whole pixels that add up to
 * [total], so the row has nothing to round; never 0, which is no weight, in a bar with no room for them.
 */
internal fun itemWidths(labels: List<Int>, total: Int, target: Int, gap: Int): List<Int> {
    if (total < labels.size) return labels.map { 1 }
    val spaced = labels.map { maxOf(target, it + gap).toFloat() }
    val whole = labels.map { maxOf(target, it).toFloat() }
    val room = total.toFloat()
    val shares = when {
        spaced.sum() < room -> withTheRestShared(spaced, room)
        whole.sum() <= room -> between(whole, spaced, room)
        target * labels.size <= total -> between(labels.map { target.toFloat() }, whole, room)
        else -> labels.map { room / labels.size }
    }
    val widths = shares.map { it.toInt() }.toMutableList()
    // Only an item above the target can have lost a part of a pixel, unless all are below it.
    val rounded = shares.indices.filter { shares[it] > target }.ifEmpty { shares.indices.toList() }
    repeat(total - widths.sum()) { widths[rounded[it % rounded.size]] += 1 }
    return widths
}

/** [total], which is more than [needs] take, shared equally except for the items that need more than that. */
private fun withTheRestShared(needs: List<Float>, total: Float): List<Float> {
    var share = total / needs.size
    while (true) {
        val (wide, others) = needs.partition { it > share }
        val rest = (total - wide.sum()) / others.size
        if (rest >= share) return needs.map { maxOf(it, share) }
        share = rest
    }
}

/** [least], and what it leaves of [total] in proportion to how much more each item [wants]. */
private fun between(least: List<Float>, wants: List<Float>, total: Float): List<Float> {
    val wanted = wants.sum() - least.sum()
    if (wanted <= 0f) return least
    val part = (total - least.sum()) / wanted
    return least.zip(wants) { one, more -> one + (more - one) * part }
}

/** Material 3's navigation bar height (`NavigationBarTokens.TallContainerHeight`; `ContainerHeight` is 64 dp). */
private val BAR_MIN_HEIGHT = 80.dp

private val TOUCH_TARGET = 48.dp

/** `NavigationBarVerticalItemTokens`: (`ActiveIndicatorWidth` - `IconSize`) / 2. */
private val PILL_PADDING = 16.dp

/** Between two labels beside each other. */
private val LABEL_GAP = Spacing.s2

@Preview
@Preview(fontScale = 2f)
@Composable
private fun PubkyBottomBarPreview() {
    PubkyTheme {
        PubkyBottomBar(selected = TopLevelDestination.Search, onSelect = {})
    }
}
