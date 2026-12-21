package app.pubky.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.tooling.preview.Preview
import app.pubky.R
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme

/** The only screen so far: the app's name, centred. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun HomeScreen(state: HomeUiState, modifier: Modifier = Modifier) {
    Scaffold(modifier = modifier.semantics { testTagsAsResourceId = true }) { padding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(state.titleRes),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.testTag(TestTags.HOME_APP_NAME),
            )
        }
    }
}

@Preview
@Composable
private fun HomeScreenPreview() {
    PubkyTheme {
        HomeScreen(state = HomeUiState(titleRes = R.string.app_name))
    }
}
