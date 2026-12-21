package app.pubky.ui

import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import app.pubky.navigation.TopLevelDestination
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme

/**
 * Android's bottom navigation for the iPhone app's bottom bar: Material 3's navigation bar in the Pubky colours. The
 * selected item takes the secondary fill behind its icon, as the active round button does on iOS. Each item is a tab
 * with its label as its name and its selected state announced, at least 48 dp in both directions; the bar pads itself
 * above the system navigation bar.
 *
 * Six items is one more than Material recommends; at large font sizes a long label is shortened on screen, and screen
 * readers still read it whole.
 */
@Composable
fun PubkyBottomBar(
    selected: TopLevelDestination?,
    onSelect: (TopLevelDestination) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavigationBar(
        modifier = modifier.testTag(TestTags.BOTTOM_BAR),
        containerColor = PubkyColors.Background,
        contentColor = PubkyColors.Foreground,
    ) {
        val colors = NavigationBarItemDefaults.colors(
            selectedIconColor = PubkyColors.Foreground,
            selectedTextColor = PubkyColors.Foreground,
            indicatorColor = PubkyColors.Secondary,
            unselectedIconColor = PubkyColors.MutedForeground,
            unselectedTextColor = PubkyColors.MutedForeground,
        )
        TopLevelDestination.entries.forEach { destination ->
            NavigationBarItem(
                selected = destination == selected,
                onClick = { onSelect(destination) },
                icon = { Icon(painter = painterResource(destination.iconRes), contentDescription = null) },
                label = {
                    Text(
                        text = stringResource(destination.labelRes),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors = colors,
                modifier = Modifier.testTag(destination.tabTag),
            )
        }
    }
}

@Preview
@Preview(fontScale = 2f)
@Composable
private fun PubkyBottomBarPreview() {
    PubkyTheme {
        PubkyBottomBar(selected = TopLevelDestination.Search, onSelect = {})
    }
}
