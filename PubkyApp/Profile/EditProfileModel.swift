import Foundation
import Observation

/// The Edit profile form's state (web `useProfileForm`, edit mode): the viewer's name, bio and links, seeded once from
/// what Nexus has for them, with the web's inline validation. No views in here, so the form can be tested by calling
/// methods.
@MainActor
@Observable
final class EditProfileModel {
    /// The submit button's text (web `PROFILE_SUBMIT_TEXT`).
    enum SubmitText: String, Equatable, Sendable {
        case saveProfile = "Save Profile"
        /// Onboarding's; iOS has no onboarding form.
        case `continue` = "Continue"
        case saving = "Saving..."
        case uploadingAvatar = "Uploading avatar..."
        case savingProfile = "Saving profile..."
        case tryAgain = "Try again!"
    }

    /// What a save writes, after the full validation: the name and bio trimmed, the links normalised with the empty ones
    /// dropped.
    struct Draft: Equatable, Sendable {
        let name: String
        let bio: String
        let links: [ProfileFormRules.Link]
    }

    let viewer: String

    /// `.idle` until `load()` runs, `.loading` while it fetches with nothing cached, `.loaded` once seeded, `.failed`
    /// when the fetch failed with nothing cached.
    private(set) var phase: LoadPhase = .idle

    /// Checked on every change, as the web's `setName`.
    var name = "" {
        didSet { if isSeeded { nameError = ProfileFormRules.nameError(name) } }
    }
    /// Checked on change when not empty, as the web's `validateBio`.
    var bio = "" {
        didSet { if isSeeded { bioError = ProfileFormRules.bioError(bio) } }
    }
    private(set) var links: [ProfileFormRules.Link] = []

    private(set) var nameError: String?
    private(set) var bioError: String?
    /// By row index.
    private(set) var linkErrors: [Int: String] = [:]
    private(set) var avatarError: String?

    private(set) var submitText: SubmitText = .saveProfile
    private(set) var isSaving = false

    /// The seed's `status`, written back as it is (web `profile.ts`, `userDetails.status`).
    @ObservationIgnored private(set) var seedStatus: String?
    /// The seed's `image` (a `pubky://` file URI), written back when the avatar is unchanged.
    @ObservationIgnored private(set) var seedImage: String?

    @ObservationIgnored private let nexus: NexusRepository

    init(viewer: String, nexus: NexusRepository) {
        self.viewer = viewer
        self.nexus = nexus
    }

    // MARK: Derived state

    private var isSeeded: Bool { phase == .loaded }

    /// Web `isSubmitDisabled`, negated.
    var canSubmit: Bool {
        nameError == nil
            && ProfileFormRules.length(ProfileFormRules.trimmed(name)) >= ProfileFormRules.nameMinLength
            && bioError == nil
            && linkErrors.isEmpty
            && avatarError == nil
            && !isSaving
    }

    /// "Add link" is offered below the limit (web: the dialog is not rendered at 5).
    var canAddLink: Bool { links.count < ProfileFormRules.maxLinks }

    // MARK: Seed

    /// Seeds the form once: from the cached profile when there is one, else from one fetch (the web reads its local
    /// user row and fetches only on a miss). Runs again only after a failure: a `.task` that re-runs never seeds over
    /// edits.
    func load() async {
        guard case .idle = phase else { return }
        let details: NexusUserDetails
        switch await nexus.cachedUser(viewer, viewer: viewer) {
        case .fresh(let user), .stale(let user):
            details = user.details
        case .miss:
            phase = .loading
            do {
                details = try await nexus.fetchUser(viewer, viewer: viewer).details
            } catch {
                phase = .failed(error)
                return
            }
        }
        seed(details)
    }

    /// The failure view's retry.
    func retry() async {
        guard case .failed = phase else { return }
        phase = .idle
        await load()
    }

    private func seed(_ details: NexusUserDetails) {
        name = details.name
        bio = details.bio
        links = ProfileFormRules.formLinks(from: details)
        seedStatus = details.status
        seedImage = details.image
        phase = .loaded
    }

    // MARK: Links

    /// A row's URL changed: it is checked with that row's label when not empty (web `validateLinkUrl`).
    func setLinkURL(_ url: String, at index: Int) {
        guard links.indices.contains(index) else { return }
        links[index].url = url
        linkErrors[index] = ProfileFormRules.linkURLError(label: links[index].label, url: url)
    }

    /// Web `handleDeleteLink`: the row goes and every link error is cleared.
    func removeLink(at index: Int) {
        guard links.indices.contains(index), !isSaving else { return }
        links.remove(at: index)
        linkErrors = [:]
    }

    /// The "Add link" dialog's Save: appends the trimmed label and URL when both pass the dialog's rules and there is
    /// room. Returns whether it was added.
    @discardableResult
    func addLink(label: String, url: String) -> Bool {
        guard canAddLink, !isSaving,
              ProfileFormRules.newLinkLabelError(label) == nil,
              ProfileFormRules.newLinkURLError(url) == nil
        else { return false }
        links.append(ProfileFormRules.Link(label: ProfileFormRules.trimmed(label), url: ProfileFormRules.trimmed(url)))
        return true
    }

    // MARK: Submit

    /// The full validation a submit runs first (web `validateUser` over `UserValidator`): sets the inline errors it finds
    /// and returns nil, or returns what to write. A link error goes under the row it belongs to.
    func validatedDraft() -> Draft? {
        nameError = ProfileFormRules.nameError(name)
        bioError = ProfileFormRules.bioError(bio)
        for (index, link) in links.enumerated() {
            let url = ProfileFormRules.normalizedURL(label: link.label, url: link.url)
            if !url.isEmpty, !ProfileFormRules.isAllowedLinkURL(url) { linkErrors[index] = "Invalid URL" }
        }
        guard nameError == nil, bioError == nil, linkErrors.isEmpty else { return nil }
        return Draft(
            name: ProfileFormRules.trimmed(name),
            bio: ProfileFormRules.trimmed(bio),
            links: ProfileFormRules.savedLinks(links)
        )
    }
}
