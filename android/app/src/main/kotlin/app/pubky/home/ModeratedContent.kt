package app.pubky.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.ui.CAN_BLUR
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * What stands in for a moderated post of [kind] (iOS `ModeratedContentView`): blurred filler, never the post's own text, under
 * an eye-off icon and a line saying what it is. A tap runs [reveal] and does not reach the card. To an accessibility service
 * it is that line, in its place in the card's text; the card offers [reveal] as an action.
 */
@Composable
internal fun ModeratedContent(kind: String, reveal: () -> Unit) {
    val label = stringResource(if (kind == COLLECTION) R.string.post_collection_moderated else R.string.post_moderated)
    Box(Modifier.fillMaxWidth().testTag(TestTags.POST_MODERATED).spokenText(label)) {
        Box(Modifier.fillMaxWidth().clip(CardShape).clickable(onClick = reveal), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(R.string.post_moderated_filler),
                style = MaterialTheme.typography.bodyLarge,
                // Where nothing can be blurred the filler only keeps the height: it would be readable.
                color = if (CAN_BLUR) PubkyColors.SecondaryForeground else Color.Transparent,
                // The padding is inside the blur, which is cut at its own bounds: the filler fades out over it, as on iOS.
                modifier = Modifier.blur(20.dp).padding(Spacing.s4),
            )
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
                Icon(
                    painterResource(R.drawable.ic_eye_off),
                    contentDescription = null,
                    tint = PubkyColors.MutedForeground,
                    modifier = Modifier.size(24.dp),
                )
                Text(label, style = CaptionStyle, color = PubkyColors.MutedForeground, textAlign = TextAlign.Center)
            }
        }
    }
}
