package app.pubky

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.pubky.home.HomeScreen
import app.pubky.ui.theme.PubkyTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val container = (application as PubkyApplication).container
        setContent {
            PubkyTheme {
                HomeScreen(state = container.homeUiState())
            }
        }
    }
}
