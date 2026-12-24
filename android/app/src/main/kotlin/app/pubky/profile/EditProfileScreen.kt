package app.pubky.profile

import android.content.ActivityNotFoundException
import android.content.ClipData
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.attachments.UriContent
import app.pubky.home.LoadPhase
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.SpinnerRow
import app.pubky.home.messageFor
import app.pubky.ui.Avatar
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.ScreenTopBar
import app.pubky.ui.TestTags
import app.pubky.ui.pane
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.launch
import java.util.Locale

/** Keeps the form while its screen is on a back stack, and tells it when that is over. */
private class EditProfileHolder(val model: EditProfileModel) : ViewModel() {
    override fun onCleared() = model.leave()
}

/**
 * The viewer's Edit profile (iOS `EditProfileView` in its `.edit` mode). Cancel and back leave without a question and drop what was typed,
 * as on iOS. A save goes on when the screen goes; the app shows the profile once it is stored ([OwnProfile.showsSaved]).
 */
@Composable
fun EditProfileRoute(own: OwnProfile, viewer: String, back: () -> Unit, modifier: Modifier = Modifier) {
    val model = viewModel(key = "editProfile:$viewer") { EditProfileHolder(own.edit()) }.model
    val leave by rememberUpdatedState(back)
    // Also one that comes back with another destination's stack after it was saved.
    LaunchedEffect(model.isSaved) { if (model.isSaved) leave() }
    val title = stringResource(R.string.edit_profile_title)
    Column(modifier.fillMaxSize().testTag(TestTags.SCREEN_EDIT_PROFILE).pane(title)) {
        ScreenTopBar(title, back, TestTags.EDIT_PROFILE_BACK)
        Column(
            verticalArrangement = Arrangement.spacedBy(Spacing.s6),
            modifier = Modifier
                .fillMaxSize()
                .testTag(TestTags.EDIT_PROFILE_FORM)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.s4, vertical = Spacing.s6),
        ) {
            FormHeader(viewer)
            EditProfileForm(model, submit = { model.save() }) { share ->
                PubkyButton(
                    text = stringResource(R.string.edit_profile_cancel),
                    onClick = back,
                    variant = PubkyButtonVariant.Outline,
                    size = PubkyButtonSize.Large,
                    enabled = !model.isSaving,
                    modifier = share.testTag(TestTags.EDIT_PROFILE_CANCEL),
                )
            }
        }
    }
}

/** The form itself, which it has filled in, for a column that scrolls: Edit profile's, and the onboarding's. [leave] is drawn beside the button that saves. */
@Composable
internal fun EditProfileForm(model: EditProfileModel, submit: () -> Unit, leave: @Composable (share: Modifier) -> Unit) {
    val choose = rememberAvatarPicker(model)
    LaunchedEffect(model) { model.load() }
    when (val phase = model.phase) {
        LoadPhase.Loaded -> Form(model, choose.takeIf { model.canChangeAvatar }, submit, leave)
        is LoadPhase.Failed -> NotLoaded(stringResource(messageFor(phase.error)), model::retry)
        else -> SpinnerRow()
    }
    model.pendingCrop?.let { source ->
        key(source) { AvatarCropScreen(source, done = model::crop, cancel = model::cancelCrop) }
    }
}

/** Opens the system's photo picker, which needs no permission, for one picture. */
@Composable
private fun rememberAvatarPicker(model: EditProfileModel): () -> Unit {
    val context = LocalContext.current.applicationContext
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null && model.awaitsPick) model.pick(UriContent(context, uri))
        model.awaitsPick = false
    }
    return remember(model, picker) {
        {
            model.awaitsPick = true
            try {
                picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
            } catch (_: ActivityNotFoundException) {
                model.awaitsPick = false
            }
        }
    }
}

@Composable
private fun FormHeader(viewer: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        val end = stringResource(R.string.edit_profile_heading_end)
        val heading = stringResource(R.string.edit_profile_heading, end)
        Text(
            text = buildAnnotatedString {
                append(heading.removeSuffix(end))
                if (heading.endsWith(end)) withStyle(SpanStyle(color = PubkyColors.Brand)) { append(end) }
            },
            style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 48.sp, lineHeight = 48.sp),
            color = PubkyColors.Foreground,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(R.string.edit_profile_subtitle),
            style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Light, fontSize = 20.sp, lineHeight = 28.sp),
            color = PubkyColors.MutedForeground,
        )
        CopyPubkyPill(viewer, Modifier, fullWidth = false)
    }
}

