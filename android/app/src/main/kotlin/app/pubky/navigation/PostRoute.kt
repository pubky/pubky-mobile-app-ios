package app.pubky.navigation

import android.net.Uri
import android.os.Bundle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import app.pubky.posttext.PostLink

/** A post's detail on Home's back stack. The route carries the post's public address, never its content. */
internal object PostRoute {
    private const val AUTHOR = "author"
    private const val ID = "id"

    val pattern: String = "${TopLevelDestination.Home.graphRoute}/post/{$AUTHOR}/{$ID}"

    fun of(post: PostLink.Post): String =
        "${TopLevelDestination.Home.graphRoute}/post/${Uri.encode(post.author)}/${Uri.encode(post.id)}"

    fun post(arguments: Bundle?): PostLink.Post? {
        val author = arguments?.getString(AUTHOR) ?: return null
        val id = arguments.getString(ID) ?: return null
        return PostLink.Post(author, id)
    }
}

/**
 * Opens [post] on top of the screen shown, unless it is the screen shown, as iOS's `Router.push`: a second quick tap, or
 * a link to the post being read, opens nothing. The back stack changes at once, before the screen does, so the second
 * tap already finds the post on top.
 */
internal fun NavHostController.openPost(post: PostLink.Post) {
    if (topPost != post) navigate(PostRoute.of(post))
}

/** Goes back when the screen shown is [post]'s own, which has just been deleted (iOS's `Router`); a list or another thread it is in stays. */
internal fun NavHostController.closePost(post: PostLink.Post) {
    if (topPost == post) popBackStack()
}

/** The post whose screen is shown. */
private val NavHostController.topPost: PostLink.Post?
    get() = currentBackStackEntry?.takeIf { it.destination.route == PostRoute.pattern }?.let { PostRoute.post(it.arguments) }

/** Back from [entry], once: a second quick tap on a back button that is leaving the screen does not go back twice. */
internal fun NavHostController.back(entry: NavBackStackEntry) {
    if (currentBackStackEntry == entry) popBackStack()
}
