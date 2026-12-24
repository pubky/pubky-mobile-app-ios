package app.pubky.collections

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.attachments.UriContent
import app.pubky.home.BodyStyle
import app.pubky.home.CardShape
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.posttext.PostLink
import app.pubky.profile.FormError
import app.pubky.profile.FormField
import app.pubky.profile.FormHeading
import app.pubky.profile.ProfileSheet
import app.pubky.profile.Sharing
import app.pubky.profile.dashedBorder
import app.pubky.ui.PicturePhase
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.SectionLabel
import app.pubky.ui.TestTags
import app.pubky.ui.rememberPicture
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** "New" beside "My Collections". It waits for the viewer's collections, which decide about the intro; so does [NewCollectionCard]. */
@Composable
internal fun NewCollectionButton(curation: CollectionCuration) {
    val spoken = stringResource(R.string.collection_new)
    PubkyButton(
        text = stringResource(R.string.collection_new_short),
        onClick = curation::openForm,
        variant = PubkyButtonVariant.Secondary,
        modifier = Modifier.testTag(TestTags.COLLECTIONS_NEW_BUTTON).semantics { contentDescription = spoken },
        size = PubkyButtonSize.Small,
        fullWidth = false,
        enabled = !curation.isLoading,
        icon = R.drawable.ic_plus,
        labelStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 12.sp, lineHeight = 16.sp),
    )
}

/** Figma "Pubky / Collection / Add", under the viewer's collections. */
@Composable
internal fun NewCollectionCard(curation: CollectionCuration) = Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(Spacing.s2, Alignment.CenterHorizontally),
    modifier = Modifier
        .fillMaxWidth()
        .testTag(TestTags.COLLECTIONS_NEW)
        .clip(CardShape)
        .clickable(enabled = !curation.isLoading, role = Role.Button, onClick = curation::openForm)
        .alpha(if (curation.isLoading) 0.5f else 1f)
        .dashedBorder(PubkyColors.MutedForeground.copy(alpha = 0.6f))
        .heightIn(min = 156.dp)
        .padding(Spacing.s4),
) {
    Icon(painterResource(R.drawable.ic_plus), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(16.dp))
    Text(stringResource(R.string.collection_new), style = MaterialTheme.typography.labelLarge, color = PubkyColors.Foreground)
}

/**
 * The New Collection sheet (iOS `NewCollectionSheet`) over the app, while [CollectionCuration.form] is there. [open]s the page of what it made.
 * The buttons scroll with the fields: pinned over a keyboard, as iOS's, they leave a small screen no room for these.
 */
@Composable
internal fun NewCollectionSheet(curation: CollectionCuration, open: (PostLink.Post) -> Unit) {
    val made = curation.opening
    LaunchedEffect(made) {
        if (made == null) return@LaunchedEffect
        open(made)
        curation.hasOpened()
    }
    // Outside the sheet, so that a rebuilt activity gets what was picked meanwhile.
    val choose = rememberCoverPicker(curation)
    val form = curation.form
    // Stays drawn while the sheet slides away.
    var last by remember { mutableStateOf(form) }
    LaunchedEffect(form) { if (form != null) last = form }
    val drawn = form ?: last
    val title = stringResource(if (drawn?.showsIntro == true) R.string.collection_intro_title else R.string.collection_new)
    ProfileSheet(title, isOpen = form != null, close = curation::closeForm, stays = form?.isSaving == true) {
        drawn?.let { NewCollectionSteps(it, choose, cancel = curation::closeForm) }
    }
}

/** The system's photo picker, which needs no permission, for one picture. */
@Composable
private fun rememberCoverPicker(curation: CollectionCuration): () -> Unit {
    val context = LocalContext.current.applicationContext
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        val form = curation.form?.takeIf { it.awaitsPick } ?: return@rememberLauncherForActivityResult
        form.awaitsPick = false
        if (uri != null) form.pick(UriContent(context, uri))
    }
    return remember(curation, picker) {
        {
            curation.form?.let { form ->
                form.awaitsPick = true
                try {
                    picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                } catch (_: ActivityNotFoundException) {
                    form.awaitsPick = false
                }
            }
        }
    }
}

