package app.pubky.profile

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.compose.LocalOwnPosts
import app.pubky.home.CaptionStyle
import app.pubky.home.HomeTimelineState
import app.pubky.home.HomeTimelineViewModel
import app.pubky.home.LabelStyle
import app.pubky.home.LoadPhase
import app.pubky.home.MentionNames
import app.pubky.home.NameStyle
import app.pubky.home.PostCard
import app.pubky.home.PostText
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.RefreshableList
import app.pubky.home.SpinnerRow
import app.pubky.home.TagChips
import app.pubky.home.Tags
import app.pubky.home.messageFor
import app.pubky.home.rememberLinkActions
import app.pubky.home.rememberPostLinkHandler
import app.pubky.home.shortPubky
import app.pubky.navigation.LocalExternalLinks
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusUser
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.posttext.PostTextCache
import app.pubky.preferences.LocalViewerPreferences
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.settings.SettingsTags
import app.pubky.social.LocalTagging
import app.pubky.social.TagTarget
import app.pubky.ui.Avatar
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.SectionLabel
import app.pubky.ui.TestTags
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The first tab (iOS `ProfileOverviewView`): the header, "Tagged as", the links and the latest posts in one scroll. The
 * posts are the Posts tab's own list, [posts]; paging on is done there.
 */
@Composable
internal fun ProfileOverview(
    state: ProfileState,
    holder: ProfileViewModel,
    posts: HomeTimelineViewModel,
    viewer: String,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    /** Null where nobody is signed in to sign out. */
    signOut: (() -> Unit)?,
    /** Null where the profile cannot be changed. */
    edit: (() -> Unit)?,
) {
    val isOwn = holder.pubky == viewer
    val editOwn = edit.takeIf { isOwn }
    val loaded by posts.state.collectAsStateWithLifecycle()
    LaunchedEffect(posts) { posts.onAppear() }
    val own = LocalOwnPosts.current
    LaunchedEffect(own, loaded.posts) { own?.reconcile(loaded.posts) }
    // With what the viewer has just published on top, and without what they deleted.
    val listed = own?.listed(loaded.filter, loaded.posts) ?: loaded.posts
    val timeline = if (listed === loaded.posts) loaded else loaded.copy(posts = listed)
    val listState = rememberLazyListState()
    // A list shown before its rows are in would lose the position it was restored to, after process death.
    val restoring = remember { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
    val complete = state.phase is LoadPhase.Failed ||
        (state.user != null && (timeline.phase == LoadPhase.Loaded || timeline.phase is LoadPhase.Failed))
    if (restoring && !complete) {
        SpinnerRow(Modifier.padding(top = Spacing.s6))
        return
    }
    val now = remember(timeline.generation, timeline.posts.size) { System.currentTimeMillis() }
    RefreshableList(
        refresh = {
            holder.refresh().join()
            posts.refresh().join()
        },
    ) { refreshAction ->
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(start = Spacing.s4, end = Spacing.s4, top = Spacing.s6, bottom = Spacing.s8),
            modifier = Modifier
                .fillMaxSize()
                .testTag(TestTags.PROFILE_OVERVIEW)
                .semantics { customActions = listOf(refreshAction) },
        ) {
            val user = state.user
            val phase = state.phase
            when {
                user != null -> {
                    item(key = "header") { ProfileHeader(user, isOwn, posts.mentionNames, openPost, openProfile, signOut, editOwn) }
                    item(key = "tagged") { TaggedAs(user) { holder.select(ProfileTab.TAGGED) } }
                    item(key = "links") { Links(user, openPost, openProfile, editOwn) }
                    latestPosts(user, isOwn, timeline, now, seeAll = { holder.select(ProfileTab.POSTS) }) { post ->
                        PostCard(post, viewer, now, mentionNames = posts.mentionNames, openPost = openPost, openProfile = openProfile)
                    }
                }
                phase is LoadPhase.Failed -> item(key = "error") { FailedProfile(phase.error, signOut.takeIf { isOwn }) { holder.refresh() } }
                else -> item(key = "loading") { SpinnerRow() }
            }
        }
    }
}

/** iOS: the message and Retry, at the top, and for the viewer Sign out; an unknown pubky says "This content isn't available.". */
@Composable
private fun FailedProfile(error: NexusException, signOut: (() -> Unit)?, retry: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.s2).testTag(TestTags.PROFILE_ERROR),
    ) {
        Text(
            text = stringResource(messageFor(error)),
            style = CaptionStyle,
            color = PubkyColors.MutedForeground,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        PubkyButton(
            text = stringResource(R.string.home_retry),
            onClick = retry,
            variant = PubkyButtonVariant.Outline,
            size = PubkyButtonSize.Small,
            fullWidth = false,
            modifier = Modifier.testTag(TestTags.PROFILE_RETRY),
        )
        if (signOut != null) {
            PubkyButton(
                text = stringResource(R.string.profile_sign_out),
                onClick = signOut,
                variant = PubkyButtonVariant.Outline,
                size = PubkyButtonSize.Small,
                fullWidth = false,
                modifier = Modifier.testTag(TestTags.PROFILE_SIGN_OUT),
            )
        }
    }
}

