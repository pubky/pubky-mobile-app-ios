import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let parentAuthor = NexusFixtures.author
private let parentID = "0035Q4D3H1SF0"

private func signedInStore() -> InMemorySessionStore {
    InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
}

private func makeService(sdk: FakePubkySDKClient = FakePubkySDKClient(), store: (any SessionStore)? = nil) -> PostWriteService {
    PostWriteService(service: SocialWriteService(sdk: sdk, store: store ?? signedInStore(), pubky: viewer))
}

private func fields(_ json: String) throws -> [String: Any] {
    try #require(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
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

struct PostPreparationTests {
    @Test func aRootPostIsBuiltByTheSpecsAndNothingIsWritten() throws {
        let sdk = FakePubkySDKClient()
        let post = try makeService(sdk: sdk).prepare(content: "  Hello world  ", replyingTo: nil, explicitTags: [])

        #expect(post.id.count == 13, "Crockford base32 timestamp id")
        #expect(post.path == "/pub/pubky.app/posts/\(post.id)")
        #expect(post.url == "pubky://\(viewer)/pub/pubky.app/posts/\(post.id)")
        #expect(post.compositeID == "\(viewer):\(post.id)")
        #expect(post.authorPubky == viewer)
        #expect(post.content == "Hello world", "as specs stored it: trimmed")
        #expect(post.kind == .short)
        #expect(post.parentURI == nil && post.parentCompositeID == nil)
        #expect(post.tagLabels.isEmpty)
        #expect(sdk.writeCalls.isEmpty, "preparing writes nothing")

        let json = try fields(post.json)
        #expect(json["content"] as? String == "Hello world")
        #expect(json["kind"] as? String == "short")
        #expect(json["parent"] == nil || json["parent"] is NSNull)
        #expect(json["attachments"] == nil || json["attachments"] is NSNull)
    }

    @Test func aReplyCarriesTheParentURI() throws {
        let post = try makeService().prepare(content: "I agree", replyingTo: (parentAuthor, parentID), explicitTags: [])
        let uri = "pubky://\(parentAuthor)/pub/pubky.app/posts/\(parentID)"
        #expect(post.parentURI == uri)
        #expect(post.parentCompositeID == "\(parentAuthor):\(parentID)")
        #expect(uri == SocialWriteService.postURI(author: parentAuthor, id: parentID))
        let json = try fields(post.json)
        #expect(json["parent"] as? String == uri)
        #expect(json["kind"] as? String == "short")
        #expect(post.url.hasPrefix("pubky://\(viewer)/pub/pubky.app/posts/"), "written to the replier's homeserver")
    }

    @Test func theKindIsInferredFromTheContent() throws {
        let service = makeService()
        let link = try service.prepare(content: "worth a read: example.com/post", replyingTo: nil, explicitTags: [])
        #expect(link.kind == .link)
        let linkFields = try fields(link.json)
        #expect(linkFields["kind"] as? String == "link")

        let video = try service.prepare(content: "https://youtu.be/dQw4w9WgXcQ", replyingTo: (parentAuthor, parentID), explicitTags: [])
        #expect(video.kind == .video)
        let videoFields = try fields(video.json)
        #expect(videoFields["kind"] as? String == "video")
        #expect(video.content == "https://youtu.be/dQw4w9WgXcQ")
    }

    @Test func tagsAreExplicitFirstThenHashtagsCanonicalAndCapped() throws {
        let service = makeService()
        let mixed = try service.prepare(content: "Hi #Pubky and #nostr #Bitcoin", replyingTo: nil, explicitTags: [" Bitcoin ", "Art"])
        #expect(mixed.tagLabels == ["bitcoin", "art", "pubky", "nostr"], "explicit first, hashtags after, duplicates once")

        let many = try service.prepare(content: "#a #b #c #d #e #f #g", replyingTo: nil, explicitTags: ["x", "y"])
        #expect(many.tagLabels == ["x", "y", "a", "b", "c"], "five in total, explicit never dropped")

        let full = try service.prepare(content: "#a #b", replyingTo: nil, explicitTags: ["1", "2", "3", "4", "5"])
        #expect(full.tagLabels == ["1", "2", "3", "4", "5"])

        let none = try service.prepare(content: "`#code` and text", replyingTo: nil, explicitTags: [])
        #expect(none.tagLabels.isEmpty, "a hashtag in code is not tappable, so it is not a tag")
    }

    @Test func contentThatIsEmptyOrOverTheLimitIsInvalid() throws {
        let service = makeService()
        expectInvalid { try service.prepare(content: "", replyingTo: nil, explicitTags: []) }
        expectInvalid { try service.prepare(content: " \n\t ", replyingTo: nil, explicitTags: []) }
        expectInvalid { try service.prepare(content: String(repeating: "a", count: 2001), replyingTo: nil, explicitTags: []) }
        expectInvalid { try service.prepare(content: String(repeating: "a", count: 2001), replyingTo: (parentAuthor, parentID), explicitTags: []) }

        let atTheLimit = try service.prepare(content: "  " + String(repeating: "a", count: 2000) + "  ", replyingTo: nil, explicitTags: [])
        #expect(atTheLimit.content.count == 2000, "the limit is on the trimmed text")

        let emoji = String(repeating: "👍", count: 2000)
        #expect(emoji.utf16.count == 4000)
        let atTheLimitInEmoji = try service.prepare(content: emoji, replyingTo: nil, explicitTags: [])
        #expect(atTheLimitInEmoji.content == emoji, "counted in characters, not UTF-16 units")
        expectInvalid { try service.prepare(content: emoji + "👍", replyingTo: nil, explicitTags: []) }
    }

    @Test func aBadExplicitTagIsInvalidBeforeAnythingIsWritten() {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        expectInvalid { try service.prepare(content: "hi", replyingTo: nil, explicitTags: ["two words"]) }
        expectInvalid { try service.prepare(content: "hi", replyingTo: nil, explicitTags: ["a:b"]) }
        expectInvalid { try service.prepare(content: "hi", replyingTo: nil, explicitTags: [String(repeating: "x", count: 21)]) }
        expectInvalid { try service.prepare(content: "hi", replyingTo: nil, explicitTags: ["1", "2", "3", "4", "5", "6"]) }
        expectInvalid { try service.prepare(content: "hi", replyingTo: nil, explicitTags: [" "]) }
        #expect(sdk.writeCalls.isEmpty)
    }

    @Test func attachmentsGoIntoThePostInOrderAndDecideItsKind() throws {
        let files = [
            PostAttachment(uri: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0", contentType: "image/jpeg"),
            PostAttachment(uri: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF1", contentType: "image/png"),
        ]
        let post = try makeService().prepare(content: "Look", replyingTo: nil, explicitTags: [], attachments: files)
        #expect(post.kind == .image)
        #expect(post.attachments == files.map(\.uri))
        let json = try fields(post.json)
        #expect(json["attachments"] as? [String] == files.map(\.uri))
        #expect(json["kind"] as? String == "image")

        let linked = try makeService().prepare(content: "https://example.com", replyingTo: nil, explicitTags: [], attachments: files)
        #expect(linked.kind == .link, "a link in the text wins")
    }

    @Test func anImageOnlyPostNeedsNoText() throws {
        let file = PostAttachment(uri: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0", contentType: "image/jpeg")
        let post = try makeService().prepare(content: "   ", replyingTo: nil, explicitTags: [], attachments: [file])
        #expect(post.content.isEmpty)
        #expect(post.kind == .image)
        expectInvalid { try makeService().prepare(content: "   ", replyingTo: nil, explicitTags: [], attachments: []) }
    }

    @Test func moreThanTenAttachmentsAreInvalid() {
        let files = (0..<11).map { PostAttachment(uri: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF\($0)", contentType: "image/jpeg") }
        expectInvalid { try makeService().prepare(content: "many", replyingTo: nil, explicitTags: [], attachments: files) }
    }

    @Test func preparingNeedsNoSession() throws {
        let post = try makeService(store: InMemorySessionStore()).prepare(content: "offline draft", replyingTo: nil, explicitTags: [])
        #expect(post.content == "offline draft")
    }
}

struct PostPublishingTests {
    @Test func publishPutsTheExactObjectAtItsURL() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "Hello", replyingTo: nil, explicitTags: [])
        try await service.publish(post)

        #expect(sdk.writeCalls.count == 1)
        let call = try #require(sdk.writeCalls.first)
        #expect(call.method == "PUT")
        #expect(call.url == "pubky://\(viewer)/pub/pubky.app/posts/\(post.id)")
        #expect(call.content == post.json)
        let json = try fields(call.content)
        #expect(json["content"] as? String == "Hello" && json["kind"] as? String == "short")
    }

    @Test func aReplyIsPutWithItsParent() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "Reply", replyingTo: (parentAuthor, parentID), explicitTags: [])
        try await service.publish(post)
        let call = try #require(sdk.writeCalls.first)
        let json = try fields(call.content)
        #expect(json["parent"] as? String == "pubky://\(parentAuthor)/pub/pubky.app/posts/\(parentID)")
    }

    @Test func aRetryPutsTheSameObjectAgain() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "Hello", replyingTo: nil, explicitTags: ["news"])
        let before = post

        sdk.setWriteFailure("Request failed: 503")
        await #expect(throws: SocialWriteError.homeserver("Request failed: 503")) { try await service.publish(post) }
        sdk.setWriteFailure(nil)
        try await service.publish(post)

        #expect(post == before, "publishing never changes the prepared object")
        #expect(sdk.writeCalls.count == 2)
        #expect(sdk.writeCalls[0].url == sdk.writeCalls[1].url, "same id: a PUT that landed is overwritten, not duplicated")
        #expect(sdk.writeCalls[0].content == sdk.writeCalls[1].content)
        #expect(sdk.writeCalls[1].url.hasSuffix("/posts/\(post.id)"))
        #expect(sdk.writeCalls.allSatisfy { $0.method == "PUT" })
    }

    @Test func failuresAreClassified() async throws {
        let sdk = FakePubkySDKClient()
        let post = try makeService(sdk: sdk).prepare(content: "Hello", replyingTo: nil, explicitTags: [])

        await #expect(throws: SocialWriteError.notSignedIn) { try await makeService(sdk: sdk, store: InMemorySessionStore()).publish(post) }
        #expect(sdk.writeCalls.isEmpty, "no session, no request")

        let other = InMemorySessionStore(initial: StoredSession(pubky: NexusFixtures.author, sessionSecret: "other"))
        await #expect(throws: SocialWriteError.notSignedIn) { try await makeService(sdk: sdk, store: other).publish(post) }
        #expect(sdk.writeCalls.isEmpty, "a session of another identity is not used")

        sdk.setWriteFailure("Request failed: 401")
        await #expect(throws: SocialWriteError.homeserver("Request failed: 401")) { try await makeService(sdk: sdk).publish(post) }
    }
}

