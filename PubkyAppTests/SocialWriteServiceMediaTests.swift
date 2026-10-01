import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
/// A secret `SessionCookie` accepts: `<owner>:<cookie>`.
private let wellFormedSecret = "\(SDKFixtures.pubky):fixture-cookie"
private let jpegHeader = Data([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01])

/// The `SocialWriteService` members the upload pipeline uses (lean upload plan, stage 2a).
struct SocialWriteServiceMediaTests {
    private let sdk = FakePubkySDKClient()

    private func service(_ store: InMemorySessionStore) -> SocialWriteService {
        SocialWriteService(sdk: sdk, store: store, pubky: viewer)
    }

    @Test func aPinnedServiceNeverReadsTheStoreAgain() async throws {
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: wellFormedSecret))
        let pinned = try service(store).pinned()
        try store.delete()  // the Keychain is gone (or locked) from here on

        try await pinned.put(url: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0", json: "{}")
        try await pinned.delete(url: "pubky://\(viewer)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER")
        #expect(try pinned.sessionCookie().owner == viewer)
        #expect(sdk.writeCalls.map(\.method) == ["PUT", "DELETE"])

        await #expect(throws: SocialWriteError.notSignedIn) { try await service(store).put(url: "pubky://\(viewer)/pub/pubky.app/files/x", json: "{}") }
    }

    @Test func pinningWithoutASessionIsNotSignedIn() {
        #expect(throws: SocialWriteError.notSignedIn) { try service(InMemorySessionStore()).pinned() }
        let other = InMemorySessionStore(initial: StoredSession(pubky: NexusFixtures.author, sessionSecret: "\(NexusFixtures.author):c"))
        #expect(throws: SocialWriteError.notSignedIn) { try service(other).pinned() }
    }

    @Test func theCookieIsBuiltOnlyFromAWellFormedSecret() throws {
        let good = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: wellFormedSecret))
        #expect(try service(good).sessionCookie().owner == viewer)

        let malformed = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
        #expect(throws: SocialWriteError.notSignedIn) { try service(malformed).sessionCookie() }
        #expect(throws: SocialWriteError.notSignedIn) { try service(InMemorySessionStore()).sessionCookie() }
    }

    @Test func blobAndFileObjectsComeFromTheSpecs() throws {
        let store = InMemorySessionStore()
        let blob = try service(store).blobObject(data: jpegHeader)
        #expect(blob.id == "F9YN1FRPBR0WHXM88VKZAQ49ER")
        #expect(blob.url == "pubky://\(viewer)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER")
        #expect(blob.contentHash == "en1QvxZeAcj2iEbn9VyJdl+DBW6rpwZ7xctPG3hDwqA=")

        let file = try service(store).fileObject(name: "photo.jpg", src: blob.url, contentType: "image/jpeg", size: jpegHeader.count)
        #expect(file.url == "pubky://\(viewer)/pub/pubky.app/files/\(file.id)")
        let json = try #require(JSONSerialization.jsonObject(with: Data(file.json.utf8)) as? [String: Any])
        #expect(json["src"] as? String == blob.url)
        #expect(json["content_type"] as? String == "image/jpeg")
        #expect((json["size"] as? NSNumber)?.intValue == jpegHeader.count)
        #expect(sdk.writeCalls.isEmpty, "building writes nothing")

        #expect(throws: SocialWriteError.self) { try service(store).blobObject(data: Data()) }
        #expect(throws: SocialWriteError.self) { try service(store).fileObject(name: "a.heic", src: blob.url, contentType: "image/heic", size: 12) }
    }

    @Test func aPostObjectCarriesItsAttachmentsInOrder() throws {
        let files = ["pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0", "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF1"]
        let object = try service(InMemorySessionStore()).postObject(content: "", kind: "image", parent: nil, attachments: files)
        let json = try #require(JSONSerialization.jsonObject(with: Data(object.json.utf8)) as? [String: Any])
        #expect(json["attachments"] as? [String] == files)
        #expect(json["kind"] as? String == "image")

        let none = try service(InMemorySessionStore()).postObject(content: "hi", kind: "short", parent: nil, attachments: [])
        let plain = try #require(JSONSerialization.jsonObject(with: Data(none.json.utf8)) as? [String: Any])
        #expect(plain["attachments"] == nil || plain["attachments"] is NSNull, "an empty list writes none")
    }

    @Test func deleteGoesThroughTheSDKWithTheSession() async throws {
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: wellFormedSecret))
        let url = "pubky://\(viewer)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER"
        try await service(store).delete(url: url)
        #expect(sdk.writeCalls.map(\.method) == ["DELETE"])
        #expect(sdk.writeCalls.map(\.url) == [url])

        sdk.setWriteFailure("Failed to delete: Request failed: Server responded with an error: 404 Not Found - Not Found")
        do {
            try await service(store).delete(url: url)
            Issue.record("expected a failure")
        } catch {
            #expect(error.httpStatus == 404)
        }
    }
}
