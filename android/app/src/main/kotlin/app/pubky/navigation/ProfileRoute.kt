package app.pubky.navigation

import android.net.Uri
import android.os.Bundle
import androidx.navigation.NavHostController
import app.pubky.posttext.InAppLinkResolver
import app.pubky.posttext.PostLink

/** Someone's profile on Home's back stack. The route carries their pubky, never what the profile holds. */
internal object ProfileRoute {
    private const val PUBKY = "pubky"

    val pattern: String = "${TopLevelDestination.Home.graphRoute}/profile/{$PUBKY}"

    fun of(profile: PostLink.Profile): String = "${TopLevelDestination.Home.graphRoute}/profile/${Uri.encode(profile.pubky)}"

    fun profile(arguments: Bundle?): PostLink.Profile? = arguments?.getString(PUBKY)?.let { PostLink.Profile(it) }
}

/**
 * Opens [profile] on top of the screen shown, unless it is the screen shown, as [openPost] does for a post. What is not a
 * pubky opens nothing: Nexus's data can hold anything, an empty id has no route, and `network` would read Home's cached feed.
 */
internal fun NavHostController.openProfile(profile: PostLink.Profile) {
    if (!InAppLinkResolver.isPubky(profile.pubky)) return
    val top = currentBackStackEntry
    if (top?.destination?.route == ProfileRoute.pattern && ProfileRoute.profile(top.arguments) == profile) return
    navigate(ProfileRoute.of(profile))
}
