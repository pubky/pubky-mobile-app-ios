package app.pubky.home

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.pubky.R
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.FeedSort
import app.pubky.profile.SectionTitle
import app.pubky.ui.TestTags
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The iPhone app's filter drawer (`FilterDrawerView` in a `SideDrawer`): Reach, Sort and Content, sliding in from the
 * start edge over the dimmed screen. [change] is given what each choice
 * changes, not a whole filter: a second choice can come before [filter] has caught up with the first, and must keep it.
 *
 * It is a dialog, a window of its own, and not Material's navigation drawer, which leaves the screen and the bottom bar
 * within TalkBack's reach and is announced as the navigation menu. So system back closes it, nothing behind it can be
 * reached, and closing it gives the focus back to the screen's window. A tap beside it, a swipe towards its edge and
 * TalkBack's dismiss close it too. [onClosed] runs once it is off the screen.
 */
@Composable
internal fun FilterDrawer(
    isOpen: Boolean,
    filter: FeedFilter,
    change: ((FeedFilter) -> FeedFilter) -> Unit,
    close: () -> Unit,
    onClosed: () -> Unit,
) = FilterDrawer(isOpen, close, onClosed) { FilterSections(filter, change) }

/** The same drawer with other [sections] in it: Hot's. */
@Composable
internal fun FilterDrawer(isOpen: Boolean, close: () -> Unit, onClosed: () -> Unit, sections: @Composable () -> Unit) {
    val title = stringResource(R.string.home_filters)
    // Already open when it is recreated open (rotation): no slide then.
    val shown = remember { MutableTransitionState(isOpen) }
    shown.targetState = isOpen
    val isGone = !isOpen && shown.isIdle && !shown.currentState
    val was = remember { WasShown() }
    LaunchedEffect(isGone) {
        if (isGone && was.shown) onClosed()
        was.shown = !isGone
    }
    if (isGone) return

    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, windowTitle = title),
    ) {
        // The drawer dims and moves itself; the window does neither.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            window?.setDimAmount(0f)
            window?.setWindowAnimations(0)
        }
        DrawerContent(shown, close, sections)
    }
}

/** The drawer and what dims the screen beside it. Split from [FilterDrawer] so a test can size it: a dialog ignores a test's. */
@Composable
internal fun DrawerContent(
    shown: MutableTransitionState<Boolean>,
    filter: FeedFilter,
    change: ((FeedFilter) -> FeedFilter) -> Unit,
    close: () -> Unit,
) = DrawerContent(shown, close) { FilterSections(filter, change) }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DrawerContent(shown: MutableTransitionState<Boolean>, close: () -> Unit, sections: @Composable () -> Unit) {
    val transition = rememberTransition(shown, label = "filters")
    // Another window than the app's, so it says again that tags double as resource IDs.
    BoxWithConstraints(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
        val wide = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
        // Room beside it to tap, whatever the font size; Material's own drawers leave as much.
        val width = minOf(if (wide) 360.dp else 256.dp, maxWidth - 56.dp)
        // Off the screen is to the left, or to the right where text runs that way.
        val away = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1 else -1
        transition.AnimatedVisibility(visible = { it }, enter = fadeIn(tween(SLIDE_MILLIS)), exit = fadeOut(tween(SLIDE_MILLIS))) {
            Scrim(close)
        }
        transition.AnimatedVisibility(
            visible = { it },
            enter = slideInHorizontally(tween(SLIDE_MILLIS)) { away * it },
            exit = slideOutHorizontally(tween(SLIDE_MILLIS)) { away * it },
        ) {
            DrawerPanel(width, close) { sections() }
        }
    }
}

@Composable
private fun Scrim(close: () -> Unit) {
    val label = stringResource(R.string.home_filters_close)
    Box(
        Modifier
            .fillMaxSize()
            .testTag(TestTags.FILTER_SCRIM)
            // Not `clickable`, which would make the whole screen a stop for the keyboard's focus.
            .pointerInput(close) { detectTapGestures { close() } }
            .semantics {
                contentDescription = label
                role = Role.Button
                onClick { close(); true }
            }
            .background(Color.Black.copy(alpha = 0.6f)),
    )
}

