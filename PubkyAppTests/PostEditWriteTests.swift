import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let lockURL = "pubky://\(NexusFixtures.author)/pub/locks/abc"

/// A Nexus post, as JSON, with a `lock` link in its details when one is given.
private func postData(id: String = "0035Q4D3H1SF0", author: String = viewer, content: String = "Some post", kind: String = "short", attachments: [String] = [], replied: String? = nil, reposted: String? = nil, lock: String? = nil) -> Data {
    var object = NexusFixtures.postJSON(id: id, author: author, content: content, indexedAt: 1_789_530_927_344, kind: kind, attachments: attachments, replied: replied, reposted: reposted)
    if let lock, var details = object["details"] as? [String: Any] {
        details["lock"] = lock
        object["details"] = details
    }
    return NexusFixtures.data(object)
}

/// A post as a loaded list returns it, with its hydrated original when it is a repost.
private func timelinePost(id: String = "0035Q4D3H1SF0", author: String = viewer, content: String = "Some post", kind: String = "short", attachments: [String] = [], replied: String? = nil, reposted: String? = nil, original: EmbeddedPost? = nil, lock: String? = nil) throws -> TimelinePost {
    let post = try JSONDecoder().decode(NexusPost.self, from: postData(id: id, author: author, content: content, kind: kind, attachments: attachments, replied: replied, reposted: reposted, lock: lock))
    return TimelinePost(post: post, author: nil, attachments: [], original: original)
}

private func fields(_ json: String) throws -> [String: Any] {
    try #require(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
}

private func makeService(sdk: FakePubkySDKClient = FakePubkySDKClient()) -> PostWriteService {
    let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
    return PostWriteService(service: SocialWriteService(sdk: sdk, store: store, pubky: viewer))
}

private func expectInvalid(_ body: () async throws -> PreparedPost, sourceLocation: SourceLocation = #_sourceLocation) async {
    do {
        _ = try await body()
        Issue.record("expected .invalid", sourceLocation: sourceLocation)
    } catch let error as SocialWriteError {
        guard case .invalid = error else {
            Issue.record("expected .invalid, got \(error)", sourceLocation: sourceLocation)
            return
        }
    } catch {
        Issue.record("expected .invalid, got \(error)", sourceLocation: sourceLocation)
    }
}

/// Seeds a stored v1 post version at `/pub/social/v1/posts/{id}/{id}.json` so `publishedPostVersion` finds it.
private func seedV1Post(
    on sdk: FakePubkySDKClient,
    id: String,
    content: String = "Some post",
    kind: String = "note",
    parent: String? = nil,
    embed: String? = nil,
    attachments: [String] = [],
    lock: String? = nil
) {
    var payload: [String: Any] = ["content": content, "kind": kind]
    if let parent { payload["parent"] = parent }
    if let embed { payload["embed"] = embed }
    if !attachments.isEmpty {
        payload["attachments"] = attachments.map { ["uri": $0] }
    }
    if let lock { payload["lock"] = lock }
    let json = String(decoding: try! JSONSerialization.data(withJSONObject: payload), as: UTF8.self)
    sdk.setPublicFile(json, at: "pubky://\(viewer)/pub/social/v1/posts/\(id)/\(id).json")
}

struct NexusLockLinkTests {
    @Test func aPostsLockLinkIsReadAndOldCacheFilesStillDecode() throws {
        let locked = try JSONDecoder().decode(NexusPost.self, from: postData(lock: lockURL))
        #expect(locked.details.lock == lockURL)
        let plain = try JSONDecoder().decode(NexusPost.self, from: postData())
        #expect(plain.details.lock == nil, "a post without the field decodes, as every cache file written before it does")

        let again = try JSONDecoder().decode(NexusPost.self, from: JSONEncoder().encode(locked))
        #expect(again.details.lock == lockURL, "and the lock survives the cache")
        #expect(!String(decoding: try JSONEncoder().encode(plain), as: UTF8.self).contains("lock"), "an unlocked post is cached without it")
    }

    @Test func aCacheFromBeforeTheLockLinkIsWipedAtSignIn() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: "NexusCacheFormat-\(UUID().uuidString)", directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: directory) }
        let locked = TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: postData(lock: lockURL)), author: nil, attachments: [])

        // What the builds before this one left: the post cached without its lock, and the owner file with the bare pubky.
        let before = NexusCache(directory: directory)
        await before.write(locked, key: "post")
        try Data(viewer.utf8).write(to: directory.appending(path: "owner"), options: .atomic)

        let cache = NexusCache(directory: directory)
        await cache.activate(pubky: viewer)
        #expect(await cache.read(TimelinePost.self, key: "post") == nil, "the same account, but an older format: wiped, so no unlocked copy of a locked post is shown")

        await cache.write(locked, key: "post")
        await cache.activate(pubky: viewer)
        #expect(await cache.read(TimelinePost.self, key: "post")?.value == locked, "a second activation keeps what the new format wrote")
        await NexusCache(directory: directory).activate(pubky: viewer)
        #expect(await NexusCache(directory: directory).read(TimelinePost.self, key: "post")?.value == locked, "and across a relaunch")
    }

    @Test func theFormatIsPartOfWhatTheOwnerFileRecords() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: "NexusCacheFormat-\(UUID().uuidString)", directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: directory) }
        let cache = NexusCache(directory: directory)
        await cache.activate(pubky: viewer)
        let owner = try String(contentsOf: directory.appending(path: "owner"), encoding: .utf8)
        #expect(owner == "\(viewer)\n\(NexusCache.format)")
        #expect(NexusCache.format >= 2)
    }
}

