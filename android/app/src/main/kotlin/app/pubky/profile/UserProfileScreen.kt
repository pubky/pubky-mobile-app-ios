package app.pubky.profile

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.compose.LocalOwnPosts
import app.pubky.home.HomeTimelineViewModel
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.TimelineList
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUser
import app.pubky.nexus.NexusUserCounts
import app.pubky.nexus.NexusUserDetails
import app.pubky.posttext.PostLink
import app.pubky.ui.ScreenTopBar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * A profile's own screen: the iPhone app's `UserProfileView`: a bar of tabs under the title, then the open tab.
 * The viewer's own is titled "You", says other things where it is empty, and is where they change it ([LocalOwnProfile]) and sign out.
 *
 * What survives what: opening something from the profile and coming back, a destination switch and rotation keep the open
 * tab, every tab's list and its scroll position, and ask for nothing (the holders and the positions live in the
 * navigation entry). After process death the profile and the open tab come back and the lists are read again from the
 * cache or Nexus.
 */
@Composable
fun UserProfileRoute(
    reader: NexusReader,
    pubky: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    /** Null for the first screen of a destination. */
    back: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Null where nobody is signed in to sign out. */
    signOut: (() -> Unit)? = null,
    /** Opens the viewer's Edit profile; null where the profile cannot be changed. */
    edit: (() -> Unit)? = null,
) {
    key(reader.viewer) {
        val holder: ProfileViewModel =
            viewModel(key = "profile:${reader.viewer}", factory = ProfileViewModel.factory(reader, pubky))
        val loaded by holder.state.collectAsStateWithLifecycle()
        LaunchedEffect(holder) { holder.onAppear() }
        val own = LocalOwnPosts.current
        // The viewer's own counts, with what they have just published and deleted.
        val user = loaded.user?.let { own?.shown(it) ?: it }
        val state = if (user === loaded.user) loaded else loaded.copy(user = user)
        val tabs = rememberSaveableStateHolder()
        val isOwn = pubky == reader.viewer
        val title = when {
            isOwn -> stringResource(R.string.profile_own_title)
            user == null -> stringResource(R.string.profile_title)
            else -> shownName(user.details)
        }
        Column(modifier.fillMaxSize().testTag(if (isOwn) TestTags.SCREEN_PROFILE else TestTags.SCREEN_USER_PROFILE)) {
            ScreenTopBar(title, back, TestTags.PROFILE_BACK)
            ProfileTabBar(state.tab, user?.counts, holder::select)
            // Each tab keeps its scroll position while another is open.
            tabs.SaveableStateProvider(state.tab.rawValue) {
                if (state.tab == ProfileTab.OVERVIEW) {
                    ProfileOverview(state, holder, timelineHolder(reader, pubky, ProfileTab.POSTS), reader.viewer, openPost, openProfile, signOut, edit)
                } else {
                    TitledTab(state.tab, user) { TabList(state.tab, user, reader, pubky, openPost, openProfile) }
                }
            }
        }
    }
}

/** The holder of a tab's posts, made when the tab is first shown; the overview shares the Posts tab's. */
@Composable
private fun timelineHolder(reader: NexusReader, pubky: String, tab: ProfileTab): HomeTimelineViewModel = viewModel(
    key = "profile:${reader.viewer}:${tab.rawValue}",
    factory = HomeTimelineViewModel.factory(reader, checkNotNull(tab.filter(pubky))),
)

/** A tab's heading, e.g. "Followers (115)" once the count is known, over its [list]. */
@Composable
private fun TitledTab(tab: ProfileTab, user: NexusUser?, list: @Composable () -> Unit) {
    val title = if (tab == ProfileTab.POSTS) {
        stringResource(R.string.profile_posts_by, user?.let { shownName(it.details) } ?: stringResource(R.string.post_unnamed))
    } else {
        stringResource(tab.titleRes)
    }
    Column(Modifier.fillMaxSize()) {
        SectionTitle(
            text = withCount(title, user?.let { tab.count(it.counts) }),
            modifier = Modifier
                .padding(start = Spacing.s4, end = Spacing.s4, top = Spacing.s6, bottom = Spacing.s3)
                .testTag(TestTags.PROFILE_TAB_TITLE),
        )
        list()
    }
}

@Composable
private fun TabList(
    tab: ProfileTab,
    user: NexusUser?,
    reader: NexusReader,
    pubky: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
) {
    val tags = remember(tab) { TestTags.profileList(tab.rawValue) }
    val source = tab.userSource
    val emptyDetail = stringResource(tab.emptyDetailRes(isOwn = pubky == reader.viewer))
    when {
        source != null -> {
            val people: UserListViewModel =
                viewModel(key = "profile:${reader.viewer}:${tab.rawValue}", factory = UserListViewModel.factory(reader, source, pubky))
            UserList(people, tags, stringResource(tab.emptyTitleRes), emptyDetail, openProfile)
        }
        tab == ProfileTab.TAGGED -> {
            val tagged: ProfileTagsViewModel =
                viewModel(key = "profile:${reader.viewer}:${tab.rawValue}", factory = ProfileTagsViewModel.factory(reader, pubky))
            TaggedList(tagged, user, tags, openProfile)
        }
        else -> TimelineList(
            holder = timelineHolder(reader, pubky, tab),
            viewer = reader.viewer,
            tags = tags,
            emptyTitle = stringResource(tab.emptyTitleRes),
            emptyDetail = emptyDetail,
            openPost = openPost,
            openProfile = openProfile,
        )
    }
}

