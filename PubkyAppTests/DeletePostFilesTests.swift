import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let other = NexusFixtures.author

/// Ids shaped as specs mints them: 13 characters for a record, 26 for a blob.
private let fileA = "0035Q4D3H1SA0"
private let fileB = "0035Q4D3H1SB0"
private let fileC = "0035Q4D3H1SC0"
private let blobA = "8DRN1DN5GFVPVKDPFR2GA0744A"
private let blobB = "8DRN1DN5GFVPVKDPFR2GA0744B"

private func fileURI(_ id: String, owner: String = viewer) -> String { "pubky://\(owner)/pub/pubky.app/files/\(id)" }
private func blobURI(_ id: String, owner: String = viewer) -> String { "pubky://\(owner)/pub/pubky.app/blobs/\(id)" }

private func ffiError(_ verb: String, _ status: String) -> String {
    "Failed to \(verb): Request failed: Server responded with an error: \(status) - x"
}

/// A file record as Nexus describes it: `src` is its blob. `uri` is the record's own unless given.
private func file(_ id: String, src: String, owner: String = viewer, uri: String? = nil) -> NexusFileDetails {
    NexusFileDetails(
        id: id,
        name: "photo.jpg",
        src: src,
        contentType: "image/jpeg",
        size: 10,
        createdAt: 1_789_600_000_000_000,
        indexedAt: 1_789_600_000_000,
        ownerID: owner,
        uri: uri ?? fileURI(id, owner: owner),
        urls: NexusFileURLs(main: "\(owner)/\(id)/main", feed: nil, small: nil)
    )
}

/// A post of the viewer's listing `files`, hydrated as a Nexus list returns it.
private func ownPost(_ id: String, files: [NexusFileDetails], replies: Int = 0, tags: [(String, Int)] = [], replied: String? = nil) -> TimelinePost {
    let object = NexusFixtures.postJSON(id: id, author: viewer, content: "Photo", indexedAt: 1_789_600_000_000, kind: files.isEmpty ? "short" : "image", attachments: files.map(\.uri), replies: replies, tags: tags, replied: replied)
    let post = try! JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object))
    return TimelinePost(post: post, author: nil, attachments: files)
}

/// A repository whose Nexus answers what `responder` returns for a URL, else the fixture feed's answer.
private func makeRepository(_ responder: @escaping @Sendable (URL) -> Data?) -> NexusRepository {
    let base = NexusFixtures.responder()
    let http = FakeHTTPClient { request in
        guard let url = request.url, let body = responder(url) else { return base(request) }
        return .http(status: 200, body: body)
    }
    return NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
}

/// The file table: which blob each of the viewer's file records points at (architecture.md, Deleting).
struct FileTableTests {
    @Test func aRecordedFileLeadsToItsBlobUntilItIsForgotten() async {
        let cache = NexusCache.inMemoryOnly()
        let record = file("FILE00000001", src: blobURI("BLOB00000001"))
        await cache.recordFiles([record], blobsOf: viewer)
        #expect(await cache.fileSource(record.uri) == blobURI("BLOB00000001"))

        await cache.forgetFile(record.uri)
        #expect(await cache.fileSource(record.uri) == nil)
    }

    @Test func onlyFilesOfTheViewersBlobsAreRecorded() async {
        let cache = NexusCache.inMemoryOnly()
        let mine = file("FILE00000001", src: blobURI("BLOB00000001"))
        let theirs = file("FILE00000002", src: blobURI("BLOB00000002", owner: other), owner: other)
        let elsewhere = file("FILE00000003", src: "https://example.com/pub/pubky.app/blobs/BLOB00000003")
        await cache.recordFiles([mine, theirs, elsewhere], blobsOf: viewer)
        #expect(await cache.fileSource(mine.uri) == mine.src)
        #expect(await cache.fileSource(theirs.uri) == nil, "another account's blob can never be one the viewer deletes")
        #expect(await cache.fileSource(elsewhere.uri) == nil, "and neither can a source that is not a blob of the viewer's")

        await cache.recordFile(fileURI("FILE00000004"), source: blobURI("BLOB00000004", owner: other), blobsOf: viewer)
        #expect(await cache.fileSource(fileURI("FILE00000004")) == nil, "an upload's record is held to the same rule")
        await cache.recordFile(fileURI("FILE00000005"), source: blobURI("BLOB00000005"), blobsOf: viewer)
        #expect(await cache.fileSource(fileURI("FILE00000005")) == blobURI("BLOB00000005"))

        let signedOut = NexusCache.inMemoryOnly()
        await signedOut.recordFiles([mine], blobsOf: nil)
        #expect(await signedOut.fileSource(mine.uri) == nil, "without a viewer nothing is recorded")
    }