struct PostEditPreparationTests {
    private let postID = "0035Q4D3H1SF0"
    private let file = "pubky://\(viewer)/pub/social/v1/files/F9YN1FRPBR0WHXM88VKZAQ49ER.jpg"
    private let parent = "pubky://\(NexusFixtures.author)/pub/social/v1/posts/0035Q2WK2N3QG"

    @Test func anEditKeepsTheIdAndMintsANewVersionLeaf() async throws {
        let sdk = FakePubkySDKClient()
        seedV1Post(on: sdk, id: postID)
        let edit = try await makeService(sdk: sdk).prepareEdit(of: try timelinePost(id: postID, kind: "note"), content: "  Edited text  ")

        #expect(edit.id == postID)
        #expect(edit.url == "pubky://\(viewer)/pub/social/v1/posts/\(postID)")
        #expect(edit.versionURL.hasPrefix("pubky://\(viewer)/pub/social/v1/posts/\(postID)/"))
        #expect(edit.versionURL.hasSuffix(".json"))
        #expect(edit.editID != postID, "v1 edit mints a newer version leaf")
        #expect(edit.compositeID == "\(viewer):\(postID)")
        #expect(edit.content == "Edited text", "as specs stored it: trimmed")
        #expect(edit.kind == .note)
        #expect(try fields(edit.json)["content"] as? String == "Edited text")
        #expect(sdk.writeCalls.isEmpty, "preparing writes nothing")
    }

    @Test func anEditKeepsKindParentEmbedAttachmentsAndLock() async throws {
        let sdk = FakePubkySDKClient()
        let originalPost = try timelinePost(id: "0035Q2WK2N3QG", author: NexusFixtures.author, content: "Original", kind: "article")
        let embedded = EmbeddedPost(originalPost)
        let reposted = "pubky://\(NexusFixtures.author)/pub/social/v1/posts/0035Q2WK2N3QG"
        seedV1Post(
            on: sdk,
            id: postID,
            content: "A quote",
            kind: "image",
            parent: parent,
            embed: reposted,
            attachments: [file],
            lock: "pubky://\(NexusFixtures.author)/pub/locks/abc"
        )
        let source = try timelinePost(
            id: postID, content: "A quote", kind: "image", attachments: [file], replied: parent, reposted: reposted,
            original: embedded, lock: "pubky://\(NexusFixtures.author)/pub/locks/abc"
        )
        let edit = try await makeService(sdk: sdk).prepareEdit(of: source, content: "A better quote")
        let json = try fields(edit.json)
        #expect(json["kind"] as? String == "image", "the stored kind, not one inferred from the text")
        #expect(json["parent"] as? String == parent)
        #expect(json["embed"] as? String == reposted)
        #expect((json["attachments"] as? [[String: Any]])?.compactMap { $0["uri"] as? String } == [file])
        #expect(json["lock"] as? String == "pubky://\(NexusFixtures.author)/pub/locks/abc")
        #expect(edit.kind == .image)
        #expect(edit.parentURI == parent)
        #expect(edit.parentCompositeID == "\(NexusFixtures.author):0035Q2WK2N3QG")
        #expect(edit.repostedURI == reposted)
        #expect(edit.attachments == [file])
    }

    @Test func canonicalPostURINormalizesZeroXAndLeavesForeignNamespacesUnchanged() {
        let v1 = "pubky://\(NexusFixtures.author)/pub/social/v1/posts/0035Q2WK2N3QG"
        let zeroX = "pubky://\(NexusFixtures.author)/pub/pubky.app/posts/0035Q2WK2N3QG"
        let versioned = "pubky://\(NexusFixtures.author)/pub/social/v1/posts/0035Q2WK2N3QG/0035Q2WK2N3QH.json"
        #expect(PostWriteService.canonicalPostURI(zeroX) == v1)
        #expect(PostWriteService.canonicalPostURI(versioned) == v1)
        let foreign = "pubky://\(NexusFixtures.author)/pub/eventky.app/posts/X"
        #expect(PostWriteService.canonicalPostURI(foreign) == foreign)
        let web = "https://example.com/pub/social/v1/posts/0035Q2WK2N3QG"
        #expect(PostWriteService.canonicalPostURI(web) == web)
    }

