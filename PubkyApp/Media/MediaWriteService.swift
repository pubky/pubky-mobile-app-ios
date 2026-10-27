import Foundation
import os

/// One attachment of a publish, as the composer holds it.
enum MediaAttachment: Equatable, Sendable {
    /// A picked file, not processed yet: it goes through `ImagePreparer`, and the result is reported back.
    case original(URL)
    /// Uploaded as it is, never re-encoded: an image sanitized by an earlier attempt, or a video, audio or other file.
    case prepared(PreparedImage)
}

/// An attachment that reached the homeserver: its blob, its file record, and the local file it came from.
struct UploadedAttachment: Equatable, Sendable {
    let image: PreparedImage
    /// `pubky://{owner}/pub/pubky.app/blobs/{id}`.
    let blobURI: String
    /// `pubky://{owner}/pub/pubky.app/files/{id}`: what the post points at.
    let fileURI: String
    /// The HEAD before the PUT found the blob already there (the same bytes, uploaded before, perhaps by another post):
    /// a rollback never deletes it.
    let blobExistedBefore: Bool

    var postAttachment: PostAttachment { PostAttachment(uri: fileURI, contentType: image.contentType) }
}

/// A post that landed with its attachments.
struct MediaPublishResult: Equatable, Sendable {
    let post: PreparedPost
    let attachments: [UploadedAttachment]
    let tags: TagWriteOutcome
}

/// How a publish with attachments failed (architecture.md, Binary uploads).
enum MediaPublishError: Error, Equatable, Sendable {
    /// Nothing to keep: a preparation, the resolution or an upload failed (no sibling is rolled back, as on the web),
    /// or the post was definitely rejected and its uploads were rolled back. A retry runs everything again with new
    /// ids, reusing the sanitized files.
    case failed(ComposeFailure)
    /// The post PUT failed without a definite answer (no HTTP status, 408, or a 5xx other than 507), or a re-send failed
    /// in any way but a cancellation before its PUT (a session that cannot be read included): it may have landed.
    /// Nothing was rolled back. A retry re-sends this same post with `resend(_:attachments:)`.
    case postOutcomeUnknown(ComposeFailure, post: PreparedPost, attachments: [UploadedAttachment])
    /// The publish was cancelled (sheet closed, background time over). What was sent stays.
    case cancelled
}

/// Publishes a post with image attachments (web `PostController.commitCreate` → `FileApplication.commitCreate` →
/// `PostApplication.commitCreate`; architecture.md, Binary uploads):
/// 1. The session is read once (`SocialWriteService.pinned()`) and, when there are attachments, the cookie is built
///    from it.
/// 2. Sequentially, before any network: each original is prepared (and reported back, so the caller swaps its draft
///    item to the sanitized file), then its blob and file record are minted, so file ids are distinct and in order.
///    The post is prepared then too, with the file URIs in order, as the web builds it before uploading.
/// 3. When there is something to upload, the owner's storage is resolved, once.
/// 4. Uploads run two at a time: an unauthenticated HEAD (a blob that was already there is never rolled back), the
///    blob PUT (one attempt), then the file record PUT. Every started upload is awaited. Any failure stops the publish
///    with no rollback of the others, as on the web's create path.
/// 5. The post PUT, then its tags. A definite rejection (4xx but 408, or 507) rolls the uploads back; any other
///    failure keeps everything so the same post can be re-sent. A re-send never rolls back.
///
/// `Task.isCancelled` is checked before every blob, record and post PUT, before each tag and before each rollback
/// DELETE. A call already on the SDK lane cannot be stopped (`SerialLane`); that is accepted.
struct MediaWriteService: Sendable {
    /// At most this many uploads at once: URLSession runs a task's timeouts while it waits for one of the
    /// `httpMaximumConnectionsPerHost` (2) connections.
    static let uploadWidth = 2
    /// Web `DELETE_IDEMPOTENT_MAX_ATTEMPTS`.
    static let deleteAttempts = 3
    /// Web `DELETE_IDEMPOTENT_RETRY_DELAY_MS`: the wait after attempt n is n × this.
    static let deleteBackoff: Duration = .milliseconds(500)

    private static let logger = Logger(subsystem: "app.pubky.mobile", category: "media")

    let writes: SocialWriteService
    let transport: any BlobTransport
    let preparer: ImagePreparer
    let policy: TransportSecurityPolicy
    /// The wait between rollback DELETE attempts; tests end it by hand.
    let sleep: DebounceSleep
    /// The file table (web `LocalFileService`): every uploaded record is entered right after its PUT, a rolled-back one
    /// leaves it. Nil keeps no table (tests that do not read it).
    let files: NexusCache?

