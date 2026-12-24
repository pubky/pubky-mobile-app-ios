package app.pubky.feeds

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.R
import app.pubky.compose.ComposeLimits
import app.pubky.compose.ComposeRules
import app.pubky.compose.WriteException
import app.pubky.compose.v1Kind
import app.pubky.home.iconRes
import app.pubky.home.titleRes
import app.pubky.nexus.FeedReach
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** An entry of one of the form's menus. [value] is what is stored. */
data class FeedOption(val value: String, @param:StringRes val title: Int, @param:DrawableRes val icon: Int)

/**
 * The form of a new saved feed, or of [edited] (iOS `CustomFeedFormModel`). [SavedFeeds.form] has the one that is open.
 *
 * As on iOS there is no choice of an icon: a new feed has the default one and an edit keeps the stored one. "Tagged as", which is the
 * reach `wot` with profile tags, cannot be chosen, and an edit keeps it with its profile tags until another reach is.
 */
class FeedForm internal constructor(
    val edited: CustomFeed?,
    private val store: SavedFeedsStore,
    /** Outlives the activity: a save goes on when the screen goes. */
    private val scope: CoroutineScope,
    private val write: suspend (FeedDraft) -> Unit,
    private val remove: suspend (CustomFeed) -> Unit,
) {
    enum class TagProblem { INVALID, TOO_MANY }

    private val start = edited?.let(FeedDraft::of) ?: FeedDraft()

    val limits: ComposeLimits get() = store.limits

    var name: String by mutableStateOf(start.name)

    /** What is typed in the field for a tag, for a rebuilt activity. */
    var tagDraft: String by mutableStateOf("")
    var tags: List<String> by mutableStateOf(start.tags)
        private set
    var domainTags: List<String> by mutableStateOf(start.domainTags)
        private set
    var reach: String by mutableStateOf(start.reach)
        private set

    // The menus have no entry for a sort or layout that another client left out or misspelled.
    var sort: String by mutableStateOf(start.sort.takeIf { SORTS.has(it) } ?: SORTS.first().value)
        private set
    var layout: String by mutableStateOf(start.layout.takeIf { LAYOUTS.has(it) } ?: LAYOUTS.first().value)
        private set

    /** Null for all. */
    var content: String? by mutableStateOf(start.content?.let(::v1Kind))
        private set

    /** Why the last tag was not added. */
    var tagProblem: TagProblem? by mutableStateOf(null)
        private set

    var isWorking: Boolean by mutableStateOf(false)
        private set

    /** What to say of the last save or deletion, which failed. The form stays as it was. */
    var error: Int? by mutableStateOf(null)
        private set

    init {
        keepToLayout()
    }

    val isTaggedAs: Boolean get() = reach == WOT && domainTags.isNotEmpty()

    /** The choices of each menu that is chosen; null for "Tagged as" and for what this app does not know. */
    val reachOption: FeedOption? get() = if (isTaggedAs) null else REACHES.find { it.value == reach }
    val sortOption: FeedOption get() = SORTS.first { it.value == sort }
    val layoutOption: FeedOption get() = LAYOUTS.first { it.value == layout }
    val contentOption: FeedOption? get() = contents.find { it.value == (content ?: ALL_CONTENT) }

    /** The Visual layout shows pictures and videos only. */
    val contents: List<FeedOption> get() = if (layout == VISUAL) CONTENTS.filter { it.value in VISUAL_CONTENT } else CONTENTS

    /** Profile tags are not for another reach to keep. */
    fun pickReach(value: String) = change {
        reach = value
        domainTags = emptyList()
    }

    fun pickSort(value: String) = change { sort = value }

    fun pickLayout(value: String) = change {
        layout = value
        keepToLayout()
    }

    fun pickContent(value: String) = change { content = value.takeIf { it != ALL_CONTENT } }

    private fun keepToLayout() {
        if (layout == VISUAL && content !in VISUAL_CONTENT) content = null
    }

    private inline fun change(change: () -> Unit) {
        if (!isWorking) change()
    }

    val canAddTag: Boolean get() = tags.size < limits.tags && !isWorking

    /** Adds [tagDraft] and empties it; one that is there already only empties it. False when it is refused, and stays with [tagProblem]. */
    fun addTag(): Boolean {
        if (isWorking) return false
        if (ComposeRules.trimmed(tagDraft).isNotEmpty()) {
            val label = store.storedLabel(tagDraft)
            tagProblem = when {
                label == null -> TagProblem.INVALID
                label !in tags && tags.size >= limits.tags -> TagProblem.TOO_MANY
                else -> null
            }
            if (label == null || tagProblem != null) return false
            if (label !in tags) tags += label
        }
        tagDraft = ""
        return true
    }

    fun removeTag(label: String) = change {
        tags -= label
        tagProblem = null
    }

    /** A name and a tag. Under "Tagged as" there is always a profile tag. */
    val canSave: Boolean get() = !isWorking && ComposeRules.trimmed(name).isNotEmpty() && (tags.isNotEmpty() || domainTags.isNotEmpty())

    fun save() {
        if (canSave) work(if (edited == null) R.string.feed_create_failed else R.string.feed_update_failed) { write(draft()) }
    }

    /** Without a question, as on iOS. Nothing for a new feed. */
    fun delete() {
        val feed = edited ?: return
        if (!isWorking) work(R.string.feed_delete_failed) { remove(feed) }
    }

    private fun work(@StringRes failed: Int, work: suspend () -> Unit) {
        // Before anything is sent, so that a second tap finds it.
        isWorking = true
        error = null
        scope.launch {
            try {
                work()
            } catch (_: WriteException) {
                error = failed
            } finally {
                isWorking = false
            }
        }
    }

    private fun draft() = start.copy(name = name, tags = tags, domainTags = domainTags, reach = reach, sort = sort, layout = layout, content = content)

    override fun toString(): String = "FeedForm(<redacted>)"

    companion object {
        /** The content that is stored as none. */
        const val ALL_CONTENT = "all"
        private const val WOT = "wot"
        private const val VISUAL = "visual"
        private val VISUAL_CONTENT = setOf(null, ALL_CONTENT, "image", "video")

        /** In the web's order. */
        val REACHES = listOf(
            WOT to FeedReach.NETWORK,
            "following" to FeedReach.FOLLOWING,
            "friends" to FeedReach.FRIENDS,
            "me" to FeedReach.ME,
            "all" to FeedReach.ALL,
        ).map { (value, reach) -> FeedOption(value, reach.titleRes, reach.iconRes) }

        /** The first of these two is the default. */
        val SORTS = listOf(
            FeedOption("recent", R.string.filter_sort_recent, R.drawable.ic_square_asterisk),
            FeedOption("popularity", R.string.filter_sort_popularity, R.drawable.ic_flame),
        )
        val LAYOUTS = listOf(
            FeedOption("columns", R.string.feed_layout_columns, R.drawable.ic_columns_3),
            FeedOption("wide", R.string.feed_layout_wide, R.drawable.ic_rows_2),
            FeedOption(VISUAL, R.string.feed_layout_visual, R.drawable.ic_grid_2x2),
            FeedOption("list", R.string.feed_layout_list, R.drawable.ic_rows_4),
            FeedOption("cards", R.string.feed_layout_cards, R.drawable.ic_layout_dashboard),
        )
        private val CONTENTS = listOf(
            FeedOption(ALL_CONTENT, R.string.filter_content_all, R.drawable.ic_layers),
            FeedOption("note", R.string.filter_content_posts, R.drawable.ic_sticky_note),
            FeedOption("article", R.string.filter_content_articles, R.drawable.ic_newspaper),
            FeedOption("collection", R.string.filter_content_collections, R.drawable.ic_library),
            FeedOption("image", R.string.filter_content_images, R.drawable.ic_picture),
            FeedOption("video", R.string.filter_content_videos, R.drawable.ic_circle_play),
            FeedOption("link", R.string.filter_content_links, R.drawable.ic_link),
            FeedOption("file", R.string.filter_content_files, R.drawable.ic_download),
        )

        private fun List<FeedOption>.has(value: String) = any { it.value == value }
    }
}
