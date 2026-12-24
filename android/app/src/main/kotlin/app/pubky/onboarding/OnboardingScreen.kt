package app.pubky.onboarding

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pubky.Feed
import app.pubky.R
import app.pubky.compose.Banner
import app.pubky.compose.LocalOwnPosts
import app.pubky.compose.WriteErrorBanner
import app.pubky.home.CardShape
import app.pubky.home.LabelStyle
import app.pubky.home.REFLOW_FONT_SCALE
import app.pubky.home.TagLabel
import app.pubky.home.TagStyle
import app.pubky.home.shortPubky
import app.pubky.moderation.LocalProtections
import app.pubky.nexus.NexusTag
import app.pubky.nexus.NexusUser
import app.pubky.pictures.LocalPictures
import app.pubky.profile.CopyPubkyPill
import app.pubky.profile.EditProfileForm
import app.pubky.profile.FollowCircle
import app.pubky.profile.FormHeading
import app.pubky.profile.Stat
import app.pubky.profile.dashedBorder
import app.pubky.profile.shownName
import app.pubky.signup.ButtonPair
import app.pubky.signup.StepCard
import app.pubky.signup.StepScaffold
import app.pubky.social.LocalFollows
import app.pubky.ui.Avatar
import app.pubky.ui.PubkyButton
import app.pubky.ui.PubkyButtonSize
import app.pubky.ui.PubkyButtonVariant
import app.pubky.ui.TestTags
import app.pubky.ui.theme.CaptionStyle
import app.pubky.ui.theme.InterTight
import app.pubky.ui.theme.PubkyColors
import app.pubky.ui.theme.Spacing
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * The step [onboarding] is at, with its notices over it (iOS `OnboardingView`). System back is the step's Back; where there is none, on the
 * first step, it leaves the app. [behind] is the login's feed, whose pictures, protections and saved profile it draws people with.
 */
@Composable
internal fun OnboardingScreen(onboarding: Onboarding, behind: Feed?) {
    CompositionLocalProvider(
        LocalPictures provides behind?.pictures,
        LocalProtections provides (behind?.protections ?: LocalProtections.current),
        LocalOwnPosts provides behind?.ownPosts,
        LocalFollows provides onboarding.follows,
    ) {
        Box {
            when (onboarding.step) {
                Onboarding.Step.PROFILE -> ProfileStep(onboarding)
                Onboarding.Step.INTERESTS -> InterestsStep(onboarding)
                Onboarding.Step.SUGGESTIONS -> SuggestionsStep(onboarding)
            }
            Notices(
                onboarding,
                Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(top = Spacing.s2),
            )
        }
    }
}

// The profile

@Composable
private fun ProfileStep(onboarding: Onboarding) {
    // While a revisit is being saved it does nothing.
    BackHandler(enabled = onboarding.hasCreatedProfile, onBack = onboarding::backFromProfile)
    StepScaffold(
        TestTags.SCREEN_ONBOARDING_PROFILE,
        R.string.onboarding_profile_lead,
        R.string.onboarding_profile_highlight,
        stringResource(R.string.onboarding_profile_subtitle),
    ) {
        CopyPubkyPill(onboarding.viewer, Modifier, fullWidth = false)
        EditProfileForm(onboarding.profile, submit = onboarding::continueFromProfile) { share ->
            PubkyButton(
                text = stringResource(R.string.sign_up_back),
                onClick = onboarding::backFromProfile,
                variant = PubkyButtonVariant.Outline,
                size = PubkyButtonSize.Large,
                enabled = onboarding.canLeaveProfile,
                modifier = share.testTag(TestTags.ONBOARDING_BACK),
            )
        }
    }
}

// The interests

@Composable
private fun InterestsStep(onboarding: Onboarding) {
    val interests = onboarding.interests
    BackHandler(onBack = onboarding::backFromInterests)
    LaunchedEffect(interests) { interests.loadPopular() }
    StepScaffold(
        TestTags.SCREEN_ONBOARDING_INTERESTS,
        R.string.onboarding_interests_lead,
        R.string.onboarding_interests_highlight,
        stringResource(R.string.onboarding_interests_subtitle),
    ) {
        StepCard {
            PopularInterests(interests)
            OwnInterests(interests)
        }
        ButtonPair(
            leading = { BackButton(isEnabled = true, back = onboarding::backFromInterests) },
            trailing = {
                PubkyButton(
                    text = stringResource(R.string.onboarding_continue),
                    onClick = onboarding::continueFromInterests,
                    variant = PubkyButtonVariant.Action,
                    size = PubkyButtonSize.Large,
                    modifier = Modifier.testTag(TestTags.ONBOARDING_CONTINUE),
                )
            },
        )
    }
}

