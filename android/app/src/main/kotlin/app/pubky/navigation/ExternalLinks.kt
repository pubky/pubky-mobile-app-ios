package app.pubky.navigation

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pubky.R
import app.pubky.moderation.LocalProtections
import app.pubky.posttext.InAppLinkResolver
import app.pubky.posttext.WebUrl
import app.pubky.ui.TestTags

/**
 * The one way a web link somebody else wrote leaves the app (iOS `ExternalLinkPolicy` and `ExternalLinkGate`): it asks "Leave
 * Pubky?" first, unless the viewer turned that off. [asks] is read at each tap.
 */
class ExternalLinks(
    private val asks: () -> Boolean,
    private val ask: (WebUrl) -> Unit,
    private val browse: (WebUrl) -> Unit,
) {
    /** For links in text, in articles, and the files of a post. */
    fun open(url: WebUrl) = if (asks()) ask(url) else browse(url)

    /** For a profile's Links section, the one place where iOS opens the web app's own pages without asking. */
    fun openFromProfile(url: WebUrl) = if (bypassesConfirmation(url)) browse(url) else open(url)

    companion object {
        /** iOS `ExternalLinkPolicy.bypassesConfirmation`, for web links: a page of pubky.app, with or without `www.`. */
        fun bypassesConfirmation(url: WebUrl): Boolean = url.host in InAppLinkResolver.PRODUCTION.appHosts
    }
}

/** What opens the web links of the screen. Outside an [ExternalLinkGate] nothing can ask, so nothing opens. */
val LocalExternalLinks = staticCompositionLocalOf { ExternalLinks(asks = { false }, ask = {}, browse = {}) }

/**
 * The address "Leave Pubky?" is open for; null while it is closed. A `ViewModel`, as the picture viewer's holder, so it survives a
 * rotation and is never in Android's saved state: a link can carry an invite or an access token. After process death the
 * question is closed.
 */
private class LeaveQuestion : ViewModel() {
    var asked: WebUrl? by mutableStateOf(null)
}

/**
 * Gives [content] its [LocalExternalLinks] and asks their question over it. Whether it asks is the feed's policy
 * ([LocalProtections]). A question left open ([LeaveQuestion]) is still there after a rotation, and goes with
 * the shell it was asked in: when that leaves for any other reason, a login's end say, the question is closed.
 */
@Composable
fun ExternalLinkGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val protections = LocalProtections.current
    val question = viewModel { LeaveQuestion() }
    val activity = LocalActivity.current
    DisposableEffect(question, activity) {
        onDispose { if (activity?.isChangingConfigurations != true) question.asked = null }
    }
    val links = remember(context, protections, question) {
        ExternalLinks(asks = { protections.confirmsLinks }, ask = { question.asked = it }, browse = context::openInBrowser)
    }
    CompositionLocalProvider(LocalExternalLinks provides links, content = content)
    question.asked?.let { url ->
        LeaveDialog(url, dismiss = { question.asked = null }) {
            question.asked = null
            context.openInBrowser(url)
        }
    }
}

/** The whole address, because the words of a link need not say where it goes; a long one scrolls. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun LeaveDialog(url: WebUrl, dismiss: () -> Unit, open: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.leave_title)) },
        text = {
            Text(url.address, modifier = Modifier.verticalScroll(rememberScrollState()).testTag(TestTags.LEAVE_ADDRESS))
        },
        confirmButton = {
            TextButton(onClick = open, modifier = Modifier.testTag(TestTags.LEAVE_OPEN)) {
                Text(stringResource(R.string.leave_open, url.host))
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag(TestTags.LEAVE_CANCEL)) {
                Text(stringResource(R.string.leave_cancel))
            }
        },
        // A dialog is a window of its own, so the shell's setting does not reach it.
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag(TestTags.LEAVE),
    )
}

/**
 * Takes a [WebUrl], so only `http` and `https` addresses ever become an intent. The browser gets a task of its own: inside
 * the app's, it would be closed when the reader comes back from the launcher once the activity is `singleTask`. For links
 * the app itself names (the sign-in screen's); one somebody else wrote goes through [LocalExternalLinks].
 */
internal fun Context.openInBrowser(url: WebUrl) {
    val intent = Intent(Intent.ACTION_VIEW, url.address.toUri())
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.post_link_no_browser, Toast.LENGTH_SHORT).show()
    }
}