    @Test func aBlobIsUsedOnlyByARecordOutsideTheBatch() async {
        let cache = NexusCache.inMemoryOnly()
        let first = file("FILE00000001", src: blobURI("SHARED000001"))
        let second = file("FILE00000002", src: blobURI("SHARED000001"))
        await cache.recordFiles([first, second], blobsOf: viewer)
        let generation = await cache.fileTableGeneration

        let shared = blobURI("SHARED000001")
        #expect(await cache.isBlob(shared, usedOutside: [first.uri], since: generation) == true, "the other record still points at it")
        #expect(await cache.isBlob(shared, usedOutside: [first.uri, second.uri], since: generation) == false, "both are going")
        #expect(await cache.isBlob(blobURI("ALONE0000001"), usedOutside: [], since: generation) == false, "nothing known points at it")

        await cache.forgetFile(second.uri)
        #expect(await cache.isBlob(shared, usedOutside: [first.uri], since: generation) == false, "a deleted record no longer protects it")
    }

    @Test func signingOutEmptiesTheTableAndStopsACleanupButAMemoryWarningDoesNot() async {
        let cache = NexusCache.inMemoryOnly()
        let record = file("FILE00000001", src: blobURI("BLOB00000001"))
        await cache.recordFiles([record], blobsOf: viewer)
        let generation = await cache.fileTableGeneration

        await cache.trimMemory()
        #expect(await cache.fileSource(record.uri) == blobURI("BLOB00000001"), "a forgotten record could let a shared blob go")
        #expect(await cache.fileTableGeneration == generation)
        #expect(await cache.isBlob(record.src, usedOutside: [], since: generation) == true)

        await cache.removeAll()
        #expect(await cache.fileSource(record.uri) == nil)
        #expect(await cache.fileTableGeneration == generation + 1)
        #expect(await cache.isBlob(record.src, usedOutside: [], since: generation) == nil, "a cleanup that began before the sign-out is told so")
    }

    @Test func switchingAccountEmptiesTheTableButActivatingTheSameOneDoesNot() async {
        let cache = NexusCache.inMemoryOnly()
        await cache.activate(pubky: viewer)
        let record = file("FILE00000001", src: blobURI("BLOB00000001"))
        await cache.recordFiles([record], blobsOf: viewer)
        let generation = await cache.fileTableGeneration

        await cache.activate(pubky: viewer)
        #expect(await cache.fileTableGeneration == generation, "the same account: nothing is emptied")
        #expect(await cache.fileSource(record.uri) == blobURI("BLOB00000001"))

        await cache.activate(pubky: other)
        #expect(await cache.fileTableGeneration == generation + 1)
        #expect(await cache.fileSource(record.uri) == nil)
    }

    // MARK: What teaches it

    @Test func fetchedPostsTeachTheTableTheirFiles() async throws {
        let mine = fileURI("FILE00000001")
        let post = NexusFixtures.data(NexusFixtures.postJSON(id: "0035QFILES001", author: viewer, content: "Photo", indexedAt: 1_789_600_000_000, kind: "image", attachments: [mine, NexusFixtures.fileURI]))
        let files = NexusFixtures.data([NexusFixtures.fileJSON(uri: mine, owner: viewer, id: "FILE00000001"), NexusFixtures.fileJSON()])
        let repository = makeRepository { url in
            if url.path.contains("/v1/post/") { return post }
            if url.path.hasSuffix("/v0/files/by_ids") { return files }
            return nil
        }

        let fetched = try await repository.fetchPost(author: viewer, postID: "0035QFILES001", viewer: viewer)
        #expect(fetched.attachments.count == 2)
        let recorded = await repository.cache.fileSource(mine)
        #expect(recorded == NexusFixtures.fileJSON(uri: mine, owner: viewer, id: "FILE00000001")["src"] as? String)
        let foreign = await repository.cache.fileSource(NexusFixtures.fileURI)
        #expect(foreign == nil, "the other author's file is not the viewer's to delete")
    }