@Composable
private fun PopularInterests(interests: InterestsModel) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.s6)) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        val title = stringResource(R.string.onboarding_popular)
        val count = if (interests.isLoadingPopular) null else stringResource(R.string.onboarding_popular_selected, interests.selectedPopularCount)
        Text(
            text = buildAnnotatedString {
                append(title)
                if (count != null) withStyle(SpanStyle(color = PubkyColors.MutedForeground, fontWeight = FontWeight.Normal)) { append(" $count") }
            },
            style = SectionStyle,
            color = PubkyColors.Foreground,
            modifier = Modifier.semantics { heading() },
        )
        Muted(R.string.onboarding_popular_detail)
    }
    when {
        interests.isLoadingPopular -> Loading()
        interests.popular.isEmpty() -> Muted(R.string.onboarding_popular_unavailable, Modifier.testTag(TestTags.ONBOARDING_INTERESTS_UNAVAILABLE))
        else -> Chips {
            for (label in interests.popular) {
                val isSelected = interests.isSelected(label)
                // Once no more fit, one can still be given up for another.
                InterestChip(label, isSelected, isEnabled = isSelected || !interests.isAtLimit) { interests.toggle(label) }
            }
        }
    }
}

/** The field for others, and those that are not among the popular ones, which a tap removes. */
@Composable
private fun OwnInterests(interests: InterestsModel) = Column(verticalArrangement = Arrangement.spacedBy(Spacing.s6)) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        FormHeading(stringResource(R.string.onboarding_own))
        Muted(R.string.onboarding_own_detail)
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
        InterestField(interests)
        if (interests.customTags.isNotEmpty()) {
            val hint = stringResource(R.string.onboarding_a11y_remove_interest)
            Chips { for (label in interests.customTags) InterestChip(label, isSelected = true, isEnabled = true, hint) { interests.remove(label) } }
        }
    }
}

/** Each brings the space above and below it. */
@Composable
private fun Chips(content: @Composable () -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) { content() }

/** 32 dp high to look at and 48 dp to touch, with a border when it is selected. */
@Composable
private fun InterestChip(label: String, isSelected: Boolean, isEnabled: Boolean, hint: String? = null, press: () -> Unit) = Box(
    contentAlignment = Alignment.Center,
    modifier = Modifier
        .testTag(TestTags.onboardingInterest(label))
        .heightIn(min = 48.dp)
        .alpha(if (isEnabled) 1f else 0.5f)
        .selectable(isSelected, enabled = isEnabled, role = Role.Button, onClick = press)
        .semantics { if (hint != null) onClick(label = hint, action = null) },
) { TagLabel(labelOnly(label), isOwn = isSelected, spoken = label) }

private fun labelOnly(label: String) = NexusTag(label, taggers = emptyList(), taggersCount = 0)

/**
 * Done adds what is typed and empties the field; once no more fit, the field says so and takes nothing. [InterestsModel.draft] never has
 * what no tag can hold; in the field that goes once the keyboard no longer composes it, as in the composer's.
 */
