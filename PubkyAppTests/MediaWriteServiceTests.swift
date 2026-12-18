import CoreGraphics
import Foundation
import ImageIO
import os
import PubkyAppSpecsKit
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let secret = SDKFixtures.wellFormedSessionSecret

private func ffiError(_ verb: String, _ status: String) -> String {
    "Failed to \(verb): Request failed: Server responded with an error: \(status) - x"
}

/// Fakes for the SDK and the session (whose HEAD and file PUT carry the uploads), plus files to attach.
private struct Rig: Sendable {
    let sdk = FakePubkySDKClient()
    let store = InMemorySessionStore(initial: StoredSession(pubky: owner, sessionSecret: secret))
    let sleeper = ManualSleeper()
    let cache = NexusCache.inMemoryOnly()
    let directory = FileManager.default.temporaryDirectory.appending(path: "MediaWriteServiceTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    init() {
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    var service: MediaWriteService { service(writes: SocialWriteService(sdk: sdk, store: store, pubky: owner)) }

    /// The same service over `writes`, for a test that holds the session's holder itself.
    func service(writes: SocialWriteService) -> MediaWriteService {
        MediaWriteService(
            writes: writes,
            preparer: ImagePreparer(outputDirectory: directory.appending(path: "out", directoryHint: .isDirectory)),
            sleep: sleeper.sleep,
            files: cache
        )
    }

    /// An already-sanitized file: distinct bytes per `n`, so a distinct blob.
    func image(_ n: Int) throws -> PreparedImage {
        let bytes = Data(repeating: UInt8(n), count: 100 + n)
        let name = String(format: "%032x.jpg", n)
        let url = directory.appending(path: name)
        try bytes.write(to: url)
        return PreparedImage(fileURL: url, fileName: name, contentType: "image/jpeg", byteCount: bytes.count)
    }

    func fileURI(_ image: PreparedImage) throws -> String {
        try v1CreateFile(author: owner, data: Data(contentsOf: image.fileURL), contentType: image.contentType).url
    }

    /// A picked JPEG, as `ImagePreparer` takes it.
    func originalJPEG() throws -> URL {
        let context = CGContext(data: nil, width: 64, height: 48, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(red: 0, green: 0.5, blue: 1, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: 64, height: 48))
        let data = NSMutableData()
        let destination = CGImageDestinationCreateWithData(data as CFMutableData, UTType.jpeg.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(destination, context.makeImage()!, nil)
        _ = CGImageDestinationFinalize(destination)
        let url = directory.appending(path: "picked-\(UUID().uuidString).jpg")
        try (data as Data).write(to: url)
        return url
    }

    /// Text, under a neutral extension so ImageIO has no type hint.
    func notAnImage() throws -> URL {
        let url = directory.appending(path: "picked-\(UUID().uuidString).bin")
        try Data("not an image".utf8).write(to: url)
        return url
    }

    func publish(_ attachments: [MediaAttachment], content: String = "Look", tags: [String] = [], onPrepared: @Sendable (Int, PreparedImage) async -> Void = { _, _ in }) async -> Result<MediaPublishResult, MediaPublishError> {
        do {
            return .success(try await service.publish(content: content, replyingTo: nil, explicitTags: tags, attachments: attachments, onPrepared: onPrepared))
        } catch {
            return .failure(error)
        }
    }

    var deletes: [String] { sdk.writeCalls.filter { $0.method == "DELETE" }.map(\.url) }
    var puts: [String] { sdk.writeCalls.filter { $0.method == "PUT" }.map(\.url) }
    /// The media file PUTs' URLs, through the session.
    var filePuts: [String] { sdk.filePutCalls.map(\.url) }
}

/// What a media file PUT that failed with `error` in the session reports.
private func uploadFailure(_ error: SessionCallError) -> Result<MediaPublishResult, MediaPublishError> {
    .failure(.failed(.media(.upload(BlobTransportError(sessionFailure: error)))))
}

/// The result of a publish started in a `Task` (to hold it part-way).
private func result(of task: Task<MediaPublishResult, any Error>) async -> Result<MediaPublishResult, MediaPublishError>? {
    do {
        return .success(try await task.value)
    } catch let error as MediaPublishError {
        return .failure(error)
    } catch {
        return nil
    }
}

/// Upload and publish with attachments (architecture.md, Binary uploads; web `commitCreate`).
struct MediaWriteServiceTests {
    // MARK: Order

    @Test func fileIDsAreDistinctAndInAttachmentOrderAndThePostListsThem() async throws {
        let rig = Rig()
        let images = try (1...3).map { try rig.image($0) }
        let published = try await rig.publish(images.map { .prepared($0) }).get()

        #expect(published.attachments.map(\.image) == images, "in the order added")
        let ids = published.attachments.map { String($0.fileURI.split(separator: "/").last!) }
        #expect(Set(ids).count == 3, "distinct content-addressed filenames")
        #expect(ids.allSatisfy { $0.hasSuffix(".jpg") })
        #expect(published.post.attachments == published.attachments.map(\.fileURI))
        let json = try #require(JSONSerialization.jsonObject(with: Data(published.post.json.utf8)) as? [String: Any])
        let encoded = try #require(json["attachments"] as? [[String: Any]])
        #expect(encoded.compactMap { $0["uri"] as? String } == published.attachments.map(\.fileURI))
        #expect(published.post.kind == .image)
    }

    @Test func mediaThenThePostThenTags() async throws {
        let rig = Rig()
        let images = try (1...2).map { try rig.image($0) }
        let published = try await rig.publish(images.map { .prepared($0) }, tags: ["photos"]).get()

        #expect(Set(rig.filePuts) == Set(published.attachments.map(\.fileURI)), "each file PUT through the session, at its own URL")
        #expect(rig.filePuts.allSatisfy { $0.hasPrefix("pubky://\(owner)/pub/social/v1/files/") && $0.hasSuffix(".jpg") })
        #expect(Set(rig.sdk.filePresenceCalls) == Set(rig.filePuts), "one HEAD per v1 file, of the path its PUT writes")
        #expect(rig.sdk.filePresenceCalls.count == 2)
        let puts = rig.puts
        try #require(puts.count == 2, "the post version, then one tag: \(puts)")
        #expect(puts[0] == published.post.versionURL, "the post first")
        #expect(puts[1].contains("/pub/social/v1/tags/"), "then its tags")
        #expect(rig.deletes.isEmpty)

        // Post JSON lists each v1 attachment with its display filename.
        let postCall = try #require(rig.sdk.writeCalls.first { $0.url == published.post.versionURL })
        let json = try #require(JSONSerialization.jsonObject(with: Data(postCall.content.utf8)) as? [String: Any])
        let encoded = try #require(json["attachments"] as? [[String: Any]])
        #expect(encoded.compactMap { $0["uri"] as? String } == published.attachments.map(\.fileURI))
        #expect(encoded.compactMap { $0["name"] as? String } == published.attachments.map(\.image.fileName))
    }

    @Test(.timeLimit(.minutes(1))) func atMostTwoUploadsAreUnderWayAtOnce() async throws {
        let rig = Rig()
        let images = try (1...4).map { try rig.image($0) }
        rig.sdk.holdFilePuts()
        let task = Task { try await rig.service.publish(content: "four", replyingTo: nil, explicitTags: [], attachments: images.map { .prepared($0) }) }

        await rig.sdk.waitUntilFilePutsHeld(2)
        #expect(rig.filePuts.count == 2, "the third waits for a slot")
        #expect(rig.sdk.filePresenceCalls.count == 2)
        rig.sdk.releaseFilePuts()

        let published = try #require(try await result(of: task)?.get())
        #expect(published.attachments.count == 4)
        #expect(rig.filePuts.count == 4)
        #expect(rig.sdk.maxFileCallsInFlight <= 2)
    }

    // MARK: Upload failures

    @Test func aFailedUploadStopsThePublishWithoutRollingBackItsSiblings() async throws {
        let rig = Rig()
        let images = try (1...3).map { try rig.image($0) }
        let failedFile = try rig.fileURI(images[1])
        rig.sdk.scriptFilePut(.server(status: 500), forURL: failedFile)

        let outcome = await rig.publish(images.map { .prepared($0) })
        #expect(outcome == .failure(.failed(.media(.upload(.http(status: 500, contentType: nil, bodyPrefix: ""))))))
        #expect(rig.deletes.isEmpty, "no sibling rollback (web create path)")
        #expect(!rig.puts.contains { $0.contains("/posts/") }, "no post")
        #expect(!rig.sdk.writeCalls.contains { $0.content.contains(failedFile) }, "nothing points at the failed file")
    }

    @Test func aFailedFilePutMeansNoPost() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.scriptFilePut(.network, forURL: try rig.fileURI(image))
        let outcome = await rig.publish([.prepared(image)])
        #expect(outcome == uploadFailure(.network))
        #expect(outcome == .failure(.failed(.media(.upload(.transport(.networkConnectionLost))))))
        #expect(rig.sdk.writeCalls.isEmpty, "no post")
        #expect(rig.filePuts.count == 1, "one call: the crate retries inside it, the app does not")
    }

    @Test func aFailedUploadStopsThePublishWithStorageLimitMessage() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.scriptFilePut(.server(status: 507), forURL: try rig.fileURI(image))
        let outcome = await rig.publish([.prepared(image)])
        #expect(outcome == .failure(.failed(.media(.upload(.http(status: 507, contentType: nil, bodyPrefix: ""))))))
        #expect(!rig.puts.contains { $0.contains("/posts/") })
        #expect(rig.deletes.isEmpty)
        if case .failure(.failed(let failure)) = outcome {
            #expect(failure.message(isReply: false) == ComposeFailure.storageLimitMessage)
        }
    }