/** The panel at the start edge: its content scrolls, and dragging it a third of its width towards the edge closes it. */
@Composable
private fun DrawerPanel(width: Dp, close: () -> Unit, content: @Composable () -> Unit) {
    val title = stringResource(R.string.home_filters)
    val scope = rememberCoroutineScope()
    val drag = remember { PanelDrag() }
    val widthPx = with(LocalDensity.current) { width.toPx() }
    Row(
        Modifier
            .width(width)
            .fillMaxHeight()
            .offset { IntOffset(drag.offset.roundToInt(), 0) }
            .draggable(
                state = rememberDraggableState(drag::dragBy),
                orientation = Orientation.Horizontal,
                reverseDirection = LocalLayoutDirection.current == LayoutDirection.Rtl,
                onDragStopped = { drag.release(widthPx, scope, close) },
            )
            .testTag(TestTags.FILTER_DRAWER)
            .semantics {
                paneTitle = title
                dismiss { close(); true }
            }
            .background(PubkyColors.Background),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(Spacing.s6),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                // The panel reaches the screen's edges; what is in it stays clear of the bars and the cutout, also while it
                // scrolls.
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start))
                .verticalScroll(rememberScrollState())
                .padding(vertical = Spacing.s6),
        ) { content() }
        Box(Modifier.width(1.dp).fillMaxHeight().background(PubkyColors.Border))
    }
}

/**
 * How far the panel is dragged from its place. A drag moves it at once, with nothing queued: a delta still to be applied
 * when the finger lifts would be missing from the decision to close, and would stop the return it came after.
 */
internal class PanelDrag {
    /** Negative towards the panel's edge, never past its open place. */
    var offset by mutableFloatStateOf(0f)
        private set

    private var returning: Job? = null

    /** Takes over from wherever a return has brought the panel. */
    fun dragBy(delta: Float) {
        returning?.cancel()
        offset = (offset + delta).coerceAtMost(0f)
    }

    /** The finger lifted: closes a panel [width] wide, or lets it spring back in [scope]. */
    fun release(width: Float, scope: CoroutineScope, close: () -> Unit) {
        returning?.cancel()
        if (isDraggedShut(offset, width)) {
            close()
        } else {
            returning = scope.launch { animate(offset, 0f) { value, _ -> offset = value } }
        }
    }
}

/** Whether a panel [width] wide, let go [dragged] from its place (negative towards its edge), closes: iOS's rule. */
internal fun isDraggedShut(dragged: Float, width: Float): Boolean = dragged < -width / 3

@Composable
private fun FilterSections(filter: FeedFilter, change: ((FeedFilter) -> FeedFilter) -> Unit) {
    // The first title takes the focus as the drawer opens, so TalkBack and a keyboard start there.
    val start = remember { FocusRequester() }
    LaunchedEffect(start) { start.requestFocus() }
    Section("reach", R.string.filter_reach, start) {
        for (reach in FeedReach.entries) {
            Option("reach", reach.rawValue, reach.titleRes, reach.iconRes, filter.reach == reach) { change { it.copy(reach = reach) } }
        }
    }
    Section("sort", R.string.filter_sort) {
        for (sort in FeedSort.entries) {
            Option("sort", sort.rawValue, sort.titleRes, sort.iconRes, filter.sort == sort) { change { it.copy(sort = sort) } }
        }
    }
    Section("content", R.string.filter_content) {
        for (kind in FeedKind.entries) {
            Option("content", kind.rawValue, kind.titleRes, kind.iconRes, filter.kind == kind) { change { it.copy(kind = kind) } }
        }
    }
}