@Composable
private fun InterestField(interests: InterestsModel) {
    val label = stringResource(R.string.composer_a11y_add_tag)
    val isFull = interests.isAtLimit
    val max = stringResource(R.string.onboarding_interests_max, OnboardingPolicy.MAX_INTERESTS)
    val typed = remember(interests, isFull) { TextFieldState(interests.draft) }
    val take = {
        val text = typed.text.toString()
        if (!interests.isAtLimit) {
            interests.draft = text
            if (typed.composition == null && interests.draft != text) typed.setTextAndPlaceCursorAtEnd(interests.draft)
        }
    }
    LaunchedEffect(typed) { snapshotFlow { typed.text.toString() to typed.composition }.collect { take() } }
    // What was typed last may still be untold when a rotation takes the field away.
    DisposableEffect(typed) { onDispose { if (!interests.isAtLimit) interests.draft = typed.text.toString() } }
    BasicTextField(
        state = typed,
        enabled = !isFull,
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = TagStyle.copy(color = PubkyColors.Foreground),
        cursorBrush = SolidColor(PubkyColors.Brand),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        onKeyboardAction = {
            take()
            interests.addDraft()
            typed.clearText()
        },
        modifier = Modifier.fillMaxWidth().testTag(TestTags.ONBOARDING_INTEREST_FIELD).semantics {
            contentDescription = label
            if (isFull) stateDescription = max
        },
        decorator = { field ->
            Box(
                contentAlignment = Alignment.CenterStart,
                modifier = Modifier.dashedBorder(PubkyColors.Input).heightIn(min = 48.dp).padding(horizontal = Spacing.s3, vertical = Spacing.s2),
            ) {
                if (typed.text.isEmpty()) {
                    Text(
                        text = if (isFull) max else stringResource(R.string.composer_tag_hint),
                        style = TagStyle,
                        color = if (isFull) PubkyColors.Destructive else PubkyColors.MutedForeground,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
                field()
            }
        },
    )
}

// The suggestions

@Composable
private fun SuggestionsStep(onboarding: Onboarding) {
    val suggestions = onboarding.suggestions
    val picked = onboarding.interests.selected
    // Also while it does nothing, or it would leave the app.
    BackHandler(onBack = onboarding::backFromSuggestions)
    // Again only for others.
    LaunchedEffect(suggestions, picked) { suggestions.load(picked) }
    StepScaffold(
        TestTags.SCREEN_ONBOARDING_SUGGESTIONS,
        R.string.onboarding_suggestions_lead,
        R.string.onboarding_suggestions_highlight,
        stringResource(R.string.onboarding_suggestions_subtitle),
    ) {
        StepCard {
            FlowRow(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(Spacing.s3),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                FormHeading(stringResource(R.string.onboarding_suggested))
                FollowAll(onboarding)
            }
            when (suggestions.phase) {
                SuggestionsModel.Phase.IDLE, SuggestionsModel.Phase.LOADING -> Loading()
                SuggestionsModel.Phase.FAILED -> NoSuggestions(R.string.onboarding_suggestions_unavailable)
                SuggestionsModel.Phase.LOADED -> if (suggestions.suggestions.isEmpty()) {
                    NoSuggestions(R.string.onboarding_no_suggestions)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s3)) {
                        for (suggestion in suggestions.suggestions) SuggestedPerson(suggestion, isLocked = suggestions.isFollowingAll || onboarding.isFinishing)
                    }
                }
            }
        }
        ButtonPair(
            leading = { BackButton(isEnabled = !onboarding.isLocked, back = onboarding::backFromSuggestions) },
            trailing = {
                PubkyButton(
                    text = stringResource(R.string.onboarding_finish),
                    onClick = onboarding::finish,
                    variant = PubkyButtonVariant.Action,
                    size = PubkyButtonSize.Large,
                    enabled = !onboarding.isLocked,
                    busy = onboarding.isFinishing,
                    modifier = Modifier.testTag(TestTags.ONBOARDING_FINISH),
                )
            },
        )
    }
}

/** While somebody is left to follow, or it runs. */
@Composable
private fun FollowAll(onboarding: Onboarding) {
    val suggestions = onboarding.suggestions
    val progress = suggestions.progress
    val left = suggestions.unfollowed.size
    if (suggestions.phase != SuggestionsModel.Phase.LOADED || (left == 0 && progress == null)) return
    PubkyButton(
        text = if (progress != null) {
            stringResource(R.string.onboarding_following, progress.completed, progress.total)
        } else {
            stringResource(R.string.onboarding_follow_all, left)
        },
        onClick = onboarding::followAll,
        variant = PubkyButtonVariant.Action,
        size = PubkyButtonSize.Small,
        fullWidth = false,
        enabled = progress == null && !onboarding.follows.isAnyPending && !onboarding.isFinishing,
        busy = progress != null,
        icon = R.drawable.ic_user_round_plus.takeIf { progress == null },
        modifier = Modifier.testTag(TestTags.ONBOARDING_FOLLOW_ALL),
    )
}

@Composable
private fun NoSuggestions(@StringRes text: Int) =
    Muted(text, Modifier.testTag(TestTags.ONBOARDING_SUGGESTIONS_EMPTY).semantics { liveRegion = LiveRegionMode.Polite })

