package app.pubky.home

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.delete
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.nexus.NexusTag
import app.pubky.nexus.TimelinePost
import app.pubky.posttext.PostLink
import app.pubky.profile.ProfileTagsViewModel
import app.pubky.profile.TAGGERS_SHOWN
import app.pubky.profile.TaggedRow
import app.pubky.social.LocalTagging
import app.pubky.social.TagTarget
import app.pubky.social.Tagging
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.text.BreakIterator
import java.util.Locale

/** The tags of a card's post where the viewer can change them: as chips, or [isOpen] in the panel its tag pill opens and closes. */
internal class PostTagging(
    val tagging: Tagging,
    val target: TagTarget,
    /** As Nexus gave them. */
    val nexus: List<NexusTag>,
    val isOpen: Boolean,
    val toggle: () -> Unit,
    /** Only for what an accessibility service is told: a repost can offer its own tags and those of the collection in it. */
    val isCollection: Boolean = false,
)

/** For [post], the one the card's tags and counts belong to ([actionTarget]); null without one, and where nothing can be written. */
@Composable
internal fun rememberPostTagging(post: TimelinePost?, isCollection: Boolean = false): PostTagging? {
    var isOpen by rememberSaveable(post?.id) { mutableStateOf(false) }
    val tagging = LocalTagging.current
    return if (tagging == null || post == null) null else PostTagging(tagging, TagTarget.of(post), post.post.tags, isOpen, { isOpen = !isOpen }, isCollection)
}

/**
 * The tags of a card's post (iOS `TagsEditor`): labels where nothing can be written, else what [PostTagging] says. The chips have no semantics
 * but their text, as every control of a card: for an accessibility service the panel, which the card offers as one action, has them all. With
 * [isSingleRow] the chips are on one row ([TagChips]).
 */
@Composable
internal fun PostTags(post: TimelinePost, tagging: PostTagging?, openProfile: ((PostLink.Profile) -> Unit)?, isSingleRow: Boolean = false) {
    when {
        tagging == null -> if (post.post.tags.isNotEmpty()) Tags(post.post.tags)
        tagging.isOpen -> TagPanel(tagging, openProfile)
        else -> TagChips(tagging.tagging, tagging.target, tagging.nexus, isPartOfCard = true, isSingleRow = isSingleRow)
    }
}

/**
 * A chip for each tag of [target], of which Nexus gave [nexus]: a tap adds the viewer's tag or removes it, and the "+" at the end opens a field
 * for another. No more than [limit] of them, and then how many are left out. They wrap, or with [isSingleRow] stay on one row that scrolls sideways,
 * each no wider than the row.
 */
@Composable
internal fun TagChips(tagging: Tagging, target: TagTarget, nexus: List<NexusTag>, isPartOfCard: Boolean, limit: Int = Int.MAX_VALUE, isSingleRow: Boolean = false) {
    val tags = tagging.own.shown(target, nexus)
    var isAdding by rememberSaveable(target) { mutableStateOf(false) }
    val chips = @Composable { chip: Modifier ->
        for (tag in tags.take(limit)) TagChip(tagging, target, tag, nexus, TestTags.tagChip(tag.label), chip, isPartOfCard)
        if (tags.size > limit) {
            Text(
                stringResource(R.string.profile_more_taggers, tags.size - limit),
                style = TagStyle.copy(fontWeight = FontWeight.Medium),
                color = PubkyColors.MutedForeground,
            )
        }
        if (isAdding) {
            TagField(isAsked = true, close = { isAdding = false }) { tagging.add(target, it, nexus) }
        } else {
            AddTagButton(isPartOfCard) { isAdding = true }
        }
    }
    // Each chip brings the space above and below it.
    val spacing = Arrangement.spacedBy(Spacing.s2)
    if (isSingleRow) {
        BoxWithConstraints {
            // What scrolls is measured without a width, of which [TagLabel] would give its label none.
            val chip = Modifier.widthIn(max = maxWidth)
            val scroll = rememberScrollState()
            // An item of its own, which says its tags, or the card would be said to scroll. Without any it would say nothing, and there is nothing to scroll.
            val item = if (tags.isEmpty()) Modifier else Modifier.semantics(mergeDescendants = true) {}.horizontalScroll(scroll)
            Row(horizontalArrangement = spacing, verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag(TestTags.TAG_ROW).then(item)) { chips(chip) }
        }
    } else {
        FlowRow(horizontalArrangement = spacing, itemVerticalAlignment = Alignment.CenterVertically) { chips(Modifier) }
    }
}

