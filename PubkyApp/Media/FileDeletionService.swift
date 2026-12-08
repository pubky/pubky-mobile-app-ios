import Foundation
import os
import PubkyAppSpecsKit

/// Deletes the viewer's file records and their blobs from their homeserver, best effort (web
/// `FileApplication.commitDelete`): per file, in order, the blob unless another known record uses it, then the record.
/// `DeletedPostsModel` calls it for a deleted post's attachments; a collection's cover or the files an edit removed go
/// the same way on the web.
///
/// - The blob is the record's `src`: from `known` (the files a card was hydrated with), else `NexusCache`'s file
///   table, else a public GET of the record. A record that is gone or cannot be read is left: its blob is unknown.
/// - Each DELETE is `MediaWriteService.deleteIdempotent`. When the blob cannot be deleted the record is kept, so it
///   still leads to the blob.
/// - Only `owner`'s own `files/<id>` and `blobs/<id>` URIs, exactly as specs builds them, are ever sent (the web refuses
///   such writes in `HomeserverService.request`, and the session refuses a path of another pubky).
/// - A sign-out or account switch since `generation` (the table was emptied) stops it at the next blob decision; the
///   web has no session left then.
/// - Nothing is thrown or shown; failures are logged. `Task.isCancelled` is checked before each file.
struct FileDeletionService: Sendable {
    enum Kind: Sendable { case file, blob }

    private static let logger = Logger(subsystem: "app.pubky.mobile", category: "media")

    /// A `pinned()` service: one login for the whole cleanup.
    let writes: SocialWriteService
    let files: NexusCache
    /// The wait between DELETE attempts; tests end it by hand.
    let sleep: DebounceSleep

    init(writes: SocialWriteService, files: NexusCache, sleep: @escaping DebounceSleep = systemSleep) {
        self.writes = writes
        self.files = files
        self.sleep = sleep
    }

    /// `generation` is `files.fileTableGeneration` as read before the post DELETE.
    func deleteFiles(_ fileURIs: [String], known: [NexusFileDetails], generation: Int) async {
        let owner = writes.pubky
        let batch = Set(fileURIs)
        let knownSources = Dictionary(known.map { ($0.uri, $0.src) }, uniquingKeysWith: { first, _ in first })
        for uri in fileURIs.uniqued(by: \.self) {
            guard !Task.isCancelled else { return }
            if Self.isOwnV1File(uri, of: owner) {
                guard let shared = await files.isBlob(uri, usedOutside: batch, since: generation) else {
                    Self.logger.notice("Stopped deleting files: the account's data was cleared")
                    return
                }
                if !shared {
                    guard await MediaWriteService.deleteIdempotent(uri, writes: writes, sleep: sleep) else { continue }
                    if let hash = Self.v1FileHash(uri) {
                        _ = await MediaWriteService.deleteIdempotent(blobUri(author: owner, blobId: hash), writes: writes, sleep: sleep)
                    }
                    await files.forgetFile(uri)
                }
                continue
            }
            guard Self.isOwn(uri, .file, of: owner) else {
                Self.logger.notice("Skipped an attachment that is not one of the viewer's file records")
                continue
            }
            let src: String
            if let source = knownSources[uri] {
                src = source
            } else if let source = await files.fileSource(uri) {
                src = source
            } else if let source = await publishedSource(of: uri) {
                src = source
            } else {
                continue
            }
            guard Self.isOwn(src, .blob, of: owner) else {
                Self.logger.notice("Kept a file record whose blob is not the viewer's")
                continue
            }
            guard let shared = await files.isBlob(src, usedOutside: batch, since: generation) else {
                Self.logger.notice("Stopped deleting files: the account's data was cleared")
                return
            }
            if !shared {
                guard await MediaWriteService.deleteIdempotent(src, writes: writes, sleep: sleep) else { continue }
            }
            guard await MediaWriteService.deleteIdempotent(uri, writes: writes, sleep: sleep) else { continue }
            await files.forgetFile(uri)
        }
    }

    /// Whether `uri` is `owner`'s v1 `/pub/social/v1/files/{hash}.{ext}` file URI.
    static func isOwnV1File(_ uri: String, of owner: String) -> Bool {
        guard let parsed = try? v1ParseUri(uri: uri),
              parsed.userId == owner,
              parsed.resource == "files",
              let filename = parsed.resourceId,
              !filename.isEmpty
        else { return false }
        return v1FileUri(author: owner, filename: filename) == uri
    }

    private static func v1FileHash(_ uri: String) -> String? {
        guard let filename = v1MediaFilename(uri: uri) else { return nil }
        return filename.split(separator: ".", maxSplits: 1).first.map(String.init)
    }

    /// Whether `uri` is `owner`'s v1 file or legacy `files/<id>` / `blobs/<id>` URI.
    static func isOwn(_ uri: String, _ kind: Kind, of owner: String) -> Bool {
        if kind == .file, isOwnV1File(uri, of: owner) { return true }
        guard let parsed = try? parseUri(uri: uri), parsed.userId == owner, let id = parsed.resourceId, !id.isEmpty else { return false }
        switch kind {
        case .file: return parsed.resource == "files" && fileUri(author: owner, fileId: id) == uri
        case .blob: return parsed.resource == "blobs" && blobUri(author: owner, blobId: id) == uri
        }
    }

    /// The record's `src` as the homeserver has it (web: a GET when no local row has it). Nil when it is gone (404)
    /// or cannot be read; either way there is nothing this cleanup can do for it.
    private func publishedSource(of fileURI: String) async -> String? {
        do throws(PublicReadError) {
            let json = try await writes.sdk.getPublic(url: fileURI)
            return (try? JSONDecoder().decode(FileRecordSource.self, from: Data(json.utf8)))?.src
        } catch .notFound {
            return nil
        } catch {
            Self.logger.error("Could not read a file record to delete")
            return nil
        }
    }

    private struct FileRecordSource: Decodable { let src: String }
}
