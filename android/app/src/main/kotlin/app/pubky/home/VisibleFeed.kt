package app.pubky.home

import app.pubky.nexus.NexusException
import app.pubky.nexus.TimelinePost

/**
 * What a list shows of [state] once the posts of [muted] authors are left out (iOS `PostListView`). The holder keeps every post, so
 * its cursor and its end stay Nexus's. A repost by someone else of a muted author's post stays, as on iOS.
 */
internal class VisibleFeed(private val state: HomeTimelineState, private val muted: Set<String>) {
    val posts: List<TimelinePost> = if (muted.isEmpty()) state.posts else state.posts.filterNot(::isHidden)

    /**
     * Whether the last loaded post is hidden with more to come. The last row on screen is then not the end of what is
     * loaded, and with no row at all nothing would ask for the next page: the list asks for it by itself.
     */
    val endsHidden: Boolean =
        state.phase == LoadPhase.Loaded && !state.reachedEnd && state.posts.lastOrNull()?.let(::isHidden) == true

    /** What a loaded list shows. */
    val body: Body = when {
        posts.isNotEmpty() -> Body.Posts
        state.posts.isEmpty() -> Body.Empty
        state.reachedEnd -> Body.AllMuted
        state.pagingError != null -> Body.PagingFailed(state.pagingError)
        else -> Body.Paging
    }

    private fun isHidden(post: TimelinePost): Boolean = post.details.author in muted

    sealed interface Body {
        data object Posts : Body

        data object Empty : Body

        /** The list has ended and everything in it is by someone muted. */
        data object AllMuted : Body

        /** Everything so far is by someone muted, and the page after it failed. */
        class PagingFailed(val error: NexusException) : Body

        /** Everything so far is by someone muted; the page after it is on its way. */
        data object Paging : Body
    }
}