/**
 * iOS `ProfileHeaderView`: the avatar, the name, the short pubky and the follower count,
 * whether they follow the viewer, the bio, the pills that copy the pubky, share the profile, follow and mute them, and the
 * status. The viewer's own has Edit profile and Sign out in the place of Follow and Mute, and a button for the status where it can be changed.
 */
@Composable
private fun ProfileHeader(
    user: NexusUser,
    isOwn: Boolean,
    mentionNames: MentionNames,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
    signOut: (() -> Unit)?,
    edit: (() -> Unit)?,
) {
    val details = user.details
    val large = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        Sharing(large, Spacing.s4) {
            Avatar(name = details.name.trim().ifEmpty { null }, size = 64.dp, user = details, modifier = Modifier.testTag(TestTags.PROFILE_AVATAR))
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s1)) {
                Text(
                    text = shownName(details),
                    style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 32.sp),
                    color = PubkyColors.Foreground,
                    maxLines = if (large) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag(TestTags.PROFILE_NAME),
                )
                PubkyAndFollowers(large) {
                    val spokenPubky = stringResource(R.string.profile_a11y_pubky, details.id)
                    Text(
                        text = shortPubky(details.id).uppercase(Locale.ROOT),
                        style = LabelStyle,
                        color = PubkyColors.MutedForeground,
                        modifier = Modifier.testTag(TestTags.PROFILE_PUBKY).semantics { contentDescription = spokenPubky },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s1)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_users_round),
                            contentDescription = null,
                            tint = PubkyColors.MutedForeground,
                            modifier = Modifier.size(16.dp),
                        )
                        SectionLabel(
                            pluralStringResource(R.plurals.profile_followers, user.counts.followers.toInt(), user.counts.followers),
                            Modifier.testTag(TestTags.PROFILE_FOLLOWERS),
                        )
                    }
                }
                if (!isOwn && user.relationship.followedBy) SectionLabel(stringResource(R.string.profile_follows_you))
            }
        }
        if (details.bio.isNotEmpty()) Bio(details.bio, mentionNames, openPost, openProfile)
        Pills(details.id, large)
        if (!isOwn) {
            Sharing(large, Spacing.s3) { pill ->
                FollowPill(user, pill)
                MutePill(details.id, pill)
            }
        } else if (edit != null || signOut != null) {
            Sharing(large, Spacing.s3) { pill ->
                if (edit != null) HeaderPill(R.string.edit_profile_title, R.drawable.ic_pencil, edit, pill.testTag(TestTags.PROFILE_EDIT))
                if (signOut != null) HeaderPill(R.string.profile_sign_out, R.drawable.ic_log_out, signOut, pill.testTag(TestTags.PROFILE_SIGN_OUT))
            }
        }
        val own = LocalOwnProfile.current
        if (isOwn && own != null) StatusPicker(own.status, details) else StatusLine(details.status)
    }
}

/** Beside each other where both fit on one line, else the followers under the pubky, as always at the large font sizes. */
@Composable
private fun PubkyAndFollowers(stacked: Boolean, content: @Composable () -> Unit) {
    if (stacked) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) { content() }
    } else {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
            verticalArrangement = Arrangement.spacedBy(Spacing.s1),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) { content() }
    }
}

@Composable
private fun StatusLine(status: String?) {
    val line = ProfileStatus.line(status) ?: return
    val words = line.words()
    Text(
        text = if (line.emoji.isEmpty()) words else "${line.emoji} $words",
        style = NameStyle,
        color = PubkyColors.Foreground,
        modifier = Modifier.padding(vertical = Spacing.s1),
    )
}

/** Only where the viewer's mutes are known and can be written. */
@Composable
private fun MutePill(pubky: String, modifier: Modifier) {
    val preferences = LocalViewerPreferences.current ?: return
    val state by preferences.state.collectAsStateWithLifecycle()
    val isMuted = pubky in ((state as? ViewerPreferencesState.Known)?.mutedAuthors ?: return)
    HeaderPill(
        if (isMuted) R.string.unmute else R.string.mute,
        R.drawable.ic_megaphone_off,
        { preferences.setMuted(pubky, !isMuted) },
        modifier.testTag(SettingsTags.PROFILE_MUTE),
    )
}

