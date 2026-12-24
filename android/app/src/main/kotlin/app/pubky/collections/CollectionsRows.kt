package app.pubky.collections

import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.bookmarks.Bookmarks.Companion.bookmarksFilter
import app.pubky.home.HomeTimelineState
import app.pubky.home.LoadPhase
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.nexus.NexusException
import app.pubky.nexus.TimelinePost
import app.pubky.ui.TestTags

/** The sections of the Collections destination, in order (iOS `CollectionsModel`). [tag] is also what its rows' keys begin with. */
internal enum class CollectionsSection(@param:StringRes val title: Int, val tag: String) {
    MINE(R.string.collections_mine, TestTags.COLLECTIONS_MINE),

    /** What the viewer bookmarked of others. */
    FOLLOWED(R.string.collections_followed, TestTags.COLLECTIONS_FOLLOWED),
    DISCOVER(R.string.collections_discover, TestTags.COLLECTIONS_DISCOVER),
    ;

    fun filter(viewer: String): FeedFilter = when (this) {
        MINE -> FeedFilter(kind = FeedKind.COLLECTIONS, author = viewer)
        FOLLOWED -> bookmarksFilter(FeedKind.COLLECTIONS)
        DISCOVER -> FeedFilter(reach = FeedReach.ALL, sort = FeedSort.POPULARITY, kind = FeedKind.COLLECTIONS)
    }
}

/** A row of the destination. [key] is its own in the whole list, where one collection can be in two sections. */
internal sealed interface CollectionsRow {
    val key: String

    data class Title(val section: CollectionsSection) : CollectionsRow {
        override val key get() = "${section.tag}.title"
    }

    data object BookmarksCard : CollectionsRow {
        override val key get() = "bookmarks"
    }

    data class Card(val section: CollectionsSection, val post: TimelinePost) : CollectionsRow {
        override val key get() = "${section.tag}:${post.id}"

        /** Which collections the viewer follows is private. */
        override fun toString(): String = "Card(<redacted>)"
    }

    /** What a section has in place of collections: a spinner without an [error], or why it could not be loaded. */
    data class Status(val section: CollectionsSection, val error: NexusException?) : CollectionsRow {
        override val key get() = "${section.tag}.status"
    }

    /** The dashed card that opens the New Collection sheet. */
    data object New : CollectionsRow {
        override val key get() = "new"
    }

    data class Empty(val section: CollectionsSection) : CollectionsRow {
        override val key get() = "${section.tag}.empty"
    }

    /** "Show more", which waits while [isLoading]. */
    data class More(val section: CollectionsSection, val isLoading: Boolean) : CollectionsRow {
        override val key get() = "${section.tag}.more"
    }
}

/**
 * The rows of [states], whose collections are shown as [shown] leaves them. As on iOS only Discover says that it is empty: the first section always
 * has the Bookmarks card, and a page that failed leaves "Show more" to ask again. [canCreate] puts New Collection under the viewer's own.
 */
internal fun collectionsRows(
    states: Map<CollectionsSection, HomeTimelineState>,
    canCreate: Boolean = false,
    shown: (HomeTimelineState) -> List<TimelinePost>,
): List<CollectionsRow> = buildList {
    for ((section, state) in states) {
        add(CollectionsRow.Title(section))
        if (section == CollectionsSection.MINE) add(CollectionsRow.BookmarksCard)
        when (val phase = state.phase) {
            LoadPhase.Idle, LoadPhase.Loading -> add(CollectionsRow.Status(section, error = null))
            is LoadPhase.Failed -> add(CollectionsRow.Status(section, phase.error))
            LoadPhase.Loaded -> {
                val posts = shown(state)
                posts.mapTo(this) { CollectionsRow.Card(section, it) }
                if (posts.isEmpty()) {
                    if (section == CollectionsSection.DISCOVER) add(CollectionsRow.Empty(section))
                } else if (!state.reachedEnd) {
                    add(CollectionsRow.More(section, state.isLoadingMore))
                }
            }
        }
        if (canCreate && section == CollectionsSection.MINE) add(CollectionsRow.New)
    }
}
