package app.pubky.ui

import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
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
import app.pubky.compose.LocalOwnPosts
import app.pubky.moderation.LocalProtections
import app.pubky.nexus.NexusUserDetails
import app.pubky.pictures.LocalPictures
import app.pubky.profile.SavedProfile
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import java.io.File
import java.text.BreakIterator
import java.util.Locale

/**
 * A round avatar, the iPhone app's `AvatarView`: [user]'s picture when their profile has one, cropped to fill. While it
 * loads, when it fails and without one, the initial of [name] on the secondary fill, or the user outline when there is no
 * name. Decorative: the name beside it says who it is, so it is hidden from accessibility services.
 *
 * The picture of someone the moderation account flagged is blurred under an eye-off icon until a tap shows it
 * ([app.pubky.moderation.Protections]). It is requested all the same, as on iOS. The tap is taken only then; every other
 * avatar leaves its taps to what it is drawn on. Where nothing can be blurred ([canBlur], before Android 12) the initial
 * stands in for the picture under that icon, so none of the picture is drawn.
 */
@Composable
fun Avatar(
    name: String?,
    size: Dp,
    user: NexusUserDetails?,
    modifier: Modifier = Modifier,
    canBlur: Boolean = CAN_BLUR,
    /** A picture on the device that is drawn in place of [user]'s: one the viewer just cropped. */
    file: File? = null,
) {
    val protections = LocalProtections.current
    // The viewer's own, everywhere: their name and picture as they last saved them.
    val saved = if (user == null) null else LocalOwnPosts.current?.profile
    val shown = if (user == null) null else saved?.shown(user) ?: user
    val initial = (if (shown === user) name else shown?.name)?.let(::initialOf)
    // Nexus does not know a picture that was just saved, nor is its address another until it does: the uploaded file is drawn. Its random name
    // is what it is kept in memory under, so it is never taken for another picture, or for another login's.
    val own = file ?: (user?.let { saved?.picture(it.id) } as? SavedProfile.Picture.Replaced)?.file
    val picture = rememberPicture(own?.name ?: LocalPictures.current?.urls?.avatar(shown), size, own)
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(PubkyColors.Secondary)
            .border(1.dp, PubkyColors.Border, CircleShape)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val covered = user != null && picture is PicturePhase.Loaded && protections.isAvatarBlurred(user.id)
        if (picture is PicturePhase.Loaded && (!covered || canBlur)) {
            Image(
                bitmap = picture.image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().testTag(TestTags.AVATAR_PICTURE).then(if (covered) Modifier.blur(avatarBlur(size)) else Modifier),
            )
        } else if (initial != null) {
            // Sized with the circle, not the font scale: a larger initial would not fit it.
            val fontSize = with(LocalDensity.current) { (size * 0.42f).toSp() }
            Text(
                text = initial,
                style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = fontSize),
                color = PubkyColors.SecondaryForeground,
                modifier = Modifier.alpha(if (covered) COVERED_ALPHA else 1f),
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_user_round),
                contentDescription = null,
                tint = PubkyColors.MutedForeground,
                modifier = Modifier.size(size * 0.45f).alpha(if (covered) COVERED_ALPHA else 1f),
            )
        }
        if (covered) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize().testTag(TestTags.AVATAR_BLURRED).clickable { protections.reveal(user.id) },
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_eye_off),
                    contentDescription = null,
                    tint = PubkyColors.Foreground,
                    modifier = Modifier.size(minOf(size / 2, 40.dp)),
                )
            }
        }
    }
}

/**
 * The blur of a flagged picture [size] across: iOS's 4 dp, up to the 64 dp of a profile's header. Larger ones have it in the same
 * proportion, so that the enlarged picture shows no more than the header does; under a fixed 4 dp it could be made out.
 */
internal fun avatarBlur(size: Dp): Dp = maxOf(4.dp, size / 16)

/** How faint the initial is under the icon where there is no blur. */
private const val COVERED_ALPHA = 0.3f

/** `Modifier.blur` does nothing before Android 12. */
internal val CAN_BLUR: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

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
