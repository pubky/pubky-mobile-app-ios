package app.pubky.navigation

import androidx.navigation.NavHostController

/** The viewer's Bookmarks, on the Collections destination's back stack: its card there is the only way to them. */
internal object BookmarksRoute {
    val PATTERN: String = "${TopLevelDestination.Collections.graphRoute}/bookmarks"
}

/** Opens Bookmarks, once however often the card is tapped. */
internal fun NavHostController.openBookmarks() = navigate(BookmarksRoute.PATTERN) { launchSingleTop = true }
