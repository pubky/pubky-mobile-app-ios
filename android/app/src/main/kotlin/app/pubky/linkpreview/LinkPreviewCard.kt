package app.pubky.linkpreview

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.home.CaptionStyle
import app.pubky.home.CardShape
import app.pubky.home.LabelStyle
import app.pubky.home.Picture
import app.pubky.home.PostLinkHandler
import app.pubky.home.singlePictureSize
import app.pubky.home.spokenText
import app.pubky.pictures.LocalPictures
import app.pubky.posttext.PostLink
import app.pubky.posttext.WebUrl
import app.pubky.ui.PicturePhase
import app.pubky.ui.TestTags
import app.pubky.ui.rememberPicture
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/**
 * The card of a post's web link (iOS `LinkPreviewView`): a page's picture, title and host, the picture a link leads to, or the host alone.
 * [isCompact] is the smaller one of the composer. A tap opens the link as [links] opens any other, which asks "Leave Pubky?", and not the post.
 *
 * To an accessibility service it is one phrase in the place it is drawn. It is no control of its own: the post's card offers the link as an
 * action already, as one of its text's.
 *
 * What is remembered of the link is there from the first frame on, its picture's place too, so a card that scrolls back does not move the list.
 */
@Composable
internal fun LinkPreviewCard(url: WebUrl, links: PostLinkHandler, isCompact: Boolean = false) {
    val previews = LocalPictures.current?.linkPreviews
    var outcome by remember(url, previews) {
        mutableStateOf(if (previews == null) LinkPreviewOutcome.Unavailable else previews.cached(url))
    }
    LaunchedEffect(url, previews) { if (outcome == null) outcome = previews?.load(url) }
    val open = links.actionFor(PostLink.External(url)) ?: {}
    when (val content = outcome?.let(LinkPreviewContent::of)) {
        null -> Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .testTag(TestTags.POST_LINK_PREVIEW)
                .spokenText(stringResource(R.string.link_preview_a11y_loading))
                .fillMaxWidth()
                .height(if (isCompact) THUMBNAIL + Spacing.s4 else LOADING_HEIGHT)
                .background(PubkyColors.Secondary, CardShape),
        ) { Spinner() }
        is LinkPreviewContent.Page -> PageCard(content, url, isCompact, open)
        LinkPreviewContent.Image -> ImageCard(url, isCompact, open)
        LinkPreviewContent.Compact -> HostLine(url, open)
    }
}

@Composable
private fun PageCard(page: LinkPreviewContent.Page, url: WebUrl, isCompact: Boolean, open: () -> Unit) {
    val picture = rememberLinkPicture(page.imageUrl, if (isCompact) THUMBNAIL else PICTURE_POINTS)
    val spoken = stringResource(R.string.link_preview_a11y_page, listOfNotNull(page.title, url.label).joinToString(", "))
    if (isCompact) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
            modifier = Modifier.opens(spoken, open).fillMaxWidth().padding(Spacing.s2),
        ) {
            if (picture != null) {
                Picture(picture, ContentScale.Crop, Modifier.size(THUMBNAIL).clip(ThumbnailShape).background(PubkyColors.Background))
            }
            Words(page.title, url, CompactTitleStyle, LabelStyle, Modifier.weight(1f))
        }
    } else {
        Column(Modifier.opens(spoken, open).fillMaxWidth()) {
            if (picture != null) Picture(picture, ContentScale.Crop, Modifier.fillMaxWidth().aspectRatio(PAGE_SHAPE))
            Words(page.title, url, TitleStyle, CaptionStyle, Modifier.padding(Spacing.s3))
        }
    }
}

@Composable
private fun Words(title: String?, url: WebUrl, titleStyle: TextStyle, hostStyle: TextStyle, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.s1)) {
        if (title != null) Text(title, style = titleStyle, color = PubkyColors.Foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(url.label, style = hostStyle, color = PubkyColors.MutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The linked picture, whole. Until its shape is known its place is as tall as a card that loads. */
@Composable
private fun ImageCard(url: WebUrl, isCompact: Boolean, open: () -> Unit) {
    val phase = rememberLinkPicture(url.address, PICTURE_POINTS) ?: return HostLine(url, open)
    val shape = (phase as? PicturePhase.Loaded)?.let { it.image.width.toFloat() / it.image.height } ?: LocalPictures.current?.shape(url.address, isOfLink = true)
    val spoken = stringResource(R.string.link_preview_a11y_image, url.label)
    if (shape == null) {
        Picture(phase, ContentScale.Fit, Modifier.opens(spoken, open).fillMaxWidth().height(LOADING_HEIGHT))
        return
    }
    val tallest = if (isCompact) COMPACT_IMAGE_HEIGHT else IMAGE_HEIGHT
    val place = Modifier.layout { measurable, constraints ->
        val maxHeight = tallest.roundToPx()
        val size = singlePictureSize(if (constraints.hasBoundedWidth) constraints.maxWidth else maxHeight, maxHeight, shape)
        val placeable = measurable.measure(Constraints.fixed(size.width, size.height))
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    // A picture with transparent parts shows what is under it, as on iOS.
    Picture(phase, ContentScale.Fit, place.opens(spoken, open, isFilled = phase !is PicturePhase.Loaded))
}

/** iOS's `compactLink`: the host between a link's icon and that of leaving. */
@Composable
private fun HostLine(url: WebUrl, open: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier
            .opens(stringResource(R.string.link_preview_a11y_link, url.label), open)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(Spacing.s3),
    ) {
        Glyph(R.drawable.ic_link)
        Text(
            url.label,
            style = CaptionStyle,
            color = PubkyColors.SecondaryForeground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Glyph(R.drawable.ic_external_link)
    }
}

/** The picture at [address] now; null when there is none to wait for: it may not be asked for, or could not be had just now. */
@Composable
private fun rememberLinkPicture(address: String?, points: Dp): PicturePhase? {
    val previews = LocalPictures.current?.linkPreviews
    val usable = remember(address, previews) { address?.takeIf { LinkPreviewHttp.allows(it) && previews?.isPictureLost(it) == false } }
    return rememberPicture(usable, points, isOfLink = true).takeUnless { it == PicturePhase.Failed }
}

@Composable
private fun Modifier.opens(spoken: String, open: () -> Unit, isFilled: Boolean = true): Modifier = this
    .testTag(TestTags.POST_LINK_PREVIEW)
    // Around the tap, so that no service finds a control in the post's one item.
    .spokenText(spoken)
    .clip(CardShape)
    .then(if (isFilled) Modifier.background(PubkyColors.Secondary) else Modifier)
    .clickable(onClick = open)

@Composable
private fun Glyph(icon: Int) =
    Icon(painterResource(icon), contentDescription = null, tint = PubkyColors.SecondaryForeground, modifier = Modifier.size(16.dp))

@Composable
private fun Spinner() = CircularProgressIndicator(color = PubkyColors.MutedForeground, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))

// iOS's sizes.
private val THUMBNAIL = 56.dp
private val LOADING_HEIGHT = 80.dp
private val IMAGE_HEIGHT = 360.dp
private val COMPACT_IMAGE_HEIGHT = 120.dp
private const val PAGE_SHAPE = 16f / 9
private val ThumbnailShape = RoundedCornerShape(6.dp)

/** About as wide as a card on a phone. */
private val PICTURE_POINTS = 384.dp
private val TitleStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 18.sp, lineHeight = 24.sp)
private val CompactTitleStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
