package app.pubky.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable

/**
 * The app's theme: the Pubky SHADCN library's colours and Inter Tight in Material 3, so standard components pick them
 * up. Dark only, whatever the system setting, as on iOS. Shapes stay Material's: the one this slice draws, the
 * capsule of buttons and the bottom bar's indicator, is Material's full corner already.
 */
@Composable
fun PubkyTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = PubkyColorScheme,
        typography = PubkyTypography,
        content = content,
    )
}