@Composable
private fun HeaderPill(@StringRes text: Int, @DrawableRes icon: Int, onClick: () -> Unit, modifier: Modifier) = PubkyButton(
    text = stringResource(text),
    onClick = onClick,
    variant = PubkyButtonVariant.Secondary,
    size = PubkyButtonSize.Small,
    icon = icon,
    labelStyle = PillLabel,
    modifier = modifier,
)

/** Its links are its own actions, as a card's are the card's. */
@Composable
private fun Bio(
    bio: String,
    mentionNames: MentionNames,
    openPost: (PostLink.Post) -> Unit,
    openProfile: (PostLink.Profile) -> Unit,
) {
    val text = remember(bio) { PostTextCache.shared.text(bio) }
    val links = rememberPostLinkHandler(openPost, openProfile)
    val actions = rememberLinkActions(listOf(text), links, mentionNames)
    PostText(
        text = text,
        mentionNames = mentionNames,
        links = links,
        maxLines = 8,
        modifier = Modifier.testTag(TestTags.PROFILE_BIO).semantics { if (actions.isNotEmpty()) customActions = actions },
    )
}

@Composable
private fun Pills(pubky: String, large: Boolean) {
    val context = LocalContext.current
    val share = stringResource(R.string.profile_share_link)
    Sharing(large, Spacing.s2) { pill ->
        CopyPubkyPill(pubky, pill.testTag(TestTags.PROFILE_COPY))
        PubkyButton(
            text = stringResource(R.string.profile_link),
            onClick = { context.share("https://pubky.app/profile/$pubky") },
            variant = PubkyButtonVariant.Secondary,
            size = PubkyButtonSize.Small,
            icon = R.drawable.ic_link,
            labelStyle = PillLabel,
            modifier = pill.testTag(TestTags.PROFILE_SHARE).semantics { contentDescription = share },
        )
    }
}

/** The short pubky, which copies the whole one and says so for a moment. */
@Composable
internal fun CopyPubkyPill(pubky: String, modifier: Modifier, fullWidth: Boolean = true) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    val copy = stringResource(if (copied) R.string.profile_copied else R.string.profile_copy_pubky)
    PubkyButton(
        text = if (copied) stringResource(R.string.profile_copied) else shortPubky(pubky).uppercase(Locale.ROOT),
        onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, "pubky$pubky")))
                copied = true
                delay(COPIED_MILLIS)
                copied = false
            }
        },
        variant = PubkyButtonVariant.Secondary,
        size = PubkyButtonSize.Small,
        fullWidth = fullWidth,
        icon = R.drawable.ic_key_round,
        labelStyle = PillLabel,
        modifier = modifier.semantics {
            contentDescription = copy
            liveRegion = LiveRegionMode.Polite
        },
    )
}

/** iOS `AdaptiveStack`: side by side, or one under the other at the large font sizes. [content] gets a child's equal share. */
@Composable
internal fun Sharing(stacked: Boolean, spacing: Dp, content: @Composable (share: Modifier) -> Unit) {
    if (stacked) {
        Column(verticalArrangement = Arrangement.spacedBy(spacing)) { content(Modifier) }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(spacing), verticalAlignment = Alignment.CenterVertically) {
            content(Modifier.weight(1f))
        }
    }
}

/** The tags the user view carries, as labels: adding one is a write, and their feeds do not exist yet. */
@Composable
private fun TaggedAs(user: NexusUser, seeAll: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3), modifier = Modifier.padding(top = Spacing.s6)) {
        SectionTitle(stringResource(R.string.profile_tagged_as))
        val tagging = LocalTagging.current
        if (tagging != null) {
            TagChips(tagging, TagTarget(user.details.id), user.tags, isPartOfCard = false, limit = TAGS_SHOWN)
        } else if (user.tags.isEmpty()) {
            Text(stringResource(R.string.profile_tagged_empty_title), style = MediumBody, color = PubkyColors.MutedForeground)
        } else {
            Tags(user.tags.take(TAGS_SHOWN))
        }
        if (user.tags.isNotEmpty()) {
            PubkyButton(
                text = stringResource(R.string.profile_see_all),
                onClick = seeAll,
                variant = PubkyButtonVariant.Outline,
                size = PubkyButtonSize.Small,
                icon = R.drawable.ic_tag,
                modifier = Modifier.testTag(TestTags.PROFILE_SEE_ALL_TAGS),
            )
        }
    }
}

