package app.pubky.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** The outlined card iOS draws around a notice and the migration's notes and progress. */
@Composable
internal fun Panel(spacing: Dp, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Column(
        verticalArrangement = Arrangement.spacedBy(spacing),
        modifier = modifier
            .fillMaxWidth()
            .background(PubkyColors.Foreground.copy(alpha = 0.05f), shape)
            .border(1.dp, PubkyColors.Border, shape)
            .padding(Spacing.s4),
        content = content,
    )
}
