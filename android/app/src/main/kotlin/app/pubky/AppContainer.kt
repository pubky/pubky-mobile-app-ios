package app.pubky

import app.pubky.home.HomeUiState

/**
 * The composition root: the one place that builds the app's object graph and hands each screen what it needs.
 * Screens never construct their own dependencies. The Rust adapter, session and data layers are added here as they
 * arrive; tests build their own container in place of this one.
 */
class AppContainer {
    fun homeUiState(): HomeUiState = HomeUiState(titleRes = R.string.app_name)
}
