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

/// The Edit profile form's state (web `useProfileForm`): the viewer's name, bio, links and avatar, seeded once from
/// what Nexus has for them, with the web's inline validation. No views in here, so the form can be tested by calling
/// methods.
///
/// In `.create` mode (the onboarding's profile step) there is no profile to read: the form starts with a random name
/// and the default link rows, and a save writes the first `profile.json` without reading it. The form then becomes the
/// onboarding's revisit: an edit of what was sent, whose submit button still says "Continue".
///
/// The avatar: a pick is downsampled (the picked original deleted) and waits in `pendingCrop` for the crop screen;
/// its Done cuts a square file, which becomes `.picked`. Leaving the screen deletes nothing: a picked file is a
/// metadata-free crop in the scratch directory, emptied at launch and sign-out.
///
/// A save (web `handleSubmit`) runs in a task the model keeps, inside a background activity, and is not cancelled by
/// leaving the screen: it finishes and reports through `onFinish`, as the web's does. Only the background time running
/// out cancels it. One session read per save: the pinned service uploads the avatar and PUTs `profile.json`. The PUT
/// replaces the whole file, so it sends only what the form changed, merged into a fresh read of `profile.json` (web
/// `commitChanges`, pubky-app #2709): every field the form left alone, the status included, stays as the homeserver
/// has it. No retry, no rollback: an avatar uploaded before a failed PUT stays, and "Try again!" uploads it again.
@MainActor
@Observable
final class EditProfileModel {
    /// The submit button's text (web `PROFILE_SUBMIT_TEXT`).
    enum SubmitText: String, Equatable, Sendable {
        case saveProfile = "Save Profile"
        /// The onboarding's idle text (web `PROFILE_SUBMIT_TEXT.continue`).
        case `continue` = "Continue"
        case saving = "Saving..."
        case uploadingAvatar = "Uploading avatar..."
        case savingProfile = "Saving profile..."
        case tryAgain = "Try again!"
    }

    /// Web `ProfileFormMode`.
    enum Mode: Equatable, Sendable {
        /// The viewer's profile, seeded from Nexus.
        case edit
        /// The first profile of a new account: nothing to read, the first save writes the file.
        case create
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

    /// The fields a save changes (web `ProfileChanges`, from `getProfileChanges`): nil keeps the published value. The
    /// avatar is decided by `avatar`.
    struct Changes: Equatable, Sendable {
        var name: String?
        var bio: String?
        var links: [ProfileFormRules.Link]?
    }

    /// `profile.json` as the homeserver has it (web `publishedProfileSchema`): a name, the rest optional. Other keys
    /// are ignored.
    struct PublishedProfile: Decodable, Equatable, Sendable {
        let name: String
        let bio: String?
        let image: String?
        let links: [NexusUserDetails.Link]?
        let status: String?
    }

    /// What a save does to `image` (web `changes.image`).
    private enum ImageChange: Sendable {
        /// Not a change: the published one stays.
        case keep
        /// A new file URI, or nil to remove the picture.
        case set(String?)
    }

    /// What a save does.
    private enum SaveKind: Sendable {
        /// Merge `Changes` into the published file.
        case update(Changes)
        /// Write the whole file.
        case create(Draft)
    }

    /// What the avatar adds to a save.
    private struct AvatarWrite {
        let image: ImageChange
        let local: LocalProfileModel.Avatar
        /// The sanitized copy that was uploaded, for the local display (and to delete if the save fails).
        let uploadedFile: URL?

        /// The `image` a new profile is written with: the uploaded file's URI, else none.
        var imageURI: String? {
            switch image {
            case .keep: nil
            case .set(let uri): uri
            }
        }
    }

    let viewer: String

    /// `.create` until the first save, then `.edit` (the onboarding's revisit).
    private(set) var mode: Mode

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
    /// for the composer's photos.
    private(set) var avatarJobs = 0
    /// Which pick is the latest: an older one that finishes late is dropped.
    @ObservationIgnored private var pickGeneration = 0

    private(set) var submitText: SubmitText
    private(set) var isSaving = false
    /// What the button says when idle: "Continue" in the onboarding, also on its revisit; else "Save Profile".
    @ObservationIgnored private let idleSubmitText: SubmitText

