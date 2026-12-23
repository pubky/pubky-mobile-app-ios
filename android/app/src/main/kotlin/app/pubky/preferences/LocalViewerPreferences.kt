package app.pubky.preferences

import androidx.compose.runtime.staticCompositionLocalOf

/** The signed-in viewer's own, where they can change them; null elsewhere, and then nothing offers to. */
val LocalViewerPreferences = staticCompositionLocalOf<ViewerPreferences?> { null }
