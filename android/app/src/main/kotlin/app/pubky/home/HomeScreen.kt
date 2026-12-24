package app.pubky.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import app.pubky.ui.TestTags
import app.pubky.ui.pane
import app.pubky.ui.theme.PubkyTheme
import app.pubky.ui.theme.Spacing

/** Home, until the feed arrives: the app's name, centred. */
@Composable
fun HomeScreen(state: HomeUiState, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxSize().padding(horizontal = Spacing.s6).testTag(TestTags.SCREEN_HOME).pane(stringResource(R.string.destination_home)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(state.titleRes),
            style = MaterialTheme.typography.headlineLarge,
            textAlign = TextAlign.Center,
            modifier = Modifier.testTag(TestTags.HOME_APP_NAME).semantics { heading() },
        )
    }
}

@Preview(backgroundColor = 0xFF05050A, showBackground = true)
@Composable
private fun HomeScreenPreview() {
    PubkyTheme {
        HomeScreen(state = HomeUiState(titleRes = R.string.app_name))
    }
}
