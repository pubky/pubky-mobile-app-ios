import Foundation
import Observation

/// What the onboarding hands to the signed-in shell (web: the local user row, the follow writes, the landing feed and
/// the welcome flag, all in stores that outlive the route change).
@MainActor
struct SessionCarryOver {
    let pubky: String
    /// The profile just created, shown everywhere until Nexus indexes it.
    let localProfile: LocalProfileModel
    /// The follows made during the onboarding, which Nexus has not caught up with.
    let follows: FollowModel
    /// `FeedFilter(reach: .all)` when no follow was made (the web stays on All, since an empty My network is a dead end);
    /// nil keeps Home's default (`.network`). The web counts the same thing: its local `<viewer>:following` stream, which
    /// only its own follow writes fill.
    let homeFilter: FeedFilter?
    /// `MainView` presents the welcome when this is set (web: Home shows `DialogWelcome`).
    let showsWelcome: Bool
}

/// Forwards the profile form's outcome to the onboarding, which is created after the form (the form is one of its
/// `let`s, and `self` cannot be captured before `init` ends).
@MainActor
private final class ProfileOutcomeRelay {
    var handler: (@MainActor (ProfileSaveOutcome) -> Void)?

    func send(_ outcome: ProfileSaveOutcome) {
        handler?(outcome)
    }
}

/// The onboarding of a new account (web `/onboarding/profile`, `/onboarding/tags`, `/onboarding/follow`): the profile
/// form in create mode, the tags of interest, and the follow suggestions, in that order, then Home with the welcome.
/// Steps are state, not routes, so Back and Continue keep every step as it was left. The steps' models do the work;
/// this one decides how they connect.
@MainActor
@Observable
final class OnboardingModel {
    enum Step: Equatable, Sendable {
        case profile
        case interests
        case suggestions
    }

    /// A transient notice (web toast): an error, or a plain confirmation.
    struct Notice: Identifiable, Equatable {
        let id = UUID()
        let message: String
        let isError: Bool
    }

    let viewer: String
    let profile: EditProfileModel
    let interests: InterestsModel
    let suggestions: SuggestionsModel
    let follows: FollowModel
    let localProfile: LocalProfileModel

    private(set) var step: Step = .profile
    private(set) var notice: Notice?
    private(set) var isFinishing = false
    /// The first `profile.json` is written: the profile step is a revisit from here on (Back is enabled).
    private(set) var hasCreatedProfile = false

    @ObservationIgnored private let onFinish: @MainActor (SessionCarryOver) -> Void

    init(
        viewer: String,
        nexus: NexusRepository,
        writes: SocialWriteService,
        media: MediaWriteService,
        backgroundActivity: any BackgroundActivity,
        scratch: MediaScratch = .app,
        onFinish: @escaping @MainActor (SessionCarryOver) -> Void
    ) {
        let relay = ProfileOutcomeRelay()
        let localProfile = LocalProfileModel(viewer: viewer, repository: nexus)
        self.viewer = viewer
        self.localProfile = localProfile
        self.follows = FollowModel(service: writes, repository: nexus)
        self.interests = InterestsModel(nexus: nexus)
        self.suggestions = SuggestionsModel(viewer: viewer, nexus: nexus)
        self.profile = EditProfileModel(
            viewer: viewer,
            nexus: nexus,
            writes: writes,
            media: media,
            backgroundActivity: backgroundActivity,
            localProfile: localProfile,
            scratch: scratch,
            mode: .create,
            onFinish: { relay.send($0) }
        )
        self.onFinish = onFinish
        relay.handler = { [weak self] outcome in self?.profileFinished(outcome) }
    }

    // MARK: Profile

    /// The profile step's Continue (web `handleSubmit`): the first visit saves the profile; a revisit saves only when
    /// something changed, and otherwise moves on. Returns the save, when there is one.
    @discardableResult
    func continueFromProfile() -> Task<Void, Never>? {
        if profile.mode == .edit, !profile.isDirty {
            step = .interests
            return nil
        }
        return profile.save()
    }

    /// The revisit's Back goes to the tags, where the profile step was entered from (web `CreateProfileForm`).
    func backFromProfile() {
        step = .interests
    }

    /// A save ended. The first one is the create, which goes on to the tags quietly; a later one is an edit, with the
    /// web's "Profile updated". A failure stays on the step, which says "Try again!".
    private func profileFinished(_ outcome: ProfileSaveOutcome) {
        switch outcome {
        case .saved:
            if hasCreatedProfile { show(message: "Profile updated", isError: false) }
            hasCreatedProfile = true
            step = .interests
        case .failed(let message):
            show(message: message, isError: true)
        }
    }

    // MARK: Interests

    func continueFromInterests() {
        step = .suggestions
    }

    func backFromInterests() {
        step = .profile
    }

    // MARK: Suggestions

    /// The web's `isNavigationLocked`: Back and Finish wait while the suggestions load, "Follow all" runs, any follow is
    /// in flight, and Finish is writing, so Finish never reads a follow count that is still settling.
    var isSuggestionsLocked: Bool {
        switch suggestions.phase {
        case .idle, .loading: return true
        case .loaded, .failed: break
        }
        return suggestions.isFollowingAll || !follows.pending.isEmpty || isFinishing
    }

    func backFromSuggestions() {
        guard !isSuggestionsLocked else { return }
        step = .interests
    }

    /// "Follow all": the one summary is the notice.
    func followAll() async {
        guard let summary = await suggestions.followAll(follows) else { return }
        show(message: summary.message, isError: summary.isError)
    }

    /// Finish: hands the session to the shell, which shows Home with the welcome. Home opens on My network only when a
    /// follow was made; with none it stays on All.
    func finish() async {
        guard !isSuggestionsLocked else { return }
        isFinishing = true
        // The banner of a follow that failed a moment ago belongs to this step, not to Home.
        follows.dismissError()
        let followed = follows.overrides.values.contains(true)
        onFinish(SessionCarryOver(
            pubky: viewer,
            localProfile: localProfile,
            follows: follows,
            homeFilter: followed ? nil : FeedFilter(reach: .all),
            showsWelcome: true
        ))
    }

    // MARK: Notices

    private func show(message: String, isError: Bool) {
        notice = Notice(message: message, isError: isError)
    }

    /// Dismisses `notice` only if it is still the one showing: a newer one has its own timer.
    func dismiss(_ notice: Notice) {
        if self.notice?.id == notice.id { self.notice = nil }
    }
}
