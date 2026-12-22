package app.pubky.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.nexus.NexusUserDetails
import app.pubky.pictures.LocalPictures
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import java.text.BreakIterator
import java.util.Locale

/**
 * A round avatar, the iPhone app's `AvatarView`: [user]'s picture when their profile has one, cropped to fill. While it
 * loads, when it fails and without one, the initial of [name] on the secondary fill, or the user outline when there is no
 * name. Decorative: the name beside it says who it is, so it is hidden from accessibility services.
 */
@Composable
fun Avatar(name: String?, size: Dp, user: NexusUserDetails?, modifier: Modifier = Modifier) {
    val initial = name?.let(::initialOf)
    val picture = rememberPicture(LocalPictures.current?.urls?.avatar(user), size)
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(PubkyColors.Secondary)
            .border(1.dp, PubkyColors.Border, CircleShape)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        if (picture is PicturePhase.Loaded) {
            Image(
                bitmap = picture.image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().testTag(TestTags.AVATAR_PICTURE),
            )
        } else if (initial != null) {
            // Sized with the circle, not the font scale: a larger initial would not fit it.
            val fontSize = with(LocalDensity.current) { (size * 0.42f).toSp() }
            Text(
                text = initial,
                style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = fontSize),
                color = PubkyColors.SecondaryForeground,
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_user_round),
                contentDescription = null,
                tint = PubkyColors.MutedForeground,
                modifier = Modifier.size(size * 0.45f),
            )
        }
    }
}

/**
 * The first character a reader sees in [name], upper-cased: a whole grapheme (an emoji with its modifiers, a letter
 * with its accent), as Swift's `first` gives iOS. Null for a blank name.
 */
internal fun initialOf(name: String): String? {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return null
    val characters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(trimmed) }
    return trimmed.substring(0, characters.next()).uppercase(Locale.ROOT)
}