/** A tag that is a button (iOS `TagChipView`): 32 dp high to look at and 48 dp to touch, bordered when it is the viewer's too, and faded while its write is out. */
@Composable
internal fun TagChip(tagging: Tagging, target: TagTarget, tag: NexusTag, nexus: List<NexusTag>, testTag: String, modifier: Modifier = Modifier, isPartOfCard: Boolean = false) {
    val isOwn = tagging.own.isOwn(tag)
    val hint = stringResource(if (isOwn) R.string.tag_a11y_remove else R.string.tag_a11y_add)
    val spoken = tagPhrase(tag)
    val interactions = remember { MutableInteractionSource() }
    Box(if (isPartOfCard) modifier.testTag(testTag).spokenText(spoken) else modifier) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .then(if (isPartOfCard) Modifier else Modifier.testTag(testTag))
                .defaultMinSize(minWidth = TARGET, minHeight = TARGET)
                .alpha(if (tagging.own.isPending(target, tag.label)) 0.5f else 1f)
                // Enabled also while its write is out, when a press does nothing: disabled, the tap would open the card.
                .clickable(interactions, indication = null, onClickLabel = hint, role = Role.Button) { tagging.toggle(target, tag.label, nexus) }
                .semantics { selected = isOwn },
        ) { TagLabel(tag, Modifier.clip(TagShape).indication(interactions, ripple()), isOwn = isOwn) }
    }
}

/** The "+" after the chips: 32 dp to look at, where a chip in its place would begin, and 48 dp to touch. */
@Composable
private fun AddTagButton(isPartOfCard: Boolean, open: () -> Unit) {
    val label = stringResource(R.string.composer_a11y_add_tag)
    Box(if (isPartOfCard) Modifier.testTag(TestTags.TAG_ADD).clearAndSetSemantics {} else Modifier) {
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .then(if (isPartOfCard) Modifier else Modifier.testTag(TestTags.TAG_ADD))
                .size(TARGET)
                .clickable(role = Role.Button, onClick = open)
                .semantics { contentDescription = label },
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(32.dp).drawBehind {
                    val line = 1.dp.toPx()
                    drawRoundRect(
                        color = PubkyColors.Border,
                        topLeft = Offset(line / 2, line / 2),
                        size = Size(size.width - line, size.height - line),
                        cornerRadius = CornerRadius(8.dp.toPx()),
                        style = Stroke(line, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))),
                    )
                },
            ) { Icon(painterResource(R.drawable.ic_plus), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp)) }
        }
    }
}

/**
 * Figma "Pubky / Post / Tags / New Tag": Done hands what was typed to [add] and empties the field. With [close] it was opened by the "+": it
 * takes the focus, and closes with its "x", when it is left empty, and once it is done.
 */
@Composable
private fun TagField(isAsked: Boolean, close: () -> Unit, add: (String) -> Unit) {
    val label = stringResource(R.string.composer_a11y_add_tag)
    val typed = rememberTextFieldState()
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    // Once: back from another screen or a rotation, the keyboard stays away.
    var hasAsked by rememberSaveable { mutableStateOf(false) }
    var hadFocus by remember { mutableStateOf(false) }
    if (isAsked) {
        LaunchedEffect(Unit) {
            if (!hasAsked) focus.requestFocus()
            hasAsked = true
        }
    }
    Box {
        Box(Modifier.matchParentSize().padding(vertical = 8.dp).border(1.dp, PubkyColors.Border, TagShape))
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                state = typed,
                inputTransformation = CutToLength,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = TagStyle.copy(color = PubkyColors.Foreground),
                cursorBrush = SolidColor(PubkyColors.Brand),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                onKeyboardAction = {
                    val text = typed.text.toString()
                    typed.clearText()
                    focusManager.clearFocus()
                    close()
                    add(text)
                },
                modifier = Modifier
                    .width(128.dp)
                    .focusRequester(focus)
                    .onFocusChanged {
                        if (hadFocus && !it.isFocused && typed.text.isEmpty()) close()
                        hadFocus = it.isFocused
                    }
                    .testTag(TestTags.TAG_FIELD)
                    .semantics { contentDescription = label },
                decorator = { field ->
                    // As the chips have it: 6 dp between the letters and the frame, which begins 8 dp in.
                    Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.heightIn(min = TARGET).padding(start = Spacing.s3, top = 14.dp, bottom = 14.dp)) {
                        if (typed.text.isEmpty()) {
                            Text(stringResource(R.string.composer_tag_hint), style = TagStyle, color = PubkyColors.MutedForeground, maxLines = 1, modifier = Modifier.clearAndSetSemantics {})
                        }
                        field()
                    }
                },
            )
            // The panel's own field stays, so there is nothing to cancel.
            if (isAsked) {
                val cancel = stringResource(R.string.tag_cancel)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .testTag(TestTags.TAG_CANCEL)
                        .size(TARGET)
                        .clickable(role = Role.Button) {
                            focusManager.clearFocus()
                            close()
                        }
                        .semantics { contentDescription = cancel },
                ) { Icon(painterResource(R.drawable.ic_x), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(12.dp)) }
            }
        }
    }
}

