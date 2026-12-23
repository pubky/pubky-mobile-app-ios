package app.pubky.onboarding

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.R
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedReach
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.profile.EditProfileModel
import app.pubky.profile.OwnProfile
import app.pubky.social.Follows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * How Home opens for the account that has just finished the onboarding: with iOS's `SessionCarryOver`, less what the login's
 * [app.pubky.Feed], which was there all along, has anyway: the profile as saved and the follows. Part of the feed, so it is over with it.
 */
class Arrival {
    /** Null keeps Home's own. */
    var homeFilter: FeedFilter? = null
        private set
    var showsWelcome by mutableStateOf(false)
        private set

    internal fun welcome(hasFollowed: Boolean) {
        // My network is empty for who follows nobody.
        homeFilter = if (hasFollowed) null else FeedFilter(reach = FeedReach.ALL)
        showsWelcome = true
    }

    fun dismissWelcome() {
        showsWelcome = false
    }
}

/** What the onboarding says for a moment. No two are equal: the same one again is told again. */
class OnboardingNotice(val text: Text, val isError: Boolean) {
    sealed interface Text {
        data class Words(@param:StringRes val text: Int) : Text

        /** Of "Follow all". */
        data class Followed(val summary: SuggestionsModel.Summary) : Text
    }
}

/**
 * What the onboarding was at when the process was killed, for the activity's saved state, which only the system reads. It counts for
 * the process after, for the same account, and only while that account's saved session goes on.
 */
