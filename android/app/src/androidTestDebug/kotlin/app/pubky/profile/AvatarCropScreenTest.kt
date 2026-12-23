package app.pubky.profile

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.R
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The crop of a picked avatar. What is cut from the picture is `DeviceAvatarToolsTest`'s, and the arithmetic `CropFrameTest`'s. */
@RunWith(AndroidJUnit4::class)
class AvatarCropScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private class Picture : AvatarSource {
        override val width = 400
        override val height = 300
        override val image = ImageBitmap(400, 300)

        override fun release() = Unit
    }

    private val picture = Picture()
    private val done = mutableListOf<CropArea>()

    @Test
    fun doneAloneTakesTheLargestSquareInTheMiddle() {
        compose.setContent { PubkyTheme { AvatarCropScreen(picture, done::add) {} } }
        node(TestTags.AVATAR_CROP_PICTURE).assertContentDescriptionEquals(
            InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.avatar_crop_picture),
        )
        node(TestTags.AVATAR_CROP_DONE).performClick()
        assertEquals(listOf(CropArea(50f, 0f, 300f)), done)
    }

    @Test
    fun aDraggedAndSpreadPictureIsStillThereAfterARotation() {
        var cancelled = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent { PubkyTheme { AvatarCropScreen(picture, done::add) { cancelled++ } } }
        node(TestTags.AVATAR_CROP_PICTURE).performTouchInput {
            pinch(center - Offset(50f, 0f), center - Offset(150f, 0f), center + Offset(50f, 0f), center + Offset(150f, 0f))
            // To the left, so that more of the right is seen.
            swipe(center, center - Offset(width.toFloat(), 0f))
        }
        node(TestTags.AVATAR_CROP_DONE).performClick()
        val chosen = done.single()
        assertTrue("$chosen", chosen.side < 300f && chosen.left > 50f && chosen.left + chosen.side <= 400f)
        restoration.emulateSavedInstanceStateRestore()
        node(TestTags.AVATAR_CROP_DONE).performClick()
        assertEquals(listOf(chosen, chosen), done)
        node(TestTags.AVATAR_CROP_CANCEL).performClick()
        assertEquals(1, cancelled)
    }

    @Test
    fun itCanBeUsedOnANarrowPhoneAtTheLargestText() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 480.dp)) then DeviceConfigurationOverride.FontScale(2f)) {
                PubkyTheme { CropContent(picture, CropFrame(400f, 300f), done = { done += CropArea(0f, 0f, 1f) }, cancel = {}) }
            }
        }
        for (tag in listOf(TestTags.AVATAR_CROP_PICTURE, TestTags.AVATAR_CROP_CANCEL, TestTags.AVATAR_CROP_DONE)) {
            assertTrue(tag, node(tag).assertIsDisplayed().getUnclippedBoundsInRoot().height >= 48.dp)
        }
        node(TestTags.AVATAR_CROP_DONE).performClick()
        assertEquals(1, done.size)
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
}
