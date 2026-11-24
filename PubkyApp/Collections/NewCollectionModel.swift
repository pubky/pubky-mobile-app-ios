import CoreGraphics
import Foundation
import ImageIO
import Observation

/// One New Collection flow (web `DialogNewCollection` with `DialogCollectionsIntro`, `DialogCollectionForm` and
/// `useCreateCollection`): the first-time intro, then the form (title, description, layout, background image), and the
/// save. No views in here, so everything the flow does can be tested by calling methods. One per sheet.
///
/// The picked cover is a file in the scratch directory (`PickedImageFile`). The upload prepares a sanitized copy of it
/// (`MediaWriteService.uploadImage`), so the original, which can carry GPS, is deleted when it is replaced, removed,
/// discarded and after a successful save.
@MainActor
@Observable
final class NewCollectionModel {
    enum Step: Equatable {
        /// "Welcome to Collections", shown once, to somebody with no collections of their own.
        case intro
        case form
    }

    /// Web `IMAGE_MAX_RAW_SIZE`: the largest cover the picker takes, which `ImagePreparer` refuses beyond as well.
    static let coverMaxBytes = ImagePreparer.maxRawBytes

    private(set) var step: Step
    var name = "" {
        didSet { if !name.isEmpty { titleTouched = true } }
    }

    var description = ""
    var layout = CollectionRules.defaultLayout
    /// The picked background image, a file in the scratch directory; nil for none.
    private(set) var cover: URL?
    /// Why the last pick was refused (the web's copy); it blocks Save until a pick works or the image is removed.
    private(set) var coverError: String?
    /// Picks still loading: an original in iCloud can take seconds to arrive.
    private(set) var coverJobs = 0
    private(set) var isSaving = false
    /// The web's failure toast; the form stays as it was.
    private(set) var errorMessage: String?
    /// The title has been typed in: erasing it again is an error (web: validation on change, not on blur).
    private(set) var titleTouched = false

    var isPreparingCover: Bool { coverJobs > 0 }

    /// The latest pick; Remove image, a discard and a save bump it too, so a pick that was under way gives way.
    @ObservationIgnored private var pickGeneration = 0
    @ObservationIgnored private let collections: LocalCollectionsModel

    init(needsIntro: Bool, collections: LocalCollectionsModel) {
        step = needsIntro ? .intro : .form
        self.collections = collections
    }

    // MARK: Form

    private var trimmedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    /// Web `createCollectionFormSchema`: "Collection title is required." once a typed title is erased.
    var titleError: String? {
        titleTouched && trimmedName.isEmpty ? "Collection title is required." : nil
    }

    /// A title, and nothing under way: no save, no cover loading, no cover refused (the rejected file never made it
    /// into the form, so saving would commit unchanged content while the error is still showing).
    var canSave: Bool {
        !trimmedName.isEmpty && !isSaving && !isPreparingCover && coverError == nil
    }

    var submitTitle: String { isSaving ? "Saving..." : "Save collection" }

    /// The intro's Continue.
    func continueToForm() {
        step = .form
    }

    /// Cuts the title and the description to their limits (web `maxLength` on the inputs). The view calls it when either
    /// changes: writing a capped value from a binding setter would leave the extra character on screen.
    func capFields() {
        let cappedName = Self.capped(name, to: CollectionRules.nameMaxLength)
        if cappedName != name { name = cappedName }
        let cappedDescription = Self.capped(description, to: CollectionRules.descriptionMaxLength)
        if cappedDescription != description { description = cappedDescription }
    }

    // MARK: Cover

    /// A pick started: the last cover error goes. `load` brings the picked file (`PickedImageFile`); nil when it could
    /// not be loaded. A file ImageIO cannot decode sets "Cover image must be an image file."; one over 20 MiB sets "Cover
    /// image is too large. Maximum size is 20MB." (the web checks the type, then the size). A refused file is deleted.
    ///
    /// Save waits while it runs. A newer pick wins: an older one that finishes late, one that finishes after Remove
    /// image, a discard or a save started, deletes its file and changes nothing.
    func pickCover(_ load: @Sendable () async -> URL?) async {
        guard !isSaving else { return }
        pickGeneration += 1
        let generation = pickGeneration
        coverJobs += 1
        defer { coverJobs -= 1 }
        coverError = nil
        guard let file = await load() else { return }
        let verdict = await Self.check(file)
        guard generation == pickGeneration, !isSaving else {
            Self.deleteFile(file)
            return
        }
        switch verdict {
        case .acceptable:
            if let previous = cover { Self.deleteFile(previous) }
            cover = file
        case .notAnImage:
            Self.deleteFile(file)
            coverError = "Cover image must be an image file."
        case .tooLarge:
            Self.deleteFile(file)
            coverError = "Cover image is too large. Maximum size is \(Self.coverMaxBytes / (1024 * 1024))MB."
        }
    }

    /// "Remove image": the picked file is deleted and any cover error goes.
    func removeCover() {
        guard !isSaving else { return }
        pickGeneration += 1
        if let cover { Self.deleteFile(cover) }
        cover = nil
        coverError = nil
    }

    // MARK: Saving

    /// Creates the collection with the title, description, layout and cover. The new collection's post, or nil with
    /// `errorMessage` set to the web's copy and the form as it was (so Save can be tried again). Nothing happens (nil)
    /// when Save is disabled.
    func save() async -> TimelinePost? {
        guard canSave else { return nil }
        isSaving = true
        errorMessage = nil
        pickGeneration += 1
        defer { isSaving = false }
        let result = await collections.create(name: name, description: description, layout: layout, cover: cover, with: [])
        switch result.outcome {
        case .created:
            if let cover { Self.deleteFile(cover) }
            cover = nil
            return result.post
        case .failed(let message):
            errorMessage = message
            return nil
        case .added, .removed, .ignored:
            return nil
        }
    }

    /// The sheet is going away: a picked file is deleted, and a pick still loading is dropped when it lands.
    func discard() {
        pickGeneration += 1
        if let cover { Self.deleteFile(cover) }
        cover = nil
    }

    // MARK: Internals

    private enum Verdict {
        case acceptable
        case notAnImage
        case tooLarge
    }

    /// Whether ImageIO can decode `file`, and whether it is small enough. Off the main actor.
    private nonisolated static func check(_ file: URL) async -> Verdict {
        guard let source = CGImageSourceCreateWithURL(file as CFURL, [kCGImageSourceShouldCache: false] as CFDictionary),
              CGImageSourceGetCount(source) > 0,
              CGImageSourceCreateThumbnailAtIndex(source, CGImageSourceGetPrimaryImageIndex(source), [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceThumbnailMaxPixelSize: 64] as CFDictionary) != nil
        else { return .notAnImage }
        let size = (try? file.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0
        return size > ImagePreparer.maxRawBytes ? .tooLarge : .acceptable
    }

    private static func deleteFile(_ url: URL) {
        try? FileManager.default.removeItem(at: url)
    }

    /// The first `limit` Unicode scalars of `text` (as specs counts them), whole.
    private static func capped(_ text: String, to limit: Int) -> String {
        let scalars = text.unicodeScalars
        guard scalars.count > limit else { return text }
        return String(String.UnicodeScalarView(scalars.prefix(limit)))
    }
}