    init(
        writes: SocialWriteService,
        transport: any BlobTransport,
        preparer: ImagePreparer = ImagePreparer(),
        policy: TransportSecurityPolicy = .production,
        sleep: @escaping DebounceSleep = systemSleep,
        files: NexusCache? = nil
    ) {
        self.writes = writes
        self.transport = transport
        self.preparer = preparer
        self.policy = policy
        self.sleep = sleep
        self.files = files
    }

    /// Prepares, uploads and publishes; with an `articleTitle` the post is an article whose body is `content`.
    /// `onPrepared(index, image)` is called for every original once it is prepared,
    /// also when a later step fails: the caller swaps that draft item to the sanitized file and deletes the original,
    /// so a retry passes `.prepared` and nothing is re-encoded.
    func publish(
        content: String,
        replyingTo parent: (author: String, id: String)?,
        reposting original: RepostTarget? = nil,
        explicitTags: [String],
        articleTitle: String? = nil,
        attachments: [MediaAttachment],
        onPrepared: @Sendable (Int, PreparedImage) async -> Void = { _, _ in }
    ) async throws(MediaPublishError) -> MediaPublishResult {
        let pinned: SocialWriteService
        let cookie: SessionCookie?
        do {
            pinned = try writes.pinned()
            // Only uploads need the cookie: a text-only post goes through the FFI alone, as before.
            cookie = try attachments.isEmpty ? nil : pinned.sessionCookie()
        } catch {
            throw .failed(.write(error))
        }
        let posts = PostWriteService(service: pinned)

        var minted: [MintedFile] = []
        for (index, attachment) in attachments.enumerated() {
            guard !Task.isCancelled else { throw .cancelled }
            let image: PreparedImage
            switch attachment {
            case .prepared(let ready):
                image = ready
            case .original(let url):
                do {
                    image = try await preparer.prepare(url)
                } catch {
                    throw .failed(.media(.preparation(error)))
                }
                await onPrepared(index, image)
            }
            minted.append(try mint(image, with: pinned, after: minted))
        }

        let post: PreparedPost
        do {
            if let articleTitle {
                post = try posts.prepareArticle(title: articleTitle, body: content, explicitTags: explicitTags, attachments: minted.map(\.postAttachment))
            } else {
                post = try posts.prepare(content: content, replyingTo: parent, reposting: original, explicitTags: explicitTags, attachments: minted.map(\.postAttachment))
            }
        } catch {
            throw .failed(.write(error))
        }

        guard !Task.isCancelled else { throw .cancelled }
        // No attachments: nothing to upload, so no resolution either (three network calls, and a failure that would
        // otherwise fail a text-only post).
        var uploaded: [UploadedAttachment] = []
        if let cookie, !minted.isEmpty {
            let storage: ResolvedStorage
            do {
                storage = try await HomeserverStorageResolver(sdk: pinned.sdk, transport: transport, policy: policy).storage(for: pinned.pubky)
            } catch {
                throw .failed(.media(.storage(error)))
            }
            uploaded = try await upload(minted, cookie: cookie, storage: storage, writes: pinned)
        }
        return try await finish(post, attachments: uploaded, posts: posts, writes: pinned, mayRollBack: true)
    }

    /// Re-sends a post whose PUT ended without a definite answer, with the attachments it already points at. Nothing is
    /// uploaded, and nothing is ever rolled back: the first attempt may have landed whatever this one hears, and deleting
    /// its files would break a live post. Every failure is `.postOutcomeUnknown` again (the PUT's, or a session that cannot
    /// be read), so a retry re-sends the same post. A cancellation before the PUT is `.cancelled`: nothing was sent, and
    /// the caller still holds the post.
    func resend(_ post: PreparedPost, attachments: [UploadedAttachment]) async throws(MediaPublishError) -> MediaPublishResult {
        let pinned: SocialWriteService
        do {
            pinned = try writes.pinned()
        } catch {
            // The first attempt may have landed: keep the post rather than start over and risk a duplicate.
            throw .postOutcomeUnknown(.write(error), post: post, attachments: attachments)
        }
        return try await finish(post, attachments: attachments, posts: PostWriteService(service: pinned), writes: pinned, mayRollBack: false)
    }