    @Test func aBootstrapTeachesTheTableItsFiles() async throws {
        let mine = fileURI("FILE00000001")
        let bootstrap = NexusFixtures.data([
            "users": [NexusFixtures.userJSON(id: viewer, name: "Satoshi")],
            "posts": [NexusFixtures.postJSON(id: "0035QFILES001", author: viewer, content: "Photo", indexedAt: 30, kind: "image", attachments: [mine, NexusFixtures.fileURI])],
            "files": [NexusFixtures.fileJSON(uri: mine, owner: viewer, id: "FILE00000001"), NexusFixtures.fileJSON()],
            "ids": ["stream": ["\(viewer):0035QFILES001"], "influencers": [], "recommended": [], "hot_tags": []],
            "indexed": true,
        ] as [String: Any])
        let repository = makeRepository { url in url.path.hasSuffix("/v1/bootstrap/\(viewer)") ? bootstrap : nil }

        let page = try await repository.fetchTimeline(FeedFilter(reach: .following), viewer: viewer, useBootstrap: true)
        #expect(page.posts.first?.attachments.count == 2, "it came from the bootstrap")
        let recorded = await repository.cache.fileSource(mine)
        #expect(recorded == NexusFixtures.fileJSON(uri: mine, owner: viewer, id: "FILE00000001")["src"] as? String)
        let foreign = await repository.cache.fileSource(NexusFixtures.fileURI)
        #expect(foreign == nil)
    }

    @Test func aCacheHitTeachesTheTableItsFiles() async {
        let repository = makeRepository { _ in nil }
        let timelineFile = file("FILE00000001", src: blobURI("BLOB00000001"))
        let postFile = file("FILE00000002", src: blobURI("BLOB00000002"))
        let timelinePost = ownPost("0035QFILES001", files: [timelineFile])
        let detailPost = ownPost("0035QFILES002", files: [postFile])
        await repository.cache.write(TimelinePage(posts: [timelinePost]), key: NexusRepository.Key.timeline(.default, viewer: viewer))
        await repository.cache.write(detailPost, key: NexusRepository.Key.post(detailPost.id, viewer: viewer))

        _ = await repository.cachedTimeline(.default, viewer: viewer)
        let fromTimeline = await repository.cache.fileSource(timelineFile.uri)
        #expect(fromTimeline == timelineFile.src)
        let notYet = await repository.cache.fileSource(postFile.uri)
        #expect(notYet == nil, "only what was read")

        _ = await repository.cachedPost(detailPost.id, viewer: viewer)
        let fromPost = await repository.cache.fileSource(postFile.uri)
        #expect(fromPost == postFile.src)
    }

    @Test func everyCachedPostReadTeachesTheTableIncludingARepostsOriginal() async {
        let repository = makeRepository { _ in nil }
        let repliesFile = file("FILE00000001", src: blobURI("BLOB00000001"))
        let collectionFile = file("FILE00000002", src: blobURI("BLOB00000002"))
        let originalFile = file("FILE00000003", src: blobURI("BLOB00000003"))
        let parentID = "\(other):0035Q4D3H1SF0"
        let repostObject = NexusFixtures.postJSON(id: "0035QFILES003", author: viewer, content: "", indexedAt: 1_789_600_000_000, reposted: "pubky://\(viewer)/pub/pubky.app/posts/0035QFILES004")
        let repost = TimelinePost(
            post: try! JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(repostObject)),
            author: nil,
            attachments: [],
            original: EmbeddedPost(ownPost("0035QFILES004", files: [originalFile]))
        )
        await repository.cache.write(TimelinePage(posts: [ownPost("0035QFILES001", files: [repliesFile])]), key: NexusRepository.Key.replies(parentID, viewer: viewer))
        await repository.cache.write(TimelinePage(posts: [ownPost("0035QFILES002", files: [collectionFile]), repost]), key: NexusRepository.Key.collectionItems(parentID, viewer: viewer))

        _ = await repository.cachedReplies(parentID, viewer: viewer)
        let fromReplies = await repository.cache.fileSource(repliesFile.uri)
        #expect(fromReplies == repliesFile.src)