@Composable
private fun NotLoaded(message: String, retry: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.s8),
    ) {
        Text(
            text = message,
            style = CaptionStyle,
            color = PubkyColors.MutedForeground,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        PubkyButton(
            text = stringResource(R.string.home_retry),
            onClick = retry,
            variant = PubkyButtonVariant.Outline,
            size = PubkyButtonSize.Small,
            fullWidth = false,
            modifier = Modifier.testTag(TestTags.EDIT_PROFILE_RETRY),
        )
    }
}

@Composable
private fun Form(model: EditProfileModel, chooseAvatar: (() -> Unit)?, submit: () -> Unit, leave: @Composable (share: Modifier) -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s6),
        modifier = Modifier.fillMaxWidth().background(PubkyColors.Card, RoundedCornerShape(8.dp)).padding(Spacing.s6),
    ) {
        // The fields keep their own text: with another profile in the form they start anew.
        key(model.fillings) { NameAndBio(model) }
        LinksSection(model)
        AvatarSection(model, chooseAvatar)
    }
    val large = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Sharing(large, Spacing.s4) { share ->
        leave(share)
        PubkyButton(
            text = stringResource(model.submitText.text),
            onClick = submit,
            variant = PubkyButtonVariant.Action,
            size = PubkyButtonSize.Large,
            enabled = model.canSubmit,
            busy = model.isSaving,
            // How far a save is, is said as it goes.
            modifier = share.testTag(TestTags.EDIT_PROFILE_SAVE).semantics { if (model.isSaving) liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun NameAndBio(model: EditProfileModel) = Section(R.string.edit_profile_section) {
    val name = stringResource(R.string.edit_profile_name)
    FormField(
        value = model.name,
        type = model::typeName,
        label = name,
        shownLabel = stringResource(R.string.edit_profile_name_required, name),
        hint = stringResource(R.string.edit_profile_name_hint),
        error = model.nameError,
        tag = TestTags.EDIT_PROFILE_NAME,
        keyboard = KeyboardOptions(KeyboardCapitalization.Words, autoCorrectEnabled = false, imeAction = ImeAction.Next),
    )
    FormField(
        value = model.bio,
        type = model::typeBio,
        label = stringResource(R.string.edit_profile_bio),
        hint = stringResource(R.string.edit_profile_bio_hint),
        error = model.bioError,
        tag = TestTags.EDIT_PROFILE_BIO,
        keyboard = KeyboardOptions(KeyboardCapitalization.Sentences),
        lines = 3..8,
    )
}

@Composable
private fun Section(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s6)) {
        FormHeading(stringResource(title))
        content()
    }
}

@Composable
internal fun FormHeading(text: String) = Text(
    text = text,
    style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 32.sp),
    color = PubkyColors.Foreground,
    modifier = Modifier.semantics { heading() },
)

@Composable
private fun LinksSection(model: EditProfileModel) = Section(R.string.edit_profile_section_links) {
    model.links.forEachIndexed { index, row ->
        // By the row, so what is being typed stays where it is when a row above it is removed.
        key(row.id) {
            val label = row.link.title.uppercase(Locale.ROOT)
            FormField(
                value = row.link.url,
                type = { model.typeLink(row.id, it) },
                label = label,
                hint = stringResource(if (ProfileFormRules.isX(label)) R.string.edit_profile_link_hint_x else R.string.edit_profile_link_hint),
                error = model.linkErrors[row.id],
                tag = TestTags.editProfileLink(index),
                keyboard = AddressKeyboard,
            ) {
                FieldButton(
                    icon = R.drawable.ic_trash_2,
                    label = stringResource(R.string.edit_profile_remove_link, label),
                    onClick = { model.removeLink(row.id) },
                    modifier = Modifier.testTag(TestTags.editProfileRemoveLink(index)),
                )
            }
        }
    }
    if (model.canAddLink) {
        var isAdding by rememberSaveable { mutableStateOf(false) }
        PubkyButton(
            text = stringResource(R.string.edit_profile_add_link),
            onClick = { isAdding = true },
            variant = PubkyButtonVariant.Secondary,
            size = PubkyButtonSize.Small,
            fullWidth = false,
            icon = R.drawable.ic_link,
            modifier = Modifier.testTag(TestTags.EDIT_PROFILE_ADD_LINK),
        )
        ProfileSheet(stringResource(R.string.edit_profile_add_link), isAdding, close = { isAdding = false }) {
            key(model.newLink) { NewLinkFields(model.newLink, cancel = { isAdding = false }) { if (model.addLink()) isAdding = false } }
        }
    }
}