/** A titled group of options; [titleFocus] on the drawer's first one. */
@Composable
internal fun Section(name: String, @StringRes title: Int, titleFocus: FocusRequester? = null, options: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        SectionTitle(
            text = stringResource(title),
            modifier = Modifier
                .padding(horizontal = SIDE)
                .testTag(TestTags.filterSection(name))
                .then(if (titleFocus == null) Modifier else Modifier.focusRequester(titleFocus).focusable()),
        )
        Column(Modifier.selectableGroup()) { options() }
    }
}

/** iOS `FilterItem`: a 20 dp icon, `text-lg/medium`, and a check mark on the chosen one. */
@Composable
internal fun Option(section: String, rawValue: String, @StringRes title: Int, @DrawableRes icon: Int, isSelected: Boolean, select: () -> Unit) {
    val colour = if (isSelected) PubkyColors.Foreground else PubkyColors.MutedForeground
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.filterOption(section, rawValue))
            .selectable(selected = isSelected, role = Role.RadioButton, onClick = select)
            .heightIn(min = 48.dp)
            .padding(horizontal = SIDE, vertical = Spacing.s2),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = colour, modifier = Modifier.size(20.dp))
        Text(
            text = stringResource(title),
            style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 18.sp, lineHeight = 28.sp),
            color = colour,
            modifier = Modifier.weight(1f),
        )
        if (isSelected) Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = colour, modifier = Modifier.size(20.dp))
    }
}

/** Whether the drawer has been on the screen since it was last gone; not state, as nothing draws it. */
private class WasShown(var shown: Boolean = false)

private const val SLIDE_MILLIS = 250
private val SIDE = Spacing.s6

internal val FeedReach.titleRes: Int
    get() = when (this) {
        FeedReach.NETWORK -> R.string.filter_reach_network
        FeedReach.FOLLOWING -> R.string.filter_reach_following
        FeedReach.FRIENDS -> R.string.filter_reach_friends
        FeedReach.ME -> R.string.filter_reach_me
        FeedReach.ALL -> R.string.filter_reach_all
    }

internal val FeedReach.iconRes: Int
    get() = when (this) {
        FeedReach.NETWORK -> R.drawable.ic_waypoints
        FeedReach.FOLLOWING -> R.drawable.ic_users_round
        FeedReach.FRIENDS -> R.drawable.ic_heart_handshake
        FeedReach.ME -> R.drawable.ic_user_round
        FeedReach.ALL -> R.drawable.ic_radio
    }

private val FeedSort.titleRes: Int
    get() = when (this) {
        FeedSort.RECENT -> R.string.filter_sort_recent
        FeedSort.POPULARITY -> R.string.filter_sort_popularity
    }

private val FeedSort.iconRes: Int
    get() = when (this) {
        FeedSort.RECENT -> R.drawable.ic_square_asterisk
        FeedSort.POPULARITY -> R.drawable.ic_flame
    }

private val FeedKind.titleRes: Int
    get() = when (this) {
        FeedKind.ALL -> R.string.filter_content_all
        FeedKind.POSTS -> R.string.filter_content_posts
        FeedKind.COLLECTIONS -> R.string.filter_content_collections
        FeedKind.ARTICLES -> R.string.filter_content_articles
        FeedKind.IMAGES -> R.string.filter_content_images
        FeedKind.VIDEOS -> R.string.filter_content_videos
        FeedKind.LINKS -> R.string.filter_content_links
        FeedKind.FILES -> R.string.filter_content_files
    }

private val FeedKind.iconRes: Int
    get() = when (this) {
        FeedKind.ALL -> R.drawable.ic_layers
        FeedKind.POSTS -> R.drawable.ic_sticky_note
        FeedKind.COLLECTIONS -> R.drawable.ic_library
        FeedKind.ARTICLES -> R.drawable.ic_newspaper
        FeedKind.IMAGES -> R.drawable.ic_picture
        FeedKind.VIDEOS -> R.drawable.ic_square_play
        FeedKind.LINKS -> R.drawable.ic_link
        FeedKind.FILES -> R.drawable.ic_download
    }
