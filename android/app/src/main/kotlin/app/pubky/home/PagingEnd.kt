package app.pubky.home

/**
 * When a paged list is over: after a page shorter than [pageSize], as Nexus returned it, or after [limit] full pages in a
 * row that added nothing new.
 *
 * By offset the next page is a different one, so a list goes past a few pages of repeats. By timestamp such a page is the end when Nexus
 * has nowhere lower to go on from ([HomeTimelineViewModel]): the same request would bring the same page.
 */
internal class PagingEnd(private val pageSize: Int, byOffset: Boolean) {
    private val limit = if (byOffset) MAX_PAGES_WITHOUT_NEWS else 1
    private var withoutNews = 0

    /** The first page of a new list. */
    fun isFirstPageTheEnd(returned: Int): Boolean {
        withoutNews = 0
        return returned < pageSize
    }

    /** A later page: Nexus [returned] so many entries, of which [added] were new to the list. */
    fun isEnd(returned: Int, added: Int): Boolean {
        withoutNews = if (added > 0) 0 else withoutNews + 1
        return returned < pageSize || withoutNews >= limit
    }

    private companion object {
        const val MAX_PAGES_WITHOUT_NEWS = 3
    }
}
