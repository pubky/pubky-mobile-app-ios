import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let other = NexusFixtures.author

private func fileURI(_ id: String, owner: String = viewer) -> String { "pubky://\(owner)/pub/pubky.app/files/\(id)" }
private func blobURI(_ id: String, owner: String = viewer) -> String { "pubky://\(owner)/pub/pubky.app/blobs/\(id)" }

/// A file record as Nexus describes it: `src` is its blob.
private func file(_ id: String, src: String, owner: String = viewer) -> NexusFileDetails {
    NexusFileDetails(
        id: id,
        name: "photo.jpg",
        src: src,
        contentType: "image/jpeg",
        size: 10,
        createdAt: 1_789_600_000_000_000,
        indexedAt: 1_789_600_000_000,
        ownerID: owner,
        uri: fileURI(id, owner: owner),
        urls: NexusFileURLs(main: "\(owner)/\(id)/main", feed: nil, small: nil)
    )
}

/// A post of the viewer's listing `files`, hydrated as a Nexus list returns it.
private func ownPost(_ id: String, files: [NexusFileDetails], replies: Int = 0, tags: [(String, Int)] = []) -> TimelinePost {
    let object = NexusFixtures.postJSON(id: id, author: viewer, content: "Photo", indexedAt: 1_789_600_000_000, kind: "image", attachments: files.map(\.uri), replies: replies, tags: tags)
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
            if url.path.contains("/v0/post/") { return post }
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
        let repository = makeRepository { url in url.path.hasSuffix("/v0/bootstrap/\(viewer)") ? bootstrap : nil }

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
