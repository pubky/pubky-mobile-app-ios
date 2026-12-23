package app.pubky.navigation

import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavHostController

/** Search opened with a tag, on the same back stacks as [PostRoute]'s. The route carries the tag as it was tapped, and nothing typed later. */
internal object TagRoute {
    private const val LABEL = "label"

    fun patternIn(destination: TopLevelDestination): String = "${destination.graphRoute}/tag/{$LABEL}"

    fun of(label: String, destination: TopLevelDestination): String = "${destination.graphRoute}/tag/${Uri.encode(label)}"

    fun label(arguments: Bundle?): String? = arguments?.getString(LABEL)
}

/** Opens Search with the tag [label] on top of the screen shown; a quick second tap on the tag, while that opens, does nothing. */
internal fun NavHostController.openTag(label: String) {
    if (label.isEmpty()) return
    val top = currentBackStackEntry
    val isOpening = OPENERS.any { top?.destination?.route == TagRoute.patternIn(it) } && TagRoute.label(top?.arguments) == label &&
        top?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) != true
    if (!isOpening) navigate(TagRoute.of(label, opener))
}