    @Test func aLinkInTheNewTextKeepsTheKind() async throws {
        let sdk = FakePubkySDKClient()
        seedV1Post(on: sdk, id: postID, kind: "note")
        let edit = try await makeService(sdk: sdk).prepareEdit(of: try timelinePost(id: postID, kind: "note"), content: "now with https://example.com/a link")
        #expect(edit.kind == .note, "the web's content-only edit keeps the stored kind")
        #expect(try fields(edit.json)["kind"] as? String == "note")
    }

    @Test func anEditWritesNoTags() async throws {
        let sdk = FakePubkySDKClient()
        seedV1Post(on: sdk, id: postID, kind: "note")
        let edit = try await makeService(sdk: sdk).prepareEdit(of: try timelinePost(id: postID, kind: "note"), content: "Now with #hashtags")
        #expect(edit.tagLabels.isEmpty, "an edit writes no tags, not even those of its hashtags")
    }

    @Test func anotherUsersPostIsRefused() async throws {
        let theirs = try timelinePost(id: postID, author: NexusFixtures.author)
        let service = makeService()
        await expectInvalid { try await service.prepareEdit(of: theirs, content: "Edited") }
    }

    @Test func aPostOfAKindWeDoNotKnowIsRefused() async throws {
        let collection = try timelinePost(id: postID, kind: "collection")
        let service = makeService()
        await expectInvalid { try await service.prepareEdit(of: collection, content: "Edited") }
    }

    @Test func aRepostWithoutItsOriginalIsRefused() async throws {
        let sdk = FakePubkySDKClient()
        let reposted = "pubky://\(NexusFixtures.author)/pub/social/v1/posts/0035Q2WK2N3QG"
        seedV1Post(on: sdk, id: postID, content: "A quote", kind: "note", embed: reposted)
        let repost = try timelinePost(id: postID, content: "A quote", kind: "note", reposted: reposted, original: nil)
        let service = makeService(sdk: sdk)
        await expectInvalid { try await service.prepareEdit(of: repost, content: "Edited") }

        let embedded = EmbeddedPost(try timelinePost(id: "0035Q2WK2N3QG", author: NexusFixtures.author))
        let complete = try timelinePost(id: postID, content: "A quote", kind: "note", reposted: reposted, original: embedded)
        _ = try await service.prepareEdit(of: complete, content: "Edited")
    }

    @Test func anEmptyEditNeedsTheFilesOfThePost() async throws {
        let sdk = FakePubkySDKClient()
        seedV1Post(on: sdk, id: postID, content: "Look", kind: "image", attachments: [file])
        let service = makeService(sdk: sdk)
        let text = try timelinePost(id: postID, kind: "note")
        await expectInvalid { try await service.prepareEdit(of: text, content: "") }
        await expectInvalid { try await service.prepareEdit(of: text, content: " \n ") }

        let photo = try timelinePost(id: postID, content: "Look", kind: "image", attachments: [file])
        let edit = try await service.prepareEdit(of: photo, content: "")
        #expect(edit.content.isEmpty)
        #expect(edit.attachments == [file])
    }

    @Test func textPastTheLimitIsRefused() async throws {
        let sdk = FakePubkySDKClient()
        seedV1Post(on: sdk, id: postID, kind: "note")
        let service = makeService(sdk: sdk)
        let text = try timelinePost(id: postID, kind: "note")
        await expectInvalid { try await service.prepareEdit(of: text, content: String(repeating: "x", count: ComposeRules.postMaxLength + 1)) }
        _ = try await service.prepareEdit(of: text, content: String(repeating: "x", count: ComposeRules.postMaxLength))
    }

    @Test func anArticleEditKeepsTheEnvelopeCoverAndKind() async throws {
        let sdk = FakePubkySDKClient()
        let envelope = String(decoding: try JSONSerialization.data(withJSONObject: ["title": "Old title", "body": "Old body", "cover_image": file]), as: UTF8.self)
        seedV1Post(on: sdk, id: postID, content: envelope, kind: "article", attachments: [file])
        let article = try timelinePost(id: postID, content: envelope, kind: "article", attachments: [file])
        let service = makeService(sdk: sdk)
        let edit = try await service.prepareArticleEdit(of: article, title: " New title ", body: "New body\n\n![x](attachment:0)")

        #expect(edit.kind == .article)
        #expect(edit.id == postID)
        let parsed = try #require(ArticleContent.parse(edit.content))
        #expect(parsed.title == "New title")
        #expect(parsed.body == "New body\n\n![x](attachment:0)")
        #expect(parsed.coverImage == file, "existing cover_image survives article edit")
        let json = try fields(edit.json)
        #expect(json["kind"] as? String == "article")
        #expect(edit.tagLabels.isEmpty)

        await expectInvalid { try await service.prepareArticleEdit(of: article, title: "", body: "Body") }
        await expectInvalid { try await service.prepareArticleEdit(of: article, title: "Title", body: "  ") }
        let notAnArticle = try timelinePost(id: postID, kind: "note")
        await expectInvalid { try await service.prepareArticleEdit(of: notAnArticle, title: "Title", body: "Body") }
    }
}
