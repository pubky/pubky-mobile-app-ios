import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let coverURI = "pubky://\(SDKFixtures.pubky)/pub/pubky.app/files/0035Q4D3H1SF0"

private func makeService(sdk: FakePubkySDKClient = FakePubkySDKClient()) -> PostWriteService {
    let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
    return PostWriteService(service: SocialWriteService(sdk: sdk, store: store, pubky: viewer))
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

struct ArticlePreparationTests {
    @Test func anArticleIsALongPostWithTheWebsEnvelope() throws {
        let sdk = FakePubkySDKClient()
        let post = try makeService(sdk: sdk).prepareArticle(title: "  My title  ", body: "\n Body text \n", explicitTags: [])

        let parsed = try #require(ArticleContent.parse(post.content))
        #expect(parsed.title == "My title")
        #expect(parsed.body == "\n Body text \n", "v1 preserves article body whitespace")
        #expect(parsed.coverImage == nil)
        #expect(post.kind == .article)
        let json = try fields(post.json)
        #expect(json["kind"] as? String == "article")
        #expect(json["content"] as? String == post.content)
        #expect(json["parent"] == nil || json["parent"] is NSNull)
        #expect(json["embed"] == nil || json["embed"] is NSNull)
        #expect(post.parentURI == nil && post.parentCompositeID == nil && post.repostedURI == nil)
        #expect(post.attachments.isEmpty)
        #expect(post.id.count == 13)
        #expect(post.url == "pubky://\(viewer)/pub/social/v1/posts/\(post.id)")
        #expect(post.versionURL == "pubky://\(viewer)/pub/social/v1/posts/\(post.id)/\(post.editID).json")
        #expect(post.authorPubky == viewer)
        #expect(sdk.writeCalls.isEmpty, "preparing writes nothing")
    }

    @Test func theTagsAreTheExplicitOnesThenTheBodysHashtags() throws {
        let service = makeService()
        let post = try service.prepareArticle(
            title: "About #titletag",
            body: "Intro #swift and #Bitcoin\n\n# Heading #nope\n\n- item #listed",
            explicitTags: ["Explicit", "bitcoin"]
        )
        #expect(post.tagLabels == ["explicit", "bitcoin", "swift", "listed"], "a title hashtag and a heading hashtag are not tags")

        let capped = try service.prepareArticle(title: "T", body: "#c #d #e #f", explicitTags: ["a", "b", "c"])
        #expect(capped.tagLabels == ["a", "b", "c", "d", "e"], "at most \(ComposeRules.maxTags)")

        let none = try service.prepareArticle(title: "T", body: "No tags", explicitTags: [])
        #expect(none.tagLabels.isEmpty)
        expectInvalid { try service.prepareArticle(title: "T", body: "B", explicitTags: ["not a label"]) }
        expectInvalid { try service.prepareArticle(title: "T", body: "B", explicitTags: ["a", "b", "c", "d", "e", "f"]) }
    }

    @Test func anArticleWithoutATitleOrABodyIsRefused() {
        let service = makeService()
        expectInvalid { try service.prepareArticle(title: "", body: "Body", explicitTags: []) }
        expectInvalid { try service.prepareArticle(title: " \n ", body: "Body", explicitTags: []) }
        expectInvalid { try service.prepareArticle(title: "Title", body: "", explicitTags: []) }
        expectInvalid { try service.prepareArticle(title: "Title", body: "  ", explicitTags: []) }
        expectInvalid { try service.prepareArticle(title: String(repeating: "t", count: 101), body: "Body", explicitTags: []) }
        expectInvalid { try service.prepareArticle(title: "Title", body: String(repeating: "b", count: ArticleRules.bodyMaxLength + 1), explicitTags: []) }
    }

    @Test func theCoverIsTheOnlyAttachment() throws {
        let service = makeService()
        let v1Cover = "pubky://\(viewer)/pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.jpg"
        let cover = PostAttachment(uri: v1Cover, contentType: "image/jpeg")
        let withCover = try service.prepareArticle(title: "T", body: "B", explicitTags: [], attachments: [cover])
        #expect(withCover.attachments.isEmpty, "v1 stores the cover in the envelope's cover_image, not attachments")
        #expect(withCover.kind == .article, "a cover does not make it an image post")
        let parsedCover = try #require(ArticleContent.parse(withCover.content))
        #expect(parsedCover.coverImage == v1Cover)
        let json = try fields(withCover.json)
        #expect(json["attachments"] == nil || (json["attachments"] as? [Any])?.isEmpty == true)
        #expect(json["kind"] as? String == "article")

        let without = try service.prepareArticle(title: "T", body: "B", explicitTags: [])
        let withoutJSON = try fields(without.json)
        #expect(withoutJSON["attachments"] == nil || (withoutJSON["attachments"] as? [Any])?.isEmpty == true)
        #expect(ArticleContent.parse(without.content)?.coverImage == nil)
    }
}

/// The SDK, the blob transport and the session, for a publish that uploads a cover.
private struct MediaRig {
    let sdk = FakePubkySDKClient()
    let transport = FakeBlobTransport()
    let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.wellFormedSessionSecret))
    let directory = FileManager.default.temporaryDirectory.appending(path: "ArticleWriteTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    init() {
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: viewer)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    var service: MediaWriteService {
        MediaWriteService(writes: SocialWriteService(sdk: sdk, store: store, pubky: viewer), transport: transport)
    }

    /// An already-sanitized file, as a retry would hand it over.
    func cover() throws -> PreparedImage {
        let bytes = Data(repeating: 7, count: 120)
        let url = directory.appending(path: "cover.jpg")
        try bytes.write(to: url)
        return PreparedImage(fileURL: url, fileName: "cover.jpg", contentType: "image/jpeg", byteCount: bytes.count)
    }
}

