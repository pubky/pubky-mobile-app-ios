package app.pubky.migration

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.R
import app.pubky.account.AccountEngine
import app.pubky.account.AccountState
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationStep
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.PubkyTheme
import app.pubky.ui.theme.Spacing
import java.util.Locale
import kotlin.math.ceil

/** The migration screen over [engine], while the gate has something to show. Nothing opens it yet. */
@Composable
fun MigrationRoute(engine: AccountEngine) {
    val state by engine.state.collectAsStateWithLifecycle()
    val migrating = state as? AccountState.Migrating ?: return
    MigrationScreen(
        stage = migrating.stage,
        start = engine::startMigration,
        retry = engine::retryMigration,
        acknowledge = engine::acknowledgeMigrationSummary,
        signOut = engine::signOutFromMigration,
    )
}

/**
 * The blocking social v1 migration: iOS `SocialMigrationView`. It scrolls when a large font size makes it taller than the
 * screen, and takes system back without doing anything, as there is nowhere to go but through or to sign out.
 *
 * TalkBack is told of a new stage by its title and text, and of a new step while it runs. The count can be read but is not
 * announced, as it changes with every item.
 */
@Composable
fun MigrationScreen(
    stage: MigrationStage,
    start: () -> Unit,
    retry: () -> Unit,
    acknowledge: () -> Unit,
    signOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler {}
    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .background(PubkyColors.Background)
            .safeDrawingPadding()
            .testTag(TestTags.SCREEN_MIGRATION),
    ) {
        // Every stage starts at its top.
        val scroll = key(stage::class) { rememberScrollState() }
        Column(
            modifier = Modifier
                .verticalScroll(scroll)
                .heightIn(min = maxHeight)
                .fillMaxWidth()
                .padding(horizontal = Spacing.s4, vertical = Spacing.s6),
        ) {
            Image(painterResource(R.drawable.pubky_logo), contentDescription = stringResource(R.string.migration_logo))
            // In a column that scrolls, weights share what is left of its minimum height.
            Spacer(Modifier.heightIn(min = Spacing.s6).weight(1f))
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                if (stage == MigrationStage.Checking) {
                    CircularProgressIndicator(color = PubkyColors.Brand, modifier = Modifier.clearAndSetSemantics {})
                }
                // One node each for every stage: a live region speaks when its text changes.
                Text(
                    text = title(stage),
                    style = MaterialTheme.typography.headlineLarge,
                    color = PubkyColors.Foreground,
                    modifier = Modifier.testTag(TestTags.MIGRATION_TITLE).semantics {
                        heading()
                        liveRegion = LiveRegionMode.Polite
                    },
                )
                Text(
                    text = body(stage),
                    style = LeadStyle,
                    color = PubkyColors.MutedForeground,
                    modifier = Modifier.testTag(TestTags.MIGRATION_BODY).semantics { liveRegion = LiveRegionMode.Polite },
                )
                when (stage) {
                    MigrationStage.Checking -> Unit
                    MigrationStage.Confirm -> {
                        Panel(Spacing.s2) {
                            for (note in listOf(R.string.migration_confirm_duration, R.string.migration_confirm_keep_open)) {
                                Text(stringResource(note), style = CaptionStyle, color = PubkyColors.MutedForeground)
                            }
                        }
                        Buttons(R.string.migration_start, TestTags.MIGRATION_START, start, signOut)
                    }
                    is MigrationStage.Running -> ProgressPanel(stage)
                    is MigrationStage.Blocked ->
                        Buttons(R.string.migration_retry, TestTags.MIGRATION_RETRY, retry, signOut)
                    is MigrationStage.Summary ->
                        Buttons(R.string.migration_continue, TestTags.MIGRATION_CONTINUE, acknowledge, signOut = null)
                }
            }
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun ProgressPanel(running: MigrationStage.Running) {
    val (step, done, total) = running.progress
    Panel(Spacing.s3) {
        // The count goes under the step when both do not fit in a line.
        FlowRow(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(label(step)),
                style = MaterialTheme.typography.bodyLarge,
                color = PubkyColors.Foreground,
                modifier = Modifier
                    .padding(end = Spacing.s2)
                    .testTag(TestTags.MIGRATION_STEP)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (total > 0) {
                Text(
                    text = stringResource(R.string.migration_count, done, total),
                    style = CaptionStyle,
                    color = PubkyColors.MutedForeground,
                    modifier = Modifier.testTag(TestTags.MIGRATION_COUNT),
                )
            }
        }
        // Says nothing of its own: the step and the count beside it do.
        val bar = Modifier.fillMaxWidth().clearAndSetSemantics {}
        if (total > 0) {
            LinearProgressIndicator(
                progress = { (done.toDouble() / total).coerceAtMost(1.0).toFloat() },
                modifier = bar,
                color = PubkyColors.Brand,
            )
        } else {
            LinearProgressIndicator(modifier = bar, color = PubkyColors.Brand)
        }
        if (running.resumed) {
            Text(
                text = stringResource(R.string.migration_resumed),
                style = CaptionStyle,
                color = PubkyColors.MutedForeground,
                modifier = Modifier.testTag(TestTags.MIGRATION_RESUMED),
            )
        }
    }
}

@Composable
private fun Panel(spacing: Dp, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Column(
        verticalArrangement = Arrangement.spacedBy(spacing),
        modifier = Modifier
            .fillMaxWidth()
            .background(PubkyColors.Foreground.copy(alpha = 0.05f), shape)
            .border(1.dp, PubkyColors.Border, shape)
            .padding(Spacing.s4),
        content = content,
    )
}

@Composable
private fun Buttons(@StringRes label: Int, tag: String, onClick: () -> Unit, signOut: (() -> Unit)?) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3), modifier = Modifier.padding(top = Spacing.s4)) {
        PubkyButton(
            text = stringResource(label),
            onClick = onClick,
            variant = PubkyButtonVariant.Action,
            size = PubkyButtonSize.Large,
            modifier = Modifier.testTag(tag),
        )
        if (signOut != null) {
            PubkyButton(
                text = stringResource(R.string.migration_sign_out),
                onClick = signOut,
                variant = PubkyButtonVariant.Secondary,
                size = PubkyButtonSize.Large,
                modifier = Modifier.testTag(TestTags.MIGRATION_SIGN_OUT),
            )
        }
    }
}

