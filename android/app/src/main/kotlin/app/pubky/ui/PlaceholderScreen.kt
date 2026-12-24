package app.pubky.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import app.pubky.R
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import app.pubky.ui.theme.Spacing

/**
 * The one screen every destination that is not built yet shows: its name and "Coming soon", as the iPhone app's
 * `ComingSoonView`. Scrolls when a large font size makes it taller than the screen.
 */
@Composable
fun PlaceholderScreen(@StringRes titleRes: Int, testTag: String, modifier: Modifier = Modifier) {
    // A scrolling column has no height to centre in, so it is given at least the screen's.
    BoxWithConstraints(modifier = modifier.fillMaxSize().testTag(testTag).pane(stringResource(titleRes))) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .fillMaxWidth()
                .padding(horizontal = Spacing.s6),
            verticalArrangement = Arrangement.spacedBy(Spacing.s3, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(titleRes),
                style = MaterialTheme.typography.headlineLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.placeholder_coming_soon),
                style = MaterialTheme.typography.bodyLarge,
                color = PubkyColors.MutedForeground,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Preview(backgroundColor = 0xFF05050A, showBackground = true)
@Composable
private fun PlaceholderScreenPreview() {
    PubkyTheme {
        PlaceholderScreen(titleRes = R.string.destination_collections, testTag = TestTags.SCREEN_COLLECTIONS)
    }
}