struct ArticleMediaPublishTests {
    @Test func mediaPublishesTheCoverThenTheArticle() async throws {
        let rig = MediaRig()
        let cover = try rig.cover()
        let result = try await rig.service.publish(
            content: "Body #swift",
            replyingTo: nil,
            explicitTags: [],
            articleTitle: "Title",
            attachments: [.prepared(cover)]
        )

        let uploaded = try #require(result.attachments.first)
        #expect(rig.transport.putCalls.count == 1, "v1 uploads the cover bytes directly to /pub/social/v1/files/")
        let puts = rig.sdk.writeCalls.filter { $0.method == "PUT" }.map(\.url)
        try #require(puts.count == 2, "the article version, then one tag: \(puts)")
        #expect(puts[0] == result.post.versionURL, "the article first")
        #expect(puts[1].contains("/pub/social/v1/tags/"), "then its tags")

        #expect(result.post.kind == .article)
        #expect(result.post.attachments.isEmpty)
        let call = try #require(rig.sdk.writeCalls.first { $0.url == result.post.versionURL })
        let json = try fields(call.content)
        #expect(json["kind"] as? String == "article")
        let content = try #require(json["content"] as? String)
        let parsed = try #require(ArticleContent.parse(content))
        #expect(parsed.title == "Title")
        #expect(parsed.body == "Body #swift")
        #expect(parsed.coverImage == uploaded.fileURI)
    }

    @Test func aPublishWithoutATitleStaysAPostOfItsKind() async throws {
        let rig = MediaRig()
        let result = try await rig.service.publish(content: "Look", replyingTo: nil, explicitTags: [], attachments: [.prepared(try rig.cover())])
        #expect(result.post.kind == .image)
    }

    @Test func anArticleWithoutATextIsRefusedBeforeAnythingIsSent() async throws {
        let rig = MediaRig()
        let cover = try rig.cover()
        let outcome: Result<MediaPublishResult, MediaPublishError>
        do {
            outcome = .success(try await rig.service.publish(content: " ", replyingTo: nil, explicitTags: [], articleTitle: "Title", attachments: [.prepared(cover)]))
        } catch {
            outcome = .failure(error)
        }
        guard case .failure(.failed(.write(.invalid))) = outcome else {
            Issue.record("expected .failed(.write(.invalid)), got \(outcome)")
            return
        }
        #expect(rig.sdk.writeCalls.isEmpty, "no record, no post")
        #expect(rig.transport.putCalls.isEmpty, "no blob")
    }
}
