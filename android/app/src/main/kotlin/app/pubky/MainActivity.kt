package app.pubky

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.pubky.navigation.PubkyApp
import app.pubky.ui.theme.PubkyTheme

/** The app's one activity. `singleTask` (the manifest), so a callback link reaches the running instance in [onNewIntent]. */
class MainActivity : ComponentActivity() {
    private val container: AppContainer get() = (application as PubkyApplication).container

    override fun onCreate(savedInstanceState: Bundle?) {
        // The app is dark whatever the system setting, so the system bars always draw light icons.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        container.authCallbacks.onCreate(intent, savedInstanceState)
        setContent {
            PubkyTheme {
                PubkyApp(container = container)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Not setIntent: the callback is used up here and must not be found again by a recreation.
        container.authCallbacks.onNewIntent(intent)
    }
}
