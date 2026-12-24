package app.pubky.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.unit.dp
import app.pubky.BuildConfig
import app.pubky.R
import app.pubky.account.FooterLink
import app.pubky.acknowledgements.AcknowledgementTags
import app.pubky.home.CardShape
import app.pubky.support.LocalSupport
import app.pubky.support.SupportTags
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing

/** The pages Settings opens in the browser, iOS's. The app names them itself, so "Leave Pubky?" is not asked. */
internal enum class SettingsPage(val url: String) {
    GUIDE("https://support.synonym.to/hc/pubky-app-help-center/en"),
    SUPPORT(FooterLink.TELEGRAM.url),
    TERMS(FooterLink.TERMS.url),
    PRIVACY(FooterLink.PRIVACY.url),
}

/** iOS `HelpCard`. Its feedback section is there where the viewer can send any ([LocalSupport]). */
@Composable
internal fun HelpCard(open: (SettingsPage) -> Unit) {
    SettingsCard(SettingsSection.HELP, R.string.settings_help_detail) {
        for (section in FAQ) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
                OptionHeading(section.title)
                for (question in section.questions) QuestionRow(question)
            }
        }
        Divider()
        LocalSupport.current?.let { support ->
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
                IconHeading(R.string.feedback_section, R.drawable.ic_message_square)
                Paragraph(R.string.feedback_section_detail)
                SettingsButton(R.string.feedback_open, R.drawable.ic_send, Modifier.testTag(SupportTags.SEND_FEEDBACK), support::openFeedback)
            }
            Divider()
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
            IconHeading(R.string.settings_guide_title, R.drawable.ic_file_text)
            Paragraph(R.string.settings_guide_detail)
            PageButton(SettingsPage.GUIDE, R.string.settings_guide, R.drawable.ic_file_text, open)
        }
        Divider()
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
            IconHeading(R.string.settings_support_title, R.drawable.ic_message_circle)
            Paragraph(R.string.settings_support_detail)
            PageButton(SettingsPage.SUPPORT, R.string.settings_support, R.drawable.ic_send, open)
        }
        Divider()
        Text(
            text = stringResource(R.string.settings_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
            style = CaptionStyle,
            color = PubkyColors.MutedForeground,
            modifier = Modifier.testTag(SettingsTags.VERSION),
        )
    }
}

/** iOS `LegalCard`. The pages open where the sign-in screen's do. The licence notices are Android's own here: iOS has them in its settings app. */
@Composable
internal fun LegalCard(open: (SettingsPage) -> Unit, openAcknowledgements: () -> Unit) {
    SettingsCard(SettingsSection.LEGAL, R.string.settings_legal_detail) {
        Divider()
        PageButton(SettingsPage.TERMS, R.string.settings_terms, R.drawable.ic_file_text, open)
        PageButton(SettingsPage.PRIVACY, R.string.settings_privacy_policy, R.drawable.ic_lock_keyhole, open)
        PubkyButton(
            text = stringResource(R.string.acknowledgements),
            onClick = openAcknowledgements,
            variant = PubkyButtonVariant.Secondary,
            icon = R.drawable.ic_library,
            // One long word: in large text it breaks where a word may.
            labelStyle = MaterialTheme.typography.labelLarge.copy(hyphens = Hyphens.Auto),
            modifier = Modifier.testTag(AcknowledgementTags.OPEN),
        )
    }
}

@Composable
private fun PageButton(page: SettingsPage, @StringRes text: Int, icon: Int, open: (SettingsPage) -> Unit) =
    SettingsButton(text, icon, Modifier.testTag(SettingsTags.page(page))) { open(page) }

/** iOS `FAQRow`: the question, and under it, once tapped, its answer. TalkBack says whether it is open. */
@Composable
private fun QuestionRow(question: Question) {
    var isOpen by rememberSaveable(question.text) { mutableStateOf(false) }
    val toggle = { isOpen = !isOpen }
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SettingsTags.question(FAQ.flatMap { it.questions }.indexOf(question)))
            .clip(CardShape)
            .border(1.dp, PubkyColors.Border, CardShape)
            .clickable(role = Role.Button, onClick = toggle)
            .semantics {
                if (isOpen) collapse { toggle(); true } else expand { toggle(); true }
            }
            .heightIn(min = 48.dp)
            .padding(horizontal = Spacing.s6, vertical = Spacing.s4),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s3), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(question.text), style = CaptionStyle, color = PubkyColors.Foreground, modifier = Modifier.weight(1f))
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = PubkyColors.MutedForeground,
                modifier = Modifier.size(16.dp).rotate(if (isOpen) 90f else 0f),
            )
        }
        if (isOpen) Text(stringResource(question.answer), style = CaptionStyle, color = PubkyColors.SecondaryForeground)
    }
}

internal class Question(@param:StringRes val text: Int, @param:StringRes val answer: Int)

internal class Section(@param:StringRes val title: Int, val questions: List<Question>)

internal val FAQ = listOf(
    Section(
        R.string.faq_section_1,
        listOf(
            Question(R.string.faq_question_1, R.string.faq_answer_1),
            Question(R.string.faq_question_2, R.string.faq_answer_2),
        ),
    ),
    Section(
        R.string.faq_section_2,
        listOf(
            Question(R.string.faq_question_3, R.string.faq_answer_3),
            Question(R.string.faq_question_4, R.string.faq_answer_4),
            Question(R.string.faq_question_5, R.string.faq_answer_5),
            Question(R.string.faq_question_6, R.string.faq_answer_6),
            Question(R.string.faq_question_7, R.string.faq_answer_7),
            Question(R.string.faq_question_8, R.string.faq_answer_8),
        ),
    ),
    Section(
        R.string.faq_section_3,
        listOf(
            Question(R.string.faq_question_9, R.string.faq_answer_9),
            Question(R.string.faq_question_10, R.string.faq_answer_10),
            Question(R.string.faq_question_11, R.string.faq_answer_11),
        ),
    ),
    Section(
        R.string.faq_section_4,
        listOf(
            Question(R.string.faq_question_12, R.string.faq_answer_12),
            Question(R.string.faq_question_13, R.string.faq_answer_13),
        ),
    ),
)
