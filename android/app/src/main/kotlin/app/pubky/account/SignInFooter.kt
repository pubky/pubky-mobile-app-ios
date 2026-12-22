package app.pubky.account

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.pubky.R
import app.pubky.ui.TestTags
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** Where the footer's links go: iOS `SignInFooter` and `LegalDocument`. */
enum class FooterLink(val url: String) {
    TERMS("https://pubky.app/terms-of-use"),
    PRIVACY("https://pubky.app/privacy-policy"),
    PUBKY_CORE("https://pubky.org"),
    SYNONYM("https://synonym.to"),
    TETHER("https://tether.io/"),
    GITHUB("https://github.com/pubky"),
    X("https://x.com/getpubky"),
    TELEGRAM("https://t.me/pubkychat"),
}

/** The legal copy with its links, one of which explains the age limit in a dialog, the two companies, and social links. */
@Composable
internal fun SignInFooter(openLink: (String) -> Unit, modifier: Modifier = Modifier) {
    var showsAgeMinimum by rememberSaveable { mutableStateOf(false) }
    val open: (FooterLink) -> Unit = { openLink(it.url) }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4), modifier = modifier.testTag(TestTags.SIGN_IN_FOOTER)) {
        Text(
            text = legalCopy(open, explainAge = { showsAgeMinimum = true }),
            style = CaptionStyle,
            color = PubkyColors.MutedForeground,
            modifier = Modifier.alpha(0.8f).testTag(TestTags.SIGN_IN_LEGAL),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Company(R.drawable.synonym_logo, R.string.sign_in_synonym, FooterLink.SYNONYM, open)
            Company(R.drawable.tether_company, R.string.sign_in_tether, FooterLink.TETHER, open)
        }
        // The icons' touch areas are wider than the icons: moved so that the first icon lines up with the text.
        Row(Modifier.offset(x = -(TOUCH_TARGET - ICON) / 2)) {
            Social(R.drawable.ic_github, R.string.sign_in_github, FooterLink.GITHUB, ICON, open)
            // X's logo is drawn smaller inside the same frame.
            Social(R.drawable.ic_x_logo, R.string.sign_in_x, FooterLink.X, 20.dp, open)
            Social(R.drawable.ic_telegram, R.string.sign_in_telegram, FooterLink.TELEGRAM, ICON, open)
        }
    }
    if (showsAgeMinimum) AgeDialog { showsAgeMinimum = false }
}

@Composable
private fun legalCopy(open: (FooterLink) -> Unit, explainAge: () -> Unit): AnnotatedString {
    val currentOpen by rememberUpdatedState(open)
    val currentExplainAge by rememberUpdatedState(explainAge)
    val links = listOf(
        stringResource(R.string.sign_in_legal_terms) to { currentOpen(FooterLink.TERMS) },
        stringResource(R.string.sign_in_legal_privacy) to { currentOpen(FooterLink.PRIVACY) },
        stringResource(R.string.sign_in_legal_age) to { currentExplainAge() },
        stringResource(R.string.sign_in_legal_core) to { currentOpen(FooterLink.PUBKY_CORE) },
    )
    // Formatted with marks in place of the links, so a translation may put them in any order.
    val copy = stringResource(R.string.sign_in_legal, mark(0), mark(1), mark(2), mark(3))
    return remember(copy, links.map { it.first }) {
        buildAnnotatedString {
            for (character in copy) {
                val link = links.getOrNull(character - FIRST_MARK)
                if (link == null) {
                    append(character)
                } else {
                    withLink(LinkAnnotation.Clickable(link.first, LinkStyles) { link.second() }) { append(link.first) }
                }
            }
        }
    }
}

/** From Unicode's private use area: in no copy. */
private const val FIRST_MARK = '\uE000'

private fun mark(index: Int): String = (FIRST_MARK + index).toString()

private val LinkStyles = TextLinkStyles(SpanStyle(color = PubkyColors.Brand))

@Composable
private fun Company(@DrawableRes logo: Int, @StringRes name: Int, link: FooterLink, open: (FooterLink) -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .testTag(TestTags.signInFooterLink(link.name))
            .clickable(role = Role.Button) { open(link) }
            .heightIn(min = TOUCH_TARGET),
    ) {
        Icon(painterResource(logo), stringResource(name), tint = PubkyColors.MutedForeground)
    }
}

@Composable
private fun Social(
    @DrawableRes icon: Int,
    @StringRes name: Int,
    link: FooterLink,
    size: Dp,
    open: (FooterLink) -> Unit,
) {
    IconButton(
        onClick = { open(link) },
        modifier = Modifier
            .size(TOUCH_TARGET)
            .testTag(TestTags.signInFooterLink(link.name)),
    ) {
        Icon(painterResource(icon), stringResource(name), tint = PubkyColors.MutedForeground, modifier = Modifier.size(size))
    }
}

/** iOS's alert, web's `DialogAge`. */
@Composable
private fun AgeDialog(dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        confirmButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag(TestTags.SIGN_IN_AGE_OK)) {
                Text(stringResource(R.string.sign_in_age_ok))
            }
        },
        title = { Text(stringResource(R.string.sign_in_age_title)) },
        text = { Text(stringResource(R.string.sign_in_age_body)) },
        modifier = Modifier.testTag(TestTags.SIGN_IN_AGE),
    )
}

private val ICON = 24.dp
private val TOUCH_TARGET = 48.dp
