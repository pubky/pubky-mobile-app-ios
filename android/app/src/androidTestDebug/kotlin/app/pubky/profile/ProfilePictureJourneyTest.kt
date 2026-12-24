package app.pubky.profile

import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.home.assertShownWhole
import app.pubky.navigation.PubkyApp
import app.pubky.navigation.openProfile
import app.pubky.nexus.NexusUserDetails
import app.pubky.posttext.PostLink
import app.pubky.ui.TestTags
import app.pubky.ui.WithoutDeviceKeyboard
import app.pubky.ui.tapInPlace
import app.pubky.ui.theme.PubkyTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** The picture of a profile's header, enlarged by a tap (iOS `AvatarZoomView`), on the debug build's synthetic Nexus. */
@RunWith(AndroidJUnit4::class)
class ProfilePictureJourneyTest {
    @get:Rule
    val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val cacheRoot = File(context.cacheDir, "profile-picture-${UUID.randomUUID()}")
    private lateinit var navigation: NavHostController
    private lateinit var input: InputModeManager

    @After
    fun cleanUp() {
        instrumentation.setInTouchMode(true)
        cacheRoot.deleteRecursively()
    }

    @Test
    fun aPictureOpensEnlargedAndATapBesideItBackAndDismissCloseIt() {
        show(SyntheticNexus.ADA)
        val picture = compose.onNodeWithTag(TestTags.PROFILE_AVATAR).assertContentDescriptionEquals(SyntheticNexus.ADA.name).fetchSemanticsNode()
        assertEquals(Role.Button, picture.config[SemanticsProperties.Role])
        assertEquals(context.getString(R.string.profile_a11y_open_picture), picture.config[SemanticsActions.OnClick].label)
        val least = with(compose.density) { 48.dp.toPx() } - 1f
        assertTrue("${picture.touchBoundsInRoot}", picture.touchBoundsInRoot.width >= least && picture.touchBoundsInRoot.height >= least)

        enlarge(SyntheticNexus.ADA.name)
        waitFor { countIn(TestTags.PROFILE_AVATAR_ENLARGED, TestTags.AVATAR_PICTURE) == 1 }
        // A tap on the picture leaves it open; one beside it does not.
        compose.onNodeWithTag(TestTags.PROFILE_AVATAR_ENLARGED).performClick()
        compose.waitForIdle()
        assertTrue(exists(TestTags.PROFILE_AVATAR_ENLARGED))
        compose.onNodeWithTag(TestTags.PROFILE_AVATAR_BACKDROP).performTouchInput { click(percentOffset(0.5f, 0.1f)) }
        waitUntilClosed()

        // In the corner of its square, outside the circle.
        enlarge(SyntheticNexus.ADA.name)
        compose.onNodeWithTag(TestTags.PROFILE_AVATAR_ENLARGED).performTouchInput { click(percentOffset(0.05f, 0.05f)) }
        waitUntilClosed()

        enlarge(SyntheticNexus.ADA.name)
        pressBack()
        waitUntilClosed()

        enlarge(SyntheticNexus.ADA.name)
        compose.onNodeWithTag(TestTags.PROFILE_AVATAR_ENLARGED).performSemanticsAction(SemanticsActions.Dismiss)
        waitUntilClosed()
    }

