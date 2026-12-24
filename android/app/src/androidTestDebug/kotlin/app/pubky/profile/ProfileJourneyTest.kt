package app.pubky.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.home.RowKey
import app.pubky.home.assertShownWhole
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.openProfile
import app.pubky.posttext.PostLink
import app.pubky.ui.ListTags
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Reading profiles on the debug build's synthetic Nexus (no network): R7's journey, going between posts and profiles and
 * back, and a recreation on a tab other than the first. Debug-only, as `HomeFeedJourneyTest`.
 */
@RunWith(AndroidJUnit4::class)
class ProfileJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "profile-journey-${UUID.randomUUID()}")
    private val ada = SyntheticNexus.ADA
    private val adaPost = SyntheticNexus.compositeId(ada, 1)

    @After
    fun deleteCache() {
        cacheRoot.deleteRecursively()
    }

    @Test
    fun everyTabListsWhatItCountsAndAnUnknownPubkySaysSo() {
        val nexus = nexus(failListPages = setOf(1))
        compose.setContent { PubkyTheme { PubkyApp(container = container(nexus)) } }
        // The profile fails to load once.
        nexus.script.profilesToFail.set(1)
        show(TestTags.HOME_LIST, adaPost)
        authorOf(TestTags.HOME_LIST, adaPost).performClick()
        waitFor { exists(TestTags.PROFILE_ERROR) }
        compose.onNodeWithTag(TestTags.PROFILE_RETRY).performClick()
        waitForProfile(ada.name)
        tab(ProfileTab.OVERVIEW).assertIsSelected().assertContentDescriptionEquals(context.getString(R.string.profile_title))

        val people = mapOf(
            ProfileTab.FOLLOWERS to nexus.peopleIds(ada, "followers"),
            ProfileTab.FOLLOWING to nexus.peopleIds(ada, "following"),
            ProfileTab.FRIENDS to nexus.peopleIds(ada, "friends"),
        )
        val posts = mapOf(
            ProfileTab.POSTS to nexus.authorIds(ada),
            ProfileTab.REPLIES to nexus.authorIds(ada, "author_replies"),
            ProfileTab.COLLECTIONS to nexus.authorIds(ada, kind = "collection"),
        )
        for ((tab, ids) in posts + people) {
            open(tab, ids.size)
            readThrough(tab, ids)
        }
        assertEquals("the second page of followers failed once", 3, nexus.script.listPageRequests.get())

        open(ProfileTab.TAGGED, SyntheticNexus.ADA_TAGS)
        val labels = (1..SyntheticNexus.ADA_TAGS).map { "trait-%02d".format(Locale.ROOT, it) }
        readThrough(ProfileTab.TAGGED, labels)
        // Someone who applied a tag opens their own profile.
        list(ProfileTab.TAGGED).performScrollToKey(labels.first())
        val tagger = people.getValue(ProfileTab.FOLLOWERS).first { exists(TestTags.tagger(labels.first(), it)) }
        compose.onNodeWithTag(TestTags.tagger(labels.first(), tagger)).performClick()
        waitFor { nexus.requests.any { it.url.contains("v1/user/$tagger?") } }
        back()
        tab(ProfileTab.TAGGED).assertIsSelected()
        back()

        // Someone Nexus does not know: the error, and what they posted.
        val unknown = SyntheticNexus.UNINDEXED
        val unknownPost = SyntheticNexus.compositeId(unknown, 7)
        show(TestTags.HOME_LIST, unknownPost)
        authorOf(TestTags.HOME_LIST, unknownPost).performClick()
        waitFor { exists(TestTags.PROFILE_ERROR) }
        tab(ProfileTab.POSTS).performScrollTo().performClick()
        waitFor { hasKey(tags(ProfileTab.POSTS).list, unknownPost) }
    }

    @Test
    fun aProfileWithNothingInItSaysSoInEveryTab() {
        val nexus = nexus()
        compose.setContent { PubkyTheme { PubkyApp(container = container(nexus)) } }
        val post = SyntheticNexus.compositeId(SyntheticNexus.NAMELESS, 6)
        show(TestTags.HOME_LIST, post)
        authorOf(TestTags.HOME_LIST, post).performClick()
        waitForProfile(context.getString(R.string.post_unnamed))
        compose.onNodeWithTag(TestTags.PROFILE_OVERVIEW).performScrollToKey("links")
        compose.onNodeWithTag(TestTags.PROFILE_LINKS_EMPTY).assertIsDisplayed()
        for (tab in ProfileTab.shown(withNotifications = false) - ProfileTab.OVERVIEW - ProfileTab.POSTS) {
            open(tab, 0)
            waitFor { exists(tags(tab).empty) }
        }
    }

    @Test
    fun aPostItsAuthorAndAnotherPostOpenOnTopOfEachOtherAndEveryStepBackReturnsToItsPosition() {
        val nexus = nexus()
        compose.setContent { PubkyTheme { PubkyApp(container = container(nexus)) } }
        val first = SyntheticNexus.compositeId(ada, SyntheticNexus.LONG_THREAD_POST)
        val homeTop = show(TestTags.HOME_LIST, first)
        cardIn(TestTags.HOME_LIST, first).performClick()
        waitFor { hasKey(TestTags.POST_DETAIL_LIST, nexus.replyIds(first)[0]) }

        // The author of the open post, then a post from their Posts tab.
        authorOf(TestTags.POST_DETAIL_LIST, first).performClick()
        waitForProfile(ada.name)
        val posts = nexus.authorIds(ada)
        tab(ProfileTab.POSTS).performScrollTo().performClick()
        // One whose text is plain and that has nothing attached: a tap in the middle of a card can land on a mention or a Play button.
        val second = posts.first { it.substringAfter("SYNTHETIC").toInt() > PLAIN_FROM && nexus.filesOf(it).isEmpty() }
        val postsTop = show(tags(ProfileTab.POSTS).list, second)
        cardIn(tags(ProfileTab.POSTS).list, second).performClick()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_USER_PROFILE) }

        // Its author is the profile below: opened again on top, as on iOS, and a tap on them there opens nothing more.
        waitFor { exists(TestTags.postCard(second)) }
        authorOf(TestTags.POST_DETAIL_LIST, second).performClick()
        waitForProfile(ada.name)
        tab(ProfileTab.OVERVIEW).assertIsSelected()
        show(TestTags.PROFILE_OVERVIEW, posts[0])
        authorOf(TestTags.PROFILE_OVERVIEW, posts[0]).performClick()
        compose.waitForIdle()

        back()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_USER_PROFILE) }
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.SCREEN_USER_PROFILE) && !exists(TestTags.SCREEN_POST) }
        tab(ProfileTab.POSTS).assertIsSelected()
        assertEquals(postsTop, cardIn(tags(ProfileTab.POSTS).list, second).assertIsDisplayed().getBoundsInRoot().top)
        back()
        waitFor { exists(TestTags.SCREEN_POST) && !exists(TestTags.SCREEN_USER_PROFILE) }
        compose.onNodeWithTag(TestTags.POST_DETAIL_BACK).performClick()
        waitFor { exists(TestTags.SCREEN_HOME) && !exists(TestTags.SCREEN_POST) }
        assertEquals(homeTop, cardIn(TestTags.HOME_LIST, first).assertIsDisplayed().getBoundsInRoot().top)
    }

    @Test
    fun aPersonInAListAndAProfileLinkOpenThemAndBackReturnsToTheTabAndItsPosition() {
        val nexus = nexus()
        compose.setContent { PubkyTheme { PubkyApp(container = container(nexus)) } }
        show(TestTags.HOME_LIST, adaPost)
        authorOf(TestTags.HOME_LIST, adaPost).performClick()
        waitForProfile(ada.name)

        // The third link of hers that has a row: "A friend here", to Bo's profile.
        val link = TestTags.profileLink(2)
        compose.onNodeWithTag(TestTags.PROFILE_OVERVIEW).performScrollToKey("links")
        compose.waitForIdle()
        val linkTop = compose.onNodeWithTag(link).assertIsDisplayed().getBoundsInRoot().top
        compose.onNodeWithTag(link).assertContentDescriptionEquals(context.getString(R.string.profile_a11y_open_link, "A friend here"))
        compose.onNodeWithTag(link).performClick()
        waitForProfile(SyntheticNexus.BO.name)
        back()
        waitForProfileAgain(TestTags.PROFILE_OVERVIEW, link)
        tab(ProfileTab.OVERVIEW).assertIsSelected()
        assertEquals(linkTop, compose.onNodeWithTag(link).getBoundsInRoot().top)

        tab(ProfileTab.FOLLOWERS).performScrollTo().performClick()
        val follower = nexus.peopleIds(ada, "followers")[3]
        val list = tags(ProfileTab.FOLLOWERS).list
        waitFor { hasKey(list, follower) }
        compose.onNodeWithTag(list).performScrollToKey(follower)
        compose.waitForIdle()
        val card = TestTags.userCard(follower)
        val cardTop = compose.onNodeWithTag(card).assertIsDisplayed().getBoundsInRoot().top
        compose.onNodeWithTag(card).performClick()
        waitForProfile(SyntheticNexus.PEOPLE.first { it.id == follower }.name)
        back()
        waitForProfileAgain(list, card)
        tab(ProfileTab.FOLLOWERS).assertIsSelected()
        assertEquals(cardTop, compose.onNodeWithTag(card).getBoundsInRoot().top)
    }

    @Test
    fun bothPillsAreOneLineOnANarrowScreen() {
        val nexus = nexus()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp))) {
                PubkyTheme { PubkyApp(container = container(nexus)) }
            }
        }
        show(TestTags.HOME_LIST, adaPost)
        authorOf(TestTags.HOME_LIST, adaPost).performClick()
        waitForProfile(ada.name)
        val pills = listOf(TestTags.PROFILE_COPY, TestTags.PROFILE_SHARE).map { compose.onNodeWithTag(it) }
        for (pill in pills) {
            val layouts = mutableListOf<TextLayoutResult>()
            val action = pill.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action
            compose.runOnUiThread { action?.invoke(layouts) }
            assertEquals(1, layouts.single().lineCount)
        }
        val (copy, share) = pills.map { it.getBoundsInRoot().height.value }
        assertEquals(share, copy, 0.5f)
    }

    @Test
    fun theFollowerCountIsOneLineOnANarrowScreenAndWholeWordsAtTwiceTheTextSize() {
        val container = container(nexus())
        var fontScale by mutableStateOf(1f)
        compose.setContent {
            val sized = DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(fontScale)
            DeviceConfigurationOverride(sized) { PubkyTheme { PubkyApp(container = container) } }
        }
        show(TestTags.HOME_LIST, adaPost)
        authorOf(TestTags.HOME_LIST, adaPost).performClick()
        waitForProfile(ada.name)
        for (scale in listOf(1f, 2f)) {
            compose.runOnIdle { fontScale = scale }
            compose.waitForIdle()
            val followers = compose.onNodeWithTag(TestTags.PROFILE_FOLLOWERS).assertIsDisplayed().fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            compose.runOnUiThread { followers.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
            val label = layouts.single()
            if (scale == 1f) assertEquals(1, label.lineCount)
            for (line in 0 until label.lineCount - 1) {
                assertTrue("between words at $scale", label.layoutInput.text[label.getLineEnd(line) - 1].isWhitespace())
            }
            assertShownWhole(label)
            for (other in listOf(TestTags.PROFILE_AVATAR, TestTags.PROFILE_NAME, TestTags.PROFILE_PUBKY, TestTags.PROFILE_COPY)) {
                val bounds = compose.onNodeWithTag(other).fetchSemanticsNode().boundsInRoot
                assertFalse("$other at $scale", bounds.overlaps(followers.boundsInRoot))
            }
        }
    }

    @Test
    fun whatIsNotAPubkyOpensNoProfile() {
        val nexus = nexus()
        lateinit var navigation: NavHostController
        compose.setContent {
            navigation = rememberNavController()
            PubkyTheme { PubkyApp(container = container(nexus), navController = navigation) }
        }
        waitFor { hasKey(TestTags.HOME_LIST, adaPost) }
        val home = compose.runOnIdle { navigation.currentBackStackEntry }
        for (pubky in listOf("", "short", "network")) {
            compose.runOnIdle { navigation.openProfile(PostLink.Profile(pubky)) }
            assertEquals("\"$pubky\"", home, compose.runOnIdle { navigation.currentBackStackEntry })
        }
        compose.runOnIdle { navigation.openProfile(PostLink.Profile(ada.id)) }
        waitForProfile(ada.name)
    }

    /** Rotation as the app sees it: a new composition from saved state, over the navigation entries that live on. */
    @Test
    fun aRecreationKeepsTheProfileItsOpenTabAndEveryTabsPositionAndAsksForNothing() {
        val restoration = StateRestorationTester(compose)
        val nexus = nexus()
        val container = container(nexus)
        restoration.setContent { PubkyTheme { PubkyApp(container = container) } }
        show(TestTags.HOME_LIST, adaPost)
        authorOf(TestTags.HOME_LIST, adaPost).performClick()
        waitForProfile(ada.name)
        tab(ProfileTab.POSTS).performScrollTo().performClick()
        val post = nexus.authorIds(ada)[3]
        val postTop = show(tags(ProfileTab.POSTS).list, post)
        tab(ProfileTab.FOLLOWERS).performScrollTo().performClick()
        val follower = nexus.peopleIds(ada, "followers")[1]
        val list = tags(ProfileTab.FOLLOWERS).list
        waitFor { hasKey(list, follower) }
        compose.onNodeWithTag(list).performScrollToKey(follower)
        compose.waitForIdle()
        val followerTop = compose.onNodeWithTag(TestTags.userCard(follower)).getBoundsInRoot().top
        val requests = nexus.requests.size

        restoration.emulateSavedInstanceStateRestore()
        waitFor { exists(TestTags.userCard(follower)) }
        tab(ProfileTab.FOLLOWERS).assertIsSelected()
        assertEquals(followerTop, compose.onNodeWithTag(TestTags.userCard(follower)).getBoundsInRoot().top)
        tab(ProfileTab.POSTS).performScrollTo().performClick()
        waitFor { exists(TestTags.postCard(post)) }
        assertEquals(postTop, cardIn(tags(ProfileTab.POSTS).list, post).getBoundsInRoot().top)
        assertEquals(requests, nexus.requests.size)

        back()
        cardIn(TestTags.HOME_LIST, adaPost).assertIsDisplayed()
    }

    // Helpers

    private fun nexus(failListPages: Set<Int> = emptySet()) = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = failListPages),
    )

    private fun container(nexus: SyntheticNexus) = AppContainer(syntheticHomeFeed(cacheRoot, nexus))

    private fun tags(tab: ProfileTab): ListTags = TestTags.profileList(tab.rawValue)

    private fun tab(tab: ProfileTab): SemanticsNodeInteraction = compose.onNodeWithTag(TestTags.profileTab(tab.rawValue))

    private fun list(tab: ProfileTab): SemanticsNodeInteraction = compose.onNodeWithTag(tags(tab).list)

    /** Opens [tab], which says its title and [count] and that it is a selected tab, and heads its list with both. */
    private fun open(tab: ProfileTab, count: Int) {
        tab(tab).performScrollTo().performClick()
        compose.waitForIdle()
        val title = context.getString(TITLES.getValue(tab))
        val node = tab(tab).assertIsSelected().assertContentDescriptionEquals(context.getString(R.string.profile_tab_with_count, title, count))
        assertEquals(Role.Tab, node.fetchSemanticsNode().config[SemanticsProperties.Role])
        val heading = if (tab == ProfileTab.POSTS) context.getString(R.string.profile_posts_by, ada.name) else title
        compose.onNodeWithTag(TestTags.PROFILE_TAB_TITLE).assertTextEquals(context.getString(R.string.profile_heading_with_count, heading, count))
    }

    /** Goes down [tab]'s list to its last row, asking again for a page that failed: every key once, in order. */
    private fun readThrough(tab: ProfileTab, keys: List<String>) {
        val tag = tags(tab).list
        for (key in keys) {
            waitFor { hasKey(tag, key) || hasKey(tag, RowKey.PagingError) }
            if (!hasKey(tag, key)) {
                list(tab).performScrollToKey(RowKey.PagingError)
                compose.onNodeWithTag(tags(tab).pagingRetry).performClick()
                waitFor { hasKey(tag, key) }
            }
            list(tab).performScrollToKey(key)
        }
        val indices = list(tab).fetchSemanticsNode().config[SemanticsProperties.IndexForKey]
        assertEquals(keys.indices.toList(), keys.map { indices(it) })
    }

    private fun waitForProfile(name: String) {
        waitFor { exists(TestTags.PROFILE_NAME) }
        compose.waitForIdle()
        compose.onNodeWithTag(TestTags.PROFILE_NAME).assertTextEquals(name)
    }

    /** Once one profile alone is shown, with [tag] in its [list]. */
    private fun waitForProfileAgain(list: String, tag: String) {
        waitFor { compose.onAllNodesWithTag(list).fetchSemanticsNodes().size == 1 && exists(tag) }
        compose.waitForIdle()
    }

    private fun cardIn(list: String, id: String): SemanticsNodeInteraction =
        compose.onNode(hasTestTag(TestTags.postCard(id)) and hasAnyAncestor(hasTestTag(list)))

    private fun authorOf(list: String, id: String): SemanticsNodeInteraction = compose.onNode(
        hasTestTag(TestTags.POST_AUTHOR) and hasAnyAncestor(hasTestTag(TestTags.postCard(id))) and hasAnyAncestor(hasTestTag(list)),
        useUnmergedTree = true,
    )

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun hasKey(list: String, key: Any): Boolean {
        val lists = compose.onAllNodesWithTag(list).fetchSemanticsNodes()
        return lists.size == 1 && lists.single().config[SemanticsProperties.IndexForKey](key) >= 0
    }

    /** Scrolls [list] to the post [id], on the first page; where it then is. */
    private fun show(list: String, id: String): Dp {
        waitFor { hasKey(list, id) }
        compose.onNodeWithTag(list).performScrollToKey(id)
        compose.waitForIdle()
        return cardIn(list, id).getBoundsInRoot().top
    }

    private fun back() {
        compose.onNodeWithTag(TestTags.PROFILE_BACK).performClick()
        compose.waitForIdle()
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private companion object {
        /** The feed's posts after this one say "Synthetic post N of 42.", with their kind if it is not a note, and nothing else. */
        const val PLAIN_FROM = 18

        val TITLES = mapOf(
            ProfileTab.POSTS to R.string.profile_tab_posts,
            ProfileTab.REPLIES to R.string.profile_tab_replies,
            ProfileTab.FOLLOWERS to R.string.profile_tab_followers,
            ProfileTab.FOLLOWING to R.string.profile_tab_following,
            ProfileTab.FRIENDS to R.string.profile_tab_friends,
            ProfileTab.TAGGED to R.string.profile_tab_tagged,
            ProfileTab.COLLECTIONS to R.string.profile_tab_collections,
        )
    }
}