        _ = await repository.cachedCollectionItems(parentID, viewer: viewer)
        let fromCollection = await repository.cache.fileSource(collectionFile.uri)
        #expect(fromCollection == collectionFile.src)
        let fromOriginal = await repository.cache.fileSource(originalFile.uri)
        #expect(fromOriginal == originalFile.src, "a repost's original is read with it")
    }
}

/// Deleting a file record and its blob, best effort (web `FileApplication.commitDelete`).
struct FileDeletionServiceTests {
    private struct Rig: Sendable {
        let sdk = FakePubkySDKClient()
        let cache = NexusCache.inMemoryOnly()
        let sleeper = ManualSleeper()
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))

        var writes: SocialWriteService { SocialWriteService(sdk: sdk, store: store, pubky: viewer) }
        var service: FileDeletionService { FileDeletionService(writes: writes, files: cache, sleep: sleeper.sleep) }
        /// The DELETEs sent, in order.
        var deletes: [String] { sdk.writeCalls.filter { $0.method == "DELETE" }.map(\.url) }

        func deleteFiles(_ uris: [String], known: [NexusFileDetails] = []) async {
            let generation = await cache.fileTableGeneration
            await service.deleteFiles(uris, known: known, generation: generation)
        }
    }

    @Test func eachFileGoesBlobFirstThenRecordAndIsForgotten() async {
        let rig = Rig()
        let a = file(fileA, src: blobURI(blobA))
        let b = file(fileB, src: blobURI(blobB))
        await rig.cache.recordFiles([a, b], blobsOf: viewer)

        await rig.deleteFiles([a.uri, b.uri])
        #expect(rig.deletes == [blobURI(blobA), a.uri, blobURI(blobB), b.uri], "a blob before its record, one file at a time")
        let sourceA = await rig.cache.fileSource(a.uri)
        let sourceB = await rig.cache.fileSource(b.uri)
        #expect(sourceA == nil && sourceB == nil, "both records left the table")
    }

    @Test func aBlobAnotherKnownRecordUsesIsKeptAndOnlyTheRecordGoes() async {
        let rig = Rig()
        let a = file(fileA, src: blobURI(blobA))
        let another = file(fileC, src: blobURI(blobA))
        await rig.cache.recordFiles([a, another], blobsOf: viewer)

        await rig.deleteFiles([a.uri])
        #expect(rig.deletes == [a.uri], "the other post's picture still needs the blob")
        let kept = await rig.cache.fileSource(another.uri)
        #expect(kept == another.src)
    }

    @Test func aBlobSharedOnlyWithinThePostIsDeleted() async {
        let rig = Rig()
        let a = file(fileA, src: blobURI(blobA))
        let b = file(fileB, src: blobURI(blobA))
        await rig.cache.recordFiles([a, b], blobsOf: viewer)

        await rig.deleteFiles([a.uri, b.uri])
        #expect(rig.deletes == [blobURI(blobA), a.uri, blobURI(blobA), b.uri], "nothing outside the post uses it; the second blob DELETE finds it gone")
    }

    @Test(.timeLimit(.minutes(1))) func aRecordIsKeptWhenItsBlobCannotBeDeletedAndTheNextFileStillGoes() async {
        let rig = Rig()
        let a = file(fileA, src: blobURI(blobA))
        let b = file(fileB, src: blobURI(blobB))
        await rig.cache.recordFiles([a, b], blobsOf: viewer)
        rig.sdk.failNextWrites(3, forURLsContaining: "/blobs/\(blobA)", message: ffiError("delete", "500 Internal Server Error"))

        let task = Task { await rig.deleteFiles([a.uri, b.uri]) }
        await rig.sleeper.waitUntilRequested(1)
        rig.sleeper.fire()
        await rig.sleeper.waitUntilRequested(2)
        rig.sleeper.fire()
        await task.value

        #expect(rig.deletes == [blobURI(blobA), blobURI(blobA), blobURI(blobA), blobURI(blobB), b.uri], "three tries, then the record is kept and the next file goes")
        #expect(rig.sleeper.requested == [.milliseconds(500), .milliseconds(1000)], "500 ms × attempt")
        let keptA = await rig.cache.fileSource(a.uri)
        let keptB = await rig.cache.fileSource(b.uri)
        #expect(keptA == a.src, "the record still leads to its blob")
        #expect(keptB == nil)
    }

    @Test(.timeLimit(.minutes(1))) func aBlobOrRecordAlreadyGoneCountsAsDeleted() async {
        let rig = Rig()
        let a = file(fileA, src: blobURI(blobA))
        let b = file(fileB, src: blobURI(blobB))
        await rig.cache.recordFiles([a, b], blobsOf: viewer)
        rig.sdk.failNextWrites(1, forURLsContaining: "/blobs/\(blobA)", message: ffiError("delete", "404 Not Found"))
        // The fake holds one transient fragment at a time; the second 404 is a standing failure of its own URL.
        rig.sdk.setWriteFailure(ffiError("delete", "404 Not Found"), forURLsContaining: "/files/\(fileB)")

        await rig.deleteFiles([a.uri, b.uri])
        #expect(rig.deletes == [blobURI(blobA), a.uri, blobURI(blobB), b.uri], "a 404 is not retried and does not stop the record")
        #expect(rig.sleeper.requested.isEmpty)
        let sourceA = await rig.cache.fileSource(a.uri)
        let sourceB = await rig.cache.fileSource(b.uri)
        #expect(sourceA == nil && sourceB == nil, "both records are forgotten")
    }

    @Test(.timeLimit(.minutes(1))) func aSignOutDuringTheCleanupStopsItBeforeTheNextFile() async {
        let rig = Rig()
        let a = file(fileA, src: blobURI(blobA))
        let b = file(fileB, src: blobURI(blobB))
        // Another post's record uses blobB, so before the sign-out blobB would be kept.
        await rig.cache.recordFiles([file(fileC, src: blobURI(blobB))], blobsOf: viewer)
        rig.sdk.holdWrites()

        let task = Task { await rig.deleteFiles([a.uri, b.uri], known: [a, b]) }
        await rig.sdk.waitUntilWritesHeld(1)
        await rig.cache.removeAll()
        rig.sdk.releaseWrites()
        await task.value

        #expect(rig.deletes == [blobURI(blobA), a.uri], "the DELETE under way finished, then the cleanup stopped: the emptied table no longer says whether blobB is shared")
    }

    @Test func anUnknownBlobIsReadFromTheRecordOnTheHomeserver() async throws {
        let rig = Rig()
        let record = try createFile(author: viewer, name: "photo.jpg", src: blobURI(blobA), contentType: "image/jpeg", size: 10)
        rig.sdk.setPublicFile(record.json, at: record.url)

        await rig.deleteFiles([record.url])
        #expect(rig.sdk.publicReadCalls == [record.url])
        #expect(rig.deletes == [blobURI(blobA), record.url])
    }

    @Test func aRecordThatIsGoneOrUnreadableIsLeftAlone() async {
        let rig = Rig()
        // The fake answers a file it does not have with a 404.
        rig.sdk.setReadFailure(.status(503), forURLsContaining: fileURI(fileB))

        await rig.deleteFiles([fileURI(fileA), fileURI(fileB)])
        #expect(rig.sdk.writeCalls.isEmpty, "the blob of either is unknown: nothing is deleted")
        #expect(rig.sdk.publicReadCalls == [fileURI(fileA), fileURI(fileB)], "both were read")
    }

    @Test(arguments: [
        fileURI(fileA, owner: other),
        "pubky://\(viewer)/pub/pubky.app/profile.json",
        "pubky://\(viewer)/pub/pubky.app/posts/0035Q4D3H1SF0",
        fileURI(fileA) + "/extra",
        "https://example.com/pub/pubky.app/files/\(fileA)",
    ])
    func anAttachmentThatIsNotTheViewersFileRecordIsSkipped(uri: String) async {
        let rig = Rig()
        // The blob is known, so only the record's own URI can stop the DELETEs.
        await rig.deleteFiles([uri], known: [file(fileA, src: blobURI(blobA), uri: uri)])
        #expect(rig.sdk.writeCalls.isEmpty, "\(uri)")
        #expect(rig.sdk.publicReadCalls.isEmpty)
    }

    @Test(arguments: [
        blobURI(blobA, owner: other),
        "https://evil.example/pub/pubky.app/blobs/\(blobA)",
        fileURI(fileB),
        blobURI(blobA) + "/extra",
    ])
    func aRecordWhoseBlobIsNotTheViewersIsKept(src: String) async {
        let rig = Rig()
        await rig.deleteFiles([fileURI(fileA)], known: [file(fileA, src: src)])
        #expect(rig.sdk.writeCalls.isEmpty, "\(src)")
    }

    @Test func aFileListedTwiceIsDeletedOnce() async {
        let rig = Rig()
        // Known to the call, not only to the table (which forgets it after the first pass): a second pass would delete again.
        let a = file(fileA, src: blobURI(blobA))

        await rig.deleteFiles([a.uri, a.uri], known: [a])
        #expect(rig.deletes == [blobURI(blobA), a.uri])
    }

    @Test func v1ContentAddressedMediaIsKeptOnPostDelete() async {
        let rig = Rig()
        let v1URI = v1FileUri(author: viewer, filename: "AKSZ57W2RFKHV1EHK007FQQ8TW.png")
        let v1Details = NexusFileDetails.v1Media(uri: v1URI)!
        await rig.cache.recordFiles([v1Details], blobsOf: viewer)

        await rig.deleteFiles([v1URI], known: [v1Details])
        #expect(rig.deletes.isEmpty, "v1 media is content-addressed and shared across posts, covers, and avatars")
        #expect(rig.sdk.publicReadCalls.isEmpty)
        let stillRecorded = await rig.cache.fileSource(v1URI)
        #expect(stillRecorded == v1URI)
    }

    @Test func specsNamesFileAndBlobURIs() throws {
        let parsedFile = try parseUri(uri: fileUri(author: viewer, fileId: fileA))
        #expect(parsedFile.userId == viewer && parsedFile.resource == "files" && parsedFile.resourceId == fileA)
        let parsedBlob = try parseUri(uri: blobUri(author: viewer, blobId: blobA))
        #expect(parsedBlob.userId == viewer && parsedBlob.resource == "blobs" && parsedBlob.resourceId == blobA)

        #expect(FileDeletionService.isOwn(fileURI(fileA), .file, of: viewer))
        #expect(FileDeletionService.isOwn(blobURI(blobA), .blob, of: viewer))
        #expect(!FileDeletionService.isOwn(fileURI(fileA), .blob, of: viewer), "a record is not a blob")
        #expect(!FileDeletionService.isOwn(blobURI(blobA), .file, of: viewer), "and a blob is not a record")
        #expect(!FileDeletionService.isOwn(fileURI(fileA, owner: other), .file, of: viewer), "another account's is not the viewer's")
        #expect(!FileDeletionService.isOwn("not a uri", .file, of: viewer))
    }
}

