import Foundation
import Testing
@testable import PubkyApp

/// v1 media: Nexus serves migrated users' attachments as `/pub/social/v1/files/{hash}.{ext}` and keeps no metadata for
/// them, so the row is synthesised from the URI (web `toV1FileDetails`) and the bytes come from the v1 static route.
struct SocialV1MediaTests {
    private let owner = NexusFixtures.author
    private let hash = "AKSZ57W2RFKHV1EHK007FQQ8TW"
    private let endpoints = NexusEndpoints(configuration: .production)

    private func v1(_ filename: String) -> String { "pubky://\(owner)/pub/social/v1/files/\(filename)" }

    private func makeRepository(_ responder: @escaping @Sendable (URLRequest) -> FakeHTTPClient.Response) -> (NexusRepository, FakeHTTPClient) {
        let http = FakeHTTPClient(responder)
        return (NexusRepository(client: NexusClient(http: http), endpoints: endpoints, cache: .inMemoryOnly()), http)
    }

    @Test func aV1ImageIsSynthesisedFromItsURI() throws {
        let file = try #require(NexusFileDetails.v1Media(uri: v1("\(hash).png")))
        #expect(file.id == "\(owner):\(hash)")
        #expect(file.src == v1("\(hash).png"))
        #expect(file.uri == v1("\(hash).png"))
        #expect(file.ownerID == owner)
        #expect(file.contentType == "image/png")
        #expect(file.name == "\(hash).png")
        #expect(file.size == 0)
        #expect(file.createdAt == 0)
        #expect(file.indexedAt == 0)
        #expect(file.urls == NexusFileURLs(main: "\(owner)/\(hash).png/main", feed: "\(owner)/\(hash).png/feed", small: "\(owner)/\(hash).png/small"))
        #expect(file.isImage)
    }

    @Test func aV1VideoHasOnlyItsMainVariant() throws {
        let file = try #require(NexusFileDetails.v1Media(uri: v1("\(hash).mp4")))
        #expect(file.contentType == "video/mp4")
        #expect(file.urls == NexusFileURLs(main: "\(owner)/\(hash).mp4/main", feed: nil, small: nil), "v1 video feed and small answer 400")
    }

    @Test func onlyV1PublicMediaTheDataModelAcceptsIsSynthesised() {
        #expect(NexusFileDetails.v1Media(uri: "pubky://\(owner)/priv/social/v1/files/\(hash).png") == nil, "private")
        #expect(NexusFileDetails.v1Media(uri: v1(hash)) == nil, "no extension")
        #expect(NexusFileDetails.v1Media(uri: v1("not-a-hash.png")) == nil)
        #expect(NexusFileDetails.v1Media(uri: NexusFixtures.fileURI) == nil, "a 0.x file")
    }

    @Test func fileURLPicksTheV1RouteForAFilenameWithAnExtension() {
        #expect(endpoints.fileURL(relativePath: "owner/\(hash).png/feed").absoluteString == "https://nexus.pubky.app/v1/static/files/owner/\(hash).png/feed")
        #expect(endpoints.fileURL(relativePath: "owner/\(hash).mp4/main").absoluteString == "https://nexus.pubky.app/v1/static/files/owner/\(hash).mp4/main")
        #expect(endpoints.fileURL(relativePath: "owner/file/feed").absoluteString == "https://nexus.pubky.app/static/files/owner/file/feed", "a 0.x id has no dot")
        #expect(endpoints.v1StaticURL.absoluteString == "https://nexus.pubky.app/v1/static")
    }

    @Test func theV1BaseDropsOnlyATrailingStatic() {
        func v1Base(cdn: String) -> String {
            let production = AppConfiguration.production
            let configuration = AppConfiguration(
                nexusURL: production.nexusURL, cdnURL: URL(string: cdn)!, webURL: production.webURL, appHosts: production.appHosts,
                moderationID: production.moderationID, moderatedTags: production.moderatedTags, homegateURL: production.homegateURL,
                homeserver: production.homeserver, authClientID: production.authClientID, authRelay: production.authRelay
            )
            return NexusEndpoints(configuration: configuration).v1StaticURL.absoluteString
        }
        #expect(v1Base(cdn: "https://cdn.example/static/") == "https://cdn.example/v1/static")
        #expect(v1Base(cdn: "https://cdn.example") == "https://cdn.example/v1/static")
        #expect(v1Base(cdn: "https://cdn.example/files") == "https://cdn.example/files/v1/static")
    }

    @Test func theCacheFormatDropsBuildEightPagesWithoutV1Media() {
        #expect(NexusCache.format >= 3, "3: v1 attachments are synthesised; a build-8 page cached them as missing")
    }