@Serializable
internal data class OnboardingSnapshot(
    /** Names the [app.pubky.account.AccountFeed] it was of, of which each process has its own. */
    val process: String,
    val pubky: String,
    val step: Onboarding.Step,
    val hasCreatedProfile: Boolean,
    val typed: EditProfileModel.Typed,
    val interests: List<String>,
    val interestDraft: String,
    val followed: Set<String>,
) {
    fun encoded(): String = Json.encodeToString(serializer(), this)

    override fun toString(): String = "OnboardingSnapshot(<redacted>)"

    companion object {
        /**
         * Of what was typed, in UTF-16 units: several times what a profile can hold. The fields take more, but Android ends an app whose
         * saved state is too large, so beyond this nothing of it is kept.
         */
        const val MAX_TYPED = 10_000

        fun decoded(text: String): OnboardingSnapshot? = try {
            Json.decodeFromString(serializer(), text)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/**
 * The onboarding of an account without a profile: the form that creates it, the tags of interest and whom to follow, in that order, then
 * Home with the welcome (iOS `OnboardingModel`, web `/onboarding`). Its steps are state, so Back and Continue find each as it was left.
 *
 * It belongs to one login, as the [app.pubky.Feed] whose parts it writes with, and lives in that login's [scope]: a rotation and a closed
 * activity change nothing. What a login's end leaves under way is neither shown nor told, and nothing more is written. After a process
 * death it goes on from [saved]. On the main thread.
 */
class Onboarding internal constructor(
    private val reader: NexusReader,
    val follows: Follows,
    ownProfile: OwnProfile,
    val interests: InterestsModel,
    private val arrival: Arrival,
    private val scope: CoroutineScope,
    saved: OnboardingSnapshot?,
    /** The account has one by now, so [saved] is there. */
    hasProfile: Boolean,
    private val onFinish: () -> Unit,
) {
    enum class Step { PROFILE, INTERESTS, SUGGESTIONS }

    val viewer: String get() = reader.viewer

    val profile: EditProfileModel = ownProfile.onboard(
        start = if (hasProfile && saved != null) {
            EditProfileModel.Start.Resume(saved.typed, wasCreated = saved.hasCreatedProfile)
        } else {
            // What a revisit left unsaved is no whole profile.
            EditProfileModel.Start.Create(saved?.typed)
        },
        onSaved = ::profileSaved,
        onFailure = { show(it.message, isError = true) },
    )
    val suggestions = SuggestionsModel(reader, follows, scope)

    private var reached by mutableStateOf(saved?.step ?: Step.PROFILE)

    /** Never beyond the profile while there is none, or while it is not known whether there still is. */
    val step: Step get() = if (hasCreatedProfile) reached else Step.PROFILE

    /** From then on the profile's step is a revisit, with a way back. After a process death it is not known until the profile was read. */
    val hasCreatedProfile: Boolean get() = !profile.isCreating && profile.unresolved == null

    var notice: OnboardingNotice? by mutableStateOf(null)
        private set
    var isFinishing by mutableStateOf(false)
        private set

    init {
        if (saved != null) {
            interests.restore(saved.interests, saved.interestDraft)
            follows.restore(saved.followed)
        }
        // At once, whatever the step: Home shows the profile the form was filled in with until Nexus has it.
        profile.load()
        // The app may have been killed before it was asked.
        if (hasProfile) askToBeIndexed()
    }

    // The profile

    val canLeaveProfile: Boolean get() = hasCreatedProfile && !profile.isSaving

    /** The first time it creates the profile; on a revisit it saves what was changed, and without a change it only goes on. */
    fun continueFromProfile() {
        if (step != Step.PROFILE || profile.isSaving) return
        if (hasCreatedProfile && !profile.isDirty) reached = Step.INTERESTS else profile.save()
    }

    /** To the interests, from where the profile was revisited. */
    fun backFromProfile() {
        if (step == Step.PROFILE && canLeaveProfile) reached = Step.INTERESTS
    }

    private fun profileSaved(save: EditProfileModel.Save) {
        when (save) {
            EditProfileModel.Save.CREATED -> askToBeIndexed()
            EditProfileModel.Save.UPDATED -> show(R.string.publish_notice_profile, isError = false)
            // They look at it before they go on.
            EditProfileModel.Save.EXISTED -> {
                // Also when a later step was reached before the app was killed.
                reached = Step.PROFILE
                return show(R.string.onboarding_profile_exists, isError = true)
            }
        }
        reached = Step.INTERESTS
    }

    private fun askToBeIndexed() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { reader.ingestViewer() }
    }

    // The interests

    fun backFromInterests() {
        if (step == Step.INTERESTS) reached = Step.PROFILE
    }

    fun continueFromInterests() {
        if (step == Step.INTERESTS) reached = Step.SUGGESTIONS
    }

    // The suggestions

    /**
     * Back and Finish wait while anything is loaded, followed or finished (web `isNavigationLocked`): what Home opens with goes by the
     * follows, so none may still be on its way.
     */
    val isLocked: Boolean
        get() = suggestions.phase == SuggestionsModel.Phase.IDLE || suggestions.phase == SuggestionsModel.Phase.LOADING ||
            suggestions.isFollowingAll || follows.isAnyPending || isFinishing

    fun backFromSuggestions() {
        if (step == Step.SUGGESTIONS && !isLocked) reached = Step.INTERESTS
    }

    /** Goes on when the screen is rebuilt. */
    fun followAll() {
        if (isFinishing) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val summary = suggestions.followAll() ?: return@launch
            notice = OnboardingNotice(OnboardingNotice.Text.Followed(summary), isError = summary.followed == 0)
        }
    }

    /** To Home, once. */
    fun finish() {
        if (step != Step.SUGGESTIONS || isLocked || !reader.isOpen) return
        isFinishing = true
        // It was this step's to tell.
        follows.dismissError()
        arrival.welcome(hasFollowed = follows.followed.isNotEmpty())
        onFinish()
    }

    // Notices

    private fun show(@StringRes text: Int, isError: Boolean) {
        notice = OnboardingNotice(OnboardingNotice.Text.Words(text), isError)
    }

    /** [shown] goes, unless a newer one has taken its place. */
    fun dismiss(shown: OnboardingNotice) {
        if (notice === shown) notice = null
    }

    internal fun snapshot(process: String) = OnboardingSnapshot(
        process,
        viewer,
        // Killed again before the profile was read: all of it is as open as it was.
        if (profile.unresolved == null) step else reached,
        profile.unresolved?.wasCreated ?: hasCreatedProfile,
        profile.typed.takeIf { it.length <= OnboardingSnapshot.MAX_TYPED } ?: EditProfileModel.Typed(),
        interests.selected,
        interests.draft,
        follows.followed,
    )

    /** Done with, or the login has ended. A save under way finds out by itself. */
    internal fun end() {
        notice = null
        profile.leave()
    }
}

/** Asks Nexus to index the viewer's pubky, whatever comes of it. */
internal suspend fun NexusReader.ingestViewer() {
    try {
        read { nexus, _ -> nexus.ingest(viewer) }
    } catch (_: NexusException) {
        // The login has ended.
    }
}
