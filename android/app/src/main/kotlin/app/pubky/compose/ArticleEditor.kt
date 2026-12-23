package app.pubky.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.R
import app.pubky.home.ArticlePicture
import app.pubky.home.COVER_SHAPE
import app.pubky.home.CaptionStyle
import app.pubky.home.CardShape
import app.pubky.home.CardTitleStyle
import app.pubky.home.OpenArticle
import app.pubky.home.PICTURE_POINTS
import app.pubky.home.PreviewedPart
import app.pubky.home.headingStyle
import app.pubky.home.localFile
import app.pubky.home.openArticle
import app.pubky.home.picture
import app.pubky.pictures.LocalPictures
import app.pubky.posttext.ArticleContent
import app.pubky.posttext.PostTextCache
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/** The parts of [article], of which one is [show]n (iOS `ArticleSectionPicker`): as wide as the screen, and wider ones scroll. */
@Composable
internal fun ArticleSections(article: ArticleDraft, show: (ArticleSection) -> Unit) {
    val name = stringResource(R.string.article_sections)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Spacing.s4)) {
        val width = maxWidth / article.sections.size
        Row(
            Modifier
                .testTag(TestTags.COMPOSER_ARTICLE_SECTIONS)
                .semantics { contentDescription = name }
                .horizontalScroll(rememberScrollState())
                .selectableGroup(),
        ) {
            for (section in article.sections) {
                val isSelected = section == article.section
                val view = remember { BringIntoViewRequester() }
                if (isSelected) LaunchedEffect(view) { view.bringIntoView() }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .bringIntoViewRequester(view)
                        .testTag(TestTags.composerArticleSection(section.name.lowercase(Locale.ROOT)))
                        .selectable(selected = isSelected, role = Role.Tab) { show(section) }
                        .widthIn(min = width)
                        .heightIn(min = 48.dp),
                ) {
                    val color = if (isSelected) PubkyColors.Foreground else PubkyColors.MutedForeground
                    Text(
                        stringResource(section.label),
                        style = MaterialTheme.typography.labelLarge,
                        color = color,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = Spacing.s2),
                    )
                    Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(if (isSelected) color else PubkyColors.Border))
                    }
                }
            }
        }
    }
}

/** The part of [article] that is shown, but the preview, and under each the tags, which line up with it as there is no avatar. */
@Composable
internal fun ArticleEditor(model: ComposerModel, article: ArticleDraft, pickers: ComposerPickers, focus: FocusRequester, caret: CaretPlace, toText: () -> Unit) {
    when (article.section) {
        ArticleSection.CONTENT -> {
            ComposerTextField(model, focus, Modifier, caret)
            LengthWarning(model)
        }
        ArticleSection.TITLE -> ComposerField(
            article.title.field,
            article.title.inputTransformation,
            stringResource(R.string.article_section_title),
            model.isEditable,
            Modifier.testTag(TestTags.COMPOSER_ARTICLE_TITLE),
            style = TitleStyle,
            lines = TextFieldLineLimits.SingleLine,
            caret = caret,
        )
        ArticleSection.HEADER -> CoverSlot(model, pickers.photos)
        // A list of its own.
        ArticleSection.PREVIEW -> Unit
    }
    ArticleTags(model, toText)
}

@Composable
private fun ArticleTags(model: ComposerModel, toText: () -> Unit) {
    if (!model.isEdit) ComposerTags(model, Modifier.padding(top = Spacing.s4), toText)
}

