package app.pubky.ui

/**
 * Stable test tags for every element a UI test touches. Tests query these strings, never visible copy. Tags are
 * exposed as resource IDs (see [app.pubky.navigation.PubkyApp]) so UI Automator can find them too.
 */
object TestTags {
    const val HOME_APP_NAME = "home.appName"

    const val BOTTOM_BAR = "bottomBar"

    // Bottom bar items, one per app.pubky.navigation.TopLevelDestination.
    const val TAB_HOME = "bottomBar.home"
    const val TAB_SEARCH = "bottomBar.search"
    const val TAB_HOT = "bottomBar.hot"
    const val TAB_COLLECTIONS = "bottomBar.collections"
    const val TAB_SETTINGS = "bottomBar.settings"
    const val TAB_PROFILE = "bottomBar.profile"

    // The first screen of each destination.
    const val SCREEN_HOME = "screen.home"
    const val SCREEN_SEARCH = "screen.search"
    const val SCREEN_HOT = "screen.hot"
    const val SCREEN_COLLECTIONS = "screen.collections"
    const val SCREEN_SETTINGS = "screen.settings"
    const val SCREEN_PROFILE = "screen.profile"
}