struct PostTagWritingTests {
    private func tagURL(_ label: String, on post: PreparedPost) throws -> String {
        try createTag(author: viewer, uri: post.url, label: label).url
    }

    @Test func tagsAreWrittenAfterThePostOneEach() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "Hi #pubky #nostr", replyingTo: nil, explicitTags: ["Art"])
        #expect(post.tagLabels == ["art", "pubky", "nostr"])

        let outcome = try await service.publishAndTag(post)
        #expect(outcome == TagWriteOutcome(written: ["art", "pubky", "nostr"], failed: []))

        let calls = sdk.writeCalls
        #expect(calls.count == 4)
        #expect(calls.allSatisfy { $0.method == "PUT" })
        #expect(calls[0].url == post.url, "the post first")
        let expectedTagURLs = try post.tagLabels.map { try tagURL($0, on: post) }
        #expect(calls[1...].map(\.url) == expectedTagURLs, "then its tags, in order, at the hash path of uri + label")
        for (call, label) in zip(calls[1...], post.tagLabels) {
            let json = try fields(call.content)
            #expect(json["label"] as? String == label)
            #expect(json["uri"] as? String == SocialWriteService.postURI(author: viewer, id: post.id), "the target is the new post")
        }
    }

    @Test func aPostWithoutTagsWritesOnlyThePost() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "plain", replyingTo: nil, explicitTags: [])
        let outcome = try await service.publishAndTag(post)
        #expect(outcome == TagWriteOutcome())
        #expect(sdk.writeCalls.count == 1)
    }

    @Test func noTagIsWrittenWhenThePostFails() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "Hi #pubky", replyingTo: nil, explicitTags: ["art"])
        sdk.setWriteFailure("Request failed: 500")
        await #expect(throws: SocialWriteError.homeserver("Request failed: 500")) { _ = try await service.publishAndTag(post) }
        #expect(sdk.writeCalls.count == 1, "only the post was attempted")
        #expect(sdk.writeCalls[0].url == post.url)

        await #expect(throws: SocialWriteError.notSignedIn) { _ = try await makeService(sdk: sdk, store: InMemorySessionStore()).publishAndTag(post) }
        #expect(sdk.writeCalls.count == 1)
    }

    @Test func aRetryAfterAFailedPostThenWritesTheTags() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "Hi #pubky", replyingTo: nil, explicitTags: [])
        sdk.setWriteFailure("Request failed: 500")
        _ = try? await service.publishAndTag(post)
        sdk.setWriteFailure(nil)
        let outcome = try await service.publishAndTag(post)
        #expect(outcome.written == ["pubky"])
        let pubkyTagURL = try tagURL("pubky", on: post)
        #expect(sdk.writeCalls.map(\.url) == [post.url, post.url, pubkyTagURL])
    }

    @Test func aFailingTagDoesNotFailThePostOrStopTheOthers() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "Hi #a #b #c", replyingTo: nil, explicitTags: [])

        let failingTagURL = try tagURL("b", on: post)
        sdk.setWriteFailure("Request failed: 500", forURLsContaining: failingTagURL)
        let outcome = try await service.publishAndTag(post)
        #expect(outcome == TagWriteOutcome(written: ["a", "c"], failed: ["b"]))
        #expect(sdk.writeCalls.count == 4, "every tag was attempted")
    }

    @Test func everyTagCanFailWhilstThePostIsPublished() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "Hi #a #b", replyingTo: nil, explicitTags: [])
        try await service.publish(post)
        sdk.setWriteFailure("Request failed: 500", forURLsContaining: "/tags/")
        let outcome = await service.writeTags(for: post)
        #expect(outcome == TagWriteOutcome(written: [], failed: ["a", "b"]))
    }

    @Test(.timeLimit(.minutes(1))) func cancellingStopsTheTagsNotYetSent() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "hi #one #two", replyingTo: nil, explicitTags: [])
        sdk.holdWrites()
        let task = Task { await service.writeTags(for: post) }

        await sdk.waitUntilWritesHeld(1)  // the first tag, already in flight
        task.cancel()
        sdk.releaseWrites()
        let outcome = await task.value

        #expect(outcome.written == ["one"], "what was already in flight lands")
        #expect(outcome.failed == ["two"], "nothing new starts")
        #expect(sdk.writeCalls.count == 1)
    }

    @Test func tagsOnAReplyTargetTheReplyNotTheParent() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let reply = try service.prepare(content: "Nice #thanks", replyingTo: (parentAuthor, parentID), explicitTags: [])
        _ = try await service.publishAndTag(reply)
        let last = try #require(sdk.writeCalls.last)
        let tag = try fields(last.content)
        #expect(tag["uri"] as? String == reply.url)
        #expect(tag["uri"] as? String != reply.parentURI)
    }
}

