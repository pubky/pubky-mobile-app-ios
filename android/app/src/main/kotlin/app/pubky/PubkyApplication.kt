package app.pubky

import android.app.Application
import app.pubky.rustadapter.PubkyCore

/** Owns the app's single [AppContainer] for the life of the process. */
class PubkyApplication : Application() {
    val container: AppContainer by lazy { AppContainer() }

    override fun onCreate() {
        super.onCreate()
        // Before anything can reach the network: the Rust crate's TLS verifier needs the application context.
        PubkyCore.initialize(this)
    }
}