    /// What the form was seeded with: a save sends only the fields that differ from it.
    @ObservationIgnored private(set) var seedDetails: NexusUserDetails?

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
    /// The request asking Nexus to index the new account, started after the first save. Readable so a test can wait for it.
    @ObservationIgnored private(set) var ingestTask: Task<Void, Never>?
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
        mode: Mode = .edit,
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
        let idle: SubmitText = mode == .create ? .continue : .saveProfile
        self.mode = mode
        idleSubmitText = idle
        submitText = idle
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

    /// Web `isEditProfileDirty`: an edit whose name, bio or links differ from what the form was seeded with, or whose
    /// avatar was picked or deleted. The onboarding's revisit tells a Continue that saves from one that only moves on
    /// by it.
    var isDirty: Bool {
        guard mode == .edit, let seed = seedDetails else { return false }
        if name != seed.name || bio != seed.bio || links != ProfileFormRules.formLinks(from: seed) { return true }
        switch avatar {
        case .picked, .deleted: return true
        case .unchanged: return false
        }
    }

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
    /// when the fetch fails, so the form shows what was set since on another client or in an earlier session. The seed
    /// is for display and for telling an edit from an untouched field; a save reads `profile.json` itself. It runs in a
    /// task the model keeps, so every caller waits for the same one and a caller that goes away (a `.task` cancelled
    /// when the screen leaves) does not stop it. Once seeded or failed, `load()` does nothing: a `.task` that re-runs
    /// never seeds over edits; `retry()` loads again.
    func load() async {
        if case .idle = phase {
            if mode == .create {
                seedForCreate()
                return
            }
            phase = .loading
            seedTask = Task { await seedFromNexus() }
        }
        await seedTask?.value
    }