/**
 * iOS `IconTabsBar`: an icon for each tab and a line under it, bright for the open one. Each says its title, its count once
 * known, and whether it is selected. A tab is at least 48 dp wide, so on a narrow phone the row scrolls, where iOS's
 * tabs shrink.
 */
@Composable
private fun ProfileTabBar(selected: ProfileTab, counts: NexusUserCounts?, select: (ProfileTab) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxOf(MIN_TAB, maxWidth / ProfileTab.entries.size)
        Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup()) {
            for (tab in ProfileTab.entries) {
                val isSelected = tab == selected
                val title = stringResource(tab.titleRes)
                val count = counts?.let(tab::count)
                val spoken = if (count == null) title else stringResource(R.string.profile_tab_with_count, title, count)
                val view = remember { BringIntoViewRequester() }
                if (isSelected) LaunchedEffect(view) { view.bringIntoView() }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .width(width)
                        .bringIntoViewRequester(view)
                        .testTag(TestTags.profileTab(tab.rawValue))
                        .selectable(selected = isSelected, role = Role.Tab) { select(tab) }
                        .semantics { contentDescription = spoken },
                ) {
                    Icon(
                        painter = painterResource(tab.iconRes),
                        contentDescription = null,
                        tint = if (isSelected) PubkyColors.Foreground else PubkyColors.MutedForeground,
                        modifier = Modifier.padding(vertical = 14.dp).size(20.dp),
                    )
                    Box(Modifier.fillMaxWidth().height(1.dp).background(if (isSelected) PubkyColors.Foreground else PubkyColors.Border))
                }
            }
        }
    }
}

/** iOS `SectionTitle`: `text-2xl/light`, muted. One line, more at the large font sizes. */
@Composable
internal fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    val wraps = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Text(
        text = text,
        style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Light, fontSize = 24.sp, lineHeight = 32.sp),
        color = PubkyColors.MutedForeground,
        maxLines = if (wraps) Int.MAX_VALUE else 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.semantics { heading() },
    )
}

@Composable
internal fun withCount(title: String, count: Long?): String =
    if (count == null) title else stringResource(R.string.profile_heading_with_count, title, count)

/** The name as iOS shows it, "Unnamed" when there is none. */
@Composable
internal fun shownName(user: NexusUserDetails): String = user.name.trim().ifEmpty { stringResource(R.string.post_unnamed) }

private val MIN_TAB = 48.dp

private val ProfileTab.iconRes: Int
    get() = when (this) {
        ProfileTab.OVERVIEW -> R.drawable.ic_circle_user_round
        ProfileTab.POSTS -> R.drawable.ic_sticky_note
        ProfileTab.REPLIES -> R.drawable.ic_message_circle
        ProfileTab.FOLLOWERS -> R.drawable.ic_users_round
        ProfileTab.FOLLOWING -> R.drawable.ic_user_round_check
        ProfileTab.FRIENDS -> R.drawable.ic_heart_handshake
        ProfileTab.TAGGED -> R.drawable.ic_tag
        ProfileTab.COLLECTIONS -> R.drawable.ic_library
    }

private val ProfileTab.titleRes: Int
    get() = when (this) {
        ProfileTab.OVERVIEW -> R.string.profile_title
        ProfileTab.POSTS -> R.string.profile_tab_posts
        ProfileTab.REPLIES -> R.string.profile_tab_replies
        ProfileTab.FOLLOWERS -> R.string.profile_tab_followers
        ProfileTab.FOLLOWING -> R.string.profile_tab_following
        ProfileTab.FRIENDS -> R.string.profile_tab_friends
        ProfileTab.TAGGED -> R.string.profile_tab_tagged
        ProfileTab.COLLECTIONS -> R.string.profile_tab_collections
    }

/** What an empty tab says; the overview shows the Posts tab's detail alone. */
private val ProfileTab.emptyTitleRes: Int
    get() = when (this) {
        ProfileTab.OVERVIEW, ProfileTab.POSTS -> R.string.profile_posts_empty_title
        ProfileTab.REPLIES -> R.string.profile_replies_empty_title
        ProfileTab.FOLLOWERS -> R.string.profile_followers_empty_title
        ProfileTab.FOLLOWING -> R.string.profile_following_empty_title
        ProfileTab.FRIENDS -> R.string.profile_friends_empty_title
        ProfileTab.TAGGED -> R.string.profile_tagged_empty_title
        ProfileTab.COLLECTIONS -> R.string.profile_collections_empty_title
    }

/** [isOwn]: to the viewer, of their own profile. Friends and Tagged say the same to everyone, as on iOS. */
@StringRes
internal fun ProfileTab.emptyDetailRes(isOwn: Boolean): Int = when (this) {
    ProfileTab.OVERVIEW, ProfileTab.POSTS -> if (isOwn) R.string.profile_own_posts_empty else R.string.profile_posts_empty
    ProfileTab.REPLIES -> if (isOwn) R.string.profile_own_replies_empty else R.string.profile_replies_empty
    ProfileTab.FOLLOWERS -> if (isOwn) R.string.profile_own_followers_empty else R.string.profile_followers_empty
    ProfileTab.FOLLOWING -> if (isOwn) R.string.profile_own_following_empty else R.string.profile_following_empty
    ProfileTab.FRIENDS -> R.string.profile_friends_empty
    ProfileTab.TAGGED -> R.string.profile_tagged_empty
    ProfileTab.COLLECTIONS -> if (isOwn) R.string.profile_own_collections_empty else R.string.profile_collections_empty
}