    /// Uploads one picture on its own: the profile's avatar (web `FileController.commitCreate`). `input` is prepared
    /// again on every attempt (the web re-sanitizes its avatar file), its blob and file record are minted, the owner's
    /// storage is resolved, then HEAD → blob PUT → record PUT. `pinned` is the caller's `pinned()` service, so a save
    /// reads the session once (the Keychain item locks with the phone). Cancellation is checked before the blob and
    /// record PUTs. Nothing is rolled back: what was uploaded stays. The sanitized file of a failed attempt is deleted
    /// here; a successful one is the caller's (`UploadedAttachment.image`).
    func uploadImage(_ input: URL, with pinned: SocialWriteService) async throws(MediaPublishError) -> UploadedAttachment {
        let cookie: SessionCookie
        do {
            cookie = try pinned.sessionCookie()
        } catch {
            throw .failed(.write(error))
        }
        let image: PreparedImage
        do {
            image = try await preparer.prepare(input)
        } catch {
            throw .failed(.media(.preparation(error)))
        }
        switch await uploadSingle(image, cookie: cookie, writes: pinned) {
        case .success(let uploaded):
            return uploaded
        case .failure(let error):
            try? FileManager.default.removeItem(at: image.fileURL)
            throw error
        }
    }

    /// Definite rejection: the homeserver answered 4xx (but 408, a timeout) or 507, or nothing was sent at all. Anything
    /// else (no status, 408, a 5xx but 507) may have landed: a gateway 502/504 can follow a committed write.
    static func isDefiniteRejection(_ error: SocialWriteError) -> Bool {
        switch error {
        case .notSignedIn, .invalid:
            return true
        case .homeserver:
            guard let status = error.httpStatus else { return false }
            return (400...499).contains(status) && status != 408 || status == 507
        }
    }

    // MARK: Steps

    /// One attachment, ready to upload: plain values only (the specs records are not `Sendable`).
    private struct MintedFile: Sendable {
        let image: PreparedImage
        let blobID: String
        let blobURI: String
        let contentHash: String
        let fileURI: String
        let fileID: String
        let fileJSON: String

        var postAttachment: PostAttachment { PostAttachment(uri: fileURI, contentType: image.contentType) }
    }

    /// Mints the blob (content hash of the sanitized bytes) and the file record (web `createFile(name, src,
    /// content_type, size)`). File ids are microsecond timestamps: one equal to an earlier file's is minted again.
    private func mint(_ image: PreparedImage, with writes: SocialWriteService, after earlier: [MintedFile]) throws(MediaPublishError) -> MintedFile {
        let data: Data
        do {
            data = try BlobFile.contents(of: image.fileURL)
        } catch {
            throw .failed(.media(.preparation(.unreadable)))
        }
        do {
            let blob = try writes.blobObject(data: data)
            var file = try writes.fileObject(name: image.fileName, src: blob.url, contentType: image.contentType, size: data.count)
            while earlier.contains(where: { $0.fileID == file.id }) {
                file = try writes.fileObject(name: image.fileName, src: blob.url, contentType: image.contentType, size: data.count)
            }
            return MintedFile(image: image, blobID: blob.id, blobURI: blob.url, contentHash: blob.contentHash, fileURI: file.url, fileID: file.id, fileJSON: file.json)
        } catch {
            throw .failed(.write(error))
        }
    }

    /// `uploadImage`'s steps after the preparation: mint, resolve, then one `uploadOne`.
    private func uploadSingle(_ image: PreparedImage, cookie: SessionCookie, writes: SocialWriteService) async -> Result<UploadedAttachment, MediaPublishError> {
        let file: MintedFile
        do {
            file = try mint(image, with: writes, after: [])
        } catch {
            return .failure(error)
        }
        guard !Task.isCancelled else { return .failure(.cancelled) }
        let storage: ResolvedStorage
        do {
            storage = try await HomeserverStorageResolver(sdk: writes.sdk, transport: transport, policy: policy).storage(for: writes.pubky)
        } catch {
            return .failure(.failed(.media(.storage(error))))
        }
        return await uploadOne(file, cookie: cookie, storage: storage, writes: writes)
    }

    /// Two at a time; the next starts when one finishes. Every started upload is awaited (web `Promise.allSettled`);
    /// after a failure no new one starts. The first failure in attachment order is thrown.
    private func upload(_ files: [MintedFile], cookie: SessionCookie, storage: ResolvedStorage, writes: SocialWriteService) async throws(MediaPublishError) -> [UploadedAttachment] {
        var results = [Result<UploadedAttachment, MediaPublishError>?](repeating: nil, count: files.count)
        await withTaskGroup(of: (Int, Result<UploadedAttachment, MediaPublishError>).self) { group in
            var next = 0
            while next < min(Self.uploadWidth, files.count) {
                let started = next
                group.addTask { (started, await uploadOne(files[started], cookie: cookie, storage: storage, writes: writes)) }
                next += 1
            }
            var failed = false
            while let (index, result) = await group.next() {
                results[index] = result
                if case .failure = result { failed = true }
                guard !failed, next < files.count else { continue }
                let started = next
                group.addTask { (started, await uploadOne(files[started], cookie: cookie, storage: storage, writes: writes)) }
                next += 1
            }
        }
        var uploaded: [UploadedAttachment] = []
        for result in results {
            switch result {
            case .success(let attachment)?: uploaded.append(attachment)
            case .failure(let error)?: throw error
            case nil: continue
            }
        }
        // Every result is in when nothing failed.
        return uploaded
    }