    // MARK: The post PUT

    /// Only the SDK's "absent" (a HEAD answered 404 or 410) lets a rollback delete a file. A file that is there, and every
    /// HEAD that failed (a status, no answer, a refused or ended login, a cancellation), count as "was there before":
    /// none of them is ever deleted.
    @Test(arguments: ["400 Bad Request", "413 Payload Too Large", "507 Insufficient Storage"], [
        Result<Bool, SessionCallError>.success(true),
        .failure(.server(status: 500)),
        .failure(.server(status: 503)),
        .failure(.network),
        .failure(.unauthorized),
        .failure(.forbidden),
        .failure(.rateLimited),
        .failure(.notFound),
        .failure(.validation("refused")),
        .failure(.notSignedIn),
        .failure(.cancelled),
    ])
    func aDefiniteRejectionRollsTheUploadsBackButNeverAFileThatWasThere(status: String, presence: Result<Bool, SessionCallError>) async throws {
        let rig = Rig()
        let images = try (1...2).map { try rig.image($0) }
        rig.sdk.scriptFilePresence(presence, forURL: try rig.fileURI(images[0]))
        let message = ffiError("put", status)
        rig.sdk.setWriteFailure(message, forURLsContaining: "/posts/")

        let outcome = await rig.publish(images.map { .prepared($0) })
        #expect(outcome == .failure(.failed(.write(.homeserver(message)))))
        let file2 = try rig.fileURI(images[1])
        // The first file existed before, so rollback leaves it alone and deletes only the second.
        #expect(rig.deletes == [file2], "\(rig.deletes)")
    }