/** What the "Add link" sheet holds. Split from it so a test can size it, as [StatusChoices] is. */
@Composable
internal fun NewLinkFields(link: NewLink, cancel: () -> Unit, save: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s6),
        modifier = Modifier
            .fillMaxWidth()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = Spacing.s6, end = Spacing.s6, bottom = Spacing.s6),
    ) {
        FormHeading(stringResource(R.string.edit_profile_add_link))
        FormField(
            value = link.label,
            type = link::typeLabel,
            label = stringResource(R.string.edit_profile_new_label),
            hint = stringResource(R.string.edit_profile_new_label_hint),
            error = link.labelError,
            tag = TestTags.EDIT_PROFILE_NEW_LABEL,
            maxUnits = link.maxLabelUnits,
            keyboard = KeyboardOptions(KeyboardCapitalization.Words, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            minHeight = 56.dp,
        )
        FormField(
            value = link.url,
            type = link::typeUrl,
            label = stringResource(R.string.edit_profile_new_url),
            hint = stringResource(R.string.edit_profile_new_url_hint),
            error = link.urlError,
            tag = TestTags.EDIT_PROFILE_NEW_URL,
            maxUnits = link.maxUrlUnits,
            keyboard = AddressKeyboard,
            minHeight = 56.dp,
        ) {
            FieldButton(
                icon = R.drawable.ic_clipboard,
                label = stringResource(R.string.edit_profile_copy_url),
                onClick = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, link.url))) } },
                modifier = Modifier.testTag(TestTags.EDIT_PROFILE_COPY_URL),
            )
        }
        Sharing(LocalDensity.current.fontScale >= REFLOW_FONT_SCALE, Spacing.s4) { share ->
            PubkyButton(
                text = stringResource(R.string.edit_profile_cancel),
                onClick = cancel,
                variant = PubkyButtonVariant.Outline,
                size = PubkyButtonSize.Large,
                modifier = share,
            )
            PubkyButton(
                text = stringResource(R.string.edit_profile_save_link),
                onClick = save,
                variant = PubkyButtonVariant.Action,
                size = PubkyButtonSize.Large,
                enabled = link.canSave,
                modifier = share.testTag(TestTags.EDIT_PROFILE_SAVE_LINK),
            )
        }
    }
}

@Composable
private fun AvatarSection(model: EditProfileModel, choose: (() -> Unit)?) = Section(R.string.edit_profile_section_avatar) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.s6),
        modifier = Modifier.fillMaxWidth(),
    ) {
        val name = model.name.trim().ifEmpty { null }
        Avatar(
            name = name,
            size = AVATAR,
            user = model.seed.takeIf { model.hasPicture },
            file = (model.avatar as? EditProfileModel.Avatar.Picked)?.picture?.file,
            modifier = if (choose == null) Modifier else Modifier.chooses(choose, enabled = !model.isSaving),
        )
        if (!model.hasPicture && choose != null) {
            PubkyButton(
                text = stringResource(R.string.edit_profile_choose_file),
                onClick = choose,
                variant = PubkyButtonVariant.Secondary,
                size = PubkyButtonSize.Small,
                fullWidth = false,
                enabled = !model.isSaving,
                icon = R.drawable.ic_file,
                modifier = Modifier.testTag(TestTags.EDIT_PROFILE_AVATAR_ACTION),
            )
        } else if (model.hasPicture) {
            PubkyButton(
                text = stringResource(R.string.edit_profile_remove_avatar),
                onClick = model::removeAvatar,
                variant = PubkyButtonVariant.Secondary,
                size = PubkyButtonSize.Small,
                fullWidth = false,
                enabled = !model.isSaving,
                icon = R.drawable.ic_trash_2,
                modifier = Modifier.testTag(TestTags.EDIT_PROFILE_AVATAR_ACTION),
            )
        }
        model.avatarError?.let { FormError(stringResource(it)) }
    }
}