@Composable
private fun title(stage: MigrationStage): String = stringResource(
    when (stage) {
        MigrationStage.Checking -> R.string.migration_checking_title
        MigrationStage.Confirm -> R.string.migration_confirm_title
        is MigrationStage.Running -> R.string.migration_running_title
        is MigrationStage.Blocked -> when (stage.reason) {
            MigrationBlock.Incomplete -> R.string.migration_incomplete_title
            is MigrationBlock.Quota -> R.string.migration_quota_title
            MigrationBlock.HomeserverUnsupported -> R.string.migration_unsupported_title
            MigrationBlock.Unexpected -> R.string.migration_unexpected_title
        }
        is MigrationStage.Summary -> R.string.migration_summary_title
    },
)

@Composable
private fun body(stage: MigrationStage): String = when (stage) {
    MigrationStage.Checking -> stringResource(R.string.migration_checking_body)
    MigrationStage.Confirm -> stringResource(R.string.migration_confirm_body)
    is MigrationStage.Running -> stringResource(R.string.migration_running_body)
    is MigrationStage.Blocked -> when (val reason = stage.reason) {
        MigrationBlock.Incomplete -> stringResource(R.string.migration_incomplete_body)
        is MigrationBlock.Quota -> stringResource(R.string.migration_quota_body, megabytes(reason.needBytes))
        MigrationBlock.HomeserverUnsupported -> stringResource(R.string.migration_unsupported_body)
        MigrationBlock.Unexpected -> stringResource(R.string.migration_unexpected_body)
    }
    is MigrationStage.Summary -> summary(stage.summary)
}

@Composable
private fun summary(summary: MigrationSummary): String {
    val skipped = summary.skippedCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val links = summary.droppedProfileLinks.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val picture = summary.droppedProfileImage > 0
    return listOfNotNull(
        if (skipped > 0) pluralStringResource(R.plurals.migration_summary_skipped, skipped, skipped) else null,
        when {
            picture && links > 0 -> pluralStringResource(R.plurals.migration_summary_picture_and_links, links, links)
            picture -> stringResource(R.string.migration_summary_picture)
            links > 0 -> pluralStringResource(R.plurals.migration_summary_links, links, links)
            else -> null
        },
    ).joinToString(" ")
}

@StringRes
private fun label(step: MigrationStep): Int = when (step) {
    MigrationStep.CHECKING -> R.string.migration_checking_title
    MigrationStep.LISTING -> R.string.migration_step_listing
    MigrationStep.MEDIA_DETAILS -> R.string.migration_step_media_details
    MigrationStep.MEDIA -> R.string.migration_step_media
    MigrationStep.POSTS -> R.string.migration_step_posts
    MigrationStep.TAGS -> R.string.migration_step_tags
    MigrationStep.FOLLOWS -> R.string.migration_step_follows
    MigrationStep.FEEDS -> R.string.migration_step_feeds
    MigrationStep.BOOKMARKS -> R.string.migration_step_bookmarks
    MigrationStep.MUTED_USERS -> R.string.migration_step_muted_users
    MigrationStep.PROFILE -> R.string.migration_step_profile
    MigrationStep.COPYING -> R.string.migration_step_copying
    MigrationStep.FINISHING -> R.string.migration_step_finishing
    MigrationStep.PREPARING -> R.string.migration_step_preparing
}

/** iOS's rounding: up to the next tenth, at least 1, and no ".0". An unknown size is 1. */
internal fun megabytes(needBytes: Long?): String {
    val tenths = ceil((needBytes ?: 0) / 100_000.0).toLong().coerceAtLeast(10)
    return if (tenths % 10 == 0L) "${tenths / 10}" else String.format(Locale.ROOT, "%d.%d", tenths / 10, tenths % 10)
}

/** `PubkyFont.lead`: `text-xl/light`. */
private val LeadStyle =
    TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Light, fontSize = 20.sp, lineHeight = 28.sp)

/** `PubkyFont.caption`: `text-sm/medium`. */
private val CaptionStyle =
    TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)

@Preview(widthDp = 360, heightDp = 720)
@Preview(widthDp = 360, heightDp = 720, fontScale = 2f)
@Composable
private fun RunningPreview() {
    PubkyTheme {
        MigrationScreen(MigrationStage.Running(MigrationProgress(MigrationStep.POSTS, 120, 480), true), {}, {}, {}, {})
    }
}

@Preview(widthDp = 360, heightDp = 720)
@Preview(widthDp = 360, heightDp = 720, fontScale = 2f)
@Composable
private fun ConfirmPreview() {
    PubkyTheme { MigrationScreen(MigrationStage.Confirm, {}, {}, {}, {}) }
}
