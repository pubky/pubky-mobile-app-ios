package app.pubky.collections

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.bookmarks.SaveTarget
import app.pubky.home.BodyStyle
import app.pubky.home.CardShape
import app.pubky.nexus.TimelinePost
import app.pubky.profile.dashedBorder
import app.pubky.ui.SectionLabel
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** The viewer's collections in the "Save post" sheet of [post], and the field that makes one holding it (iOS `PostSaveSheet`). [resizes] counts how often the room for them changed. */
@Composable
internal fun CollectionTargets(post: TimelinePost, curation: CollectionCuration, resizes: Int) {
    val rows = curation.rows(post)
    if (rows.isEmpty() && curation.isLoading) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
            modifier = Modifier.testTag(TestTags.SAVE_LOADING).semantics(mergeDescendants = true) {},
        ) {
            CircularProgressIndicator(color = PubkyColors.MutedForeground, strokeWidth = 2.dp, modifier = Modifier.size(20.dp).clearAndSetSemantics {})
            Text(stringResource(R.string.collections_loading), style = BodyStyle, color = PubkyColors.MutedForeground)
        }
    }
    for (row in rows) {
        SaveTarget(
            icon = R.drawable.ic_library,
            title = row.name,
            isSaved = row.isSaved,
            isBusy = curation.isPending(post, row.collection),
            tag = TestTags.saveCollection(row.collection.details.id),
        ) { curation.toggle(post, row.collection) }
    }
    if (curation.canLoadMore) LoadMore(curation.isLoadingMore) { curation.list.loadMore() }
    NewCollection(post, curation, resizes)
}

@Composable
private fun LoadMore(isBusy: Boolean, load: () -> Unit) = Row(
    verticalAlignment = Alignment.CenterVertically,
    modifier = Modifier
        .fillMaxWidth()
        .testTag(TestTags.SAVE_LOAD_MORE)
        .clip(CardShape)
        .background(PubkyColors.Card)
        .clickable(enabled = !isBusy, role = Role.Button, onClick = load)
        .heightIn(min = 52.dp)
        .padding(horizontal = Spacing.s4),
) {
    Text(stringResource(R.string.collections_load_more), style = BodyStyle, color = PubkyColors.Foreground, modifier = Modifier.weight(1f))
    if (isBusy) CircularProgressIndicator(color = PubkyColors.MutedForeground, strokeWidth = 2.dp, modifier = Modifier.size(20.dp).clearAndSetSemantics {})
}

/** A name and "+": a collection with nothing but that and [post], shown as Cards. */
@Composable
private fun NewCollection(post: TimelinePost, curation: CollectionCuration, resizes: Int) {
    val field = curation.newName
    val isCreating = curation.isCreating
    val canCreate = !isCreating && field.text.isNotBlank()
    // As in the sheet of the statuses: the whole frame stays over a keyboard that opens.
    val frame = remember { BringIntoViewRequester() }
    var isTyping by remember { mutableStateOf(false) }
    LaunchedEffect(isTyping, resizes) { if (isTyping) frame.bringIntoView() }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2), modifier = Modifier.padding(bottom = Spacing.s2)) {
        HorizontalDivider(Modifier.padding(vertical = Spacing.s2), color = PubkyColors.Border)
        SectionLabel(stringResource(R.string.collection_new), Modifier.semantics { heading() })
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .bringIntoViewRequester(frame)
                .dashedBorder(PubkyColors.Input)
                .padding(start = Spacing.s4, end = Spacing.s2),
        ) {
            val label = stringResource(R.string.collection_new_name)
            BasicTextField(
                state = field,
                enabled = !isCreating,
                inputTransformation = remember(curation) { CodePointLimit(curation.limits.name) },
                textStyle = BodyStyle.copy(color = PubkyColors.Foreground),
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                // The keyboard stays when nothing was made.
                onKeyboardAction = { hide -> if (curation.createWith(post)) hide() },
                lineLimits = TextFieldLineLimits.SingleLine,
                cursorBrush = SolidColor(PubkyColors.Brand),
                decorator = { inner ->
                    Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.heightIn(min = 56.dp)) {
                        if (field.text.isEmpty()) Text(label, style = BodyStyle, color = PubkyColors.MutedForeground, modifier = Modifier.clearAndSetSemantics {})
                        inner()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag(TestTags.SAVE_NEW_NAME)
                    .onFocusChanged { isTyping = it.isFocused }
                    .semantics { contentDescription = label },
            )
            CreateButton(canCreate, isCreating) { curation.createWith(post) }
        }
    }
}

/** iOS's circle of 32 points, in 48 dp to touch. */
@Composable
private fun CreateButton(isEnabled: Boolean, isBusy: Boolean, create: () -> Unit) {
    val label = stringResource(R.string.collection_new_create)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(48.dp)
            .testTag(TestTags.SAVE_NEW_CREATE)
            .clip(CircleShape)
            .clickable(enabled = isEnabled, role = Role.Button, onClick = create)
            .semantics { contentDescription = label }
            .alpha(if (isEnabled || isBusy) 1f else 0.5f),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(32.dp).background(PubkyColors.Secondary, CircleShape)) {
            if (isBusy) {
                CircularProgressIndicator(color = PubkyColors.Foreground, strokeWidth = 2.dp, modifier = Modifier.size(16.dp).clearAndSetSemantics {})
            } else {
                Icon(painterResource(R.drawable.ic_plus), contentDescription = null, tint = PubkyColors.Foreground, modifier = Modifier.size(16.dp))
            }
        }
    }
}

/** A field that takes [max] code points, as the specs count a name, and drops what runs over at the end, as iOS's. */
internal fun CodePointLimit(max: Int) = InputTransformation {
    val text = asCharSequence()
    if (Character.codePointCount(text, 0, text.length) > max) replace(Character.offsetByCodePoints(text, 0, max), text.length, "")
}