/// Reposts and quotes (web `commitCreate` with `originalPostId`): the original goes in the embed, the text is optional,
/// and a plain repost's tags go on the original (web `resolveTagTargetCompositeIdForPostCreate`).
struct RepostPreparationTests {
    private let original = RepostTarget(author: parentAuthor, id: parentID, kind: "short")
    private var originalURI: String { SocialWriteService.postURI(author: parentAuthor, id: parentID) }

    @Test func aPlainRepostNeedsNoTextAndEmbedsTheOriginal() throws {
        let post = try makeService().prepare(content: "  ", replyingTo: nil, reposting: original, explicitTags: [])
        #expect(post.content == "")
        #expect(post.kind == .short)
        #expect(post.repostedURI == originalURI)
        #expect(post.isPlainRepost)
        #expect(post.parentURI == nil)

        let json = try fields(post.json)
        let embed = try #require(json["embed"] as? [String: Any])
        #expect(embed["uri"] as? String == originalURI)
        #expect(embed["kind"] as? String == "short")
    }

    @Test func aQuoteKeepsItsText() throws {
        let post = try makeService().prepare(content: " So true ", replyingTo: nil, reposting: original, explicitTags: [])
        #expect(post.content == "So true")
        #expect(post.repostedURI == originalURI)
        #expect(!post.isPlainRepost)
        #expect(post.tagTargetURI == post.url)
        let embed = try #require(try fields(post.json)["embed"] as? [String: Any])
        #expect(embed["uri"] as? String == originalURI)
    }

