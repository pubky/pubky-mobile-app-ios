package app.pubky.post

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.home.ArticleEnd
import app.pubky.home.ArticlePart
import app.pubky.home.ArticlePartRow
import app.pubky.home.ArticleTop
import app.pubky.home.LoadMoreAtEnd
import app.pubky.home.LoadPhase
import app.pubky.home.MentionNames
import app.pubky.home.OpenArticle
import app.pubky.home.PagingRetryRow
import app.pubky.home.ParentPreview
import app.pubky.home.PostCard
import app.pubky.home.PostLinkHandler
import app.pubky.home.RefreshableList
import app.pubky.home.SpinnerRow
import app.pubky.home.anchorOf
import app.pubky.home.messageFor
import app.pubky.home.previewSurface
import app.pubky.home.rememberPostLinkHandler
import app.pubky.moderation.LocalProtections
import app.pubky.nexus.NexusReader
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.LocalPictures
import app.pubky.posttext.PostLink
import app.pubky.ui.ScreenTopBar
import app.pubky.ui.SectionLabel
import app.pubky.ui.TestTags
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

/**
 * A post's own screen: the iPhone app's `PostDetailView`, read only (no reply bar), with the post it answers above it.
 *
 * What survives what, as on Home: opening another post and coming back, a destination switch and rotation keep the thread
 * and the scroll position and ask for nothing (the holder and the position live in the navigation entry). After process
 * death the holder reads the cache again, and the screen returns to the row it showed, a reply only if the
 * first page of replies holds it.
 */
@Composable
fun PostDetailRoute(
    reader: NexusReader,
    post: PostLink.Post,
    /** The post as the screen before it already has it, or null; read once, when the holder is made. */
    seed: () -> TimelinePost?,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    back: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pictureUrls = LocalPictures.current?.urls
    key(reader.viewer) {
        val holder: PostDetailViewModel =
            viewModel(key = "post:${reader.viewer}", factory = PostDetailViewModel.factory(reader, post, pictureUrls, seed))
        PostDetailHost(holder, reader.viewer, openPost, openProfile, back, modifier)
    }
}

/** The screen over [holder], split from [PostDetailRoute] so a test can hand it a holder rebuilt from saved state. */
@Composable
internal fun PostDetailHost(
    holder: PostDetailViewModel,
    viewer: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    back: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by holder.state.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    LaunchedEffect(holder) { holder.onAppear() }
    val protections = LocalProtections.current
    // A moderated article is a card with a placeholder until its reader asks to see it.
    val article = state.post?.let { post -> state.article.takeUnless { protections.isBlurred(post.id, post.post.tags) } }
    val links = rememberPostLinkHandler(openPost, openProfile)

    // As Home's: nothing is recorded until the screen has returned to a restored position.
    var restorationSettled by remember(holder) { mutableStateOf(holder.restoredAnchor == null) }
    LaunchedEffect(holder, listState) {
        snapshotFlow { if (restorationSettled) anchorOf(listState) else null }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { holder.onScrolled(it) }
    }
    val canReturn = holder.restoredAnchor?.let { state.canReturnTo(it.postId) } == true
    LaunchedEffect(holder, canReturn) {
        val anchor = holder.restoredAnchor
        if (!canReturn || anchor == null) return@LaunchedEffect
        val index = rowIndex(anchor.postId, article, state.replies)
        if (index >= 0) listState.scrollToItem(index, anchor.offset) else listState.scrollToItem(0)
        holder.consumeRestoredAnchor()
        restorationSettled = true
    }

    Column(modifier.fillMaxSize().testTag(TestTags.SCREEN_POST)) {
        ScreenTopBar(stringResource(R.string.post_detail_title), back, TestTags.POST_DETAIL_BACK)
        RefreshableList(refresh = { holder.refresh().join() }) { refreshAction ->
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = Spacing.s3),
                verticalArrangement = Arrangement.spacedBy(Spacing.s3),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag(TestTags.POST_DETAIL_LIST)
                    .semantics { customActions = listOf(refreshAction) },
            ) {
                thread(state, article, links, viewer, holder.mentionNames, openPost, openProfile, loadMore = { holder.loadMore() })
            }
        }
    }
    LoadMoreAtEnd(listState, state.generation, state.replies.lastOrNull()?.id, state.replies.size) { holder.loadMore() }
}