@Composable
private fun Links(user: NexusUser, openPost: (PostLink.Post) -> Unit, openProfile: (PostLink.Profile) -> Unit, add: (() -> Unit)?) {
    val context = LocalContext.current
    val external = LocalExternalLinks.current
    val links = remember(user.details.links) { ProfileLink.of(user.details.links) }
    Column(modifier = Modifier.padding(top = Spacing.s6)) {
        SectionTitle(stringResource(R.string.profile_links))
        if (links.isEmpty()) {
            Text(
                text = stringResource(R.string.profile_links_empty),
                style = MediumBody,
                color = PubkyColors.MutedForeground,
                modifier = Modifier.padding(top = Spacing.s2).testTag(TestTags.PROFILE_LINKS_EMPTY),
            )
        }
        links.forEachIndexed { position, link ->
            LinkRow(link.title, Modifier.testTag(TestTags.profileLink(position))) {
                when (val target = link.target) {
                    is ProfileLink.Target.Screen -> when (val screen = target.link) {
                        is PostLink.Post -> openPost(screen)
                        is PostLink.Profile -> openProfile(screen)
                        is PostLink.Tag, is PostLink.External -> Unit
                    }
                    is ProfileLink.Target.Web -> external.openFromProfile(target.url)
                    is ProfileLink.Target.Mail -> context.startOrSay(Intent(Intent.ACTION_SENDTO, target.address.toUri()))
                    is ProfileLink.Target.Phone -> context.startOrSay(Intent(Intent.ACTION_DIAL, target.address.toUri()))
                }
            }
        }
        if (add != null) {
            PubkyButton(
                text = stringResource(R.string.profile_add_link),
                onClick = add,
                variant = PubkyButtonVariant.Outline,
                size = PubkyButtonSize.Small,
                icon = R.drawable.ic_link,
                modifier = Modifier.padding(top = Spacing.s2).testTag(TestTags.PROFILE_ADD_LINK),
            )
        }
    }
}

@Composable
private fun LinkRow(title: String, modifier: Modifier, open: () -> Unit) {
    val spoken = stringResource(R.string.profile_a11y_open_link, title)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = open)
            .heightIn(min = 48.dp)
            .semantics { contentDescription = spoken },
    ) {
        Icon(painterResource(R.drawable.ic_link), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
        Text(
            text = title,
            style = MediumBody,
            color = PubkyColors.SecondaryForeground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).clearAndSetSemantics {},
        )
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = PubkyColors.MutedForeground,
            modifier = Modifier.size(16.dp),
        )
    }
}

/** "Posts by {name} (n)", the posts loaded so far, and "See all posts" while there are more. */
private fun LazyListScope.latestPosts(
    user: NexusUser,
    isOwn: Boolean,
    timeline: HomeTimelineState,
    now: Long,
    seeAll: () -> Unit,
    card: @Composable (TimelinePost) -> Unit,
) {
    item(key = "posts") {
        val title = stringResource(R.string.profile_posts_by, shownName(user.details))
        SectionTitle(withCount(title, user.counts.posts), Modifier.padding(top = Spacing.s6))
    }
    when (val phase = timeline.phase) {
        LoadPhase.Idle, LoadPhase.Loading -> item(key = "postsStatus") { SpinnerRow() }
        is LoadPhase.Failed -> item(key = "postsStatus") {
            Text(
                text = stringResource(messageFor(phase.error)),
                style = CaptionStyle,
                color = PubkyColors.MutedForeground,
                modifier = Modifier.padding(top = Spacing.s3).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        LoadPhase.Loaded -> if (timeline.posts.isEmpty()) {
            item(key = "postsStatus") {
                Text(
                    text = stringResource(ProfileTab.POSTS.emptyDetailRes(isOwn)),
                    style = MaterialTheme.typography.bodyLarge,
                    color = PubkyColors.MutedForeground,
                    modifier = Modifier.padding(top = Spacing.s3).testTag(TestTags.PROFILE_POSTS_EMPTY),
                )
            }
        } else {
            items(timeline.posts, key = { it.id }, contentType = { "post" }) { post ->
                Box(Modifier.padding(top = Spacing.s3)) { card(post) }
            }
            if (!timeline.reachedEnd) {
                item(key = "seeAll") {
                    PubkyButton(
                        text = stringResource(R.string.profile_see_all_posts),
                        onClick = seeAll,
                        variant = PubkyButtonVariant.Outline,
                        size = PubkyButtonSize.Small,
                        modifier = Modifier.padding(top = Spacing.s3).testTag(TestTags.PROFILE_SEE_ALL_POSTS),
                    )
                }
            }
        }
    }
}

private fun Context.share(text: String) =
    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))

private fun Context.startOrSay(intent: Intent) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.post_link_no_browser, Toast.LENGTH_SHORT).show()
    }
}

private const val TAGS_SHOWN = 6
private const val COPIED_MILLIS = 1_500L

/** `text-xs/bold`: iOS's `HeaderPill`, smaller than the label of its other buttons. */
internal val PillLabel = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 12.sp, lineHeight = 16.sp)

/** `text-base/medium`. */
internal val MediumBody = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 24.sp)
