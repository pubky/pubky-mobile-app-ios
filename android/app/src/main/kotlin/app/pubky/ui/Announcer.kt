package app.pubky.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Tells accessibility services what happened where the screen shows it in another way, or not at all: iOS's `AccessibilityNotification.Announcement`. */
@Stable
class Announcer {
    @get:StringRes
    internal var message by mutableStateOf<Int?>(null)
        private set
    internal var count by mutableIntStateOf(0)
        private set

    fun say(@StringRes message: Int) {
        this.message = message
        count += 1
    }
}

/** The app shell's; on its own, a screen says nothing. */
val LocalAnnouncer = staticCompositionLocalOf { Announcer() }

/** The live region [announcer] speaks through. It is there all the time and only its words change, which is what a service is told of. */
@Composable
fun Announcements(announcer: Announcer) = Announcement(announcer.count, announcer.message?.let { stringResource(it) })

/** The same for a window over the shell, whose own region is behind it there: says [words] whenever [occasion] is another. */
@Composable
internal fun Announcement(occasion: Any?, words: String?) {
    var spoken by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(occasion) {
        // Empty for a moment, so that the same words again are a change too.
        spoken = null
        if (words == null) return@LaunchedEffect
        delay(GAP_MILLIS)
        spoken = words
        delay(LIFETIME_MILLIS)
        // Nothing for a reader to come across later.
        spoken = null
    }
    Box(
        Modifier.size(1.dp).testTag(TestTags.ANNOUNCEMENT).semantics {
            liveRegion = LiveRegionMode.Polite
            spoken?.let { contentDescription = it }
        },
    )
}

private const val GAP_MILLIS = 100L
private const val LIFETIME_MILLIS = 4_000L