    @Test
    fun theFocusReturnsToThePicture() {
        // A button takes the focus only where a keyboard is in use, so not in touch mode.
        instrumentation.setInTouchMode(false)
        show(SyntheticNexus.ADA)
        waitFor { compose.runOnIdle { input.inputMode } == InputMode.Keyboard }
        compose.onNodeWithTag(TestTags.PROFILE_AVATAR).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.PROFILE_AVATAR_ENLARGED) }
        pressBack()
        waitUntilClosed()
        compose.waitForIdle()
        compose.onNodeWithTag(TestTags.PROFILE_AVATAR).assertIsFocused()
    }

    /** The viewer's own profile, and one with neither a picture nor a name. */
    @Test
    fun aProfileWithoutAPictureEnlargesWhatStandsInForIt() {
        show(SyntheticNexus.VIEWER)
        enlarge(SyntheticNexus.VIEWER.name)
        assertEquals(0, countIn(TestTags.PROFILE_AVATAR_ENLARGED, TestTags.AVATAR_PICTURE))
        pressBack()
        waitUntilClosed()
        open(SyntheticNexus.NAMELESS)
        enlarge(context.getString(R.string.post_unnamed))
    }

    /** TalkBack's double tap opens it without a touch, so it can be open while it is still covered. */
    @Test
    fun aFlaggedPictureStaysCoveredEnlargedUntilItIsTappedThere() {
        show(SyntheticNexus.GIL)
        waitFor { countIn(TestTags.PROFILE_AVATAR, TestTags.AVATAR_BLURRED) == 1 }
        compose.onNodeWithTag(TestTags.PROFILE_AVATAR).performSemanticsAction(SemanticsActions.OnClick)
        waitFor { exists(TestTags.PROFILE_AVATAR_ENLARGED) }
        // Once it is there, shown or covered, it is covered. What was drawn before that is not looked at.
        waitFor { countIn(TestTags.PROFILE_AVATAR_ENLARGED, TestTags.AVATAR_PICTURE) + countIn(TestTags.PROFILE_AVATAR_ENLARGED, TestTags.AVATAR_BLURRED) > 0 }
        assertEquals(1, countIn(TestTags.PROFILE_AVATAR_ENLARGED, TestTags.AVATAR_BLURRED))

        compose.onNodeWithTag(TestTags.PROFILE_AVATAR_ENLARGED).performClick()
        waitFor { countIn(TestTags.PROFILE_AVATAR_ENLARGED, TestTags.AVATAR_BLURRED) == 0 }
        assertEquals("shown, and still open", 1, countIn(TestTags.PROFILE_AVATAR_ENLARGED, TestTags.AVATAR_PICTURE))
        pressBack()
        waitUntilClosed()
        assertEquals("shown in the header too", 0, countIn(TestTags.PROFILE_AVATAR, TestTags.AVATAR_BLURRED))
    }

    @Test
    fun aTapOnAFlaggedPictureInTheHeaderShowsItAndTheNextOneEnlargesIt() {
        show(SyntheticNexus.GIL)
        waitFor { countIn(TestTags.PROFILE_AVATAR, TestTags.AVATAR_BLURRED) == 1 }
        compose.tapInPlace(TestTags.PROFILE_AVATAR)
        waitFor { countIn(TestTags.PROFILE_AVATAR, TestTags.AVATAR_BLURRED) == 0 }
        compose.waitForIdle()
        assertTrue(!exists(TestTags.PROFILE_AVATAR_ENLARGED))
        enlarge(SyntheticNexus.GIL.name)
        waitFor { countIn(TestTags.PROFILE_AVATAR_ENLARGED, TestTags.AVATAR_PICTURE) == 1 }
        assertEquals(0, countIn(TestTags.PROFILE_AVATAR_ENLARGED, TestTags.AVATAR_BLURRED))
    }

    @Test
    fun onANarrowPhoneAtTwiceTheTextSizeItIsNineTenthsOfTheWidth() {
        val (circle, screen) = contentAt(DpSize(320.dp, 640.dp), Insets.of(0, 40, 0, 40))
        assertEquals(screen.width * 0.9f, circle.width, 2f)
        assertRoundAndInside(circle, screen, Insets.of(0, 40, 0, 40))
    }

    @Test
    fun inLandscapeItFitsTheHeightBesideTheCutout() {
        val insets = Insets.of(80, 40, 0, 40)
        val (circle, screen) = contentAt(DpSize(640.dp, 320.dp), insets)
        assertEquals((screen.height - 80) * 0.9f, circle.height, 2f)
        assertRoundAndInside(circle, screen, insets)
    }

    // Helpers

    /** The enlarged initial of someone without a picture, and the screen, in pixels: the content alone, as a dialog ignores the test's size. */
    private fun contentAt(size: DpSize, insets: Insets): Pair<Rect, Rect> {
        val bars = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.systemBars(), insets).build()
        compose.setContent {
            val sized = DeviceConfigurationOverride.ForcedSize(size) then DeviceConfigurationOverride.FontScale(2f) then
                DeviceConfigurationOverride.WindowInsets(bars)
            DeviceConfigurationOverride(sized) {
                PubkyTheme { EnlargedAvatarContent(NexusUserDetails(id = "someone", name = "Wide", indexedAt = 0), "Wide") {} }
            }
        }
        val initial = compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag(TestTags.PROFILE_AVATAR_ENLARGED)),
            useUnmergedTree = true,
        ).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.runOnUiThread { initial.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
        assertShownWhole(layouts.single())
        return bounds(TestTags.PROFILE_AVATAR_ENLARGED) to bounds(TestTags.PROFILE_AVATAR_BACKDROP)
    }

    private fun assertRoundAndInside(circle: Rect, screen: Rect, insets: Insets) {
        assertEquals("round", circle.width, circle.height, 1f)
        val free = Rect(screen.left + insets.left, screen.top + insets.top, screen.right - insets.right, screen.bottom - insets.bottom)
        assertTrue("$circle in $free", circle.left >= free.left && circle.top >= free.top && circle.right <= free.right && circle.bottom <= free.bottom)
        assertTrue("in the middle of $free: $circle", (circle.center - free.center).getDistance() <= 2f)
    }

    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag).fetchSemanticsNode().let { Rect(it.positionInRoot, Offset(it.positionInRoot.x + it.size.width, it.positionInRoot.y + it.size.height)) }

    /** The app, on the profile of [person]. */
    private fun show(person: SyntheticNexus.Author) {
        val script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet(), failListPages = emptySet())
        val container = AppContainer(syntheticHomeFeed(cacheRoot, SyntheticNexus(latencyMillis = 0, script = script, withProtected = true)))
        compose.setContent {
            navigation = rememberNavController()
            input = LocalInputModeManager.current
            WithoutDeviceKeyboard { PubkyTheme { PubkyApp(container, navigation) } }
        }
        waitFor { exists(TestTags.HOME_LIST) }
        open(person)
    }

    private fun open(person: SyntheticNexus.Author) {
        compose.runOnUiThread { navigation.openProfile(PostLink.Profile(person.id)) }
        val name = person.name.ifEmpty { context.getString(R.string.post_unnamed) }
        waitFor { pictures().singleOrNull()?.config?.get(SemanticsProperties.ContentDescription) == listOf(name) }
        compose.waitForIdle()
    }

    /** By a tap on the header's picture. The enlarged one is in a window of its own and says whose it is. */
    private fun enlarge(name: String) {
        compose.tapInPlace(TestTags.PROFILE_AVATAR)
        waitFor { exists(TestTags.PROFILE_AVATAR_ENLARGED) }
        compose.waitForIdle()
        compose.onNode(hasTestTag(TestTags.PROFILE_AVATAR_ENLARGED) and hasAnyAncestor(isDialog()))
            .assertContentDescriptionEquals(context.getString(R.string.profile_a11y_picture_enlarged, name))
    }

    private fun waitUntilClosed() {
        waitFor { !exists(TestTags.PROFILE_AVATAR_ENLARGED) && exists(TestTags.PROFILE_AVATAR) }
        compose.waitForIdle()
    }

    /** The window that has the focus gets it, as when the reader presses it. */
    private fun pressBack() = instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    private fun pictures() = compose.onAllNodesWithTag(TestTags.PROFILE_AVATAR).fetchSemanticsNodes()

    private fun countIn(ancestor: String, tag: String): Int =
        compose.onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag(ancestor)), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 10_000L, condition = condition)
}
