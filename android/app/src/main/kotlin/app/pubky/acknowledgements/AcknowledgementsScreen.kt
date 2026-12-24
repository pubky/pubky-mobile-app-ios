package app.pubky.acknowledgements

import android.content.res.AssetManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.home.CardShape
import app.pubky.home.NameStyle
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The licence notices of what the app ships (the iPhone's are in iOS Settings): a list, and over it the texts of the entry that was tapped.
 * Everything is read from the app itself. The open entry and both scroll positions survive a rotation.
 */
@Composable
internal fun AcknowledgementsScreen(close: () -> Unit) {
    val assets = LocalContext.current.assets
    val notices by produceState<LicenceNotices?>(null, assets) {
        value = withContext(Dispatchers.IO) { LicenceNotices.parse(assets.licence(LicenceNotices.PATH)) }
    }
    var openedTitle by rememberSaveable { mutableStateOf<String?>(null) }
    val states = rememberSaveableStateHolder()
    val back = { if (openedTitle == null) close() else openedTitle = null }
    BackHandler(onBack = back)
    // A moment without anything, not the list's title where a rotation is to show an entry.
    val entries = notices?.entries ?: return
    val opened = entries.find { it.title == openedTitle }
    if (opened == null) {
        // Kept while an entry is open, so Back returns to the same place.
        states.SaveableStateProvider("list") {
            Page(stringResource(R.string.acknowledgements), AcknowledgementTags.LIST, back, isLoaded = true) {
                items(entries, key = { it.title }) { entry -> EntryRow(entry) { openedTitle = entry.title } }
            }
        }
    } else {
        key(opened.title) { EntryPage(opened, assets, back) }
    }
}

@Composable
private fun EntryPage(entry: LicenceEntry, assets: AssetManager, back: () -> Unit) {
    val texts by produceState<List<List<String>>?>(null, entry) {
        value = withContext(Dispatchers.IO) { entry.texts.map { paragraphs(assets.licence(it)) } }
    }
    Page(entry.title, AcknowledgementTags.ENTRY, back, isLoaded = texts != null) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s2), modifier = Modifier.padding(bottom = Spacing.s4)) {
                Text(entry.licences.joinToString(), style = CaptionStyle, color = PubkyColors.Foreground)
                if (entry.modules.isNotEmpty()) Text(entry.modules.joinToString("\n"), style = CaptionStyle, color = PubkyColors.MutedForeground)
            }
        }
        for (text in texts.orEmpty()) {
            item { HorizontalDivider(color = PubkyColors.Border, modifier = Modifier.padding(bottom = Spacing.s4)) }
            items(text) { paragraph ->
                Text(paragraph, style = CaptionStyle, color = PubkyColors.SecondaryForeground, modifier = Modifier.padding(bottom = Spacing.s4))
            }
        }
    }
}

@Composable
private fun EntryRow(entry: LicenceEntry, open: () -> Unit) {
    Column {
        Row(
            horizontalArrangement = Arrangement.spacedBy(Spacing.s3),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(AcknowledgementTags.row(entry.title))
                .clip(CardShape)
                .clickable(role = Role.Button, onClick = open)
                .heightIn(min = 48.dp)
                .padding(vertical = Spacing.s3),
        ) {
            Column(Modifier.weight(1f)) {
                Text(entry.title, style = NameStyle, color = PubkyColors.Foreground)
                Text(entry.licences.joinToString(), style = CaptionStyle, color = PubkyColors.MutedForeground)
            }
            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = PubkyColors.MutedForeground, modifier = Modifier.size(16.dp))
        }
        HorizontalDivider(color = PubkyColors.Border)
    }
}

/**
 * Back and [title], then a list. Unlike `ScreenTopBar`'s, the title is never cut: a component's name takes the lines it needs, and in large text
 * it scrolls with the list, over the whole width. The list waits for its content, as an empty one would forget where it was.
 */
@Composable
private fun Page(title: String, tag: String, back: () -> Unit, isLoaded: Boolean, content: LazyListScope.() -> Unit) {
    val isLarge = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Column(Modifier.fillMaxSize().semantics { paneTitle = title }) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.s1)) {
            IconButton(onClick = back, modifier = Modifier.testTag(AcknowledgementTags.BACK)) {
                Icon(painterResource(R.drawable.ic_arrow_left), stringResource(R.string.post_detail_back), tint = PubkyColors.Foreground)
            }
            if (!isLarge) Title(title, Modifier.weight(1f).padding(end = Spacing.s4))
        }
        if (isLoaded) {
            LazyColumn(contentPadding = PaddingValues(horizontal = Spacing.s4, vertical = Spacing.s2), modifier = Modifier.fillMaxSize().testTag(tag)) {
                if (isLarge) item { Title(title, Modifier.padding(bottom = Spacing.s4)) }
                content()
            }
        }
    }
}

@Composable
private fun Title(title: String, modifier: Modifier) = Text(
    text = title,
    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, hyphens = Hyphens.Auto),
    color = PubkyColors.Foreground,
    modifier = modifier.testTag(AcknowledgementTags.TITLE).semantics { heading() },
)

private fun AssetManager.licence(name: String): String = open("licenses/$name").bufferedReader().use { it.readText() }

/** The test tags of the notices. */
object AcknowledgementTags {
    /** The button in Settings. */
    const val OPEN = "settings.legal.acknowledgements"
    const val LIST = "acknowledgements.list"

    /** The texts of the open entry. */
    const val ENTRY = "acknowledgements.entry"
    const val TITLE = "acknowledgements.title"
    const val BACK = "acknowledgements.back"

    fun row(title: String): String = "acknowledgements.row.$title"
}
