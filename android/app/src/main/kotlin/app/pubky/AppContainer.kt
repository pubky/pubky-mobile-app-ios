package app.pubky

import app.pubky.home.HomeUiState
import app.pubky.rustadapter.PublicReads

/**
 * The composition root: the one place that builds the app's object graph and hands each screen what it needs.
 * Screens never construct their own dependencies. The session and data layers are added here as they arrive; tests
 * build their own container in place of this one.
 */
class AppContainer {
    /**
     * The shared Rust crate's public reads, once [PubkyApplication] has initialised the crate. Only the minified smoke test
     * calls them so far; the app does not hold the INTERNET permission yet, so a read that needs the network fails.
     */
    val publicReads: PublicReads by lazy { PublicReads() }

    fun homeUiState(): HomeUiState = HomeUiState(titleRes = R.string.app_name)
}
