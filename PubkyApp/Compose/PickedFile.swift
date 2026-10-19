import CoreTransferable
import Foundation
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// What an attachment is, for the composer's tile and its label.
enum AttachmentKind: Equatable, Sendable {
    case image, video, audio, file

    /// By MIME type: `image/*`, `video/*`, `audio/*`, anything else.
    init(contentType: String) {
        if contentType.hasPrefix("image/") {
            self = .image
        } else if contentType.hasPrefix("video/") {
            self = .video
        } else if contentType.hasPrefix("audio/") {
            self = .audio
        } else {
            self = .file
        }
    }
}

/// A picked item, copied into the scratch directory. The composer owns `url` from now on, never the user's original.
struct PickedFile: Equatable, Sendable {
    enum Origin: Equatable, Sendable {
        case photos
        case files
    }

    let url: URL
    /// The picked file's own name (web `File.name`): the file record's `name` for anything but an image, which
    /// `ImagePreparer` renames at random.
    let name: String
    /// A Photos movie is remuxed to MP4; a QuickTime movie from Files is refused, as on the web.
    let origin: Origin
}

/// One picked item: what it is before it loads, and how to load it.
struct AttachmentPick: Sendable {
    /// `.image` for a photo, `.video` for a Photos video, nil for a file from Files (unknown until it loads).
    let expected: AttachmentKind?
    /// Known at pick time, as the web knows `File.type` and `File.size`: a file from Files the web would refuse at once.
    /// Such a pick takes no slot and is never loaded. Declared before `load` so `AttachmentPick(expected:) { … }` stays.
    var refusal: ComposerModel.AttachmentRejection? = nil
    /// The picked file copied into the scratch directory, or nil when it could not be loaded.
    let load: @Sendable () async -> PickedFile?

    /// A Photos item: a video only when the item offers a movie type and no image type (a Live Photo stays a photo) and
    /// videos are accepted; else a photo, loaded as `PickedImageFile` loads it.
    static func photosItem(_ item: PhotosPickerItem, acceptsVideos: Bool) -> AttachmentPick {
        let types = item.supportedContentTypes
        if acceptsVideos, types.contains(where: { $0.conforms(to: .movie) }), !types.contains(where: { $0.conforms(to: .image) }) {
            return AttachmentPick(expected: .video) {
                try? await item.loadTransferable(type: PickedMovieFile.self)?.file
            }
        }
        return AttachmentPick(expected: .image) {
            (try? await item.loadTransferable(type: PickedImageFile.self)).map { PickedFile(url: $0.url, name: $0.url.lastPathComponent, origin: .photos) }
        }
    }

    /// A file chosen in Files. At once, under its security scope, what the web knows when it is picked: the name's
    /// category (`AttachmentTypes.category(ofFileNamed:acceptsFiles:)`, nil is `.unsupportedType`) and its size
    /// (an image over `ImagePreparer.maxRawBytes` is `.imageTooLarge`, any other file over
    /// `AttachmentTypes.maxFileBytes` `.fileTooLarge`; no size, no refusal: the intake checks after the copy).
    /// `load` copies it into `scratch` under its security scope (an APFS clone on the same volume), keeping its
    /// extension; when that fails the destination is removed and `load` returns nil.
    static func document(_ url: URL, acceptsFiles: Bool = FeatureFlags.postFileAttachments, scratch: MediaScratch = .app) -> AttachmentPick {
        let name = url.lastPathComponent
        var refusal: ComposerModel.AttachmentRejection?
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let size = (try? url.resourceValues(forKeys: [.fileSizeKey]))?.fileSize
        switch AttachmentTypes.category(ofFileNamed: name, acceptsFiles: acceptsFiles) {
        case nil:
            refusal = .unsupportedType
        case .image?:
            if let size, size > ImagePreparer.maxRawBytes { refusal = .imageTooLarge }
        case .file?:
            if let size, size > AttachmentTypes.maxFileBytes { refusal = .fileTooLarge }
        }
        return AttachmentPick(expected: nil, refusal: refusal) {
            let copying = url.startAccessingSecurityScopedResource()
            defer { if copying { url.stopAccessingSecurityScopedResource() } }
            guard let copy = try? scratch.newFileURL(pathExtension: url.pathExtension) else { return nil }
            do {
                try FileManager.default.copyItem(at: url, to: copy)
            } catch {
                try? FileManager.default.removeItem(at: copy)
                return nil
            }
            return PickedFile(url: copy, name: name, origin: .files)
        }
    }
}

/// A video from `PhotosPicker`, copied out of the system's file inside the import closure (as `PickedImageFile`).
struct PickedMovieFile: Transferable, Sendable {
    let file: PickedFile

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { received in
            let copy = try MediaScratch.app.newFileURL(pathExtension: received.file.pathExtension)
            try FileManager.default.copyItem(at: received.file, to: copy)
            return PickedMovieFile(file: PickedFile(url: copy, name: received.file.lastPathComponent, origin: .photos))
        }
    }
}