/// A post the viewer just published, as `LocalPostsModel` takes it.
private func prepared(_ id: String, replyingTo parentComposite: String? = nil, repostOf repostedURI: String? = nil, attachments: [String] = [], kind: PostKind = .short) -> PreparedPost {
    PreparedPost(
        id: id,
        path: "/pub/pubky.app/posts/\(id)",
        url: "pubky://\(viewer)/pub/pubky.app/posts/\(id)",
        json: "{}",
        content: "Just published",
        kind: kind,
        parentURI: parentComposite.map { composite in
            let parts = composite.split(separator: ":").map(String.init)
            return SocialWriteService.postURI(author: parts[0], id: parts[1])
        },
        parentCompositeID: parentComposite,
        tagLabels: [],
        authorPubky: viewer,
        attachments: attachments,
        repostedURI: repostedURI
    )
}

/// A wait that ends at once, so a retry that would sleep gives up instead of hanging.
private let giveUpAtOnce: DebounceSleep = { _ in throw CancellationError() }

/// Deleting a post nothing points at deletes its files after the post (web `PostApplication.commitDelete`).
@MainActor
struct DeletedPostsFilesTests {
    /// A reply, a repost or a tag the viewer wrote, which Nexus has not counted yet.
    enum Connection: Sendable, CaseIterable {
        case reply, repost, tag
    }

