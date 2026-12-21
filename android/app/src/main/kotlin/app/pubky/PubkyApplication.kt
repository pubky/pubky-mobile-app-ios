package app.pubky

import android.app.Application

/** Owns the app's single [AppContainer] for the life of the process. */
class PubkyApplication : Application() {
    val container: AppContainer by lazy { AppContainer() }
}