    @Test func aPostThatIsNotARepostHasNoEmbed() throws {
        let post = try makeService().prepare(content: "Hello", replyingTo: nil, explicitTags: [])
        #expect(post.repostedURI == nil && !post.isPlainRepost)
        let json = try fields(post.json)
        #expect(json["embed"] == nil || json["embed"] is NSNull)
    }

    @Test func aPlainRepostsTagsGoOnTheOriginal() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "", replyingTo: nil, reposting: original, explicitTags: ["art"])
        let outcome = try await service.publishAndTag(post)
        #expect(outcome.written == ["art"])
        let tag = try fields(try #require(sdk.writeCalls.last).content)
        #expect(tag["uri"] as? String == originalURI)
    }

    @Test func theEmbedCarriesTheOriginalsKindNotTheNewPosts() throws {
        let article = RepostTarget(author: parentAuthor, id: parentID, kind: "long")
        let post = try makeService().prepare(content: "Worth a read", replyingTo: nil, reposting: article, explicitTags: [])
        #expect(post.kind == .short, "the quote's own kind")
        let json = try fields(post.json)
        #expect(json["kind"] as? String == "short")
        let embed = try #require(json["embed"] as? [String: Any])
        #expect(embed["kind"] as? String == "long", "the original's")
    }

    @Test func aRepostWithAPhotoAndNoTextIsNotPlain() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let photo = PostAttachment(uri: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0", contentType: "image/jpeg")
        let post = try service.prepare(content: "", replyingTo: nil, reposting: original, explicitTags: ["art"], attachments: [photo])
        #expect(!post.isPlainRepost, "it has something of its own")
        #expect(post.kind == .image)
        #expect(post.tagTargetURI == post.url)
        let embed = try #require(try fields(post.json)["embed"] as? [String: Any])
        #expect(embed["kind"] as? String == "short", "the original's kind, not the new post's image")

        _ = try await service.publishAndTag(post)
        let tag = try fields(try #require(sdk.writeCalls.last).content)
        #expect(tag["uri"] as? String == post.url, "its tags stay on it")
    }

    @Test func aQuotesTagsGoOnTheQuote() async throws {
        let sdk = FakePubkySDKClient()
        let service = makeService(sdk: sdk)
        let post = try service.prepare(content: "Look #here", replyingTo: nil, reposting: original, explicitTags: [])
        _ = try await service.publishAndTag(post)
        let tag = try fields(try #require(sdk.writeCalls.last).content)
        #expect(tag["uri"] as? String == post.url)
    }
}
