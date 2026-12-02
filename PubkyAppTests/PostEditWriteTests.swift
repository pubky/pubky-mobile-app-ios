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

private func expectInvalid(_ body: () throws -> PreparedPost, sourceLocation: SourceLocation = #_sourceLocation) {
    do {
        _ = try body()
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
    private let file = "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SG1"
    private let parent = "pubky://\(NexusFixtures.author)/pub/pubky.app/posts/0035Q2WK2N3QG"

    @Test func anEditKeepsTheIdPathAndURL() throws {
        let sdk = FakePubkySDKClient()
        let edit = try makeService(sdk: sdk).prepareEdit(of: try timelinePost(id: postID), content: "  Edited text  ")

        #expect(edit.id == postID)
        #expect(edit.path == "/pub/pubky.app/posts/\(postID)")
        #expect(edit.url == "pubky://\(viewer)/pub/pubky.app/posts/\(postID)")
        #expect(edit.compositeID == "\(viewer):\(postID)")
        #expect(edit.content == "Edited text", "as specs stored it: trimmed")
        #expect(edit.kind == .short)
        #expect(try fields(edit.json)["content"] as? String == "Edited text")
        #expect(sdk.writeCalls.isEmpty, "preparing writes nothing")
    }

    @Test func anEditKeepsKindParentEmbedAttachmentsAndLock() throws {
        let originalPost = try timelinePost(id: "0035Q2WK2N3QG", author: NexusFixtures.author, content: "Original", kind: "long")
        let embedded = EmbeddedPost(originalPost)
        let reposted = "pubky://\(NexusFixtures.author)/pub/pubky.app/posts/0035Q2WK2N3QG"
        let source = try timelinePost(
            id: postID, content: "A quote", kind: "image", attachments: [file], replied: parent, reposted: reposted,
            original: embedded, lock: "pubky://\(NexusFixtures.author)/pub/locks/abc"
        )
        let edit = try makeService().prepareEdit(of: source, content: "A better quote")
        let json = try fields(edit.json)
        #expect(json["kind"] as? String == "image", "the stored kind, not one inferred from the text")
        #expect(json["parent"] as? String == parent)
        #expect((json["embed"] as? [String: Any])?["uri"] as? String == reposted)
        #expect((json["embed"] as? [String: Any])?["kind"] as? String == "long", "the embed carries its original's kind")
        #expect(json["attachments"] as? [String] == [file])
        #expect(json["lock"] as? String == "pubky://\(NexusFixtures.author)/pub/locks/abc")
        #expect(edit.kind == .image)
        #expect(edit.parentURI == parent)
        #expect(edit.parentCompositeID == "\(NexusFixtures.author):0035Q2WK2N3QG")
        #expect(edit.repostedURI == reposted)
        #expect(edit.attachments == [file])
    }

    @Test func anEditOfARelationshipServedInItsV1SpellingWritesTheZeroXSpelling() throws {
        let v1Parent = "pubky://\(NexusFixtures.author)/pub/social/v1/posts/0035Q2WK2N3QG/0035Q2WK2N3QH.json"
        let v1Reposted = "pubky://\(NexusFixtures.author)/pub/social/v1/posts/0035Q2WK2N3QG"
        let zeroX = "pubky://\(NexusFixtures.author)/pub/pubky.app/posts/0035Q2WK2N3QG"
        let embedded = EmbeddedPost(try timelinePost(id: "0035Q2WK2N3QG", author: NexusFixtures.author, content: "Original"))
        let service = makeService()

        let reply = try service.prepareEdit(of: try timelinePost(id: postID, content: "A reply", replied: v1Parent), content: "Edited reply")
        let zeroXReply = try service.prepareEdit(of: try timelinePost(id: postID, content: "A reply", replied: zeroX), content: "Edited reply")
        #expect(try fields(reply.json)["parent"] as? String == zeroX)
        #expect(reply.parentURI == zeroX)
        #expect(reply.parentCompositeID == "\(NexusFixtures.author):0035Q2WK2N3QG")
        #expect(try fields(reply.json) as NSDictionary == (try fields(zeroXReply.json)) as NSDictionary, "the same JSON as with the pubky.app spelling")

        let quote = try service.prepareEdit(of: try timelinePost(id: postID, content: "A quote", reposted: v1Reposted, original: embedded), content: "Edited quote")
        let zeroXQuote = try service.prepareEdit(of: try timelinePost(id: postID, content: "A quote", reposted: zeroX, original: embedded), content: "Edited quote")
        #expect((try fields(quote.json)["embed"] as? [String: Any])?["uri"] as? String == zeroX)
        #expect(quote.repostedURI == zeroX)
        #expect(try fields(quote.json) as NSDictionary == (try fields(zeroXQuote.json)) as NSDictionary)
    }

    @Test func zeroXPostURILeavesForeignNamespacesUnchanged() {
        let foreign = "pubky://\(NexusFixtures.author)/pub/eventky.app/posts/X"
        #expect(PostWriteService.zeroXPostURI(foreign) == foreign)
        let priv = "pubky://\(NexusFixtures.author)/priv/social/v1/posts/0035Q2WK2N3QG"
        #expect(PostWriteService.zeroXPostURI(priv) == priv)
        let web = "https://example.com/pub/social/v1/posts/0035Q2WK2N3QG"
        #expect(PostWriteService.zeroXPostURI(web) == web)
    }

    @Test func aLinkInTheNewTextKeepsTheKind() throws {
        let edit = try makeService().prepareEdit(of: try timelinePost(id: postID), content: "now with https://example.com/a link")
        #expect(edit.kind == .short, "the web's content-only edit passes no kind: the stored one stays")
        #expect(try fields(edit.json)["kind"] as? String == "short")
    }

    @Test func anEditWritesNoTags() throws {
        let edit = try makeService().prepareEdit(of: try timelinePost(id: postID), content: "Now with #hashtags")
        #expect(edit.tagLabels.isEmpty, "an edit writes no tags, not even those of its hashtags")
    }

    @Test func anotherUsersPostIsRefused() throws {
        let theirs = try timelinePost(id: postID, author: NexusFixtures.author)
        let service = makeService()
        expectInvalid { try service.prepareEdit(of: theirs, content: "Edited") }
    }

    @Test func aPostOfAKindWeDoNotKnowIsRefused() throws {
        let collection = try timelinePost(id: postID, kind: "collection")
        let service = makeService()
        expectInvalid { try service.prepareEdit(of: collection, content: "Edited") }
    }

    @Test func aRepostWithoutItsOriginalIsRefused() throws {
        let reposted = "pubky://\(NexusFixtures.author)/pub/pubky.app/posts/0035Q2WK2N3QG"
        let repost = try timelinePost(id: postID, content: "A quote", reposted: reposted, original: nil)
        let service = makeService()
        expectInvalid { try service.prepareEdit(of: repost, content: "Edited") }

        let embedded = EmbeddedPost(try timelinePost(id: "0035Q2WK2N3QG", author: NexusFixtures.author))
        let complete = try timelinePost(id: postID, content: "A quote", reposted: reposted, original: embedded)
        #expect(throws: Never.self) { try service.prepareEdit(of: complete, content: "Edited") }
    }

    @Test func anEmptyEditNeedsTheFilesOfThePost() throws {
        let service = makeService()
        let text = try timelinePost(id: postID)
        expectInvalid { try service.prepareEdit(of: text, content: "") }
        expectInvalid { try service.prepareEdit(of: text, content: " \n ") }

        let photo = try timelinePost(id: postID, content: "Look", kind: "image", attachments: [file])
        let edit = try service.prepareEdit(of: photo, content: "")
        #expect(edit.content.isEmpty)
        #expect(edit.attachments == [file])
    }

    @Test func textPastTheLimitIsRefused() throws {
        let service = makeService()
        let text = try timelinePost(id: postID)
        expectInvalid { try service.prepareEdit(of: text, content: String(repeating: "x", count: ComposeRules.postMaxLength + 1)) }
        #expect(throws: Never.self) { try service.prepareEdit(of: text, content: String(repeating: "x", count: ComposeRules.postMaxLength)) }
    }

    @Test func anArticleEditKeepsTheEnvelopeAndTheKind() throws {
        let envelope = SocialWriteService.articleJSON(title: "Old title", body: "Old body")
        let article = try timelinePost(id: postID, content: envelope, kind: "long", attachments: [file])
        let service = makeService()
        let edit = try service.prepareArticleEdit(of: article, title: " New title ", body: "New body\n\n![x](attachment:0)")

        #expect(edit.kind == .long)
        #expect(edit.id == postID)
        #expect(edit.content == SocialWriteService.articleJSON(title: "New title", body: "New body\n\n![x](attachment:0)"))
        let json = try fields(edit.json)
        #expect(json["kind"] as? String == "long")
        #expect(json["attachments"] as? [String] == [file], "the cover and the inline slots stay")
        #expect(edit.tagLabels.isEmpty)

        expectInvalid { try service.prepareArticleEdit(of: article, title: "", body: "Body") }
        expectInvalid { try service.prepareArticleEdit(of: article, title: "Title", body: "  ") }
        let notAnArticle = try timelinePost(id: postID)
        expectInvalid { try service.prepareArticleEdit(of: notAnArticle, title: "Title", body: "Body") }
    }
}
