import CoreGraphics
import Foundation
import ImageIO
import os
import PubkyAppSpecsKit
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

private let owner = SDKFixtures.pubky
/// A secret `SessionCookie` accepts.
private let secret = "\(SDKFixtures.pubky):fixture-cookie"

private func ffiError(_ verb: String, _ status: String) -> String {
    "Failed to \(verb): Request failed: Server responded with an error: \(status) - x"
}

/// Fakes for the SDK, the blob transport and the session, plus files to attach.
private struct Rig: Sendable {
    let sdk = FakePubkySDKClient()
    let transport = FakeBlobTransport()
    let store = InMemorySessionStore(initial: StoredSession(pubky: owner, sessionSecret: secret))
    let sleeper = ManualSleeper()
    let cache = NexusCache.inMemoryOnly()
    let directory = FileManager.default.temporaryDirectory.appending(path: "MediaWriteServiceTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    init() {
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: owner)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    var service: MediaWriteService {
        MediaWriteService(
            writes: SocialWriteService(sdk: sdk, store: store, pubky: owner),
            transport: transport,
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

    func blobID(_ image: PreparedImage) throws -> String {
        try createBlob(author: owner, data: Data(contentsOf: image.fileURL)).id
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
        #expect(Set(ids).count == 3, "distinct")
        #expect(ids == ids.sorted(), "timestamp ids minted in order: \(ids)")
        #expect(published.post.attachments == published.attachments.map(\.fileURI))
        let json = try #require(JSONSerialization.jsonObject(with: Data(published.post.json.utf8)) as? [String: Any])
        #expect(json["attachments"] as? [String] == published.attachments.map(\.fileURI))
        #expect(published.post.kind == .image)
    }

    @Test func blobsThenRecordsThenThePost() async throws {
        let rig = Rig()
        let images = try (1...2).map { try rig.image($0) }
        let published = try await rig.publish(images.map { .prepared($0) }, tags: ["photos"]).get()

        #expect(rig.transport.putCalls.count == 2)
        #expect(rig.transport.putCalls.allSatisfy { $0.cookieOwner == owner && $0.host == "homeserver.pubky.app" && $0.route == .pathAddressed })
        #expect(rig.transport.presenceCalls.count == 2, "one HEAD per blob")
        let puts = rig.puts
        #expect(puts.count == 4, "two records, the post, one tag: \(puts)")
        #expect(Set(puts.prefix(2)) == Set(published.attachments.map(\.fileURI)), "the records first")
        #expect(puts[2] == published.post.url, "then the post")
        #expect(puts[3].contains("/tags/"), "then its tags")
        #expect(rig.deletes.isEmpty)

        // Each record names its blob and the sanitized file.
        for attachment in published.attachments {
            let record = try #require(rig.sdk.writeCalls.first { $0.url == attachment.fileURI })
            let json = try #require(JSONSerialization.jsonObject(with: Data(record.content.utf8)) as? [String: Any])
            #expect(json["src"] as? String == attachment.blobURI)
            #expect(json["name"] as? String == attachment.image.fileName)
            #expect(json["content_type"] as? String == "image/jpeg")
            #expect((json["size"] as? NSNumber)?.intValue == attachment.image.byteCount)
        }
    }

    @Test(.timeLimit(.minutes(1))) func atMostTwoUploadsAreUnderWayAtOnce() async throws {
        let rig = Rig()
        let images = try (1...4).map { try rig.image($0) }
        rig.transport.hold()
        let task = Task { try await rig.service.publish(content: "four", replyingTo: nil, explicitTags: [], attachments: images.map { .prepared($0) }) }

        await rig.transport.waitUntilPutsHeld(2)
        #expect(rig.transport.putCalls.count == 2, "the third waits for a slot")
        #expect(rig.transport.presenceCalls.count == 2)
        rig.transport.release()

        let published = try #require(try await result(of: task)?.get())
        #expect(published.attachments.count == 4)
        #expect(rig.transport.putCalls.count == 4)
        #expect(rig.transport.maxInFlight <= 2)
    }

    // MARK: Upload failures

    @Test func aFailedUploadStopsThePublishWithoutRollingBackItsSiblings() async throws {
        let rig = Rig()
        let images = try (1...3).map { try rig.image($0) }
        let failing = BlobTransportError.http(status: 500, contentType: "text/plain", bodyPrefix: "boom")
        rig.transport.scriptPut(.failure(failing), forBlob: try rig.blobID(images[1]))

        let outcome = await rig.publish(images.map { .prepared($0) })
        #expect(outcome == .failure(.failed(.media(.upload(failing)))))
        #expect(rig.deletes.isEmpty, "no sibling rollback (web create path)")
        #expect(!rig.puts.contains { $0.contains("/posts/") }, "no post")
        let failedBlob = "pubky://\(owner)/pub/pubky.app/blobs/\(try rig.blobID(images[1]))"
        #expect(!rig.sdk.writeCalls.contains { $0.content.contains(failedBlob) }, "the failed blob's record is never PUT")
    }

    @Test func aFailedBlobPutMeansNoRecordForIt() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.transport.scriptPut(.failure(.transport(.timedOut)), forBlob: try rig.blobID(image))
        let outcome = await rig.publish([.prepared(image)])
        #expect(outcome == .failure(.failed(.media(.upload(.transport(.timedOut))))))
        #expect(rig.sdk.writeCalls.isEmpty, "no record, no post")
        #expect(rig.transport.putCalls.count == 1, "one attempt: blob PUTs are not retried")
    }

    @Test func aFailedRecordPutStopsThePublish() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        let message = ffiError("put", "507 Insufficient Storage")
        rig.sdk.setWriteFailure(message, forURLsContaining: "/files/")
        let outcome = await rig.publish([.prepared(image)])
        #expect(outcome == .failure(.failed(.write(.homeserver(message)))))
        #expect(!rig.puts.contains { $0.contains("/posts/") })
        #expect(rig.deletes.isEmpty)
        if case .failure(.failed(let failure)) = outcome {
            #expect(failure.message(isReply: false) == ComposeFailure.storageLimitMessage)
        }
    }