    @MainActor
    private struct Rig {
        let sdk = FakePubkySDKClient()
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
        let repository: NexusRepository
        let localPosts: LocalPostsModel
        let tags: TagModel
        let sleeper = ManualSleeper()

        init() {
            let sdk = self.sdk
            let store = self.store
            let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
            self.repository = repository
            localPosts = LocalPostsModel(viewer: viewer, repository: repository)
            tags = TagModel(service: SocialWriteService(sdk: sdk, store: store, pubky: viewer), repository: repository)
        }

        func model(deletesFiles: Bool = true, sleep: DebounceSleep? = nil) -> DeletedPostsModel {
            DeletedPostsModel(
                service: SocialWriteService(sdk: sdk, store: store, pubky: viewer),
                repository: repository,
                localPosts: localPosts,
                tags: tags,
                deletesFiles: deletesFiles,
                sleep: sleep ?? sleeper.sleep
            )
        }

        /// The DELETEs sent, in order.
        var deletes: [String] { sdk.writeCalls.filter { $0.method == "DELETE" }.map(\.url) }

        /// What the viewer wrote on `post` that Nexus has not counted yet.
        func connect(_ connection: Connection, to post: TimelinePost) async {
            switch connection {
            case .reply:
                await localPosts.record(prepared("0035QREP1Y000", replyingTo: post.id), writtenTags: [], author: nil, parentReplyCount: 0)
            case .repost:
                await localPosts.record(prepared("0035QREP0ST00", repostOf: SocialWriteService.postURI(author: viewer, id: post.details.id)), writtenTags: [], author: nil, original: EmbeddedPost(post))
            case .tag:
                tags.showWritten(["keeper"], on: SocialWriteService.postURI(author: viewer, id: post.details.id))
            }
        }
    }

