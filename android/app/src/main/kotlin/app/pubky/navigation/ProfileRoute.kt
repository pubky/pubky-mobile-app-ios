package app.pubky.navigation

import android.net.Uri
import android.os.Bundle
import androidx.navigation.NavHostController
import app.pubky.posttext.InAppLinkResolver
import app.pubky.posttext.PostLink

/** Someone's profile, on the same back stacks as [PostRoute]'s. The route carries their pubky, never what the profile holds. */
internal object ProfileRoute {
    private const val PUBKY = "pubky"

    fun patternIn(destination: TopLevelDestination): String = "${destination.graphRoute}/profile/{$PUBKY}"

    fun of(profile: PostLink.Profile, destination: TopLevelDestination = TopLevelDestination.Home): String =
        "${destination.graphRoute}/profile/${Uri.encode(profile.pubky)}"

    fun profile(arguments: Bundle?): PostLink.Profile? = arguments?.getString(PUBKY)?.let { PostLink.Profile(it) }
}

/**
 * Opens [profile] on top of the screen shown, unless it is the screen shown, as [openPost] does for a post. What is not a
 * pubky opens nothing, nor does [viewer], who is reading, while the Profile destination shows them: Nexus's data can hold anything, an empty id has no route, and `network` would read Home's cached feed.
 */
internal fun NavHostController.openProfile(profile: PostLink.Profile, viewer: String? = null) {
    if (!InAppLinkResolver.isPubky(profile.pubky)) return
    val top = currentBackStackEntry
    val route = top?.destination?.route
    val shown = when {
        route == TopLevelDestination.Profile.startRoute -> viewer?.let { PostLink.Profile(it) }
        OPENERS.any { route == ProfileRoute.patternIn(it) } -> ProfileRoute.profile(top?.arguments)
        else -> null
    }
    if (shown != profile) navigate(ProfileRoute.of(profile, opener))
}