/** What the sheet holds. Split from it so a test can size it: a sheet is a window of its own and ignores a test's size. */
@Composable
internal fun NewCollectionSteps(form: NewCollectionModel, chooseCover: () -> Unit, cancel: () -> Unit) {
    // Counted, as the room can change and be the same again before this is composed.
    var resizes by remember { mutableIntStateOf(0) }
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s6),
        modifier = Modifier
            .testTag(TestTags.COLLECTIONS_NEW_SHEET)
            .fillMaxWidth()
            .imePadding()
            .onSizeChanged { resizes++ }
            .verticalScroll(rememberScrollState())
            .padding(start = Spacing.s6, end = Spacing.s6, bottom = Spacing.s6),
    ) {
        if (form.showsIntro) Intro(form::continueToForm, cancel) else Fields(form, resizes, chooseCover, cancel)
    }
}

@Composable
private fun Intro(goOn: () -> Unit, cancel: () -> Unit) {
    FormHeading(stringResource(R.string.collection_intro_title))
    Text(stringResource(R.string.collection_intro_text), style = BodyStyle, color = PubkyColors.SecondaryForeground)
    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth()) {
        Image(
            painterResource(R.drawable.collections_onboarding),
            contentDescription = stringResource(R.string.collection_intro_a11y_illustration),
            modifier = Modifier.size(192.dp),
        )
    }
    Text(stringResource(R.string.collection_intro_note), style = CaptionStyle, color = PubkyColors.MutedForeground)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        PubkyButton(
            text = stringResource(R.string.collection_intro_continue),
            onClick = goOn,
            variant = PubkyButtonVariant.Action,
            modifier = Modifier.testTag(TestTags.COLLECTIONS_INTRO_CONTINUE),
            size = PubkyButtonSize.Large,
        )
        PubkyButton(
            text = stringResource(R.string.collection_form_cancel),
            onClick = cancel,
            variant = PubkyButtonVariant.Outline,
            modifier = Modifier.testTag(TestTags.COLLECTIONS_INTRO_CANCEL),
            size = PubkyButtonSize.Large,
        )
    }
}

@Composable
private fun Fields(form: NewCollectionModel, resizes: Int, chooseCover: () -> Unit, cancel: () -> Unit) {
    FormHeading(stringResource(R.string.collection_new))
    KeptInView(resizes) {
        FormField(
            value = form.name,
            type = form::typeName,
            label = stringResource(R.string.collection_form_title),
            hint = stringResource(R.string.collection_form_title_hint),
            error = form.nameError,
            tag = TestTags.COLLECTION_FORM_NAME,
            keyboard = KeyboardOptions(KeyboardCapitalization.Sentences, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            minHeight = 56.dp,
            cut = remember(form) { CodePointLimit(form.limits.name) },
            enabled = !form.isSaving,
        )
    }
    KeptInView(resizes) {
        FormField(
            value = form.description,
            type = form::typeDescription,
            label = stringResource(R.string.collection_form_description),
            hint = stringResource(R.string.collection_form_description_hint),
            error = null,
            tag = TestTags.COLLECTION_FORM_DESCRIPTION,
            keyboard = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            minHeight = 56.dp,
            cut = remember(form) { CodePointLimit(form.limits.description) },
            enabled = !form.isSaving,
        )
    }
    LayoutPicker(form)
    if (form.canPickCover) Background(form, chooseCover)
    form.error?.let { FormError(stringResource(it), TestTags.COLLECTION_FORM_ERROR) }
    Sharing(stacked = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE, Spacing.s4) { share ->
        PubkyButton(
            text = stringResource(R.string.collection_form_cancel),
            onClick = cancel,
            variant = PubkyButtonVariant.Outline,
            modifier = share.testTag(TestTags.COLLECTION_FORM_CANCEL),
            size = PubkyButtonSize.Large,
            enabled = !form.isSaving,
        )
        PubkyButton(
            text = stringResource(if (form.isSaving) R.string.collection_form_saving else R.string.collection_form_save),
            onClick = form::save,
            variant = PubkyButtonVariant.Action,
            // That it is being saved is said.
            modifier = share.testTag(TestTags.COLLECTION_FORM_SAVE).semantics { if (form.isSaving) liveRegion = LiveRegionMode.Polite },
            size = PubkyButtonSize.Large,
            enabled = form.canSave,
            busy = form.isSaving,
        )
    }
}

/** As in the sheet of the statuses: the whole [field] stays over a keyboard that opens. */
@Composable
private fun KeptInView(resizes: Int, field: @Composable () -> Unit) {
    val frame = remember { BringIntoViewRequester() }
    var isTyping by remember { mutableStateOf(false) }
    LaunchedEffect(isTyping, resizes) { if (isTyping) frame.bringIntoView() }
    Box(Modifier.bringIntoViewRequester(frame).onFocusChanged { isTyping = it.hasFocus }) { field() }
}

/** Icons over a line, bright for the chosen one, which each says of itself. */
@Composable
private fun LayoutPicker(form: NewCollectionModel) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
    SectionLabel(stringResource(R.string.collection_form_layout))
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        for (layout in CollectionLayout.entries) {
            val isChosen = form.layout == layout
            val spoken = stringResource(layout.title)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .weight(1f)
                    .testTag(TestTags.collectionFormLayout(layout.wire))
                    .selectable(isChosen, enabled = !form.isSaving, role = Role.RadioButton) { form.choose(layout) }
                    .semantics { contentDescription = spoken },
            ) {
                Icon(
                    painterResource(layout.icon),
                    contentDescription = null,
                    tint = if (isChosen) PubkyColors.Foreground else PubkyColors.MutedForeground,
                    modifier = Modifier.padding(vertical = 14.dp).size(20.dp),
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(if (isChosen) PubkyColors.Foreground else PubkyColors.Border))
            }
        }
    }
}

