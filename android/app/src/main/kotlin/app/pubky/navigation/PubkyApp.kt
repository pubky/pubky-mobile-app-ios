package app.pubky.navigation

import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.navigation
import androidx.navigation.compose.rememberNavController
import app.pubky.AppContainer
import app.pubky.home.HomeScreen
import app.pubky.home.HomeTimelineRoute
import app.pubky.ui.PlaceholderScreen
import app.pubky.ui.PubkyBottomBar
import app.pubky.ui.theme.PubkyColors

/**
 * The app's shell: one [NavHost] with a graph per [TopLevelDestination], and the bottom bar under it.
 *
 * - Selecting a destination keeps the start destination (Home) under it and saves the back stack it leaves, so each
 *   destination comes back as it was left; selecting the one already shown returns to its first screen, as a bottom
 *   bar tap does on iOS.
 * - System back pops the current destination's stack, then returns to Home, then leaves the app.
 * - The navigation controller saves its state in the activity's saved state: rotation and process death restore the
 *   selected destination and every saved back stack. Routes carry no account or content data; Navigation and Compose
 *   also save their own UI state there, such as a screen's scroll position.
 * - Edge to edge: the scaffold pads the content for the status bar and cutouts, and the bottom bar pads itself for
 *   the system navigation bar.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PubkyApp(container: AppContainer, navController: NavHostController = rememberNavController()) {
    val backStackEntry by navController.currentBackStackEntryAsState()
    val selected = TopLevelDestination.containing(
        backStackEntry?.destination?.hierarchy?.map { it.route } ?: emptySequence(),
    )
    Scaffold(
        // Tags double as resource IDs, so UI Automator finds what Compose tests find.
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        containerColor = PubkyColors.Background,
        bottomBar = {
            PubkyBottomBar(
                selected = selected,
                onSelect = { navController.select(it, alreadySelected = it == selected) },
            )
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = TopLevelDestination.Start.graphRoute,
            modifier = Modifier.padding(padding).consumeWindowInsets(padding),
        ) {
            TopLevelDestination.entries.forEach { destination ->
                navigation(startDestination = destination.startRoute, route = destination.graphRoute) {
                    composable(destination.startRoute) {
                        when (destination) {
                            TopLevelDestination.Home -> {
                                // A feed only where the build has one (debug's synthetic Nexus); else the app's name.
                                val reader = container.homeReader
                                if (reader != null) HomeTimelineRoute(reader) else HomeScreen(state = container.homeUiState())
                            }
                            else -> PlaceholderScreen(titleRes = destination.labelRes, testTag = destination.screenTag)
                        }
                    }
                }
            }
        }
    }
}

private fun NavHostController.select(destination: TopLevelDestination, alreadySelected: Boolean) {
    if (alreadySelected) {
        popBackStack(destination.startRoute, inclusive = false)
        return
    }
    navigate(destination.graphRoute) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