    private static func postURL(_ post: TimelinePost) -> String {
        "pubky://\(viewer)/pub/pubky.app/posts/\(post.details.id)"
    }

    private let a = file(fileA, src: blobURI(blobA))
    private let b = file(fileB, src: blobURI(blobB))

    @Test func deletingAPostNothingPointsAtDeletesItsFilesAfterThePost() async {
        let rig = Rig()
        let post = ownPost("0035QDE100010", files: [a, b])
        let model = rig.model()

        await model.delete(post)
        #expect(rig.deletes == [Self.postURL(post), blobURI(blobA), a.uri, blobURI(blobB), b.uri], "the post first, then each file's blob and record")
        #expect(model.confirmedCount == 1)
        #expect(model.lastError == nil)
        #expect(model.hides(post))
    }

    @Test func aPostSomethingPointsAtKeepsItsFiles() async {
        let rig = Rig()
        let replied = ownPost("0035QDE100010", files: [a], replies: 1)
        let tagged = ownPost("0035QDE100012", files: [b], tags: [("keeper", 1)])
        let model = rig.model()

        await model.delete(replied)
        await model.delete(tagged)
        #expect(rig.deletes == [Self.postURL(replied), Self.postURL(tagged)], "it stays as a tombstone and keeps what it shows")
        #expect(model.entries[replied.id]?.outcome == .tombstone)
        #expect(model.entries[tagged.id]?.outcome == .tombstone)
    }

    @Test(arguments: Connection.allCases)
    func aConnectionNexusHasNotIndexedYetKeepsTheFiles(connection: Connection) async {
        let rig = Rig()
        let post = ownPost("0035QDE100010", files: [a])
        await rig.connect(connection, to: post)

        await rig.model().delete(post)
        #expect(rig.deletes == [Self.postURL(post)], "\(connection)")
    }

    @Test func anIndexedReplyTheViewerDeletedDoesNotLetTheFilesGoWhileSomeoneElsesRemains() async {
        let rig = Rig()
        let model = rig.model()
        let reply = ownPost("0035QDE100014", files: [], replied: postURI("0035QDE100010", author: viewer))
        await model.delete(reply)

        // Nexus has processed that delete, and counts one reply left: another person's.
        let post = ownPost("0035QDE100010", files: [a], replies: 1)
        await model.delete(post)
        #expect(rig.deletes == [Self.postURL(reply), Self.postURL(post)])
    }

