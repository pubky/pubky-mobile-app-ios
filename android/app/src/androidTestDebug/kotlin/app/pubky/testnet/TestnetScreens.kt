package app.pubky.testnet

import androidx.lifecycle.SavedStateHandle
import app.pubky.Feed
import app.pubky.compose.compositeIdOf
import app.pubky.home.ComposerActions
import app.pubky.home.HomeTimelineViewModel
import app.pubky.home.LoadPhase
import app.pubky.home.VisibleFeed
import app.pubky.nexus.EmbeddedPost
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.NexusUser
import app.pubky.nexus.TimelinePost
import app.pubky.nexus.UserStreamSource
import app.pubky.post.ParentState
import app.pubky.post.PostDetailViewModel
import app.pubky.post.asEmbedded
import app.pubky.post.repliedUri
import app.pubky.posttext.PostLink
import app.pubky.profile.ProfileViewModel
import app.pubky.profile.UserListViewModel
import org.junit.Assert.assertEquals

/**
 * What the screens over [feed] show: their own state holders over the feed's reader, joined to the viewer's own posts as `TimelineList`,
 * `ProfileOverview` and `PostDetailHost` join them. Nothing is drawn. On the main thread.
 */
class TestnetScreens(val feed: Feed) {
    val composers = checkNotNull(feed.composers) { "nothing can write" }
    private val own = feed.ownPosts

    /** What a card's pills and its "More" menu do. */
    val actions = ComposerActions(composers, own, feed.reader)

    val home = Listing(FeedFilter())

    /** The viewer's profile, its Replies tab. */
    val ownReplies = Listing(FeedFilter(author = feed.reader.viewer, authorReplies = true))

    /**
     * The screens draw what Nexus gave once before their effect tells [own] of it: then as well as afterwards, each post is there once. The
     * counts may change with it, so the steps compare those of either moment themselves.
     */
    private fun reconcile(loaded: List<TimelinePost>, drawn: () -> List<TimelinePost>) {
        val first = drawn().map { it.id }
        assertEquals("each once as soon as it is loaded", first.distinct(), first)
        own.reconcile(loaded)
        assertEquals("and the same ones after that", first, drawn().map { it.id })
    }

    inner class Listing(private val filter: FeedFilter) {
        private val holder = HomeTimelineViewModel(feed.reader, SavedStateHandle(), filter)

        /** The posts as the cards drew them first after the last [refresh], before [own] was told what it brought. */
        var firstShown: List<TimelinePost> = emptyList()
            private set

        /** A pull. */
        suspend fun refresh() {
            holder.refresh().join()
            val loaded = holder.state.value
            assertEquals(LoadPhase.Loaded, loaded.phase)
            assertEquals(null, loaded.lastError)
            firstShown = shown
            reconcile(loaded.posts) { cards }
        }

        /** The posts as the cards are given them, which is what a card's actions take. */
        val cards: List<TimelinePost>
            get() {
                val state = holder.state.value
                if (filter.author != null) return own.listed(filter, state.posts)
                return VisibleFeed(state, feed.protections.mutedAuthors, own.published.onTop(filter, state.posts), own.deleted.removedIds).posts
            }

        fun card(id: String): TimelinePost = cards.single { it.id == id }

        /** The posts as the cards draw them. */
        val shown: List<TimelinePost> get() = cards.map(own::shown)
    }

    /** [replies] as the cards are given them; the rest as it is drawn. [firstPost] is [post] as it was drawn before [own] was told of the replies. */
    class Thread(
        val postPhase: LoadPhase,
        val firstPost: TimelinePost?,
        val post: TimelinePost?,
        val parent: EmbeddedPost?,
        val replies: List<TimelinePost>,
        val shownReplies: List<TimelinePost>,
    )

    /** The profile of [pubky], opened anew and loaded from Nexus. */
    suspend fun profile(pubky: String): NexusUser {
        val holder = ProfileViewModel(feed.reader, pubky, SavedStateHandle())
        holder.refresh().join()
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        return holder.state.value.user!!
    }

    /** What the Follow button of [user] says. */
    fun isFollowing(user: NexusUser): Boolean = composers.follows.isFollowing(user.details.id, user.relationship.following)

    /** The viewer's list of whom they follow, as Nexus has it. */
    suspend fun following(): List<NexusUser> {
        val holder = UserListViewModel(feed.reader, UserStreamSource.FOLLOWING, feed.reader.viewer)
        holder.refresh().join()
        assertEquals(LoadPhase.Loaded, holder.state.value.phase)
        return holder.state.value.users
    }

    /** The screen of the post [id], opened anew and loaded from Nexus. */
    suspend fun open(id: String): Thread {
        val seed = own.published.post(id)
        val link = PostLink.Post(id.substringBefore(':'), id.substringAfter(':'))
        val holder = PostDetailViewModel(feed.reader, link, SavedStateHandle(), seed, seedIsLocal = seed != null)
        holder.refresh().join()
        val loaded = holder.state.value
        assertEquals(LoadPhase.Loaded, loaded.repliesPhase)
        val firstPost = loaded.post?.let(own::shown)
        reconcile(loaded.replies) { own.replies(id, loaded.replies) }
        val replies = own.replies(id, loaded.replies)
        val parent = (loaded.parent as? ParentState.Shown)?.post
            ?: compositeIdOf(loaded.post?.repliedUri)?.let { own.published.post(it) }?.asEmbedded()
        return Thread(loaded.postPhase, firstPost, loaded.post?.let(own::shown), parent?.let(own::shown), replies, replies.map(own::shown))
    }
}