    // MARK: The post PUT

    /// Anything but a 404 to the HEAD counts as "was there before": the same bytes (`.matching`), other bytes or a weak
    /// ETag (`.differs`), another status or no answer (`.unknown`). None of them is ever deleted.
    @Test(arguments: ["400 Bad Request", "413 Payload Too Large", "507 Insufficient Storage"], [BlobPresence.matching, .differs, .unknown])
    func aDefiniteRejectionRollsTheUploadsBackButNeverABlobThatWasThere(status: String, presence: BlobPresence) async throws {
        let rig = Rig()
        let images = try (1...2).map { try rig.image($0) }
        rig.transport.scriptPresence(presence, forBlob: try rig.blobID(images[0]))
        let message = ffiError("put", status)
        rig.sdk.setWriteFailure(message, forURLsContaining: "/posts/")

        let outcome = await rig.publish(images.map { .prepared($0) })
        #expect(outcome == .failure(.failed(.write(.homeserver(message)))))
        let blob1 = "pubky://\(owner)/pub/pubky.app/blobs/\(try rig.blobID(images[0]))"
        let blob2 = "pubky://\(owner)/pub/pubky.app/blobs/\(try rig.blobID(images[1]))"
        // Each record names its blob in `src`.
        let record1 = try #require(rig.sdk.writeCalls.first { $0.url.contains("/files/") && $0.content.contains(blob1) }?.url)
        let record2 = try #require(rig.sdk.writeCalls.first { $0.url.contains("/files/") && $0.content.contains(blob2) }?.url)
        // In attachment order: the first blob was there before, so only its record; then the second blob, then its record.
        #expect(rig.deletes == [record1, blob2, record2], "\(rig.deletes)")
    }

    @Test(.timeLimit(.minutes(1))) func aRecordIsKeptWhenItsBlobCannotBeDeletedAfterThreeTries() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        let blobURL = "pubky://\(owner)/pub/pubky.app/blobs/\(try rig.blobID(image))"
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")
        rig.sdk.failNextWrites(3, forURLsContaining: "/blobs/", message: ffiError("delete", "500 Internal Server Error"))

        let task = Task { try await rig.service.publish(content: "x", replyingTo: nil, explicitTags: [], attachments: [.prepared(image)]) }
        await rig.sleeper.waitUntilRequested(1)
        rig.sleeper.fire()
        await rig.sleeper.waitUntilRequested(2)
        rig.sleeper.fire()
        _ = await result(of: task)

