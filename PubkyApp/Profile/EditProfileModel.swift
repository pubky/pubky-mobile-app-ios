import CoreGraphics
import Foundation
import Observation
import PubkyAppSpecsKit

/// How a save ended, for the app to show (web: the "Profile updated" toast and the push to the profile, or the error
/// toast). Built into the model, so it is reported after the screen is gone too.
enum ProfileSaveOutcome: Equatable, Sendable {
    case saved
    case failed(message: String)
}

/// The Edit profile form's state (web `useProfileForm`, edit mode): the viewer's name, bio, links and avatar, seeded
/// once from what Nexus has for them, with the web's inline validation. No views in here, so the form can be tested
/// by calling methods.
///
/// The avatar: a pick is downsampled (the picked original deleted) and waits in `pendingCrop` for the crop screen;
/// its Done cuts a square file, which becomes `.picked`. Leaving the screen deletes nothing: a picked file is a
/// metadata-free crop in the scratch directory, emptied at launch and sign-out.
///
/// A save (web `handleSubmit`) runs in a task the model keeps, inside a background activity, and is not cancelled by
/// leaving the screen: it finishes and reports through `onFinish`, as the web's does. Only the background time running
/// out cancels it. One session read per save: the pinned service uploads the avatar and PUTs `profile.json`. No
/// `profile.json` read, no retry, no rollback: an avatar uploaded before a failed PUT stays, and "Try again!" uploads
/// it again.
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

    /// The form's avatar.
    enum Avatar: Equatable, Sendable {
        /// What the profile has: its CDN URL, or nil for none. After a save of a new picture, the uploaded file.
        case unchanged(URL?)
        /// A new crop, uploaded at the next save.
        case picked(URL)
        /// Removed: the next save writes no `image`.
        case deleted
    }

    /// What a save writes, after the full validation: the name and bio trimmed, the links normalised with the empty ones
    /// dropped.
    struct Draft: Equatable, Sendable {
        let name: String
        let bio: String
        let links: [ProfileFormRules.Link]
    }

    let viewer: String

    /// `.idle` until `load()` runs, `.loading` while it reads the cache or fetches, `.loaded` once seeded, `.failed` when
    /// the fetch failed with nothing cached.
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

    private(set) var avatar: Avatar = .unchanged(nil)
    /// A picked picture waiting for its crop: the screen shows the crop while this is set.
    private(set) var pendingCrop: AvatarCrop.Source?
    /// Picks loading (an iCloud original can take seconds) and crops being written: Save waits for them, as Post waits
    /// for the composer's photos (lean upload plan §2).
    private(set) var avatarJobs = 0
    /// Which pick is the latest: an older one that finishes late is dropped.
    @ObservationIgnored private var pickGeneration = 0

    private(set) var submitText: SubmitText = .saveProfile
    private(set) var isSaving = false

    /// The seed's `status`, written back as it is (web `profile.ts`, `userDetails.status`).
    @ObservationIgnored private(set) var seedStatus: String?
    /// The seed's `image` (a `pubky://` file URI), written back when the avatar is unchanged.
    @ObservationIgnored private(set) var seedImage: String?

    @ObservationIgnored private let nexus: NexusRepository
    @ObservationIgnored private let writes: SocialWriteService
    @ObservationIgnored private let media: MediaWriteService
    @ObservationIgnored private let backgroundActivity: any BackgroundActivity
    @ObservationIgnored private let localProfile: LocalProfileModel
    /// Where a crop is written.
    @ObservationIgnored private let scratch: MediaScratch
    @ObservationIgnored private let onFinish: @MainActor (ProfileSaveOutcome) -> Void
    /// The save under way.
    @ObservationIgnored private var saveTask: Task<Void, Never>?
    /// The seed, shared by every `load()` call.
    @ObservationIgnored private var seedTask: Task<Void, Never>?
    @ObservationIgnored private var backgroundToken: BackgroundActivityToken?

    init(
        viewer: String,
        nexus: NexusRepository,
        writes: SocialWriteService,
        media: MediaWriteService,
        backgroundActivity: any BackgroundActivity,
        localProfile: LocalProfileModel,
        scratch: MediaScratch = .app,
        onFinish: @escaping @MainActor (ProfileSaveOutcome) -> Void
    ) {
        self.viewer = viewer
        self.nexus = nexus
        self.writes = writes
        self.media = media
        self.backgroundActivity = backgroundActivity
        self.localProfile = localProfile
        self.scratch = scratch
        self.onFinish = onFinish
    }

    // MARK: Derived state

    private var isSeeded: Bool { phase == .loaded }

    /// Web `isSubmitDisabled`, negated, and nothing of the avatar in flight: a picture still loading, a crop open or a
    /// crop being written would otherwise be left out of a save that reports success.
    var canSubmit: Bool {
        nameError == nil
            && ProfileFormRules.length(ProfileFormRules.trimmed(name)) >= ProfileFormRules.nameMinLength
            && bioError == nil
            && linkErrors.isEmpty
            && avatarError == nil
            && !isSaving
            && !isPreparingAvatar
            && pendingCrop == nil
    }

    /// A pick is loading or a crop is being written.
    var isPreparingAvatar: Bool { avatarJobs > 0 }

    /// "Add link" is offered below the limit (web: the dialog is not rendered at 5).
    var canAddLink: Bool { links.count < ProfileFormRules.maxLinks }

    /// There is a picture to show: "Delete" is offered, otherwise "Choose file".
    var hasAvatarPreview: Bool {
        switch avatar {
        case .unchanged(let url): url != nil
        case .picked: true
        case .deleted: false
        }
    }

    // MARK: Seed

    /// Seeds the form once: from a fresh cached profile, else from one fetch, falling back to a stale cached copy only
    /// when the fetch fails. A save PUTs the whole profile, the status and image the form never shows included, so a
    /// stale seed could revert what was set since on another client or in an earlier session. The seed runs in a task
    /// the model keeps, so every caller waits for the same one and a caller that goes away (a `.task` cancelled when the
    /// screen leaves) does not stop it. Once seeded or failed, `load()` does nothing: a `.task` that re-runs never seeds
    /// over edits; `retry()` loads again.
    func load() async {
        if case .idle = phase {
            phase = .loading
            seedTask = Task { await seedFromNexus() }
        }
        await seedTask?.value
    }

    private func seedFromNexus() async {
        let details: NexusUserDetails
        switch await nexus.cachedUser(viewer, viewer: viewer) {
        case .fresh(let user):
            details = user.details
        case .stale(let user):
            do {
                details = try await nexus.fetchUser(viewer, viewer: viewer).details
            } catch {
                details = user.details
            }
        case .miss:
            do {
                details = try await nexus.fetchUser(viewer, viewer: viewer).details
            } catch {
                // A cancelled request is not a failure: the next `load()` starts again.
                phase = error == .cancelled ? .idle : .failed(error)
                return
            }
        }
        // What the viewer saved this session wins over a cache Nexus has not caught up with.
        seed(localProfile.details(details))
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
        // An empty `image` is no avatar, as on the web (`userDetails.image &&`).
        avatar = .unchanged(details.image?.isEmpty == false ? nexus.endpoints.avatarURL(pubky: viewer, indexedAt: details.indexedAt) : nil)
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
        guard links.indices.contains(index) else { return }
        links.remove(at: index)
        linkErrors = [:]
    }

    /// The "Add link" dialog's Save: appends the trimmed label and URL when both pass the dialog's rules and there is
    /// room. Returns whether it was added.
    @discardableResult
    func addLink(label: String, url: String) -> Bool {
        guard canAddLink,
              ProfileFormRules.newLinkLabelError(label) == nil,
              ProfileFormRules.newLinkURLError(url) == nil
        else { return false }
        links.append(ProfileFormRules.Link(label: ProfileFormRules.trimmed(label), url: ProfileFormRules.trimmed(url)))
        return true
    }

    // MARK: Avatar

    /// A pick started: the last avatar error goes (web `handleFileChange`). `load` brings the picked file
    /// (`PickedImageFile`); nil when it could not be loaded. A file ImageIO cannot decode sets "Avatar must be an image
    /// file"; otherwise its downsample waits in `pendingCrop`. The picked file is deleted either way.
    ///
    /// Save waits while it runs. A newer pick wins: an older one that finishes late, or one that finishes after a save
    /// started, is dropped (its file is deleted by the downsample either way).
    func pickAvatar(_ load: @Sendable () async -> URL?) async {
        guard !isSaving else { return }
        pickGeneration += 1
        let generation = pickGeneration
        avatarJobs += 1
        defer { avatarJobs -= 1 }
        avatarError = nil
        guard let file = await load() else { return }
        let source = await AvatarCrop.downsample(file)
        guard generation == pickGeneration, !isSaving else { return }
        guard let source else {
            avatarError = "Avatar must be an image file"
            return
        }
        pendingCrop = source
    }

    /// The crop's Done (TOCrop's `didCropImageToRect`, `rect` in the downsampled picture's pixels): the square becomes
    /// the avatar and a previous pick's file is deleted. If nothing can be written nothing changes, as a failed crop on
    /// the web only logs.
    func cropFinished(rect: CGRect) async {
        guard let source = pendingCrop else { return }
        pendingCrop = nil
        guard !isSaving else { return }
        avatarJobs += 1
        defer { avatarJobs -= 1 }
        guard let file = await AvatarCrop.square(source, rect: rect, scratch: scratch) else { return }
        // Save waits for the crop; this only keeps a picture a save might be reading.
        guard !isSaving else {
            Self.deleteFile(file)
            return
        }
        if case .picked(let previous) = avatar { Self.deleteFile(previous) }
        avatar = .picked(file)
        avatarError = nil
    }

    /// The crop's Cancel: the picked picture is dropped and the avatar stays as it was.
    func cropCancelled() {
        pendingCrop = nil
    }

    /// "Delete": the next save writes no `image`. A picked file is deleted; nothing is deleted on the server (the old
    /// avatar's blob and file stay, as on the web).
    func deleteAvatar() {
        guard !isSaving else { return }
        if case .picked(let file) = avatar { Self.deleteFile(file) }
        avatar = .deleted
        avatarError = nil
    }

    private static func deleteFile(_ url: URL) {
        try? FileManager.default.removeItem(at: url)
    }

    // MARK: Submit

    /// Save Profile (web `handleSubmit`): "Saving...", the full validation (inline errors and back to "Save Profile"
    /// when it fails), then the save in a task the model keeps, which it returns. Nothing happens (nil) when Post is
    /// disabled or a save is under way.
    @discardableResult
    func save() -> Task<Void, Never>? {
        guard isSeeded, canSubmit, saveTask == nil else { return nil }
        isSaving = true
        submitText = .saving
        guard let draft = validatedDraft() else {
            submitText = .saveProfile
            isSaving = false
            return nil
        }
        let task = Task { await run(draft) }
        saveTask = task
        return task
    }

    /// One save inside a background activity: if its time runs out, the save is cancelled, then the activity ends.
    /// Success records the written profile and reports `.saved`; the form stays busy, as the web's does until it has
    /// navigated away. A failure shows "Try again!" and reports the web's message.
    private func run(_ draft: Draft) async {
        backgroundToken = backgroundActivity.begin(name: "app.pubky.ios.profile-save") { [weak self] in
            self?.backgroundTimeExpired()
        }
        let outcome = await write(draft)
        endBackgroundActivity()
        saveTask = nil
        switch outcome {
        case .success:
            onFinish(.saved)
        case .failure(let failure):
            submitText = .tryAgain
            isSaving = false
            onFinish(.failed(message: failure.profileMessage))
        }
    }

    /// The avatar's upload when there is a new one, then one PUT of the whole profile, then the local entry.
    private func write(_ draft: Draft) async -> Result<Void, ComposeFailure> {
        let pinned: SocialWriteService
        do {
            pinned = try await Self.pin(writes)
        } catch {
            return .failure(.write(error))
        }

        let image: String?
        let localAvatar: LocalProfileModel.Avatar
        var uploadedFile: URL?
        switch avatar {
        case .unchanged:
            image = seedImage
            localAvatar = .unchanged
        case .deleted:
            image = nil
            localAvatar = .deleted
        case .picked(let file):
            submitText = .uploadingAvatar
            do {
                let uploaded = try await media.uploadImage(file, with: pinned)
                image = uploaded.fileURI
                localAvatar = .replaced(uploaded.image.fileURL)
                uploadedFile = uploaded.image.fileURL
            } catch {
                switch error {
                case .failed(let failure), .postOutcomeUnknown(let failure, _, _): return .failure(failure)
                case .cancelled: return .failure(.cancelled)
                }
            }
        }

        submitText = .savingProfile
        let result = await putProfile(draft, image: image, with: pinned)
        switch result {
        case .success(let json):
            // The crop was uploaded and is no longer needed: the form now shows the saved picture, the sanitized copy
            // that local display owns (`LocalProfileModel`).
            if case .picked(let crop) = avatar {
                Self.deleteFile(crop)
                avatar = .unchanged(uploadedFile)
            }
            await localProfile.record(json: json, avatar: localAvatar)
            return .success(())
        case .failure(let failure):
            // The upload stays on the server; its local copy is not needed (a retry uploads again).
            if let uploadedFile { try? FileManager.default.removeItem(at: uploadedFile) }
            return .failure(failure)
        }
    }

    /// Builds `profile.json` and PUTs it once to the viewer's profile URI. Returns the JSON that was sent.
    private func putProfile(_ draft: Draft, image: String?, with pinned: SocialWriteService) async -> Result<String, ComposeFailure> {
        let object: SpecsObject
        do {
            object = try pinned.profileObject(
                name: draft.name,
                bio: draft.bio,
                image: image,
                links: draft.links.map { SpecsUserLink(title: $0.label, url: $0.url) },
                status: seedStatus
            )
        } catch {
            return .failure(.write(error))
        }
        guard !Task.isCancelled else { return .failure(.cancelled) }
        do {
            try await pinned.put(url: SocialWriteService.profileURI(viewer), json: object.json)
        } catch {
            return .failure(.write(error))
        }
        return .success(object.json)
    }

    /// The one session read of a save, off the main actor (a Keychain read).
    private nonisolated static func pin(_ writes: SocialWriteService) async throws(SocialWriteError) -> SocialWriteService {
        try writes.pinned()
    }

    private func backgroundTimeExpired() {
        saveTask?.cancel()
        endBackgroundActivity()
    }

    private func endBackgroundActivity() {
        guard let token = backgroundToken else { return }
        backgroundToken = nil
        backgroundActivity.end(token)
    }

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
