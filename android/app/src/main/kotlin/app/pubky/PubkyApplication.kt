package app.pubky

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.Composable
import app.pubky.navigation.PubkyApp
import app.pubky.rustadapter.PubkyCore

/**
 * Owns the app's single [AppContainer] for the life of the process. Open so that the debug build's application
 * (`src/debug/`) and the benchmark build's (`src/benchmark/`) can hand the container the synthetic feed; the minified and
 * release builds use this one as it is.
 */
open class PubkyApplication : Application() {
    val container: AppContainer by lazy { createContainer() }

    /** The container this build runs with. Called once, on first use of [container]. */
    protected open fun createContainer(): AppContainer = AppContainer()

    /**
     * What the activity opened with [intent] shows: the shell, signed in or not, as this build has no accounts yet. The debug
     * build can show the account's screens instead (`src/debug/`).
     */
    @Composable
    open fun Content(intent: Intent) {
        PubkyApp(container = container)
    }

    override fun onCreate() {
        super.onCreate()
        // Before anything can reach the network: the Rust crate's TLS verifier needs the application context.
        PubkyCore.initialize(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        container.onTrimMemory(level)
    }
}
