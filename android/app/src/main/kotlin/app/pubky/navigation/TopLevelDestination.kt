package app.pubky.navigation

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.ui.TestTags

/**
 * The bottom bar's destinations: the iPhone app's `BottomBar.Tab`, in its order and with its names
 * (`PubkyApp/Views/HomeTimelineView.swift`). Each is a nested navigation graph ([graphRoute]) whose first screen is
 * [startRoute], so the screens a destination opens later stay on its own back stack.
 *
 * Routes carry no account or content data. Navigation and Compose save their own UI state beside them (see [PubkyApp]).
 */
enum class TopLevelDestination(
    val graphRoute: String,
    @param:StringRes val labelRes: Int,
    @param:DrawableRes val iconRes: Int,
    val tabTag: String,
    val screenTag: String,
) {
    Home("home", R.string.destination_home, R.drawable.ic_house, TestTags.TAB_HOME, TestTags.SCREEN_HOME),
    Search("search", R.string.destination_search, R.drawable.ic_search, TestTags.TAB_SEARCH, TestTags.SCREEN_SEARCH),
    Hot("hot", R.string.destination_hot, R.drawable.ic_flame, TestTags.TAB_HOT, TestTags.SCREEN_HOT),
    Collections(
        "collections",
        R.string.destination_collections,
        R.drawable.ic_library,
        TestTags.TAB_COLLECTIONS,
        TestTags.SCREEN_COLLECTIONS,
    ),
    Settings(
        "settings",
        R.string.destination_settings,
        R.drawable.ic_settings,
        TestTags.TAB_SETTINGS,
        TestTags.SCREEN_SETTINGS,
    ),

    // The bar shows the viewer's picture, as iOS does; the user-round outline is for a build without an account.
    Profile(
        "profile",
        R.string.destination_profile,
        R.drawable.ic_user_round,
        TestTags.TAB_PROFILE,
        TestTags.SCREEN_PROFILE,
    ),
    ;

    /** The destination's first screen, inside its graph. */
    val startRoute: String get() = "$graphRoute/root"

    companion object {
        /** Where the app starts, and where system back from another destination's first screen returns to. */
        val Start = Home

        /**
         * The destination whose graph holds the current screen, given the routes from the screen up to the root
         * (Navigation's `NavDestination.hierarchy`), or null when no destination's graph does.
         */
        fun containing(hierarchyRoutes: Sequence<String?>): TopLevelDestination? {
            val routes = hierarchyRoutes.toSet()
            return entries.firstOrNull { it.graphRoute in routes }
        }
    }
}
