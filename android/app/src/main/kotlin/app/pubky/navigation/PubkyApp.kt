package app.pubky.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.navigation
import androidx.navigation.compose.rememberNavController
import app.pubky.AppContainer
import app.pubky.Feed
import app.pubky.R
import app.pubky.bookmarks.BookmarkBanner
import app.pubky.bookmarks.BookmarksScreen
import app.pubky.bookmarks.LocalBookmarks
import app.pubky.bookmarks.SaveSheet
import app.pubky.collections.CollectionDeletion
import app.pubky.collections.CollectionsRoute
import app.pubky.collections.LocalCollectionCuration
import app.pubky.collections.NewCollectionSheet
import app.pubky.compose.ComposeContext
import app.pubky.compose.Composer
import app.pubky.compose.Composers
import app.pubky.compose.DeletionConfirmation
import app.pubky.compose.LocalOwnPosts
import app.pubky.compose.ProfileErrorBanner
import app.pubky.compose.PublishNoticeBanner
import app.pubky.deletion.DeleteAccountSheet
import app.pubky.compose.TagErrorBanner
import app.pubky.compose.WriteErrorBanner
import app.pubky.home.ComposerActions
import app.pubky.home.HomeScreen
import app.pubky.home.HomeTimelineRoute
import app.pubky.home.HomeUiState
import app.pubky.home.LocalOpenTag
import app.pubky.home.LocalPostActions
import app.pubky.home.homeTimelineHolder
import app.pubky.home.link
import app.pubky.hot.HotRoute
import app.pubky.media.LocalMediaViewer
import app.pubky.media.MediaViewer
import app.pubky.media.MediaViewerHolder
import app.pubky.moderation.LocalProtections
import app.pubky.notifications.LocalNotifications
import app.pubky.notifications.NotificationsHost
import app.pubky.notifications.newNotifications
import app.pubky.onboarding.WelcomeSheet
import app.pubky.pictures.LocalPictures
import app.pubky.post.PostDetailRoute
import app.pubky.posttext.PostLink
import app.pubky.preferences.LocalViewerPreferences
import app.pubky.profile.EditProfileRoute as EditProfileScreen
import app.pubky.profile.LocalOwnProfile
import app.pubky.profile.UserProfileRoute
import app.pubky.search.SearchRoute
import app.pubky.settings.PreferencesErrorBanner
import app.pubky.settings.SettingsRoute
import app.pubky.social.LocalFollows
import app.pubky.social.LocalTagging
import app.pubky.support.LocalSupport
import app.pubky.support.SupportForms
import app.pubky.ui.Announcements
import app.pubky.ui.Announcer
import app.pubky.ui.LocalAnnouncer
import app.pubky.ui.PlaceholderScreen
import app.pubky.ui.PubkyBottomBar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.viewerInBar

/** The shell of a build whose [container] has the feed, or none. */
@Composable
fun PubkyApp(container: AppContainer, navController: NavHostController = rememberNavController()) =
    PubkyApp(container.feed(LocalContext.current), navController, container.homeUiState())