    @Test func sizeLabelIsNilForAnUnknownSize() throws {
        #expect(try #require(NexusFileDetails.v1Media(uri: v1("\(hash).pdf"))).sizeLabel == nil)
        let decoded = try JSONDecoder().decode(NexusFileDetails.self, from: NexusFixtures.data(NexusFixtures.fileJSON()))
        #expect(decoded.sizeLabel == ByteCountFormatter.string(fromByteCount: 563_263, countStyle: .file), "a 0.x file keeps its label")
    }

    @Test func bootstrapSynthesisesV1AttachmentsItHasNoFilesFor() async throws {
        let image = v1("\(hash).jpg")
        let refused = "pubky://\(owner)/priv/social/v1/files/\(hash).png"
        let post = String(decoding: NexusFixtures.data(NexusFixtures.postJSON(id: "0035Q4D3H1SF0", content: "v1", indexedAt: 1, kind: "image", attachments: [image, refused])), as: UTF8.self)
        let user = String(decoding: NexusFixtures.data(NexusFixtures.userJSON(id: owner, name: "Fixture Author")), as: UTF8.self)
        let body = #"{"users":[\#(user)],"posts":[\#(post)],"files":[],"ids":{"stream":["\#(owner):0035Q4D3H1SF0"],"influencers":[],"recommended":[],"hot_tags":[]},"indexed":true}"#
        let (repo, _) = makeRepository { _ in .http(status: 200, body: Data(body.utf8)) }

        let page = try await repo.fetchTimeline(FeedFilter(reach: .following), viewer: SDKFixtures.pubky, useBootstrap: true)
        let attachments = try #require(page.posts.first?.attachments)
        #expect(attachments.map(\.uri) == [image], "the refused /priv/ URI is dropped")
        #expect(attachments.first?.contentType == "image/jpeg")
    }

    @Test func hydrationAsksFilesByIDsForZeroXURIsOnly() async throws {
        let image = v1("\(hash).png")
        let posts = NexusFixtures.data([
            NexusFixtures.postJSON(id: "0035Q4D3H1SF0", content: "v1", indexedAt: 2, kind: "image", attachments: [image]),
            NexusFixtures.postJSON(id: "0035Q4D3H1SF1", content: "0.x", indexedAt: 1, kind: "image", attachments: [NexusFixtures.fileURI]),
        ])
        let users = NexusFixtures.data([NexusFixtures.userJSON(id: owner, name: "Fixture Author")])
        let files = NexusFixtures.data([NexusFixtures.fileJSON()])
        let (repo, http) = makeRepository { request in
            let path = request.url?.path ?? ""
            if path.hasSuffix("/v1/stream/posts") { return .http(status: 200, body: posts) }
            if path.hasSuffix("/v1/stream/users/by_ids") { return .http(status: 200, body: users) }
            if path.hasSuffix("/v0/files/by_ids") { return .http(status: 200, body: files) }
            return .http(status: 404, body: Data())
        }

        let page = try await repo.fetchTimeline(FeedFilter(reach: .all), viewer: SDKFixtures.pubky, useBootstrap: false)
        #expect(page.posts.map { $0.attachments.map(\.uri) } == [[image], [NexusFixtures.fileURI]])
        #expect(page.posts[0].attachments.first?.urls.feed == "\(owner)/\(hash).png/feed")
        let fileRequests = http.requests.filter { $0.url?.path.hasSuffix("/v0/files/by_ids") == true }
        #expect(fileRequests.count == 1)
        let sent = try JSONSerialization.jsonObject(with: try #require(fileRequests.first?.httpBody)) as? [String: [String]]
        #expect(sent?["uris"] == [NexusFixtures.fileURI], "the v1 URI is never sent")
    }

    @Test func aPageOfV1MediaOnlySendsNoFilesRequest() async throws {
        let posts = NexusFixtures.data([NexusFixtures.postJSON(id: "0035Q4D3H1SF0", content: "v1", indexedAt: 2, kind: "video", attachments: [v1("\(hash).mp4")])])
        let users = NexusFixtures.data([NexusFixtures.userJSON(id: owner, name: "Fixture Author")])
        let (repo, http) = makeRepository { request in
            let path = request.url?.path ?? ""
            if path.hasSuffix("/v1/stream/posts") { return .http(status: 200, body: posts) }
            if path.hasSuffix("/v1/stream/users/by_ids") { return .http(status: 200, body: users) }
            return .http(status: 404, body: Data())
        }

        let page = try await repo.fetchTimeline(FeedFilter(reach: .all), viewer: SDKFixtures.pubky, useBootstrap: false)
        #expect(page.posts.first?.attachments.first?.contentType == "video/mp4")
        #expect(!http.requests.contains { $0.url?.path.hasSuffix("/v0/files/by_ids") == true })
    }
}
