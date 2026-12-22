package app.pubky.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors

/**
 * Home's floating "+" (iOS `ComposeButton`, web `Fab`): a circle of white at 12 %, so that the feed shows through, with a thin Plus and
 * the design's `shadow/xl`. The shadow is not drawn under the circle, which would darken it.
 */
@Composable
internal fun ComposeButton(open: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.home_compose)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .testTag(TestTags.HOME_COMPOSE)
            .size(COMPOSE_BUTTON)
            .dropShadow(CircleShape, Shadow(radius = 10.dp, color = PubkyColors.Background.copy(alpha = 0.25f), offset = DpOffset(0.dp, 8.dp)))
            .dropShadow(CircleShape, Shadow(radius = 25.dp, color = PubkyColors.Background.copy(alpha = 0.5f), offset = DpOffset(0.dp, 20.dp)))
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.12f))
            .clickable(role = Role.Button, onClick = open)
            .semantics { contentDescription = label },
    ) {
        // Lucide's Plus on its grid of 24, whose stroke in the bundled icons is three times as heavy.
        Canvas(Modifier.size(40.dp)) {
            val unit = size.width / 24
            val centre = size.width / 2
            drawLine(PubkyColors.Foreground, Offset(5 * unit, centre), Offset(19 * unit, centre), 0.8f * unit, StrokeCap.Round)
            drawLine(PubkyColors.Foreground, Offset(centre, 5 * unit), Offset(centre, 19 * unit), 0.8f * unit, StrokeCap.Round)
        }
    }
}

internal val COMPOSE_BUTTON = 80.dp
