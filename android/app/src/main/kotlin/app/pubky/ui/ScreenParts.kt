package app.pubky.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.util.Locale

/** Makes this the pane [title], which TalkBack says when the screen comes. Null, while the title is not known yet, says nothing. */
internal fun Modifier.pane(title: String?): Modifier = semantics { if (title != null) paneTitle = title }

/**
 * The name of a screen whose title can arrive late or change, such as a profile's: the first [title] that [isSettled], for as long as the screen
 * is there. A pane that gets another title is said again, though nothing else came up. Until then it is the last title that [standsIn], such as
 * that of a post that could not be loaded, which can turn out to be another by the next try.
 */
@Composable
internal fun rememberPaneName(title: String, isSettled: Boolean = true, standsIn: Boolean = false): String? =
    remember { PaneName() }.of(title, isSettled, standsIn)

internal class PaneName {
    private var name: String? = null
    private var isSettled = false

    fun of(title: String, isSettled: Boolean, standsIn: Boolean = false): String? {
        if (!this.isSettled && (isSettled || standsIn)) name = title
        this.isSettled = this.isSettled || isSettled
        return name
    }
}

/** The bar of a screen opened on top of another: Back, and the screen's [title] as its heading. A destination's first screen has no [back]. */
@Composable
internal fun ScreenTopBar(title: String, back: (() -> Unit)?, backTag: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.s1)) {
        if (back != null) {
            IconButton(onClick = back, modifier = Modifier.testTag(backTag)) {
                Icon(painterResource(R.drawable.ic_arrow_left), stringResource(R.string.post_detail_back), tint = PubkyColors.Foreground)
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // The back button's width on the other side too, so the title is centred on the screen, and its height without one.
            modifier = Modifier.weight(1f).padding(start = if (back == null) 48.dp else 0.dp, end = 48.dp, top = if (back == null) 12.dp else 0.dp, bottom = if (back == null) 12.dp else 0.dp).semantics { heading() },
        )
    }
}

/** iOS's section label: `PubkyFont.label`, upper case to the eye only. */
@Composable
internal fun SectionLabel(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title.uppercase(Locale.ROOT),
        style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 1.2.sp),
        color = PubkyColors.MutedForeground,
        modifier = modifier.semantics { text = AnnotatedString(title) },
    )
}
