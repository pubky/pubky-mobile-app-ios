import Foundation

/// What a pick becomes in the draft (web `handleFilesAdded`, in its order: a failed load, the type, then the size), or
/// why it is refused. Deletes the files of a refused pick itself. Nonisolated: it runs off the main actor.
///
/// - A photo goes by its bytes, as before: `ImagePreparer` takes JPEG, PNG, GIF, still WebP and HEIC, at most 20 MiB.
/// - A video from Photos is remuxed to an MP4 (`VideoRemuxer`), after the size check, and uploaded under its own name.
/// - A file from Files is checked by its name's type first, as the web checks `File.type`. Its bytes are an image
///   under any name that is allowed (the web sniffs magic bytes too), so it takes the photo rules and `ImagePreparer`
///   strips it; the two image types iOS cannot sanitize, SVG and animated WebP, are refused. Anything else is uploaded
///   byte for byte under its own name and its table MIME type.
struct AttachmentIntake: Sendable {
    let remuxer: VideoRemuxer
    /// Whether videos, audio and other files are taken at all (`FeatureFlags.postFileAttachments`).
    let acceptsFiles: Bool

    init(remuxer: VideoRemuxer = VideoRemuxer(), acceptsFiles: Bool = FeatureFlags.postFileAttachments) {
        self.remuxer = remuxer
        self.acceptsFiles = acceptsFiles
    }

    func accept(_ picked: PickedFile?, expected: AttachmentKind?) async -> Result<MediaAttachment, ComposerModel.AttachmentRejection> {
        guard let picked, let size = Self.size(of: picked.url) else {
            if let picked { Self.delete(picked.url) }
            return .failure(expected == .image ? .loadFailed : .fileLoadFailed)
        }
        switch picked.origin {
        case .photos where expected == .video:
            return await video(picked, size: size)
        case .photos:
            return await photo(picked, size: size)
        case .files:
            return await file(picked, size: size)
        }
    }

    /// Today's rules for a photo: its type from its bytes, then the raw size.
    private func photo(_ picked: PickedFile, size: Int) async -> Result<MediaAttachment, ComposerModel.AttachmentRejection> {
        guard await ImagePreparer.isSupportedInput(picked.url) else {
            Self.delete(picked.url)
            return .failure(.unsupportedType)
        }
        return original(picked, size: size)
    }

    /// An image `ImagePreparer` takes: it goes on as the picked original, to be re-encoded at publish.
    private func original(_ picked: PickedFile, size: Int) -> Result<MediaAttachment, ComposerModel.AttachmentRejection> {
        guard size <= ImagePreparer.maxRawBytes else {
            Self.delete(picked.url)
            return .failure(.imageTooLarge)
        }
        return .success(.original(picked.url))
    }

    /// A video from Photos: the size before the remux, the one costly step, then the MP4's own size.
    private func video(_ picked: PickedFile, size: Int) async -> Result<MediaAttachment, ComposerModel.AttachmentRejection> {
        guard acceptsFiles else {
            Self.delete(picked.url)
            return .failure(.unsupportedType)
        }
        guard size <= AttachmentTypes.maxFileBytes else {
            Self.delete(picked.url)
            return .failure(.fileTooLarge)
        }
        let mp4: URL
        do {
            mp4 = try await remuxer.mp4(from: picked.url)
        } catch {
            Self.delete(picked.url)
            return .failure(.fileLoadFailed)
        }
        Self.delete(picked.url)
        guard let mp4Size = Self.size(of: mp4) else {
            Self.delete(mp4)
            return .failure(.fileLoadFailed)
        }
        guard mp4Size <= AttachmentTypes.maxFileBytes else {
            Self.delete(mp4)
            return .failure(.fileTooLarge)
        }
        let base = (picked.name as NSString).deletingPathExtension
        let name = "\(base.isEmpty ? "video" : base).mp4"
        return .success(.prepared(PreparedImage(fileURL: mp4, fileName: name, contentType: "video/mp4", byteCount: mp4Size)))
    }

    /// A file from Files: the name's type, then the bytes, then the size.
    private func file(_ picked: PickedFile, size: Int) async -> Result<MediaAttachment, ComposerModel.AttachmentRejection> {
        guard let category = AttachmentTypes.category(ofFileNamed: picked.name, acceptsFiles: acceptsFiles) else {
            Self.delete(picked.url)
            return .failure(.unsupportedType)
        }
        // An image under any name is sanitized like a photo.
        if await ImagePreparer.isSupportedInput(picked.url) {
            return original(picked, size: size)
        }
        if AttachmentTypes.isUnsanitizableImage(header: Self.header(of: picked.url)) {
            Self.delete(picked.url)
            return .failure(.unsupportedType)
        }
        switch category {
        case .image:
            // Named like an image, but not one.
            Self.delete(picked.url)
            return .failure(.unsupportedType)
        case .file(let mimeType):
            guard size <= AttachmentTypes.maxFileBytes else {
                Self.delete(picked.url)
                return .failure(.fileTooLarge)
            }
            return .success(.prepared(PreparedImage(fileURL: picked.url, fileName: picked.name, contentType: mimeType, byteCount: size)))
        }
    }

    /// The file's size in bytes, nil when it cannot be read (`attributesOfItem` is not used: it is slower and
    /// follows nothing).
    private static func size(of url: URL) -> Int? {
        (try? url.resourceValues(forKeys: [.fileSizeKey]))?.fileSize
    }

    /// The first bytes of the file; empty when it cannot be read.
    private static func header(of url: URL) -> Data {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return Data() }
        defer { try? handle.close() }
        return (try? handle.read(upToCount: AttachmentTypes.headerLength)) ?? Data()
    }

    private static func delete(_ url: URL) {
        try? FileManager.default.removeItem(at: url)
    }
}

extension MediaAttachment {
    /// The file on disk.
    var fileURL: URL {
        switch self {
        case .original(let url): url
        case .prepared(let file): file.fileURL
        }
    }
}