@Composable
private fun LengthWarning(model: ComposerModel) {
    val warning = ArticleRules.lengthWarning(model.textField.text.toString(), model.limits) ?: return
    Text(
        text = stringResource(warning.message),
        style = CaptionStyle,
        color = if (warning == ArticleRules.LengthWarning.REACHED) PubkyColors.Destructive else PubkyColors.MutedForeground,
        modifier = Modifier
            .padding(top = Spacing.s2)
            .testTag(TestTags.COMPOSER_ARTICLE_WARNING)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** The cover (iOS `ArticleCoverSlot`): a card with "Add image" while there is none, then the picture as it will be shown, with "Remove image". */
@Composable
private fun CoverSlot(model: ComposerModel, pick: () -> Unit) {
    val cover = model.attachments.items.firstOrNull()
    if (cover == null) {
        Box(Modifier.fillMaxWidth().heightIn(min = 128.dp).background(PubkyColors.Card, CardShape), contentAlignment = Alignment.Center) {
            SlotButton(R.string.composer_add_image, R.drawable.ic_picture, model.canAttach, TestTags.COMPOSER_COVER_ADD, pick)
        }
        return
    }
    Box(contentAlignment = Alignment.Center) {
        key(cover.id) { DraftCover(cover, Modifier.testTag(TestTags.COMPOSER_COVER)) }
        SlotButton(R.string.article_cover_remove, R.drawable.ic_trash_2, model.isEditable, TestTags.COMPOSER_COVER_REMOVE) { model.removeAttachment(cover.id) }
    }
}

@Composable
private fun SlotButton(label: Int, icon: Int, isEnabled: Boolean, tag: String, act: () -> Unit) = PubkyButton(
    stringResource(label),
    onClick = act,
    variant = PubkyButtonVariant.Secondary,
    size = PubkyButtonSize.Small,
    fullWidth = false,
    enabled = isEnabled,
    icon = icon,
    modifier = Modifier.testTag(tag),
)

@Composable
private fun DraftCover(cover: DraftAttachment, modifier: Modifier) {
    val spoken = stringResource(if (cover.isLoading) R.string.article_cover_loading else R.string.article_cover)
    ArticlePicture(rememberDraftPicture(cover, PICTURE_POINTS), COVER_SHAPE, modifier.picture(spoken))
}

/**
 * What the article will look like (iOS `ArticleComposerPreview`): the title, the cover and the body as the reader draws it, with links that do
 * nothing. The body is read in the background, and as in the reader only the blocks near the screen are drawn.
 *
 * [header] scrolls with it, over it.
 *
 * An edit keeps the cover the post has. iOS looks for it among the post's files alone, where that of a v1 article is not.
 */
@Composable
internal fun ArticlePreview(model: ComposerModel, article: ArticleDraft, modifier: Modifier, header: (@Composable () -> Unit)? = null) {
    val title = ComposeRules.trimmed(article.title.field.text.toString())
    val body = model.textField.text.toString()
    val isEmpty = ComposeRules.trimmed(body).isEmpty()
    val edited = (model.context as? ComposeContext.Edit)?.post?.let { withOwnFiles(it) }
    val urls = LocalPictures.current?.urls
    var read by remember { mutableStateOf<OpenArticle?>(null) }
    LaunchedEffect(title, body, edited, urls) {
        read = withContext(Dispatchers.Default) {
            val cache = PostTextCache.shared
            val stored = edited?.let { cache.article(it.details.content) }
            val content = ArticleContent(title, body, stored?.coverImage, stored?.hasCoverImageField == true)
            openArticle(content, body, edited?.details, edited?.attachments.orEmpty(), urls, cache)
        }
    }
    val parts = read?.parts.orEmpty()
    LazyColumn(
        contentPadding = PaddingValues(start = Spacing.s4, end = Spacing.s4, top = Spacing.s4, bottom = Spacing.s6),
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = modifier.fillMaxWidth().testTag(TestTags.COMPOSER_ARTICLE_PREVIEW),
    ) {
        if (header != null) item(key = "header") { Column { header() } }
        item(key = "title") {
            Text(
                title.ifEmpty { stringResource(R.string.article_untitled) },
                style = headingStyle(1),
                color = if (title.isEmpty()) PubkyColors.MutedForeground else PubkyColors.Foreground,
                modifier = Modifier.testTag(TestTags.ARTICLE_TITLE).semantics(mergeDescendants = true) { heading() },
            )
        }
        val picked = model.attachments.items.firstOrNull()
        val kept = read?.cover
        if (picked != null) {
            item(key = "cover") { DraftCover(picked, Modifier.testTag(TestTags.ARTICLE_COVER)) }
        } else if (kept != null) {
            item(key = "cover") {
                val spoken = stringResource(R.string.article_cover)
                ArticlePicture(kept, COVER_SHAPE, Modifier.testTag(TestTags.ARTICLE_COVER).picture(spoken), localFile(read?.coverAddress))
            }
        }
        if (isEmpty) {
            item(key = "empty") { Text(stringResource(R.string.article_preview_empty), style = TextFieldStyle, color = PubkyColors.MutedForeground) }
        } else if (read == null) {
            item(key = "reading") {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = PubkyColors.MutedForeground, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
                }
            }
        }
        items(parts, key = { it.index }, contentType = { it.block.javaClass }) { PreviewedPart(it, model.mentionNames) }
        item(key = "tags") { ArticleTags(model, toText = {}) }
    }
}

/** iOS's title field: the web's `text-2xl font-bold`. */
private val TitleStyle = CardTitleStyle.copy(fontSize = 24.sp, lineHeight = 32.sp, color = PubkyColors.Foreground)