    /// A new account's form (web `useProfileForm`, create mode): a random name, no bio, the default link rows and no
    /// avatar. Nothing is read: Nexus does not know the account, and there is no `profile.json` yet.
    private func seedForCreate() {
        name = ProfileFormRules.randomUsername()
        bio = ""
        links = ProfileFormRules.defaultLinks
        avatar = .unchanged(nil)
        seedDetails = nil
        phase = .loaded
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
        seedDetails = details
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

    /// Save Profile (web `handleSubmit`): "Saving...", the full validation (inline errors and back to the idle text
    /// when it fails), then the save in a task the model keeps, which it returns: of what changed in an edit, of the
    /// whole profile in `.create`. Nothing happens (nil) when Save is disabled or a save is under way.
    @discardableResult
    func save() -> Task<Void, Never>? {
        guard isSeeded, canSubmit, saveTask == nil else { return nil }
        // An edit sends what changed against the seed: a form that never seeded has nothing to compare with.
        let seed = seedDetails
        if mode == .edit, seed == nil { return nil }
        isSaving = true
        submitText = .saving
        guard let draft = validatedDraft() else {
            submitText = idleSubmitText
            isSaving = false
            return nil
        }
        let kind: SaveKind
        if mode == .edit, let seed {
            kind = .update(Self.changes(draft, rows: links, seed: seed))
        } else {
            kind = .create(draft)
        }
        let task = Task { await run(kind) }
        saveTask = task
        return task
    }

    /// One save inside a background activity: if its time runs out, the save is cancelled, then the activity ends.
    /// Success records the written profile and reports `.saved`; the form stays busy, as the web's does until it has
    /// navigated away, unless the button says "Continue": the onboarding's form is then an edit of what was sent
    /// (`reseed`), ready for its next visit. A failure shows "Try again!" and reports the web's message.
    private func run(_ kind: SaveKind) async {
        backgroundToken = backgroundActivity.begin(name: "app.pubky.mobile.profile-save") { [weak self] in
            self?.backgroundTimeExpired()
        }
        let outcome: Result<String, ComposeFailure>
        switch kind {
        case .update(let changes): outcome = await write(changes)
        case .create(let draft): outcome = await create(draft)
        }
        endBackgroundActivity()
        saveTask = nil
        switch outcome {
        case .success(let json):
            mode = .edit
            if idleSubmitText == .continue { reseed(sent: json) }
            onFinish(.saved)
        case .failure(let failure):
            submitText = .tryAgain
            isSaving = false
            onFinish(.failed(message: mode == .create ? failure.profileCreateMessage : failure.profileMessage))
        }
    }

    /// The avatar's upload when there is a new one, then, holding the session's profile lock, one read and one PUT of
    /// `profile.json` and the local entry of what was sent. Returns the JSON that was sent.
    private func write(_ changes: Changes) async -> Result<String, ComposeFailure> {
        let pinned: SocialWriteService
        do {
            pinned = try await Self.pin(writes)
        } catch {
            return .failure(.write(error))
        }
        let avatarWrite: AvatarWrite
        switch await uploadAvatar(with: pinned) {
        case .success(let uploaded): avatarWrite = uploaded
        case .failure(let failure): return .failure(failure)
        }

        submitText = .savingProfile
        let result = await localProfile.withWriteLock { () async -> Result<String, ComposeFailure> in
            let sent = await putProfile(changes, image: avatarWrite.image, with: pinned)
            if case .success(let json) = sent { await localProfile.record(json: json, avatar: avatarWrite.local) }
            return sent
        }
        return settle(result, uploadedFile: avatarWrite.uploadedFile)
    }

    /// The first save of a new account (web `ProfileController.commitCreate`): the avatar's upload when there is one,
    /// then, holding the session's profile lock, one PUT of the whole `profile.json` with no read first (there is
    /// nothing to merge into) and the local entry of what was sent. Once written, Nexus is asked to index the account,
    /// best-effort. Returns the JSON that was sent.
    private func create(_ draft: Draft) async -> Result<String, ComposeFailure> {
        let pinned: SocialWriteService
        do {
            pinned = try await Self.pin(writes)
        } catch {
            return .failure(.write(error))
        }
        let avatarWrite: AvatarWrite
        switch await uploadAvatar(with: pinned) {
        case .success(let uploaded): avatarWrite = uploaded
        case .failure(let failure): return .failure(failure)
        }

        submitText = .savingProfile
        let result = await localProfile.withWriteLock { () async -> Result<String, ComposeFailure> in
            let sent = await putNewProfile(draft, image: avatarWrite.imageURI, with: pinned)
            if case .success(let json) = sent { await localProfile.record(json: json, avatar: avatarWrite.local) }
            return sent
        }
        if case .success = result {
            ingestTask = Task { [nexus, viewer] in await nexus.ingest(viewer) }
        }
        return settle(result, uploadedFile: avatarWrite.uploadedFile)
    }

    /// The avatar's part of a save: what to write as `image`, and for the local display. A picked crop is uploaded
    /// ("Uploading avatar...").
    private func uploadAvatar(with pinned: SocialWriteService) async -> Result<AvatarWrite, ComposeFailure> {
        switch avatar {
        case .unchanged:
            return .success(AvatarWrite(image: .keep, local: .unchanged, uploadedFile: nil))
        case .deleted:
            return .success(AvatarWrite(image: .set(nil), local: .deleted, uploadedFile: nil))
        case .picked(let file):
            submitText = .uploadingAvatar
            do {
                let uploaded = try await media.uploadImage(file, with: pinned)
                return .success(AvatarWrite(
                    image: .set(uploaded.fileURI),
                    local: .replaced(uploaded.image.fileURL),
                    uploadedFile: uploaded.image.fileURL
                ))
            } catch {
                switch error {
                case .failed(let failure), .postOutcomeUnknown(let failure, _, _): return .failure(failure)
                case .cancelled: return .failure(.cancelled)
                }
            }
        }
    }

    /// After the PUT. A success: the form shows the saved picture, the sanitized copy that local display owns
    /// (`LocalProfileModel`), and the crop is no longer needed. A failure: the upload stays on the server, its local
    /// copy is not needed (a retry uploads again).
    private func settle(_ result: Result<String, ComposeFailure>, uploadedFile: URL?) -> Result<String, ComposeFailure> {
        switch result {
        case .success:
            if case .picked(let crop) = avatar {
                Self.deleteFile(crop)
                avatar = .unchanged(uploadedFile)
            }
        case .failure:
            if let uploadedFile { try? FileManager.default.removeItem(at: uploadedFile) }
        }
        return result
    }

    /// The form as an edit of `json`, the profile the save sent (web: the revisit mounts from the saved user every
    /// time, `CreateProfileForm.tsx`), so `isDirty` and the next save compare with the last save. Without it, create A,
    /// revisit and save B, revisit and type A would read as unchanged and leave B published.
    private func reseed(sent json: String) {
        isSaving = false
        submitText = idleSubmitText
        guard let published = try? JSONDecoder().decode(PublishedProfile.self, from: Data(json.utf8)) else { return }
        let details = NexusUserDetails(
            id: viewer,
            name: published.name,
            bio: published.bio ?? "",
            image: published.image,
            links: published.links,
            status: nil,
            indexedAt: 0
        )
        seedDetails = details
        name = details.name
        bio = details.bio
        links = ProfileFormRules.formLinks(from: details)
        linkErrors = [:]
        // A deleted picture is the profile without one now; a picked one was settled by the save.
        if case .deleted = avatar { avatar = .unchanged(nil) }
    }

    /// Reads `profile.json`, applies `changes` and `image` to it (web `UserNormalizer.merge`), and PUTs the result once
    /// to the viewer's profile URI. A failed read sends no `profile.json` (a picked avatar is already uploaded by then,
    /// as on the web). A 404 is refused rather than written: the profile was deleted (web "Cannot update a deleted
    /// profile", shown as "Could not update profile"). Returns the JSON that was sent.
    private func putProfile(_ changes: Changes, image: ImageChange, with pinned: SocialWriteService) async -> Result<String, ComposeFailure> {
        let published: PublishedProfile
        do {
            let json = try await pinned.publishedProfile()
            guard let decoded = try? JSONDecoder().decode(PublishedProfile.self, from: Data(json.utf8)) else {
                return .failure(.write(.homeserver("malformed profile.json")))
            }
            published = decoded
        } catch {
            return .failure(.write(error))
        }
        let writtenImage: String? = switch image {
        case .keep: published.image
        case .set(let uri): uri
        }
        let links = changes.links?.map { SpecsUserLink(title: $0.label, url: $0.url) }
            ?? (published.links ?? []).map { SpecsUserLink(title: $0.title, url: $0.url) }
        let object: SpecsObject
        do {
            object = try pinned.profileObject(
                name: changes.name ?? published.name,
                bio: changes.bio ?? published.bio ?? "",
                image: writtenImage,
                links: links,
                status: published.status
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

    /// PUTs the whole first `profile.json` once, built from the form alone (web `UserNormalizer.createUser` over
    /// `commitCreate`): `bio` always, the links as an array, no status. Nothing is read, so a file already there is
    /// replaced. Returns the JSON that was sent.
    private func putNewProfile(_ draft: Draft, image: String?, with pinned: SocialWriteService) async -> Result<String, ComposeFailure> {
        let object: SpecsObject
        do {
            object = try pinned.profileObject(
                name: draft.name,
                bio: draft.bio,
                image: image,
                links: draft.links.map { SpecsUserLink(title: $0.label, url: $0.url) },
                status: nil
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

    /// The fields `draft` changes against `seed` (web `getProfileChanges`): the name and bio when they differ from the
    /// seed's, trimmed; the links when the rows were edited and what they save differs from the seed's links (titles
    /// upper-cased as the form loads them, URLs trimmed), so a stored link the form's rules would rewrite is kept until
    /// its row is edited.
    static func changes(_ draft: Draft, rows: [ProfileFormRules.Link], seed: NexusUserDetails) -> Changes {
        var changes = Changes()
        if draft.name != ProfileFormRules.trimmed(seed.name) { changes.name = draft.name }
        if draft.bio != ProfileFormRules.trimmed(seed.bio) { changes.bio = draft.bio }
        let original = (seed.links ?? []).map { ProfileFormRules.Link(label: $0.title.uppercased(), url: ProfileFormRules.trimmed($0.url)) }
        if rows != ProfileFormRules.formLinks(from: seed), draft.links != original { changes.links = draft.links }
        return changes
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
