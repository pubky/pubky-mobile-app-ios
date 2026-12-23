package app.pubky.post

import androidx.compose.runtime.Immutable
import app.pubky.home.LoadPhase
import app.pubky.home.OpenArticle
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.NexusException
import app.pubky.nexus.TimelinePost

/** The post a reply answers, as its detail shows it above the reply. */
sealed interface ParentState {
    /** The post is not a reply, or is not known yet. */
    data object None : ParentState

    data object Loading : ParentState

    /** Known to Nexus, deleted or not. */
    data class Shown(val post: EmbeddedPost) : ParentState

    /** Nexus does not have it, or the reply names no post. */
    data object Missing : ParentState

    data class Failed(val error: NexusException) : ParentState
}

/**
 * What a post's detail shows: the iPhone app's `PostDetailModel` properties as one value, plus the parent and the paging
 * of the replies, which iOS does not have.
 *
 * [replies] has unique ids, oldest first. [generation] moves on every time a first page replaces them, not when a page is
 * appended.
 */
@Immutable
data class PostDetailState(
    val post: TimelinePost? = null,
    /** The article [post] holds, read before the post shows; null when it is no article, or a malformed one. */
    val article: OpenArticle? = null,
    val postPhase: LoadPhase = LoadPhase.Idle,
    val parent: ParentState = ParentState.None,
    val replies: List<TimelinePost> = emptyList(),
    val repliesPhase: LoadPhase = LoadPhase.Idle,
    val isLoadingMore: Boolean = false,
    /** There is no later reply to ask for: Nexus answered a short page, or one that leaves nothing to go on from. */
    val reachedEnd: Boolean = false,
    /** A page failed; the retry row (or the next ask) tries again. */
    val pagingError: NexusException? = null,
    val generation: Int = 0,
    /** The posts of the collection [post] is, in its order. A collection's page shows them in place of the replies. */
    val items: List<TimelinePost> = emptyList(),
    val itemsPhase: LoadPhase = LoadPhase.Idle,
) {
    /** A collection's page: [shown], its posts, stand where the replies of any other post do, all of them at once. */
    internal fun listingItems(shown: List<TimelinePost>): PostDetailState =
        copy(replies = shown, repliesPhase = itemsPhase, isLoadingMore = false, reachedEnd = true, pagingError = null)
}
