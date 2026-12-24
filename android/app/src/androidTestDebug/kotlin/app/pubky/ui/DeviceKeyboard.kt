package app.pubky.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.awaitCancellation
import kotlin.math.abs

// Another process slides the device's keyboard in and out, in real time. Compose's idling does not know that it is still to come.

/** [content], for which the device's keyboard does not open. Inside whatever overrides the window's insets, whose view has a keyboard controller of its own. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun WithoutDeviceKeyboard(content: @Composable () -> Unit) = InterceptPlatformTextInput(interceptor = { _, _ -> awaitCancellation() }) {
    // A tap on a field that has the focus asks this one, past the interceptor.
    CompositionLocalProvider(LocalSoftwareKeyboardController provides NoKeyboard, content = content)
}

private object NoKeyboard : SoftwareKeyboardController {
    override fun show() = Unit

    override fun hide() = Unit
}

/**
 * One tap on the node with [tag], as soon as all of it is seen; with [scrollTo] it is scrolled to for that, again if need be.
 *
 * `performClick` reads where the node is and touches that place in a later turn of the main thread. When the keyboard or a new window's insets
 * move the node in between, the touch lands beside it, and nothing says so. Here it is looked at and touched in the same turn.
 */
internal fun ComposeTestRule.tapInPlace(tag: String, scrollTo: Boolean = false) {
    val node = onNodeWithTag(tag)
    waitUntil("all of $tag is seen and at rest", 10_000L) {
        if (scrollTo) node.performScrollTo() else waitForIdle()
        runOnUiThread {
            // Waiting for idle is not possible on the main thread, and was done just now.
            runWithoutImplicitWait { (!hasPendingWork() && node.isWhollySeen()).also { if (it) node.performClick() } }
        }
    }
}

private fun SemanticsNodeInteraction.isWhollySeen(): Boolean {
    val node = fetchSemanticsNode()
    val seen = node.boundsInRoot
    return abs(seen.width - node.size.width) < 1f && abs(seen.height - node.size.height) < 1f
}