/** Who they are, two figures, those of their tags that were picked, and Follow. It leads nowhere: the profile is outside the onboarding. */
@Composable
private fun SuggestedPerson(suggestion: SuggestionsModel.Suggestion, isLocked: Boolean) {
    val user = suggestion.user
    val large = LocalDensity.current.fontScale >= REFLOW_FONT_SCALE
    Column(
        verticalArrangement = Arrangement.spacedBy(Spacing.s3),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(TestTags.userCard(suggestion.pubky))
            .background(PubkyColors.Background, CardShape)
            .border(1.dp, PubkyColors.Border, CardShape)
            .padding(Spacing.s4),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s2)) {
            Avatar(name = user.details.name.trim().ifEmpty { null }, size = 32.dp, user = user.details)
            Column(Modifier.weight(1f)) {
                Text(
                    text = shownName(user.details),
                    style = TagStyle,
                    color = PubkyColors.Foreground,
                    maxLines = if (large) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = shortPubky(suggestion.pubky).uppercase(Locale.ROOT),
                    style = LabelStyle,
                    color = PubkyColors.MutedForeground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
            if (!large) Figures(user)
        }
        if (large) Figures(user)
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s3), verticalAlignment = Alignment.CenterVertically) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.s2),
                verticalArrangement = Arrangement.spacedBy(Spacing.s2),
                modifier = Modifier.weight(1f),
            ) { for (label in suggestion.matchingTags) TagLabel(labelOnly(label), spoken = label) }
            FollowCircle(user, isLocked = isLocked)
        }
    }
}

@Composable
private fun Figures(user: NexusUser) = Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s3)) {
    Stat(stringResource(R.string.user_card_tags), user.counts.tagged)
    Stat(stringResource(R.string.user_card_posts), user.counts.posts)
}

// Notices

/** One at a time: a follow that failed first, then the notice. */
@Composable
private fun Notices(onboarding: Onboarding, modifier: Modifier) {
    val follows = onboarding.follows
    val unfollowed = follows.lastError.takeIf { onboarding.step == Onboarding.Step.SUGGESTIONS && !onboarding.suggestions.isFollowingAll }
    val notice = onboarding.notice
    if (unfollowed != null) {
        WriteErrorBanner(unfollowed, follows::dismissError, modifier)
    } else if (notice != null) {
        val accessibility = LocalAccessibilityManager.current
        LaunchedEffect(notice) {
            val lifetime = if (notice.isError) ERROR_MILLIS else CONFIRMATION_MILLIS
            delay(accessibility?.calculateRecommendedTimeoutMillis(lifetime, containsText = true, containsControls = true) ?: lifetime)
            onboarding.dismiss(notice)
        }
        Banner(
            icon = if (notice.isError) R.drawable.ic_triangle_alert else R.drawable.ic_check,
            tint = if (notice.isError) PubkyColors.Destructive else PubkyColors.Brand,
            message = notice.text.words(),
            dismiss = { onboarding.dismiss(notice) },
            modifier = modifier.testTag(TestTags.ONBOARDING_NOTICE),
        )
    }
}

@Composable
private fun OnboardingNotice.Text.words(): String = when (this) {
    is OnboardingNotice.Text.Words -> stringResource(text)
    is OnboardingNotice.Text.Followed -> with(summary) {
        val total = followed + failed
        when {
            failed == 0 -> pluralStringResource(R.plurals.onboarding_followed_all, followed, followed)
            followed == 0 -> stringResource(R.string.onboarding_followed_none)
            else -> pluralStringResource(R.plurals.onboarding_followed_some, total, followed, total, failed)
        }
    }
}

// Pieces the steps share

@Composable
private fun BackButton(isEnabled: Boolean, back: () -> Unit) = PubkyButton(
    text = stringResource(R.string.sign_up_back),
    onClick = back,
    variant = PubkyButtonVariant.Outline,
    size = PubkyButtonSize.Large,
    fullWidth = false,
    enabled = isEnabled,
    modifier = Modifier.testTag(TestTags.ONBOARDING_BACK),
)

@Composable
private fun Muted(@StringRes text: Int, modifier: Modifier = Modifier) =
    Text(stringResource(text), style = CaptionStyle, color = PubkyColors.MutedForeground, modifier = modifier)

@Composable
private fun Loading() = Box(Modifier.fillMaxWidth().heightIn(min = 80.dp), contentAlignment = Alignment.Center) {
    CircularProgressIndicator(color = PubkyColors.Brand)
}

private val SectionStyle = TextStyle(fontFamily = InterTight, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 32.sp)
private const val CONFIRMATION_MILLIS = 4_000L
private const val ERROR_MILLIS = 5_000L
