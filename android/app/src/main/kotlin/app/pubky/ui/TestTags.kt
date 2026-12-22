package app.pubky.ui

/**
 * Stable test tags for every element a UI test touches. Tests query these strings, never visible copy. Tags are
 * exposed as resource IDs (see [app.pubky.navigation.PubkyApp]) so UI Automator can find them too.
 */
object TestTags {
    const val HOME_APP_NAME = "home.appName"

    // Home's list and its states.
    const val HOME_LIST = "home.list"
    const val HOME_LOADING = "home.loading"
    const val HOME_EMPTY = "home.empty"
    const val HOME_ERROR = "home.error"
    const val HOME_RETRY = "home.retry"
    const val HOME_REFRESH_ERROR = "home.refreshError"
    const val HOME_PAGING_SPINNER = "home.pagingSpinner"
    const val HOME_PAGING_ERROR = "home.pagingError"
    const val HOME_PAGING_RETRY = "home.pagingRetry"

    // A post card, by the post's composite id (`author:id`), and its parts.
    fun postCard(compositeId: String): String = "post.card.$compositeId"

    const val POST_AUTHOR = "post.author"
    const val POST_TEXT = "post.text"
    const val POST_TOMBSTONE = "post.tombstone"
    const val POST_REPOST_PREVIEW = "post.repostPreview"

    /** The text of the post in a preview: a reposted post's, or a parent's. */
    const val POST_PREVIEW_TEXT = "post.previewText"

    // A post's detail and its thread.
    const val SCREEN_POST = "screen.postDetail"
    const val POST_DETAIL_BACK = "postDetail.back"
    const val POST_DETAIL_LIST = "postDetail.list"
    const val POST_DETAIL_ERROR = "postDetail.error"
    const val POST_DETAIL_PARENT = "postDetail.parent"
    const val POST_DETAIL_REPLIES = "postDetail.replies"
    const val POST_DETAIL_REPLIES_EMPTY = "postDetail.repliesEmpty"
    const val POST_DETAIL_REPLIES_ERROR = "postDetail.repliesError"
    const val POST_DETAIL_PAGING_ERROR = "postDetail.pagingError"
    const val POST_DETAIL_PAGING_RETRY = "postDetail.pagingRetry"

    const val BOTTOM_BAR = "bottomBar"

    // Bottom bar items, one per app.pubky.navigation.TopLevelDestination.
    const val TAB_HOME = "bottomBar.home"
    const val TAB_SEARCH = "bottomBar.search"
    const val TAB_HOT = "bottomBar.hot"
    const val TAB_COLLECTIONS = "bottomBar.collections"
    const val TAB_SETTINGS = "bottomBar.settings"
    const val TAB_PROFILE = "bottomBar.profile"

    // The first screen of each destination.
    const val SCREEN_HOME = "screen.home"
    const val SCREEN_SEARCH = "screen.search"
    const val SCREEN_HOT = "screen.hot"
    const val SCREEN_COLLECTIONS = "screen.collections"
    const val SCREEN_SETTINGS = "screen.settings"
    const val SCREEN_PROFILE = "screen.profile"
}
