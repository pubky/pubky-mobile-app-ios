import CoreGraphics
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

/// Files standing in for picked photos: JPEGs written to a test directory.
struct ComposerTestFiles {
    let directory = FileManager.default.temporaryDirectory.appending(path: "ComposerTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    /// A small real JPEG, so a publish can prepare it.
    func jpeg() throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let context = CGContext(data: nil, width: 32, height: 24, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(red: 0.2, green: 0.6, blue: 0.9, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: 32, height: 24))
        let data = NSMutableData()
        let destination = try #require(CGImageDestinationCreateWithData(data as CFMutableData, UTType.jpeg.identifier as CFString, 1, nil), "ImageIO encodes JPEG")
        CGImageDestinationAddImage(destination, context.makeImage()!, nil)
        _ = CGImageDestinationFinalize(destination)
        let url = directory.appending(path: "picked-\(UUID().uuidString).jpg")
        try (data as Data).write(to: url)
        return url
    }

    static func exists(_ url: URL) -> Bool {
        FileManager.default.fileExists(atPath: url.path(percentEncoded: false))
    }
}

/// A `UserDefaults` suite of its own for a test's saved draft; `remove()` ends it.
struct ComposerDraftSuite {
    let name = "ComposerDraftTests.\(UUID().uuidString)"
    var store: UserDefaultsComposerDraftStore { UserDefaultsComposerDraftStore(suiteName: name) }
    func remove() { UserDefaults(suiteName: name)?.removePersistentDomain(forName: name) }
}

/// A composer over the fake SDK, a fake blob transport and the Nexus fixtures, the way `MainView` wires one: the
/// session secret is one `SessionCookie` accepts and the viewer's homeserver resolves, so photo posts upload. For the
/// tests of the article, edit and draft features (`ComposerModelTests` keeps its own, which is not shared).
@MainActor
struct ComposerTestRig {
    static let viewer = SDKFixtures.pubky

    let sdk = FakePubkySDKClient()
    let transport = FakeBlobTransport()
    let files = ComposerTestFiles()
    let localPosts: LocalPostsModel
    let editedPosts: EditedPostsModel
    let tagWrites: TagModel
    let mentions: MentionSearchModel
    let model: ComposerModel

    init(context: ComposeContext = .post, drafts: (any ComposerDraftStore)? = nil, draft: ComposerDraft? = nil) {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let store = InMemorySessionStore(initial: StoredSession(pubky: Self.viewer, sessionSecret: SDKFixtures.wellFormedSessionSecret))
        let social = SocialWriteService(sdk: sdk, store: store, pubky: Self.viewer)
        let media = MediaWriteService(
            writes: social,
            transport: transport,
            preparer: ImagePreparer(outputDirectory: files.directory.appending(path: "out", directoryHint: .isDirectory)),
            sleep: { _ in }
        )
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: Self.viewer)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        localPosts = LocalPostsModel(viewer: Self.viewer, repository: repository)
        // A fixed clock, later than the fixtures' posts, so an edit is judged the same on any day.
        editedPosts = EditedPostsModel(viewer: Self.viewer, repository: repository, now: { Date(timeIntervalSince1970: 1_800_000_000) })
        tagWrites = TagModel(service: social, repository: repository)
        mentions = MentionSearchModel(repository: repository, viewer: Self.viewer, debounce: .zero)
        model = ComposerModel(context: context, writes: PostWriteService(service: social), media: media, backgroundActivity: NoopBackgroundActivity(), localPosts: localPosts, mentions: mentions, tagWrites: tagWrites, editedPosts: editedPosts, drafts: drafts, draft: draft)
    }

    /// Adds one picked JPEG and waits until it is loaded.
    @discardableResult
    func attachPhoto() async throws -> URL {
        let url = try files.jpeg()
        model.addAttachments([{ url }])
        let loaded = await Self.settle { !model.isLoadingAttachments }
        #expect(loaded, "the picked photo loads")
        return url
    }

    /// Types `text` with the caret at its end, like the text view reports it.
    func type(_ text: String) {
        model.text = text
        model.selection = NSRange(location: text.utf16.count, length: 0)
    }

    /// Lets other work run until `condition` holds, without sleeping: the wait ends when the work does. `timeout` only
    /// bounds a test that would otherwise never end.
    static func settle(timeout: Duration = .seconds(30), _ condition: @MainActor () -> Bool) async -> Bool {
        let deadline = ContinuousClock.now.advanced(by: timeout)
        while !condition(), ContinuousClock.now < deadline { await Task.yield() }
        return condition()
    }

    var putCalls: [(method: String, url: String, content: String)] { sdk.writeCalls.filter { $0.method == "PUT" } }
    var postCalls: [(method: String, url: String, content: String)] { putCalls.filter { $0.url.contains("/posts/") } }
    var tagCalls: [(method: String, url: String, content: String)] { putCalls.filter { $0.url.contains("/tags/") } }
    var fileRecordCalls: [(method: String, url: String, content: String)] { putCalls.filter { $0.url.contains("/files/") } }
    var deleteCalls: [(method: String, url: String, content: String)] { sdk.writeCalls.filter { $0.method == "DELETE" } }

    /// The failure text the FFI gives for an HTTP status.
    static func ffiError(_ status: String) -> String {
        "Failed to put: Request failed: Server responded with an error: \(status) - x"
    }

    /// A post by another author, as the feed loaded it.
    static func feedPost(id: String = "0035Q4D3H1SF0", content: String = "Hello from the fixture feed", replies: Int = 2) throws -> TimelinePost {
        let object = NexusFixtures.postJSON(id: id, author: NexusFixtures.author, content: content, indexedAt: 1_789_530_927_344, replies: replies)
        return TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
    }

    /// One of the viewer's own posts, as a loaded list returns it.
    static func ownPost(id: String = "0035Q4D3H1SF0", content: String = "Original text", kind: String = "short", attachments: [String] = []) throws -> TimelinePost {
        let object = NexusFixtures.postJSON(id: id, author: viewer, content: content, indexedAt: 1_789_530_927_344, kind: kind, attachments: attachments)
        return TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: NexusFixtures.data(object)), author: nil, attachments: [])
    }

    /// The JSON a PUT carried.
    static func fields(_ json: String) throws -> [String: Any] {
        try #require(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
    }
}
