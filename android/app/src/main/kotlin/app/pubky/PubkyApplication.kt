package app.pubky

import android.app.Application
import app.pubky.rustadapter.PubkyCore

/**
 * Owns the app's single [AppContainer] for the life of the process. Open so that the debug build's application
 * (`src/debug/`) can hand the container its synthetic feed; the minified and release builds use this one as it is.
 */
open class PubkyApplication : Application() {
    val container: AppContainer by lazy { createContainer() }

    /** The container this build runs with. Called once, on first use of [container]. */
    protected open fun createContainer(): AppContainer = AppContainer()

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