/**
 * The app's shell: one [NavHost] with a graph per [TopLevelDestination], and the bottom bar under it.
 *
 * - Selecting a destination keeps the start destination (Home) under it and saves the back stack it leaves, so each
 *   destination comes back as it was left; selecting the one already shown returns to its first screen, as a bottom
 *   bar tap does on iOS.
 * - System back pops the current destination's stack, then returns to Home, then leaves the app.
 * - The navigation controller saves its state in the activity's saved state: rotation and process death restore the
 *   selected destination and every saved back stack. Routes carry no account or content data, only the public address
 *   of an open post ([PostRoute]) or profile ([ProfileRoute]), or the tag a search was opened with ([TagRoute]); Navigation and Compose also save their own UI state there, such as a screen's scroll
 *   position.
 * - Edge to edge: the scaffold pads the content for the status bar and cutouts, and the bottom bar pads itself for
 *   the system navigation bar.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PubkyApp(
    /** Null shows the app's name on Home. */
    feed: Feed?,
    navController: NavHostController = rememberNavController(),
    withoutFeed: HomeUiState = HomeUiState(R.string.app_name),
    /** Null shows no way to write. */
    composers: Composers? = feed?.composers,
    /** Null where nobody is signed in to sign out. */
    signOut: (() -> Unit)? = null,
) {
    val backStackEntry by navController.currentBackStackEntryAsState()
    val selected = TopLevelDestination.containing(
        backStackEntry?.destination?.hierarchy?.map { it.route } ?: emptySequence(),
    )
    val reader = feed?.reader
    val viewer = reader?.viewer
    // One function each for the life of the controller, so the cards they are handed to are not redrawn for them.
    val openPost: (PostLink.Post) -> Unit = remember(navController) { { navController.openPost(it) } }
    val openProfile: (PostLink.Profile) -> Unit = remember(navController, viewer) { { navController.openProfile(it, viewer) } }
    val openTag: (String) -> Unit = remember(navController) { { navController.openTag(it) } }
    // One account's pictures never stay open over another's feed.
    val mediaViewer = viewModel(key = "mediaViewer:${reader?.viewer}") { MediaViewerHolder() }
    val postActions = remember(feed, composers) { if (feed == null || composers == null) null else ComposerActions(composers, feed.ownPosts, feed.reader, leave = navController::closePost) }
    val announcer = remember { Announcer() }
    val ownProfile = composers?.profile
    val bookmarks = composers?.bookmarks
    val collections = composers?.collections
    val accountDeletion = composers?.accountDeletion
    // Who cannot write has nothing to change them with.
    val preferences = feed?.preferences?.takeIf { composers != null }
    val editProfile: (() -> Unit)? = remember(navController, ownProfile) { if (ownProfile == null) null else ({ navController.openEditProfile() }) }
    CompositionLocalProvider(
        LocalPictures provides feed?.pictures,
        LocalProtections provides (feed?.protections ?: LocalProtections.current),
        LocalMediaViewer provides mediaViewer,
        LocalOwnPosts provides feed?.ownPosts,
        LocalPostActions provides postActions,
        LocalFollows provides composers?.follows,
        LocalTagging provides composers?.tagging,
        LocalBookmarks provides bookmarks,
        LocalCollectionCuration provides collections,
        LocalOwnProfile provides composers?.profile,
        LocalSupport provides composers?.support,
        LocalViewerPreferences provides preferences,
        LocalNotifications provides feed?.notifications,
        LocalAnnouncer provides announcer,
        LocalOpenTag provides openTag.takeIf { feed != null },
    ) {
        composers?.let {
            ComposerHost(it)
            DeletionConfirmation(it)
        }
        bookmarks?.let { SaveSheet(it, collections) }
        collections?.let {
            CollectionDeletion(it, leave = navController::closePost)
            NewCollectionSheet(it, open = openPost)
        }
        accountDeletion?.let { DeleteAccountSheet(it) }
        feed?.notifications?.let { NotificationsHost(it) }
        feed?.let { WelcomeSheet(it.arrival, it.reader.viewer) }
        mediaViewer.shown?.let { MediaViewer(it, close = mediaViewer::close, turnedTo = mediaViewer::turnedTo) }
        ExternalLinkGate {
            composers?.support?.let { SupportForms(it) }
            Scaffold(
                // Tags double as resource IDs, so UI Automator finds what Compose tests find.
                modifier = Modifier.semantics { testTagsAsResourceId = true },
                containerColor = PubkyColors.Background,
                bottomBar = {
                    PubkyBottomBar(
                        selected = selected,
                        onSelect = { navController.select(it, alreadySelected = it == selected) },
                        newNotifications = newNotifications(feed?.notifications),
                        viewer = viewerInBar(reader, selected),
                    )
                },
            ) { padding ->
                NavHost(
                    navController = navController,
                    startDestination = TopLevelDestination.Start.graphRoute,
                    // Above the keyboard too, which a field for a tag brings up.
                    modifier = Modifier.padding(padding).consumeWindowInsets(padding).imePadding(),
                ) {
                    TopLevelDestination.entries.forEach { destination ->
                        navigation(startDestination = destination.startRoute, route = destination.graphRoute) {
                            composable(destination.startRoute) {
                                when {
                                    // The app's name only without a feed, as in a test's empty container: no build's shell is without one.
                                    destination == TopLevelDestination.Home && reader == null -> HomeScreen(state = withoutFeed)
                                    destination == TopLevelDestination.Home && feed != null && reader != null ->
                                        HomeTimelineRoute(
                                            reader, openPost, openProfile,
                                            compose = composers?.let { { it.start(ComposeContext.Post) } },
                                            filter = feed.arrival.homeFilter,
                                            savedFeeds = feed.savedFeeds,
                                            canEditFeeds = composers != null,
                                        )
                                    destination == TopLevelDestination.Hot && reader != null ->
                                        HotRoute(reader, openPost, openProfile, openTag)
                                    destination == TopLevelDestination.Search && feed != null ->
                                        SearchRoute(feed.reader, feed.recentSearches, openPost, openProfile)
                                    destination == TopLevelDestination.Profile && reader != null ->
                                        UserProfileRoute(reader, reader.viewer, openPost, openProfile, back = null, signOut = signOut, edit = editProfile)
                                    destination == TopLevelDestination.Settings && reader != null && preferences != null ->
                                        SettingsRoute(preferences, reader, openProfile, signOut, editProfile, accountDeletion?.let { it::open })
                                    destination == TopLevelDestination.Collections && reader != null && bookmarks != null ->
                                        CollectionsRoute(reader, bookmarks, collections, navController::openBookmarks, openPost, openProfile)
                                    else -> PlaceholderScreen(titleRes = destination.labelRes, testTag = destination.screenTag)
                                }
                            }
                            if (destination in OPENERS && feed != null && reader != null) {
                                composable(TagRoute.patternIn(destination)) { entry ->
                                    val label = TagRoute.label(entry.arguments) ?: return@composable
                                    SearchRoute(feed.reader, feed.recentSearches, openPost, openProfile, initialTag = label, back = { navController.back(entry) })
                                }
                                composable(PostRoute.patternIn(destination)) { entry ->
                                    val post = PostRoute.post(entry.arguments) ?: return@composable
                                    // Home is always under every other screen; as on iOS, a post it has loaded shows at once.
                                    val home = remember(entry) { navController.getBackStackEntry(TopLevelDestination.Home.startRoute) }
                                    val timeline = homeTimelineHolder(reader, home, feed.arrival.homeFilter)
                                    PostDetailRoute(
                                        reader = reader,
                                        post = post,
                                        seed = { timeline.state.value.posts.firstOrNull { it.link == post } },
                                        openPost = openPost,
                                        openProfile = openProfile,
                                        back = { navController.back(entry) },
                                    )
                                }
                                composable(ProfileRoute.patternIn(destination)) { entry ->
                                    val profile = ProfileRoute.profile(entry.arguments) ?: return@composable
                                    UserProfileRoute(
                                        reader = reader,
                                        pubky = profile.pubky,
                                        openPost = openPost,
                                        openProfile = openProfile,
                                        back = { navController.back(entry) },
                                        signOut = signOut,
                                        edit = editProfile,
                                    )
                                }
                                if (destination == TopLevelDestination.Collections) {
                                    composable(BookmarksRoute.PATTERN) { entry ->
                                        if (bookmarks != null) BookmarksScreen(reader, bookmarks, openPost, openProfile, back = { navController.back(entry) })
                                    }
                                }
                                composable(EditProfileRoute.of(destination)) { entry ->
                                    if (ownProfile != null) EditProfileScreen(ownProfile, reader.viewer, back = { navController.back(entry) })
                                }
                            }
                        }
                    }
                }
                Box(Modifier.padding(padding)) { Announcements(announcer) }
                if (ownProfile != null) {
                    LaunchedEffect(ownProfile, ownProfile.showsSaved) {
                        if (ownProfile.showsSaved) {
                            navController.showOwnProfile()
                            ownProfile.hasBeenShown()
                        }
                    }
                }
                val follows = composers?.follows
                val tags = composers?.tagging?.own
                val deleted = feed?.ownPosts?.deleted
                val unfollowed = follows?.lastError
                val untagged = tags?.lastError
                val undeleted = deleted?.lastError
                val unsaved = preferences?.failure?.collectAsStateWithLifecycle()?.value
                val unchanged = ownProfile?.lastError
                val followed = bookmarks?.followNotice
                // One at a time, in iOS's order: the next has its time after it, and the notice last.
                if (unfollowed != null) {
                    WriteErrorBanner(unfollowed, follows::dismissError, Modifier.padding(padding))
                } else if (untagged != null) {
                    TagErrorBanner(untagged, tags::dismissError, Modifier.padding(padding))
                } else if (undeleted != null) {
                    WriteErrorBanner(undeleted, deleted::dismissError, Modifier.padding(padding))
                } else if (unsaved != null) {
                    PreferencesErrorBanner(unsaved, preferences::dismissFailure, Modifier.padding(padding))
                } else if (unchanged != null) {
                    ProfileErrorBanner(unchanged, ownProfile::dismissError, Modifier.padding(padding))
                } else if (followed != null) {
                    BookmarkBanner(followed, { bookmarks.dismissFollowNotice(followed) }, Modifier.padding(padding).testTag(TestTags.FOLLOW_NOTICE))
                } else {
                    val savedFeeds = feed?.savedFeeds
                    (composers?.notice ?: savedFeeds?.notice)?.let { notice ->
                        PublishNoticeBanner(notice, backStackEntry?.openPost, view = openPost, dismiss = {
                            composers?.dismiss(notice)
                            savedFeeds?.dismiss(notice)
                        }, Modifier.padding(padding))
                    }
                }
            }
        }
    }
}

/** The composer of [composers] over the app: the one open, or the one whose draft the last process left. */
@Composable
private fun ComposerHost(composers: Composers) {
    LaunchedEffect(composers) { composers.restore() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { composers.saveDraft() }
    val coordinator = LocalPictures.current?.players?.coordinator
    composers.open?.let { model ->
        key(model) {
            // What plays in a card would sound on behind the composer, with no control in sight.
            LaunchedEffect(coordinator) { coordinator?.pause() }
            Composer(model, close = composers::close)
        }
    }
}

internal fun NavHostController.select(destination: TopLevelDestination, alreadySelected: Boolean) {
    if (alreadySelected) {
        popBackStack(destination.startRoute, inclusive = false)
        return
    }
    navigate(destination.graphRoute) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