    /// HEAD (unauthenticated), blob PUT (one unconditional attempt, as the web's `putBlob`; `.accepted` counts as
    /// stored), then the file record PUT through the FFI.
    private func uploadOne(_ file: MintedFile, cookie: SessionCookie, storage: ResolvedStorage, writes: SocialWriteService) async -> Result<UploadedAttachment, MediaPublishError> {
        guard !Task.isCancelled else { return .failure(.cancelled) }
        let upload = BlobUpload(owner: writes.pubky, blobID: file.blobID, contentHash: file.contentHash, fileURL: file.image.fileURL, byteCount: Int64(file.image.byteCount), contentType: file.image.contentType)
        // Anything but a 404 counts as "was there before": a rollback must never delete someone else's (or an older
        // post's) blob. The PUT happens either way.
        let existedBefore = await transport.presence(of: upload, at: storage) != .absent
        guard !Task.isCancelled else { return .failure(.cancelled) }
        do {
            _ = try await transport.put(upload, cookie: cookie, at: storage, progress: nil)
        } catch {
            return .failure(error == .cancelled ? .cancelled : .failed(.media(.upload(error))))
        }
        guard !Task.isCancelled else { return .failure(.cancelled) }
        do {
            try await writes.put(url: file.fileURI, json: file.fileJSON)
        } catch {
            return .failure(.failed(.write(error)))
        }
        // Known before the post PUT, as on the web: a post whose outcome is unknown, or still in flight, protects its blob.
        await files?.recordFile(file.fileURI, source: file.blobURI, blobsOf: writes.pubky)
        return .success(UploadedAttachment(image: file.image, blobURI: file.blobURI, fileURI: file.fileURI, blobExistedBefore: existedBefore))
    }

    /// The post PUT and its tags, or the rollback of a definite rejection of a first attempt (`mayRollBack`).
    private func finish(_ post: PreparedPost, attachments: [UploadedAttachment], posts: PostWriteService, writes: SocialWriteService, mayRollBack: Bool) async throws(MediaPublishError) -> MediaPublishResult {
        guard !Task.isCancelled else { throw .cancelled }
        do {
            let tags = try await posts.publishAndTag(post)
            return MediaPublishResult(post: post, attachments: attachments, tags: tags)
        } catch {
            guard mayRollBack, Self.isDefiniteRejection(error) else {
                throw .postOutcomeUnknown(.write(error), post: post, attachments: attachments)
            }
            await rollback(attachments, writes: writes)
            throw .failed(.write(error))
        }
    }

    /// Web `commitDeleteUploaded`, best effort: per attachment the blob (skipped when it was there before), then the
    /// record; a record whose blob DELETE failed is kept (web `file.ts`). Errors are only logged.
    private func rollback(_ attachments: [UploadedAttachment], writes: SocialWriteService) async {
        for attachment in attachments {
            if !attachment.blobExistedBefore {
                guard await Self.deleteIdempotent(attachment.blobURI, writes: writes, sleep: sleep) else { continue }
            }
            if await Self.deleteIdempotent(attachment.fileURI, writes: writes, sleep: sleep) {
                await files?.forgetFile(attachment.fileURI)
            }
        }
    }

    /// Web `HomeserverService.deleteIdempotent`: up to 3 attempts, `500 ms × attempt` apart; a 404 is done. Whether it
    /// is gone. The rollback's, and `FileDeletionService`'s.
    static func deleteIdempotent(_ url: String, writes: SocialWriteService, sleep: DebounceSleep) async -> Bool {
        for attempt in 1...deleteAttempts {
            guard !Task.isCancelled else { return false }
            do {
                try await writes.delete(url: url)
                return true
            } catch {
                if error.httpStatus == 404 { return true }
                logger.error("DELETE failed: attempt \(attempt, privacy: .public), status \(error.httpStatus ?? 0, privacy: .public)")
                guard attempt < deleteAttempts else { return false }
                do {
                    try await sleep(deleteBackoff * attempt)
                } catch {
                    return false
                }
            }
        }
        return false
    }
}