private fun Modifier.chooses(choose: () -> Unit, enabled: Boolean) = composed {
    val label = stringResource(R.string.edit_profile_choose_avatar)
    testTag(TestTags.EDIT_PROFILE_CHOOSE_AVATAR).clip(CircleShape).clickable(enabled, role = Role.Button, onClick = choose).semantics { contentDescription = label }
}

/**
 * A label over a field with a dashed line round it, red with the error under it: iOS `FormField`. The label is only drawn; the field says
 * it, and what is wrong with it, itself. [action] is at its end.
 */
@Composable
internal fun FormField(
    value: String,
    type: (String) -> Unit,
    label: String,
    hint: String,
    error: FieldError?,
    tag: String,
    keyboard: KeyboardOptions,
    shownLabel: String = label,
    lines: IntRange = 1..1,
    minHeight: Dp = 48.dp,
    /** How many UTF-16 units it takes; null for as many as are typed. */
    maxUnits: Int? = null,
    /** Another cut than by [maxUnits]. */
    cut: InputTransformation? = null,
    enabled: Boolean = true,
    action: (@Composable () -> Unit)? = null,
) {
    // The field has the text and tells the model of each change; the model never changes what is in a field that is shown.
    val typed = remember { TextFieldState(value) }
    val tell by rememberUpdatedState(type)
    LaunchedEffect(typed) {
        var told = value
        snapshotFlow { typed.text.toString() }.collect { text ->
            if (text != told) {
                told = text
                tell(text)
            }
        }
    }
    val isSingle = lines.last == 1
    val wrong = error?.words()
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2)) {
        Text(
            text = shownLabel.uppercase(Locale.ROOT),
            style = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 1.2.sp),
            color = PubkyColors.MutedForeground,
            modifier = Modifier.clearAndSetSemantics {},
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .dashedBorder(if (wrong == null) PubkyColors.Border else PubkyColors.Destructive)
                .heightIn(min = minHeight),
        ) {
            BasicTextField(
                state = typed,
                inputTransformation = cut ?: remember(maxUnits) { maxUnits?.let(::cutTo) },
                enabled = enabled,
                textStyle = MediumBody.copy(color = PubkyColors.Foreground),
                cursorBrush = SolidColor(PubkyColors.Brand),
                keyboardOptions = keyboard,
                lineLimits = if (isSingle) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(lines.first, lines.last),
                modifier = Modifier.weight(1f).testTag(tag).semantics {
                    contentDescription = label
                    if (wrong != null) error(wrong)
                },
                decorator = { field ->
                    Box(
                        contentAlignment = if (isSingle) Alignment.CenterStart else Alignment.TopStart,
                        modifier = Modifier.heightIn(min = minHeight).padding(start = Spacing.s3, end = if (action == null) Spacing.s3 else 0.dp, top = Spacing.s2, bottom = Spacing.s2),
                    ) {
                        if (typed.text.isEmpty()) Text(hint, style = MediumBody, color = PubkyColors.MutedForeground, modifier = Modifier.clearAndSetSemantics {})
                        field()
                    }
                },
            )
            action?.invoke()
        }
        if (wrong != null) FormError(wrong)
    }
}

/** Said when it appears, too. */
@Composable
internal fun FormError(text: String, tag: String = TestTags.EDIT_PROFILE_ERROR) = Text(
    text = text,
    style = CaptionStyle,
    color = PubkyColors.Destructive,
    modifier = Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
)

@Composable
private fun FieldError.words(): String = if (limit == null) stringResource(message) else stringResource(message, limit)

@Composable
private fun FieldButton(icon: Int, label: String, onClick: () -> Unit, modifier: Modifier) =
    IconButton(onClick = onClick, modifier = modifier) {
        Icon(painterResource(icon), contentDescription = label, tint = PubkyColors.MutedForeground, modifier = Modifier.padding(4.dp))
    }

internal fun Modifier.dashedBorder(color: Color) = drawBehind {
    val line = 1.dp.toPx()
    val dash = 4.dp.toPx()
    drawRoundRect(
        color = color,
        topLeft = Offset(line / 2, line / 2),
        size = Size(size.width - line, size.height - line),
        cornerRadius = CornerRadius(8.dp.toPx()),
        style = Stroke(line, pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash))),
    )
}

private val AddressKeyboard =
    KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next)

private val AVATAR = 192.dp