    @Test func aReplyPublishedAfterOneWasDeletedKeepsTheFiles() async {
        let rig = Rig()
        let model = rig.model()
        let post = ownPost("0035QDE100010", files: [a])
        let reply = ownPost("0035QDE100014", files: [], replied: postURI("0035QDE100010", author: viewer))
        await model.delete(reply)

        // Nexus has processed that delete (no replies left); the viewer replies again before its entry expires.
        await rig.localPosts.record(prepared("0035QDE100016", replyingTo: post.id), writtenTags: [], author: nil, parentReplyCount: 0)
        await model.delete(post)
        #expect(rig.deletes == [Self.postURL(reply), Self.postURL(post)])
    }

    @Test func aRefusedDeleteTouchesNoFile() async {
        let rig = Rig()
        let post = ownPost("0035QDE100010", files: [a])
        rig.sdk.setWriteFailure(ffiError("delete", "403 Forbidden"), forURLsContaining: "/posts/")
        let model = rig.model()

        await model.delete(post)
        #expect(rig.deletes == [Self.postURL(post)], "one DELETE, and no file")
        #expect(model.lastError != nil)
        #expect(model.entries.isEmpty, "rolled back")
        #expect(model.confirmedCount == 0)
    }

    @Test func aFailedCleanupKeepsTheDeleteAndSaysNothing() async {
        let rig = Rig()
        let post = ownPost("0035QDE100010", files: [a])
        rig.sdk.setWriteFailure(ffiError("delete", "500 Internal Server Error"), forURLsContaining: "/blobs/")
        let model = rig.model(sleep: giveUpAtOnce)

        await model.delete(post)
        #expect(rig.deletes == [Self.postURL(post), blobURI(blobA)], "the blob failed, so its record is kept")
        #expect(model.lastError == nil, "nothing is shown")
        #expect(model.confirmedCount == 1)
        #expect(model.hides(post), "and the delete stands")
    }

    @Test func withTheFlagOffOnlyThePostIsDeleted() async {
        let rig = Rig()
        let post = ownPost("0035QDE100010", files: [a, b])

        await rig.model(deletesFiles: false).delete(post)
        #expect(rig.deletes == [Self.postURL(post)])
    }

    @Test func aJustPublishedPhotoPostGoesWithItsUploadedFiles() async {
        let rig = Rig()
        let image = PreparedImage(fileURL: FileManager.default.temporaryDirectory.appending(path: "\(fileA).jpg"), fileName: "\(fileA).jpg", contentType: "image/jpeg", byteCount: 10)
        let uploaded = UploadedAttachment(image: image, blobURI: blobURI(blobA), fileURI: fileURI(fileA), blobExistedBefore: false)
        let local = await rig.localPosts.record(prepared("0035QDE100014", attachments: [fileURI(fileA)], kind: .image), writtenTags: [], author: nil, attachments: [uploaded])

        await rig.model().delete(local)
        #expect(rig.deletes == [Self.postURL(local), blobURI(blobA), fileURI(fileA)], "the local copy knows its blob")
    }

    @Test(.timeLimit(.minutes(1))) func aSignOutDuringThePostDeleteStartsNoCleanup() async {
        let rig = Rig()
        let post = ownPost("0035QDE100010", files: [a])
        let model = rig.model()
        rig.sdk.holdWrites()

        let task = Task { await model.delete(post) }
        await rig.sdk.waitUntilWritesHeld(1)
        await rig.repository.cache.removeAll()
        rig.sdk.releaseWrites()
        _ = await task.value

        #expect(rig.deletes == [Self.postURL(post)], "the table was emptied while the post DELETE was in flight")
    }

    @Test(.timeLimit(.minutes(1))) func theCleanupKeepsTheSessionItReadWhenItStarted() async throws {
        let rig = Rig()
        let post = ownPost("0035QDE100010", files: [a])
        let model = rig.model(sleep: giveUpAtOnce)
        rig.sdk.holdWrites()

        let task = Task { await model.delete(post) }
        await rig.sdk.waitUntilWritesHeld(1)
        rig.sdk.releaseNextWrite()
        await rig.sdk.waitUntilWritesHeld(1)
        // The post DELETE is accepted and the cleanup has begun (its blob DELETE is held): the Keychain locks.
        try rig.store.delete()
        rig.sdk.releaseWrites()
        _ = await task.value

        #expect(rig.deletes == [Self.postURL(post), blobURI(blobA), a.uri], "the record DELETE still went out with the session read at the start")
    }
}