        #expect(rig.deletes == [blobURL, blobURL, blobURL], "three tries, then the record is kept")
        #expect(rig.sleeper.requested == [.milliseconds(500), .milliseconds(1000)], "500 ms × attempt")
        let recordURL = try #require(rig.puts.first { $0.contains("/files/") })
        let kept = await rig.cache.fileSource(recordURL)
        #expect(kept == blobURL, "a record that stays on the homeserver stays in the file table")
    }

    @Test func aDeleteThatFindsNothingIsDone() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")
        rig.sdk.failNextWrites(1, forURLsContaining: "/blobs/", message: ffiError("delete", "404 Not Found"))

        _ = await rig.publish([.prepared(image)])
        #expect(rig.deletes.count == 2, "the blob (404: gone) once, then the record: \(rig.deletes)")
        #expect(rig.deletes.last?.contains("/files/") == true)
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
        #expect(post.url == rig.puts.last, "the post that was sent")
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
        let blobPuts = rig.transport.putCalls.count
        let sent = try #require(rig.sdk.writeCalls.last)

        rig.sdk.setWriteFailure(nil)
        let resent = try await rig.service.resend(post, attachments: attachments)
        #expect(resent.post == post)
        #expect(rig.transport.putCalls.count == blobPuts, "nothing uploaded again")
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

    @Test func aRolledBackRecordLeavesTheFileTable() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")

        _ = await rig.publish([.prepared(image)])
        let recordURL = try #require(rig.puts.first { $0.contains("/files/") })
        #expect(rig.deletes.contains(recordURL), "the rollback deleted the record")
        let source = await rig.cache.fileSource(recordURL)
        #expect(source == nil)
    }

    @Test func anOlderPostsDeleteKeepsTheBlobOfAPostThatMayHaveLanded() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "504 Gateway Timeout"), forURLsContaining: "/posts/")
        guard case .failure(.postOutcomeUnknown(_, _, let attachments)) = await rig.publish([.prepared(image)]) else {
            Issue.record("expected an unknown post outcome")
            return
        }
        let newer = try #require(attachments.first)

        // An older post of the viewer's lists the same photo: another record, the same blob.
        let olderURI = "pubky://\(owner)/pub/pubky.app/files/0035Q4D3H1SA0"
        var object = NexusFixtures.fileJSON(uri: olderURI, owner: owner, id: "0035Q4D3H1SA0")
        object["src"] = newer.blobURI
        let older = try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(object))
        let generation = await rig.cache.fileTableGeneration
        let writes = SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner)

        await FileDeletionService(writes: writes, files: rig.cache, sleep: rig.sleeper.sleep).deleteFiles([olderURI], known: [older], generation: generation)
        #expect(rig.deletes == [olderURI], "the blob stays: the newer post may be live and its record is known")
        let stillKnown = await rig.cache.fileSource(newer.fileURI)
        #expect(stillKnown == newer.blobURI)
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
        #expect(rig.transport.putCalls.isEmpty && rig.sdk.writeCalls.isEmpty, "nothing uploaded")

        // The caller swapped the draft item to the sanitized file: a retry uploads it as it is.
        reports.withLock { $0 = [] }
        let retry = try await rig.publish([.prepared(sanitized)]) { index, image in reports.withLock { $0.append((index, image)) } }.get()
        #expect(reports.withLock { $0.isEmpty }, "not prepared again")
        #expect(retry.attachments.map(\.image) == [sanitized])
        let record = try #require(rig.sdk.writeCalls.first { $0.url.contains("/files/") })
        #expect(record.content.contains(sanitized.fileName), "the same file, the same name")
    }

    @Test func aPreparationFailureSendsNothing() async throws {
        let rig = Rig()
        let outcome = await rig.publish([.original(try rig.notAnImage())])
        #expect(outcome == .failure(.failed(.media(.preparation(.unsupportedType)))))
        #expect(rig.sdk.homeserverCalls.isEmpty, "not even a resolution")
        #expect(rig.transport.featureCalls.isEmpty && rig.transport.putCalls.isEmpty)
    }

    // MARK: Session and storage

    @Test func noSessionOrAMalformedOneIsNotSignedInAndNothingIsSent() async throws {
        let rig = Rig()
        try rig.store.delete()
        #expect(await rig.publish([.prepared(try rig.image(1))]) == .failure(.failed(.write(.notSignedIn))))

        let malformed = Rig()
        try malformed.store.write(StoredSession(pubky: owner, sessionSecret: SDKFixtures.sessionSecret))
        #expect(await malformed.publish([.prepared(try malformed.image(1))]) == .failure(.failed(.write(.notSignedIn))))
        #expect(malformed.transport.putCalls.isEmpty && malformed.sdk.writeCalls.isEmpty)
    }

    @Test func aTextOnlyPublishResolvesNothingAndNeedsNoCookie() async throws {
        let rig = Rig()
        // A secret the cookie builder refuses: only uploads need the cookie.
        try rig.store.write(StoredSession(pubky: owner, sessionSecret: SDKFixtures.sessionSecret))
        let published = try await rig.publish([], content: "just text").get()
        #expect(published.attachments.isEmpty)
        #expect(published.post.kind == .short)
        #expect(rig.sdk.homeserverCalls.isEmpty && rig.sdk.httpsCalls.isEmpty, "no PKARR lookups")
        #expect(rig.transport.featureCalls.isEmpty && rig.transport.presenceCalls.isEmpty && rig.transport.putCalls.isEmpty)
        #expect(rig.puts == [published.post.url])
    }

    @Test func aStorageThatCannotBeResolvedSendsNothing() async throws {
        let rig = Rig()
        rig.sdk.setHomeserverResponse(SDKFixtures.errorResponse("No homeserver found for this public key"), for: owner)
        #expect(await rig.publish([.prepared(try rig.image(1))]) == .failure(.failed(.media(.storage(.homeserverNotFound)))))
        #expect(rig.transport.putCalls.isEmpty && rig.sdk.writeCalls.isEmpty)
    }

    @Test(.timeLimit(.minutes(1))) func theSessionIsReadOnceRecordsPostAndRollbackGoOutAfterTheStoreFails() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.setWriteFailure(ffiError("put", "400 Bad Request"), forURLsContaining: "/posts/")
        rig.transport.hold()
        let task = Task { try await rig.service.publish(content: "x", replyingTo: nil, explicitTags: [], attachments: [.prepared(image)]) }

        await rig.transport.waitUntilPutsHeld(1)
        try rig.store.delete()  // the phone locked: the Keychain cannot be read from here on
        rig.transport.release()
        _ = await result(of: task)

        #expect(rig.sdk.writeCalls.map(\.method) == ["PUT", "PUT", "DELETE", "DELETE"], "record, post, then the rollback")
    }

    // MARK: Cancellation

    @Test(.timeLimit(.minutes(1))) func cancellingDuringTheUploadsSendsNothingMore() async throws {
        let rig = Rig()
        let images = try (1...3).map { try rig.image($0) }
        rig.transport.hold()
        let task = Task { try await rig.service.publish(content: "x", replyingTo: nil, explicitTags: [], attachments: images.map { .prepared($0) }) }

        await rig.transport.waitUntilPutsHeld(2)
        task.cancel()
        rig.transport.release()

        #expect(await result(of: task) == .failure(.cancelled))
        #expect(rig.sdk.writeCalls.isEmpty, "no record, no post")
        #expect(rig.transport.putCalls.count == 2, "no third upload")
    }

    /// The check before the post PUT is what stops it when the sheet closes during a record PUT (`PostWriteService`
    /// does not check).
    @Test(.timeLimit(.minutes(1))) func cancellingDuringARecordPutStopsBeforeThePost() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.holdWrites()
        let task = Task { try await rig.service.publish(content: "x", replyingTo: nil, explicitTags: [], attachments: [.prepared(image)]) }

        await rig.sdk.waitUntilWritesHeld(1)  // the record PUT, on the lane
        #expect(rig.sdk.writeCalls.last?.url.contains("/files/") == true)
        task.cancel()
        rig.sdk.releaseWrites()

        #expect(await result(of: task) == .failure(.cancelled))
        #expect(!rig.puts.contains { $0.contains("/posts/") }, "the post PUT never started")
        #expect(rig.deletes.isEmpty, "what landed stays")
    }

    @Test(.timeLimit(.minutes(1))) func cancellingAfterThePostWasAcceptedStartsNoTag() async throws {
        let rig = Rig()
        let image = try rig.image(1)
        rig.sdk.holdWrites()
        let task = Task { try await rig.service.publish(content: "x #swift", replyingTo: nil, explicitTags: ["photos"], attachments: [.prepared(image)]) }

        await rig.sdk.waitUntilWritesHeld(1)  // the record PUT
        rig.sdk.releaseNextWrite()
        await rig.sdk.waitUntilWritesHeld(1)  // the post PUT, on the lane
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

    @Test(.timeLimit(.minutes(1))) func anImageUploadIsHeadThenBlobThenRecordAndNoPost() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
        rig.transport.hold()
        let task = Task { try await rig.service.uploadImage(input, with: pinned) }
        await rig.transport.waitUntilPutsHeld(1)
        #expect(rig.transport.presenceCalls.count == 1, "the HEAD came first")
        #expect(rig.puts.isEmpty, "the record waits for the blob")
        rig.transport.release()
        let uploaded = try await task.value

        #expect(rig.puts == [uploaded.fileURI], "one record PUT, no post")
        #expect(rig.deletes.isEmpty)
        #expect(uploaded.blobURI.contains("/blobs/") && uploaded.fileURI.contains("/files/"))
        #expect(uploaded.image.contentType == "image/jpeg")
        #expect(FileManager.default.fileExists(atPath: uploaded.image.fileURL.path(percentEncoded: false)), "the sanitized file is the caller's")
        #expect(FileManager.default.fileExists(atPath: input.path(percentEncoded: false)), "the input is the caller's too")
        let record = try #require(rig.sdk.writeCalls.first { $0.url == uploaded.fileURI })
        let json = try #require(JSONSerialization.jsonObject(with: Data(record.content.utf8)) as? [String: Any])
        #expect(json["src"] as? String == uploaded.blobURI)
        let source = await rig.cache.fileSource(uploaded.fileURI)
        #expect(source == uploaded.blobURI, "the avatar's record is in the file table too")
    }

    @Test func aFailedImageUploadRollsNothingBackAndDropsItsSanitizedFile() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
        rig.sdk.setWriteFailure(ffiError("put", "503 Service Unavailable"), forURLsContaining: "/files/")
        do {
            _ = try await rig.service.uploadImage(input, with: pinned)
            Issue.record("expected a failure")
        } catch {
            #expect(error == .failed(.write(.homeserver(ffiError("put", "503 Service Unavailable")))))
        }
        #expect(rig.transport.putCalls.count == 1, "the blob went up")
        #expect(rig.puts.count == 1, "the record was tried")
        #expect(rig.deletes.isEmpty, "no rollback")
        #expect(preparedFiles(rig).isEmpty, "the failed attempt's sanitized file is deleted")
    }

    @Test func eachImageUploadPreparesAgainAndMintsANewFile() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
        let first = try await rig.service.uploadImage(input, with: pinned)
        let second = try await rig.service.uploadImage(input, with: pinned)
        #expect(first.fileURI != second.fileURI, "a new file id")
        #expect(first.image.fileURL != second.image.fileURL, "prepared again")
    }

    @Test func cancellingBeforeTheBlobPutSendsNothing() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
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
        #expect(rig.transport.presenceCalls.isEmpty && rig.transport.putCalls.isEmpty, "no HEAD, no blob PUT")
        #expect(rig.sdk.writeCalls.isEmpty, "no record PUT")
        #expect(preparedFiles(rig).isEmpty)
    }

    @Test func anImageUploadReadsOnlyThePinnedSession() async throws {
        let rig = Rig()
        let input = try rig.originalJPEG()
        let pinned = try SocialWriteService(sdk: rig.sdk, store: rig.store, pubky: owner).pinned()
        try rig.store.delete()  // the Keychain is gone (or locked) from here on
        let uploaded = try await rig.service.uploadImage(input, with: pinned)
        #expect(rig.puts == [uploaded.fileURI], "the pinned secret did it")
    }
}
