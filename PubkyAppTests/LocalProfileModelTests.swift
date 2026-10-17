import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let other = NexusFixtures.author

private func details(_ id: String, name: String = "Nexus Name", image: String? = nil) -> NexusUserDetails {
    NexusUserDetails(id: id, name: name, bio: "from Nexus", image: image, links: [.init(title: "old", url: "https://old.example/")], status: "🌴 Vacationing", indexedAt: 1_757_000_000_000)
}

/// The JSON a save PUTs, built by specs as `EditProfileModel` builds it.
private func written(name: String = "Satoshi", bio: String = "", image: String? = nil, links: [SpecsUserLink] = []) throws -> String {
    try SocialWriteService(sdk: FakePubkySDKClient(), store: InMemorySessionStore(), pubky: viewer)
        .profileObject(name: name, bio: bio, image: image, links: links, status: nil).json
}

/// A model over an in-memory cache, and files standing in for uploaded avatars.
@MainActor
private struct Rig {
    let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    let directory = FileManager.default.temporaryDirectory.appending(path: "LocalProfileModelTests-\(UUID().uuidString)", directoryHint: .isDirectory)
    let model: LocalProfileModel

    init() {
        model = LocalProfileModel(viewer: viewer, repository: repository)
    }

    func avatarFile() throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appending(path: "\(UUID().uuidString).jpg")
        try Data([0xFF, 0xD8, 0xFF]).write(to: url)
        return url
    }

    static func exists(_ url: URL) -> Bool {
        FileManager.default.fileExists(atPath: url.path(percentEncoded: false))
    }
}

/// The profile the viewer saved this session (lean upload plan §1.3, §2; web local user row and `localFiles`).
@MainActor
struct LocalProfileModelTests {
    @Test func theEntryHoldsWhatSpecsWrote() async throws {
        let rig = Rig()
        #expect(rig.model.entry == nil)
        let json = try written(name: "  Satoshi  ", bio: " Bitcoin ", links: [SpecsUserLink(title: "WEBSITE", url: "https://example.com")])
        await rig.model.record(json: json, avatar: .unchanged)

        let entry = try #require(rig.model.entry)
        #expect(entry.name == "Satoshi" && entry.bio == "Bitcoin", "trimmed by specs")
        #expect(entry.links == [NexusUserDetails.Link(title: "WEBSITE", url: "https://example.com/")], "the URL as specs normalised it")
        #expect(entry.image == nil && entry.avatar == .unchanged)
    }

    @Test func aSecondSaveReplacesTheEntryAndDeletesTheOldFile() async throws {
        let rig = Rig()
        let first = try rig.avatarFile()
        await rig.model.record(json: try written(name: "First", image: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"), avatar: .replaced(first))
        let second = try rig.avatarFile()
        await rig.model.record(json: try written(name: "Second", image: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF1"), avatar: .replaced(second))

        #expect(rig.model.entry?.name == "Second")
        #expect(rig.model.entry?.avatar == .replaced(second))
        #expect(!Rig.exists(first), "the replaced file is deleted")
        #expect(Rig.exists(second))

        await rig.model.record(json: try written(name: "Third"), avatar: .deleted)
        #expect(rig.model.entry?.avatar == .deleted && rig.model.entry?.image == nil)
        #expect(!Rig.exists(second), "a deletion drops the file too")
    }

    @Test func anUnchangedAvatarKeepsThePreviousEntrysPicture() async throws {
        let rig = Rig()
        let file = try rig.avatarFile()
        let image = "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"
        await rig.model.record(json: try written(name: "First", image: image), avatar: .replaced(file))
        await rig.model.record(json: try written(name: "Second", image: image), avatar: .unchanged)

        #expect(rig.model.entry?.name == "Second")
        #expect(rig.model.entry?.avatar == .replaced(file), "still the new picture")
        #expect(Rig.exists(file))
    }

    @Test func anUnchangedAvatarWithAnotherImageDropsThePreviousPicture() async throws {
        let rig = Rig()
        let file = try rig.avatarFile()
        await rig.model.record(json: try written(name: "First", image: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"), avatar: .replaced(file))
        // The save left the avatar alone, and the homeserver had a picture set on another client since.
        let elsewhere = "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF1"
        await rig.model.record(json: try written(name: "Second", image: elsewhere), avatar: .unchanged)

        #expect(rig.model.entry?.image == elsewhere)
        #expect(rig.model.entry?.avatar == .unchanged, "Nexus's copy of the other picture, not this session's file")
        #expect(!Rig.exists(file), "the file is no longer shown")
    }

    @Test func detailsChangesOnlyTheViewer() async throws {
        let rig = Rig()
        let untouched = details(viewer)
        #expect(rig.model.details(untouched) == untouched, "no entry yet")

        let image = "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"
        await rig.model.record(json: try written(name: "Saved", bio: "New bio", image: image, links: [SpecsUserLink(title: "X (TWITTER)", url: "https://x.com/satoshi")]), avatar: .unchanged)
        let overlaid = rig.model.details(details(viewer))
        #expect(overlaid.name == "Saved" && overlaid.bio == "New bio" && overlaid.image == image)
        #expect(overlaid.links == [NexusUserDetails.Link(title: "X (TWITTER)", url: "https://x.com/satoshi")])
        #expect(overlaid.status == "🌴 Vacationing" && overlaid.indexedAt == 1_757_000_000_000, "Nexus's status and version stay")

        let someoneElse = details(other)
        #expect(rig.model.details(someoneElse) == someoneElse)
        #expect(rig.model.avatar(for: other) == nil && rig.model.avatar(for: nil) == nil)
        #expect(rig.model.avatar(for: viewer) == .unchanged)
    }

    @Test func recordingDropsTheViewersUserCacheEntries() async throws {
        let rig = Rig()
        let cache = rig.repository.cache
        let user = try JSONDecoder().decode(NexusUser.self, from: NexusFixtures.data(NexusFixtures.userJSON(id: viewer, name: "Cached")))
        await cache.write(user, key: NexusRepository.Key.userView(viewer, viewer: viewer))
        await cache.write(user.details, key: NexusRepository.Key.user(viewer))
        await cache.write(user, key: NexusRepository.Key.userView(other, viewer: viewer))

        await rig.model.record(json: try written(), avatar: .unchanged)
        #expect(await cache.read(NexusUser.self, key: NexusRepository.Key.userView(viewer, viewer: viewer)) == nil)
        #expect(await cache.read(NexusUserDetails.self, key: NexusRepository.Key.user(viewer)) == nil)
        #expect(await cache.read(NexusUser.self, key: NexusRepository.Key.userView(other, viewer: viewer)) != nil, "only the viewer's")
    }

    @Test func unreadableJSONLeavesTheEntryButStillDropsTheCache() async throws {
        let rig = Rig()
        let user = try JSONDecoder().decode(NexusUser.self, from: NexusFixtures.data(NexusFixtures.userJSON(id: viewer, name: "Cached")))
        await rig.repository.cache.write(user, key: NexusRepository.Key.userView(viewer, viewer: viewer))
        await rig.repository.cache.write(user.details, key: NexusRepository.Key.user(viewer))
        await rig.model.record(json: "not json", avatar: .deleted)
        #expect(rig.model.entry == nil)
        #expect(await rig.repository.cache.read(NexusUser.self, key: NexusRepository.Key.userView(viewer, viewer: viewer)) == nil)
        #expect(await rig.repository.cache.read(NexusUserDetails.self, key: NexusRepository.Key.user(viewer)) == nil)
    }
}
