package app.pubky.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.HomeFeedSource
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.SyntheticPicture
import app.pubky.debug.SyntheticPictures
import app.pubky.debug.SyntheticViewerPolicy
import app.pubky.home.assertShownWhole
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.NexusUserDetails
import app.pubky.pictures.LocalPictures
import app.pubky.pictures.PictureSource
import app.pubky.profile.SavedProfile
import app.pubky.rustadapter.ProfileValue
import app.pubky.ui.PubkyBottomBar
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.math.abs

/** The viewer's picture on the bottom bar's Profile, as iOS's `BottomBar` has it. That it follows a saved profile is in `EditProfileJourneyTest`. */
@RunWith(AndroidJUnit4::class)
class ProfileTabJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "profile-tab-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0, script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet()))

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun profileShowsTheViewersPictureElseTheirInitialElseTheOutline() {
        var container by mutableStateOf(feedOf(SyntheticNexus.ADA))
        compose.setContent { key(container) { Shell(container) } }
        waitFor { inBar(TestTags.AVATAR_PICTURE) == 1 }
        // The item is what it was: a tab with its label as its only words.
        val item = node(TestTags.TAB_PROFILE).assertIsNotSelected().fetchSemanticsNode().config
        assertEquals(Role.Tab, item[SemanticsProperties.Role])
        assertEquals(listOf(context.getString(R.string.destination_profile)), item[SemanticsProperties.Text].map { it.text })
        assertEquals(null, item.getOrNull(SemanticsProperties.ContentDescription))

        compose.runOnIdle { container = feedOf(SyntheticNexus.VIEWER) }
        waitFor { inBar(hasText("S")) == 1 }
        assertEquals(0, inBar(TestTags.AVATAR_PICTURE))
        val iconSpace = iconSpace()

        compose.runOnIdle { container = feedOf(SyntheticNexus.NAMELESS) }
        waitFor { inBar(TestTags.TAB_PROFILE_AVATAR) == 1 && inBar(hasText("S")) == 0 }
        waitFor { exists(TestTags.HOME_LIST) }
        assertEquals(0, inBar(TestTags.AVATAR_PICTURE))
        assertEquals("the label alone", 1, inBar(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)))
        assertTrue("the outline is drawn", drawsAnIconIn(iconSpace))

        // A build without an account keeps the icon.
        compose.runOnIdle { container = AppContainer() }
        waitFor { inBar(TestTags.TAB_PROFILE_AVATAR) == 0 }
        assertTrue("the icon is drawn", drawsAnIconIn(iconSpace))
    }

    /** What Edit profile records once it is saved, on whatever screen the viewer is. */
    @Test
    fun aSavedNameAndPictureShowAtOnceAndARemovedOneGoes() {
        val container = feedOf(SyntheticNexus.VIEWER)
        compose.setContent { Shell(container) }
        waitFor { inBar(hasText("S")) == 1 }
        val saved = checkNotNull(container.feed(context)).ownPosts.profile
        val file = File(root, "saved.png").apply { writeBytes(SyntheticPictures.png(SyntheticPicture.PLAIN, seed = 1)) }
        fun save(name: String, image: String?, picture: SavedProfile.Picture) {
            val stored = ProfileValue(name = name, bio = null, image = image, links = null, status = null)
            compose.runOnUiThread { MainScope().launch { saved.record(stored, picture) } }
        }
        save("Another", "pubky://synthetic", SavedProfile.Picture.Replaced(file))
        waitFor { inBar(TestTags.AVATAR_PICTURE) == 1 }
        save("Another", null, SavedProfile.Picture.Removed)
        waitFor { inBar(TestTags.AVATAR_PICTURE) == 0 && inBar(hasText("A")) == 1 }
    }

    @Test
    fun theRingIsThereWhileProfileIsSelected() {
        val container = feedOf(SyntheticNexus.ADA)
        compose.setContent { Shell(container) }
        waitFor { inBar(TestTags.AVATAR_PICTURE) == 1 }
        assertEquals(0, inBar(TestTags.TAB_PROFILE_RING))
        node(TestTags.TAB_PROFILE).performClick()
        waitFor { exists(TestTags.SCREEN_PROFILE) && inBar(TestTags.TAB_PROFILE_RING) == 1 }
        node(TestTags.TAB_HOME).performClick()
        waitFor { exists(TestTags.SCREEN_HOME) && inBar(TestTags.TAB_PROFILE_RING) == 0 }
    }

    /** Also beside the picture, where Compose would still give the touch to a button as small as a covered one. */
    @Test
    fun aFlaggedPictureStaysCoveredAndATapOnItOpensTheProfile() {
        val container = feedOf(SyntheticNexus.GIL)
        compose.setContent { Shell(container) }
        waitFor { inBar(TestTags.AVATAR_BLURRED) == 1 }
        for (beside in listOf(DpSize(0.dp, 0.dp), DpSize(16.dp, 0.dp), DpSize(0.dp, 16.dp))) {
            val item = node(TestTags.TAB_PROFILE)
            val picture = bounds(TestTags.TAB_PROFILE_AVATAR).center - item.fetchSemanticsNode().boundsInRoot.topLeft
            item.performTouchInput { click(picture + Offset(beside.width.toPx(), beside.height.toPx())) }
            waitFor { exists(TestTags.SCREEN_PROFILE) }
            node(TestTags.TAB_PROFILE).assertIsSelected()
            assertEquals("tapped $beside from its middle", 1, inBar(TestTags.AVATAR_BLURRED))
            node(TestTags.TAB_HOME).performClick()
            waitFor { exists(TestTags.SCREEN_HOME) && !exists(TestTags.SCREEN_PROFILE) }
        }
    }

    @Test
    fun aPictureThatCouldNotBeLoadedIsAskedForAgainAtTheNextDestination() {
        nexus.isOffline = true
        val container = feedOf(SyntheticNexus.ADA)
        compose.setContent { Shell(container) }
        waitFor { exists(TestTags.HOME_RETRY) }
        assertEquals(1, inBar(TestTags.TAB_PROFILE_AVATAR))
        assertEquals(0, inBar(TestTags.AVATAR_PICTURE))
        nexus.isOffline = false
        node(TestTags.TAB_HOT).performClick()
        waitFor { inBar(TestTags.AVATAR_PICTURE) == 1 }
    }

    @Test
    fun theBadgeIsReadableOverThePictureAndEveryItemKeepsItsSizeOnANarrowPhoneWithLargeText() {
        val container = feedOf(SyntheticNexus.ADA)
        val ada = NexusUserDetails(id = SyntheticNexus.ADA.id, name = SyntheticNexus.ADA.name, image = "pubky://synthetic", indexedAt = 1)
        var viewer by mutableStateOf<NexusUserDetails?>(null)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 640.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                CompositionLocalProvider(LocalPictures provides container.pictures(context)) {
                    PubkyTheme { PubkyBottomBar(selected = TopLevelDestination.Profile, onSelect = {}, newNotifications = 100, viewer = viewer) }
                }
            }
        }
        fun items() = TopLevelDestination.entries.map { bounds(it.tabTag) }
        val withTheIcon = compose.runOnIdle { items() }
        val pillPixels = pill()
        compose.runOnIdle { viewer = ada }
        waitFor { inBar(TestTags.AVATAR_PICTURE) == 1 }
        assertEquals(withTheIcon, items())
        assertEquals("the pill", pillPixels, pill())
        TopLevelDestination.entries.forEach { node(it.tabTag).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp) }

        val many = context.getString(R.string.notifications_badge_many)
        val badge = compose.onNode(hasText(many) and hasAnyAncestor(hasTestTag(TestTags.TAB_PROFILE)), useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnUiThread { badge.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        assertShownWhole(layouts.single())
        // In the badge, just before its text, where the picture is under it.
        val dp = badge.layoutInfo.density.density
        val point = badge.boundsInRoot.centerLeft - Offset(2 * dp, 0f)
        assertTrue("$point is over the picture", bounds(TestTags.TAB_PROFILE_AVATAR).contains(point))
        val inBar = point - bounds(TestTags.BOTTOM_BAR).topLeft
        val drawn = node(TestTags.BOTTOM_BAR).captureToImage().toPixelMap()[inBar.x.toInt(), inBar.y.toInt()]
        assertTrue("$drawn under the badge's text", drawn.isClose(PubkyColors.Brand))
    }

    /** The middle of the 24 dp above Profile's label, within the circle's border: where its icon or its picture is, in the bar. */
    private fun iconSpace(): Rect =
        bounds(TestTags.TAB_PROFILE_AVATAR).let { it.deflate(it.width / 6) }.translate(-bounds(TestTags.BOTTOM_BAR).topLeft)

    /** Whether anything there has the grey of an unselected icon. It has no semantics, and what is around it, the circle too, is far darker. */
    private fun drawsAnIconIn(space: Rect): Boolean {
        val bar = node(TestTags.BOTTOM_BAR).captureToImage().toPixelMap()
        val least = (PubkyColors.Secondary.green + PubkyColors.MutedForeground.green) / 2
        return (space.top.toInt()..space.bottom.toInt()).any { y -> (space.left.toInt()..space.right.toInt()).any { x -> bar[x, y].green > least } }
    }

    /** How many pixels in the row through the middle of the pill, beside the 24 dp picture, have its colour. */
    private fun pill(): Int {
        val bar = node(TestTags.BOTTOM_BAR).captureToImage().toPixelMap()
        val item = bounds(TestTags.TAB_PROFILE).translate(-bounds(TestTags.BOTTOM_BAR).topLeft)
        val dp = node(TestTags.TAB_PROFILE).fetchSemanticsNode().layoutInfo.density.density
        val beside = (item.center.x - 14 * dp).toInt()
        val top = (0 until bar.height).first { bar[beside, it].isClose(PubkyColors.Secondary) }
        // Under the badge, which covers the pill's upper part.
        val row = top + (26 * dp).toInt()
        return (item.left.toInt() until bar.width).count { x -> abs(x - item.center.x) > 13 * dp && bar[x, row].isClose(PubkyColors.Secondary) }
    }

    @Composable
    private fun Shell(container: AppContainer) = PubkyTheme { PubkyApp(container) }

    /** The synthetic Nexus as [viewer] reads it. */
    private fun feedOf(viewer: SyntheticNexus.Author) = File(root, viewer.id).let { directory ->
        AppContainer(
            HomeFeedSource(
                viewer = viewer.id,
                transport = nexus,
                configuration = SyntheticNexus.CONFIGURATION,
                v1MediaNames = CrateV1MediaNames,
                cacheDirectory = File(directory, SyntheticNexus.CACHE_DIRECTORY_NAME),
                pictures = PictureSource(nexus.pictures.client, File(directory, SyntheticNexus.PICTURE_DIRECTORY_NAME), nexus.media.client),
                policy = SyntheticViewerPolicy,
            ),
        )
    }

    private fun inBar(tag: String): Int = inBar(hasTestTag(tag))

    private fun inBar(matcher: SemanticsMatcher): Int =
        compose.onAllNodes(matcher and hasAnyAncestor(hasTestTag(TestTags.TAB_PROFILE)), useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).size

    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)

    private fun Color.isClose(other: Color) =
        abs(red - other.red) < 0.02f && abs(green - other.green) < 0.02f && abs(blue - other.blue) < 0.02f
}