/**
 * The rows. The blocks of an article are rows of their own ([ArticleTop]). The parent shares the post's row: as a row of its own, arriving after the post, it would be inserted above
 * what the list keeps in place, out of sight.
 */
internal fun LazyListScope.thread(
    state: PostDetailState,
    /** Null also while its post is covered. */
    article: OpenArticle?,
    links: PostLinkHandler,
    viewer: String,
    mentionNames: MentionNames,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    loadMore: () -> Unit,
) {
    item(key = ROW_POST, contentType = ROW_POST) {
        val post = state.post
        val phase = state.postPhase
        when {
            post != null -> Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
                val now = remember(post) { System.currentTimeMillis() }
                Parent(state.parent, now, mentionNames, openPost, openProfile)
                if (article != null) {
                    ArticleTop(post, article, now, openProfile)
                } else {
                    PostCard(post, viewer, now, mentionNames = mentionNames, openPost = openPost, openProfile = openProfile, isExpanded = true)
                }
            }
            phase is LoadPhase.Failed -> Text(
                text = stringResource(messageFor(phase.error)),
                style = MaterialTheme.typography.bodyLarge,
                color = PubkyColors.MutedForeground,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = Spacing.s8)
                    .testTag(TestTags.POST_DETAIL_ERROR)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
            else -> SpinnerRow()
        }
    }
    val post = state.post
    if (post != null && article != null) {
        val parts = article.parts
        items(parts.size, key = { articleRow(parts[it]) }, contentType = { parts[it].block.javaClass }) {
            ArticlePartRow(parts[it], isFirst = it == 0, mentionNames, links)
        }
        item(key = ROW_ARTICLE_END, contentType = ROW_ARTICLE_END) { ArticleEnd(post) }
    }
    item(key = ROW_REPLIES, contentType = ROW_REPLIES) {
        val title = if (state.replies.isEmpty()) {
            stringResource(R.string.post_detail_replies)
        } else {
            stringResource(R.string.post_detail_replies_count, state.replies.size)
        }
        SectionLabel(
            title,
            Modifier.padding(top = Spacing.s3).testTag(TestTags.POST_DETAIL_REPLIES).semantics {
                heading()
                text = AnnotatedString(title)
            },
        )
    }
    when (val phase = state.repliesPhase) {
        LoadPhase.Idle, LoadPhase.Loading -> item(key = ROW_STATUS) { SpinnerRow() }
        is LoadPhase.Failed -> item(key = ROW_STATUS) {
            StatusText(
                stringResource(messageFor(phase.error)),
                Modifier.testTag(TestTags.POST_DETAIL_REPLIES_ERROR).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        LoadPhase.Loaded -> if (state.replies.isEmpty()) {
            item(key = ROW_STATUS) {
                Text(
                    text = stringResource(R.string.post_detail_no_replies),
                    style = MaterialTheme.typography.bodyLarge,
                    color = PubkyColors.MutedForeground,
                    modifier = Modifier.padding(vertical = Spacing.s2).testTag(TestTags.POST_DETAIL_REPLIES_EMPTY),
                )
            }
        } else {
            replies(state, viewer, mentionNames, openPost, openProfile, loadMore)
        }
    }
}

private fun LazyListScope.replies(
    state: PostDetailState,
    viewer: String,
    mentionNames: MentionNames,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    loadMore: () -> Unit,
) {
    items(state.replies, key = { it.id }, contentType = { "reply" }) { reply ->
        val now = remember(state.generation, state.replies.size) { System.currentTimeMillis() }
        PostCard(reply, viewer, now, mentionNames = mentionNames, openPost = openPost, openProfile = openProfile)
    }
    if (state.isLoadingMore) {
        item(key = ROW_STATUS) { SpinnerRow() }
    } else if (state.pagingError != null) {
        item(key = ROW_PAGING_ERROR) {
            PagingRetryRow(
                loadMore,
                retryTag = TestTags.POST_DETAIL_PAGING_RETRY,
                modifier = Modifier.testTag(TestTags.POST_DETAIL_PAGING_ERROR),
            )
        }
    }
}

/** What the post replies to: the parent, or why it is not there in the words a reposted post's preview uses. */
@Composable
private fun Parent(
    parent: ParentState,
    now: Long,
    mentionNames: MentionNames,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
) {
    if (parent == ParentState.None) return
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        SectionLabel(stringResource(R.string.post_detail_replying_to))
        val tagged = Modifier.testTag(TestTags.POST_DETAIL_PARENT)
        when (parent) {
            ParentState.None -> Unit
            ParentState.Loading -> SpinnerRow()
            is ParentState.Shown -> ParentPreview(parent.post, now, mentionNames, openPost, openProfile, tagged)
            ParentState.Missing -> ParentPreview(null, now, mentionNames, openPost, openProfile, tagged)
            is ParentState.Failed -> StatusText(
                stringResource(messageFor(parent.error)),
                tagged.fillMaxWidth().previewSurface().padding(Spacing.s4).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/** `PubkyFont.caption`, muted. */
@Composable
private fun StatusText(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
        color = PubkyColors.MutedForeground,
        modifier = modifier,
    )
}

/**
 * Whether everything a return to [row] needs is in: its post, with its parent, and for the rows under the article also the replies.
 * The post and its article are above every reply, so they wait only until the cache has been asked for the replies
 * (no longer [LoadPhase.Idle]): cached ones are then under the last blocks, which could not reach the top without them.
 */
internal fun PostDetailState.canReturnTo(row: String): Boolean {
    val post = post ?: return false
    if (parent == ParentState.Loading || (parent == ParentState.None && post.repliedUri != null)) return false
    val isAboveReplies = row == ROW_POST || row.startsWith(ARTICLE_ROWS)
    return if (isAboveReplies) repliesPhase != LoadPhase.Idle else repliesPhase == LoadPhase.Loaded
}

/** Where in the list the row keyed [row] is, worked out without a key for each of an article's blocks; -1 when it is not there. */
internal fun rowIndex(row: String, article: OpenArticle?, replies: List<TimelinePost>): Int {
    val parts = article?.parts
    // The first row after the post's and the article's.
    val label = if (parts == null) 1 else parts.size + 2
    return when {
        row == ROW_POST -> 0
        row == ROW_REPLIES -> label
        row.startsWith(ARTICLE_ROWS) -> when {
            parts == null -> -1
            row == ROW_ARTICLE_END -> label - 1
            else -> {
                val index = row.removePrefix(ARTICLE_ROWS).toIntOrNull() ?: return -1
                val place = parts.binarySearchBy(index) { it.index }
                if (place < 0) -1 else place + 1
            }
        }
        else -> replies.indexOfFirst { it.id == row }.let { if (it < 0) -1 else label + 1 + it }
    }
}

/** The key of a block of an article, by its place in the body. */
internal fun articleRow(part: ArticlePart): String = "$ARTICLE_ROWS${part.index}"

// The rows that are not replies. A reply's key is its composite id, which has a colon, so none of these can be one.
internal const val ROW_POST = "post"
private const val ARTICLE_ROWS = "article."
internal const val ROW_ARTICLE_END = ARTICLE_ROWS + "end"
internal const val ROW_REPLIES = "replies"
internal const val ROW_STATUS = "status"
internal const val ROW_PAGING_ERROR = "pagingError"