/** What goes past [MAX_LENGTH] characters is cut off, as on iOS. Whether the rest is a label, and no longer than one can be, is for the crate to say. */
private val CutToLength = InputTransformation {
    val end = endOfTyped(asCharSequence().toString())
    if (end < length) delete(end, length)
}

/**
 * Where in [text] its first [MAX_LENGTH] characters end. Characters as a reader sees them, however many code points each has: cut inside one, an
 * emoji or an accented letter would become another, and the tag a valid one that nobody typed.
 */
internal fun endOfTyped(text: String): Int {
    val end = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }.next(MAX_LENGTH)
    return if (end == BreakIterator.DONE) text.length else end
}

/**
 * What the tag pill opens in place of the chips (iOS `TagsEditor.expanded`, web `PostTagsPanel`): the field, without the focus, over a row for each
 * tag with who applied it, a page at a time. The rows scroll within a height of their own, so the card stays short. The post view's own five
 * tags stand in until the first page arrives. Its controls are accessibility items of their own, after the card's.
 */
@Composable
private fun TagPanel(shown: PostTagging, openProfile: ((PostLink.Profile) -> Unit)?) {
    val (tagging, target) = shown.tagging to shown.target
    val holder: ProfileTagsViewModel = viewModel(
        key = "tags:${tagging.reader.viewer}:${target.pubky}:${target.postId}",
        factory = ProfileTagsViewModel.factory(tagging.reader, target.pubky, target.postId),
    )
    val state by holder.state.collectAsStateWithLifecycle()
    LaunchedEffect(holder) { holder.onAppear() }
    val nexus = if (state.hasLoaded) state.tags else shown.nexus
    val tags = tagging.own.shown(target, nexus)
    val listState = rememberLazyListState()
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s2),
        // A tap between the controls does not open the post.
        modifier = Modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures {} },
    ) {
        TagField(isAsked = false, close = {}) { tagging.add(target, it, nexus) }
        if (tags.isNotEmpty()) {
            val taggers = remember(tags) { tags.flatMapTo(LinkedHashSet()) { it.taggers.take(TAGGERS_SHOWN) } }
            LaunchedEffect(holder, taggers) { holder.loadTaggers(taggers) }
            LoadMoreAtEnd(listState, generation = 0, lastKey = if (state.hasLoaded) nexus.lastOrNull()?.label else null, progress = state.consumed) { holder.loadMore() }
            val name = stringResource(if (shown.isCollection) R.string.collection_a11y_tag_list else R.string.post_a11y_tag_list)
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(Spacing.s2),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = PANEL_HEIGHT)
                    .testTag(TestTags.TAG_LIST.list)
                    // An item of its own, or the card would be said to scroll.
                    .semantics(mergeDescendants = true) { contentDescription = name },
            ) {
                items(tags, key = { it.label }, contentType = { "tag" }) { TaggedRow(it, state.taggers, openProfile, tagging, target, nexus) }
                pagingRow(state.isLoadingMore && state.hasLoaded, state.pagingError != null, TestTags.TAG_LIST) { holder.loadMore() }
            }
        }
    }
}

/** The tag pill as an action of the card's one accessibility item. It comes out of the actions its links and files share ([actionCount]). */
@Composable
internal fun PostTagging?.actionLabel(): String? = this?.let {
    stringResource(
        when {
            it.isCollection -> if (it.isOpen) R.string.collection_a11y_hide_tags else R.string.collection_a11y_show_tags
            it.isOpen -> R.string.post_a11y_hide_tags
            else -> R.string.post_a11y_show_tags
        },
    )
}

/** How many of a card's actions it takes. */
internal val PostTagging?.actionCount: Int get() = if (this == null) 0 else 1

private val TARGET = 48.dp
private val PANEL_HEIGHT = 320.dp

/** The whole characters the field takes, as many as iOS's. The specs' own limit is in code points, so a label of as many characters can be too long. */
private const val MAX_LENGTH = 20