    @Test(.timeLimit(.minutes(1))) func aFileIsKeptInTheTableWhenItCannotBeDeletedAfterThreeTries() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        let fileURL = try rig.fileURI(image)
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")
        rig.sdk.failNextWrites(3, forURLsContaining: "/files/", message: ffiError("delete", "500 Internal Server Error"))

        let task = Task { try await rig.service.publish(content: "x", replyingTo: nil, explicitTags: [], attachments: [.prepared(image)]) }
        await rig.sleeper.waitUntilRequested(1)
        rig.sleeper.fire()
        await rig.sleeper.waitUntilRequested(2)
        rig.sleeper.fire()
        _ = await result(of: task)

        #expect(rig.deletes == [fileURL, fileURL, fileURL], "three tries, then kept")
        #expect(rig.sleeper.requested == [.milliseconds(500), .milliseconds(1000)], "500 ms × attempt")
        let kept = await rig.cache.fileSource(fileURL)
        #expect(kept == fileURL, "a file that stays on the homeserver stays in the file table")
    }

    @Test func aDeleteThatFindsNothingIsDone() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")
        rig.sdk.failNextWrites(1, forURLsContaining: "/files/", message: ffiError("delete", "404 Not Found"))

        _ = await rig.publish([.prepared(image)])
        #expect(rig.deletes == [try rig.fileURI(image)], "404 counts as gone on the first try")
        #expect(rig.sleeper.requested.isEmpty, "no retry after a 404")
    }

    @Test(arguments: [
        "Failed to put: Request failed: HTTP transport error: error sending request",
        ffiError("put", "408 Request Timeout"),
        ffiError("put", "502 Bad Gateway"),
        ffiError("put", "504 Gateway Timeout"),
    ])
    func anAmbiguousPostFailureRollsNothingBackAndKeepsThePost(message: String) async throws {
        let rig = Rig()
        let images = try (1...2).map { try rig.image($0) }
        rig.sdk.setWriteFailure(message, forURLsContaining: "/posts/")

        let outcome = await rig.publish(images.map { .prepared($0) })
        guard case .failure(.postOutcomeUnknown(let failure, let post, let attachments)) = outcome else {
            Issue.record("expected an unknown post outcome, got \(outcome)")
            return
        }
        #expect(failure == .write(.homeserver(message)))
        #expect(rig.deletes.isEmpty, "it may have landed")
        #expect(post.versionURL == rig.puts.last, "the post version that was sent")
        #expect(attachments.count == 2)
        #expect(post.attachments == attachments.map(\.fileURI))
    }

    @Test func storedThenA504ThenTheSamePostIsResentWithoutUploading() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "504 Gateway Timeout"), forURLsContaining: "/posts/")
        let first = await rig.publish([.prepared(image)])
        guard case .failure(.postOutcomeUnknown(_, let post, let attachments)) = first else {
            Issue.record("expected an unknown post outcome, got \(first)")
            return
        }
        let filePuts = rig.filePuts.count
        let heads = rig.sdk.filePresenceCalls.count
        let sent = try #require(rig.sdk.writeCalls.last)

        rig.sdk.setWriteFailure(nil)
        let resent = try await rig.service.resend(post, attachments: attachments)
        #expect(resent.post == post)
        #expect(rig.filePuts.count == filePuts && rig.sdk.filePresenceCalls.count == heads, "nothing probed or uploaded again")
        let again = try #require(rig.sdk.writeCalls.last)
        #expect(again.url == sent.url && again.content == sent.content, "the same post, same id and JSON")
        #expect(rig.deletes.isEmpty)
    }

    @Test(arguments: ["429 Too Many Requests", "400 Bad Request", "507 Insufficient Storage", "504 Gateway Timeout"])
    func aResendNeverRollsBackWhateverItHears(status: String) async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "504 Gateway Timeout"), forURLsContaining: "/posts/")
        guard case .failure(.postOutcomeUnknown(_, let post, let attachments)) = await rig.publish([.prepared(image)]) else {
            Issue.record("expected an unknown post outcome")
            return
        }

        // The first attempt may be live: a later answer, even a definite one, must not delete its files.
        let message = ffiError("put", status)
        rig.sdk.setWriteFailure(message, forURLsContaining: "/posts/")
        do {
            _ = try await rig.service.resend(post, attachments: attachments)
            Issue.record("expected a failure")
        } catch {
            #expect(error == .postOutcomeUnknown(.write(.homeserver(message)), post: post, attachments: attachments), "the same post is kept")
        }
        #expect(rig.deletes.isEmpty)
    }

    @Test func anUploadedRecordIsInTheFileTableEvenWhenThePostMayNotHaveLanded() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "504 Gateway Timeout"), forURLsContaining: "/posts/")

        guard case .failure(.postOutcomeUnknown(_, _, let attachments)) = await rig.publish([.prepared(image)]) else {
            Issue.record("expected an unknown post outcome")
            return
        }
        let attachment = try #require(attachments.first)
        let source = await rig.cache.fileSource(attachment.fileURI)
        #expect(source == attachment.blobURI, "the record protects its blob until the post's fate is known")
    }

    @Test func aRolledBackFileLeavesTheFileTable() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")

        _ = await rig.publish([.prepared(image)])
        let fileURL = try rig.fileURI(image)
        #expect(rig.deletes == [fileURL], "the rollback deleted the v1 file")
        let source = await rig.cache.fileSource(fileURL)
        #expect(source == nil)
    }

    @Test func anOlderPostsDeleteKeepsTheFileOfAPostThatMayHaveLanded() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "504 Gateway Timeout"), forURLsContaining: "/posts/")
        guard case .failure(.postOutcomeUnknown(_, _, let attachments)) = await rig.publish([.prepared(image)]) else {
            Issue.record("expected an unknown post outcome")
            return
        }
        let newer = try #require(attachments.first)
        let generation = await rig.cache.fileTableGeneration
        let olderURI = "pubky://\(owner)/pub/pubky.app/files/0035Q4D3H1SA0"
        #expect(await rig.cache.isBlob(newer.fileURI, usedOutside: [olderURI], since: generation) == true, "the newer post's file entry stays registered while its fate is unknown")
        let stillKnown = await rig.cache.fileSource(newer.fileURI)
        #expect(stillKnown == newer.fileURI)
    }

    @Test func classification() {
        let definite = ["400 Bad Request", "401 Unauthorized", "403 Forbidden", "404 Not Found", "409 Conflict", "413 Payload Too Large", "429 Too Many Requests", "507 Insufficient Storage"]
        for status in definite {
            #expect(MediaWriteService.isDefiniteRejection(.homeserver(ffiError("put", status))), "\(status)")
        }
        let ambiguous = ["408 Request Timeout", "500 Internal Server Error", "502 Bad Gateway", "503 Service Unavailable", "504 Gateway Timeout"]
        for status in ambiguous {
            #expect(!MediaWriteService.isDefiniteRejection(.homeserver(ffiError("put", status))), "\(status)")
        }
        #expect(!MediaWriteService.isDefiniteRejection(.homeserver("Failed to put: Request failed: HTTP transport error: timeout")))
        #expect(MediaWriteService.isDefiniteRejection(.notSignedIn), "nothing was sent")
    }

    // MARK: Preparation

    @Test func aPreparationFailureOnTheSecondImageReportsTheFirstAndARetryDoesNotReencodeIt() async throws {
        let rig = Rig()
        let picked = try rig.originalJPEG()
        let bad = try rig.notAnImage()
        let reports = OSAllocatedUnfairLock<[(Int, PreparedImage)]>(initialState: [])

        let first = await rig.publish([.original(picked), .original(bad)]) { index, image in reports.withLock { $0.append((index, image)) } }
        #expect(first == .failure(.failed(.media(.preparation(.unsupportedType)))))
        let reported = reports.withLock { $0 }
        #expect(reported.map(\.0) == [0], "the first image's sanitized file is reported")
        let sanitized = try #require(reported.first?.1)
        #expect(sanitized.contentType == "image/jpeg")
        #expect(FileManager.default.fileExists(atPath: sanitized.fileURL.path))
        #expect(rig.filePuts.isEmpty && rig.sdk.writeCalls.isEmpty, "nothing uploaded")

        // The caller swapped the draft item to the sanitized file: a retry uploads it as it is.
        reports.withLock { $0 = [] }
        let retry = try await rig.publish([.prepared(sanitized)]) { index, image in reports.withLock { $0.append((index, image)) } }.get()
        #expect(reports.withLock { $0.isEmpty }, "not prepared again")
        #expect(retry.attachments.map(\.image) == [sanitized])
        let postCall = try #require(rig.sdk.writeCalls.first { $0.url.contains("/posts/") })
        #expect(postCall.content.contains(sanitized.fileName), "the same file, the same name")
    }

    @Test func aPreparationFailureSendsNothing() async throws {
        let rig = Rig()
        let outcome = await rig.publish([.original(try rig.notAnImage())])
        #expect(outcome == .failure(.failed(.media(.preparation(.unsupportedType)))))
        #expect(rig.sdk.filePresenceCalls.isEmpty && rig.filePuts.isEmpty, "not even a HEAD")
    }

    // MARK: Session and storage

    @Test func noSessionIsNotSignedInAndNothingIsSent() async throws {
        let rig = Rig()
        try rig.store.delete()
        #expect(await rig.publish([.prepared(try rig.image(1))]) == .failure(.failed(.write(.notSignedIn))))
        #expect(rig.sdk.filePresenceCalls.isEmpty && rig.filePuts.isEmpty && rig.sdk.writeCalls.isEmpty)
    }

    @Test func aTextOnlyPublishProbesNothing() async throws {
        let rig = Rig()
        let published = try await rig.publish([], content: "just text").get()
        #expect(published.attachments.isEmpty)
        #expect(published.post.kind == .note)
        #expect(rig.sdk.filePresenceCalls.isEmpty && rig.filePuts.isEmpty)
        #expect(rig.puts == [published.post.versionURL])
    }

    /// The app no longer resolves the owner's homeserver or needs an ICANN endpoint for it: a homeserver with only a direct
    /// (PubkyTLS) record takes uploads, because the HEAD and the PUT go through the held session, which the SDK sends to
    /// the issuer (the crate's `auth::fixture` serves exactly such a homeserver). The fake has no PKARR at all.
    @Test func anUploadNeedsNoResolutionOrICANNEndpoint() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        let published = try await rig.publish([.prepared(image)]).get()
        let file = try rig.fileURI(image)
        #expect(published.attachments.map(\.fileURI) == [file])
        #expect(rig.sdk.filePresenceCalls == [file] && rig.filePuts == [file], "a HEAD, then the PUT, both through the session")
        #expect(published.attachments.first?.blobExistedBefore == false)
    }

    @Test(.timeLimit(.minutes(1))) func recordsPostAndRollbackGoOutAfterTheStoreFails() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")
        rig.sdk.holdFilePuts()
        let task = Task { try await rig.service.publish(content: "x", replyingTo: nil, explicitTags: [], attachments: [.prepared(image)]) }

        await rig.sdk.waitUntilFilePutsHeld(1)
        try rig.store.delete()  // the phone locked: the Keychain cannot be read from here on
        rig.sdk.releaseFilePuts()
        _ = await result(of: task)

        #expect(rig.sdk.writeCalls.map(\.method) == ["PUT", "DELETE"], "post PUT then v1 file rollback")
    }

    // MARK: Cancellation

    @Test(.timeLimit(.minutes(1))) func cancellingDuringTheUploadsSendsNothingMore() async throws {
        let rig = Rig()
        let images = try (1...3).map { try rig.image($0) }
        rig.sdk.holdFilePuts()
        let task = Task { try await rig.service.publish(content: "x", replyingTo: nil, explicitTags: [], attachments: images.map { .prepared($0) }) }

        await rig.sdk.waitUntilFilePutsHeld(2)
        task.cancel()
        rig.sdk.releaseFilePuts()

        #expect(await result(of: task) == .failure(.cancelled))
        #expect(rig.sdk.writeCalls.isEmpty, "no post")
        #expect(rig.filePuts.count == 2, "no third upload")
    }

    @Test(.timeLimit(.minutes(1))) func cancellingDuringTheHeadSendsNoPut() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.holdFilePresences()
        let task = Task { try await rig.service.publish(content: "x", replyingTo: nil, explicitTags: [], attachments: [.prepared(image)]) }

        await rig.sdk.waitUntilFilePresencesHeld(1)
        task.cancel()
        rig.sdk.releaseFilePresences()

        #expect(await result(of: task) == .failure(.cancelled))
        #expect(rig.filePuts.isEmpty && rig.sdk.writeCalls.isEmpty, "no file PUT, no post")
    }

    // MARK: Login changes

    /// The HEAD and the PUT run in the pinned login. A sign-out, a sign-in again to the same pubky, or another account
    /// between them stops the PUT before it is sent, as a lost session.
    @Test(.timeLimit(.minutes(1)), arguments: [nil, owner, NexusFixtures.author] as [String?])
    func aLoginChangeBetweenTheHeadAndThePutSendsNoPut(nextUser: String?) async throws {
        let rig = Rig()
        let image = try rig.image(1)
        let holder = SessionHolder(installed: FakeAppSession(pubky: owner, secret: secret, sdk: rig.sdk))
        let service = rig.service(writes: SocialWriteService(sdk: rig.sdk, holder: holder, pubky: owner))
        rig.sdk.holdFilePresences()
        let task = Task { try await service.publish(content: "x", replyingTo: nil, explicitTags: [], attachments: [.prepared(image)]) }

        await rig.sdk.waitUntilFilePresencesHeld(1)
        await holder.drop()
        if let nextUser {
            await holder.install(FakeAppSession(pubky: nextUser, secret: "next", sdk: rig.sdk))
        }
        rig.sdk.releaseFilePresences()

        let outcome = await result(of: task)
        #expect(outcome == uploadFailure(.notSignedIn), "\(String(describing: outcome))")
        if case .failure(.failed(let failure))? = outcome {
            #expect(failure.message(isReply: false) == ComposeFailure.sessionExpiredMessage)
        }
        #expect(rig.filePuts.isEmpty, "the PUT never goes out in another login")
        #expect(rig.sdk.writeCalls.isEmpty, "no post, no rollback")
    }

    @Test func aSignOutBeforeTheUploadsProbesNothing() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let holder = SessionHolder(installed: FakeAppSession(pubky: owner, secret: secret, sdk: rig.sdk))
        let pinned = try await SocialWriteService(sdk: rig.sdk, holder: holder, pubky: owner).pinned()
        await holder.drop()

        do {
            _ = try await rig.service.uploadImage(input, with: pinned)
            Issue.record("expected a failure")
        } catch {
            #expect(error == .failed(.media(.upload(.http(status: 401, contentType: nil, bodyPrefix: "")))))
        }
        #expect(rig.sdk.filePresenceCalls.isEmpty && rig.filePuts.isEmpty, "the holder stops both before the session")
    }

    // MARK: Retries

    /// A retry after a failed upload runs everything again: the file the first attempt stored is found by its HEAD, so
    /// even a definite rejection of the post then leaves it; only the file that was still absent is rolled back.
    @Test func aRetryNeverRollsBackAFileAnEarlierAttemptStored() async throws {
        let rig = Rig()
        let images = try (1...2).map { try rig.image($0) }
        let files = try images.map { try rig.fileURI($0) }
        rig.sdk.scriptFilePut(.server(status: 503), forURL: files[1])
        let first = await rig.publish(images.map { .prepared($0) })
        #expect(first == uploadFailure(.server(status: 503)))

        rig.sdk.scriptFilePut(nil, forURL: files[1])
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")
        let retry = await rig.publish(images.map { .prepared($0) })
        #expect(retry == .failure(.failed(.write(.homeserver(ffiError("put", "400 Bad Request"))))))
        #expect(rig.filePuts.filter { $0 == files[0] }.count == 2, "the same file PUT again, identical")
        #expect(rig.deletes == [files[1]], "only the file that was absent before the retry: \(rig.deletes)")
    }

    /// A PUT whose reply was lost may have stored the file. The retry's HEAD then finds it, and it is never deleted.
    @Test func aFileWhosePutReplyWasLostIsNeverRolledBack() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        let file = try rig.fileURI(image)
        rig.sdk.scriptFilePut(.network, forURL: file)
        #expect(await rig.publish([.prepared(image)]) == uploadFailure(.network))
        rig.sdk.setPublicFile("stored", at: file)  // it landed after all

        rig.sdk.scriptFilePut(nil, forURL: file)
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")
        _ = await rig.publish([.prepared(image)])
        #expect(rig.filePuts == [file, file])
        #expect(rig.deletes.isEmpty, "the HEAD found it: kept")
    }

    @Test(.timeLimit(.minutes(1))) func cancellingAfterThePostWasAcceptedStartsNoTag() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.holdWrites()
        let task = Task { try await rig.service.publish(content: "x #swift", replyingTo: nil, explicitTags: ["photos"], attachments: [.prepared(image)]) }

        await rig.sdk.waitUntilWritesHeld(1)  // the post PUT, held
        #expect(rig.sdk.writeCalls.last?.url.contains("/posts/") == true)
        task.cancel()
        rig.sdk.releaseWrites()

        let published = try #require(try await result(of: task)?.get(), "the post landed")
        #expect(!rig.sdk.writeCalls.contains { $0.url.contains("/tags/") }, "no tag PUT started")
        #expect(published.tags.written.isEmpty)
        #expect(Set(published.tags.failed) == ["photos", "swift"])
    }

    // MARK: uploadImage (the profile's avatar)

    /// Files the preparer wrote and left behind.
    private func preparedFiles(_ rig: Rig) -> [URL] {
        (try? FileManager.default.contentsOfDirectory(at: rig.directory.appending(path: "out", directoryHint: .isDirectory), includingPropertiesForKeys: nil)) ?? []
    }

    @Test(.timeLimit(.minutes(1))) func anImageUploadIsHeadThenV1FilePutAndNoPost() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try await SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
        rig.sdk.holdFilePuts()
        let task = Task { try await rig.service.uploadImage(input, with: pinned) }
        await rig.sdk.waitUntilFilePutsHeld(1)
        #expect(rig.sdk.filePresenceCalls.count == 1, "the HEAD came first")
        #expect(rig.puts.isEmpty, "no separate metadata record PUT in v1")
        rig.sdk.releaseFilePuts()
        let uploaded = try await task.value

        #expect(rig.puts.isEmpty, "single-step v1 upload sends no separate metadata record or post")
        #expect(rig.deletes.isEmpty)
        #expect(uploaded.fileURI.hasPrefix("pubky://\(owner)/pub/social/v1/files/") && uploaded.fileURI.hasSuffix(".jpg"))
        #expect(uploaded.blobURI == uploaded.fileURI)
        #expect(uploaded.image.contentType == "image/jpeg")
        #expect(FileManager.default.fileExists(atPath: uploaded.image.fileURL.path(percentEncoded: false)), "the sanitized file is the caller's")
        #expect(FileManager.default.fileExists(atPath: input.path(percentEncoded: false)), "the input is the caller's too")
        let source = await rig.cache.fileSource(uploaded.fileURI)
        #expect(source == uploaded.fileURI, "the avatar's v1 file is in the file table too")
    }

    @Test func aFailedImageUploadRollsNothingBackAndDropsItsSanitizedFile() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try await SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
        rig.sdk.scriptFilePuts([.server(status: 503)])
        do {
            _ = try await rig.service.uploadImage(input, with: pinned)
            Issue.record("expected a failure")
        } catch {
            #expect(error == .failed(.media(.upload(.http(status: 503, contentType: nil, bodyPrefix: "")))))
        }
        #expect(rig.filePuts.count == 1, "the v1 file upload was tried")
        #expect(rig.deletes.isEmpty, "no rollback")
        #expect(preparedFiles(rig).isEmpty, "the failed attempt's sanitized file is deleted")
    }

    @Test func eachImageUploadPreparesAgainAndProducesDeterministicContentURI() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try await SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
        let first = try await rig.service.uploadImage(input, with: pinned)
        let second = try await rig.service.uploadImage(input, with: pinned)
        #expect(first.fileURI == second.fileURI, "content-addressed v1 URI is deterministic for identical bytes")
        #expect(first.image.fileURL != second.image.fileURL, "prepared again")
        #expect(!first.blobExistedBefore && second.blobExistedBefore, "the second HEAD finds the first upload")
    }

    @Test func cancellingBeforeTheBlobPutSendsNothing() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try await SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
        let task = Task { () async -> Result<UploadedAttachment, MediaPublishError> in
            withUnsafeCurrentTask { $0?.cancel() }
            // Swift 6.0 does not infer a closure's caught error type: name it.
            do throws(MediaPublishError) {
                return .success(try await rig.service.uploadImage(input, with: pinned))
            } catch {
                return .failure(error)
            }
        }
        let result = await task.value
        guard case .failure(.cancelled) = result else {
            Issue.record("expected .cancelled, got \(result)")
            return
        }
        #expect(rig.sdk.filePresenceCalls.isEmpty && rig.filePuts.isEmpty, "no HEAD, no file PUT")
        #expect(rig.sdk.writeCalls.isEmpty, "no writes")
        #expect(preparedFiles(rig).isEmpty)
    }

    @Test func anImageUploadGoesOnWithTheKeychainGone() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try await SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
        try rig.store.delete()  // the Keychain is gone (or locked) from here on
        let uploaded = try await rig.service.uploadImage(input, with: pinned)
        #expect(rig.filePuts.count == 1 && uploaded.fileURI.hasPrefix("pubky://\(owner)/pub/social/v1/files/"), "the pinned login did it")
    }
}