@get:StringRes
private val CollectionLayout.title: Int
    get() = when (this) {
        CollectionLayout.GRID -> R.string.collection_layout_grid
        CollectionLayout.LIST -> R.string.collection_layout_list
        CollectionLayout.VISUAL -> R.string.collection_layout_visual
    }

@get:DrawableRes
private val CollectionLayout.icon: Int
    get() = when (this) {
        CollectionLayout.GRID -> R.drawable.ic_layout_dashboard
        CollectionLayout.LIST -> R.drawable.ic_rows_4
        CollectionLayout.VISUAL -> R.drawable.ic_grid_2x2
    }

/** A card with "Add image" or, over the picture, "Remove image". */
@Composable
private fun Background(form: NewCollectionModel, choose: () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
    SectionLabel(stringResource(R.string.collection_form_background))
    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth().heightIn(min = 128.dp).clip(CardShape).background(PubkyColors.Card)) {
        val file = form.cover?.file
        // Its name is random, and it is no address: only the file is ever read.
        val picture = rememberPicture(file?.name, COVER_POINTS, file)
        if (picture is PicturePhase.Loaded) {
            Image(picture.image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize().testTag(TestTags.COLLECTION_FORM_COVER))
        }
        if (form.isPreparingCover) {
            CircularProgressIndicator(color = PubkyColors.Brand)
        } else {
            val hasCover = file != null
            PubkyButton(
                text = stringResource(if (hasCover) R.string.collection_form_remove_image else R.string.collection_form_add_image),
                onClick = if (hasCover) form::removeCover else choose,
                variant = PubkyButtonVariant.Secondary,
                modifier = Modifier.testTag(if (hasCover) TestTags.COLLECTION_FORM_REMOVE_IMAGE else TestTags.COLLECTION_FORM_ADD_IMAGE),
                size = PubkyButtonSize.Small,
                fullWidth = false,
                enabled = !form.isSaving,
                icon = if (hasCover) R.drawable.ic_trash_2 else R.drawable.ic_picture,
            )
        }
    }
    form.coverError?.let { FormError(stringResource(it), TestTags.COLLECTION_FORM_COVER_ERROR) }
}

/** iOS's, for the longest side. */
private val COVER_POINTS = 400.dp
