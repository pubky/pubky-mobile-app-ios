package app.pubky.navigation

import androidx.navigation.NavHostController

/** The viewer's Edit profile, on the same back stacks as [ProfileRoute]'s. */
internal object EditProfileRoute {
    fun of(destination: TopLevelDestination): String = "${destination.graphRoute}/editProfile"
}

/** Opens Edit profile on top of the profile shown, once however often it is tapped. */
internal fun NavHostController.openEditProfile() = navigate(EditProfileRoute.of(opener)) { launchSingleTop = true }

/** Leaves the saved form, if it is the screen shown, and shows the viewer's own profile from its first screen: iOS `editProfileSaved`. */
internal fun NavHostController.showOwnProfile() {
    val route = currentBackStackEntry?.destination?.route
    if (OPENERS.any { route == EditProfileRoute.of(it) }) popBackStack()
    if (currentBackStackEntry?.destination?.route == TopLevelDestination.Profile.startRoute) return
    if (opener != TopLevelDestination.Profile) select(TopLevelDestination.Profile, alreadySelected = false)
    popBackStack(TopLevelDestination.Profile.startRoute, inclusive = false)
}
