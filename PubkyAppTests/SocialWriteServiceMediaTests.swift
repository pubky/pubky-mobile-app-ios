import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let wellFormedSecret = SDKFixtures.wellFormedSessionSecret
private let jpegHeader = Data([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01])

/// The `SocialWriteService` members the upload pipeline and the profile save use.
struct SocialWriteServiceMediaTests {
    private let sdk = FakePubkySDKClient()

    private func service(_ store: InMemorySessionStore) -> SocialWriteService {
        SocialWriteService(sdk: sdk, store: store, pubky: viewer)
    }

    @Test func aPinnedServiceGoesOnWithTheKeychainGone() async throws {
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: wellFormedSecret))
        let pinned = try await service(store).pinned()
        try store.delete()  // the Keychain is gone (or locked) from here on

        try await pinned.put(url: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0", json: "{}")
        try await pinned.delete(url: "pubky://\(viewer)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER")
        #expect(sdk.writeCalls.map(\.method) == ["PUT", "DELETE"])

        await #expect(throws: SocialWriteError.notSignedIn) { try await service(store).put(url: "pubky://\(viewer)/pub/pubky.app/files/x", json: "{}") }
    }

    @Test func pinningWithoutASessionIsNotSignedIn() async {
        await #expect(throws: SocialWriteError.notSignedIn) { try await service(InMemorySessionStore()).pinned() }
        let other = InMemorySessionStore(initial: StoredSession(pubky: NexusFixtures.author, sessionSecret: "\(NexusFixtures.author):c"))
        await #expect(throws: SocialWriteError.notSignedIn) { try await service(other).pinned() }
    }

    /// A file of `bytes` in the temporary directory; the caller removes it.
    private func temporaryFile(_ bytes: Data) throws -> URL {
        let url = FileManager.default.temporaryDirectory.appending(path: "upload-test-\(UUID().uuidString).jpg")
        try bytes.write(to: url)
        return url
    }

    private let fileURI = "pubky://\(viewer)/pub/social/v1/files/F9YN1FRPBR0WHXM88VKZAQ49ER.jpg"

    @Test func aMediaFileGoesThroughTheHeldSessionAtItsOwnURL() async throws {
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: wellFormedSecret))
        let file = try temporaryFile(jpegHeader)
        defer { try? FileManager.default.removeItem(at: file) }

        #expect(try await service(store).putMediaFile(url: fileURI, fileURL: file) == .accepted(status: 200))
        #expect(sdk.filePutCalls.map(\.url) == [fileURI])
        #expect(sdk.filePutCalls.map(\.fileURL) == [file])
        #expect(sdk.writeCalls.isEmpty, "the bytes are not a text write")
    }

    @Test func aFailedMediaPutKeepsTheUploadErrorMapping() async throws {
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: wellFormedSecret))
        let file = try temporaryFile(jpegHeader)
        defer { try? FileManager.default.removeItem(at: file) }
        let cases: [(SessionCallError, BlobTransportError)] = [
            (.server(status: 507), .http(status: 507, contentType: nil, bodyPrefix: "")),
            (.forbidden, .http(status: 403, contentType: nil, bodyPrefix: "")),
            (.notFound, .http(status: 404, contentType: nil, bodyPrefix: "")),
            (.rateLimited, .http(status: 429, contentType: nil, bodyPrefix: "")),
            (.server(status: 300), .redirect(status: 300)),
            (.network, .transport(.networkConnectionLost)),
            (.recordUnresolved, .transport(.networkConnectionLost)),
            (.homeserverUnreachable, .transport(.networkConnectionLost)),
            (.unauthorized, .transport(.userAuthenticationRequired)),
            (.cancelled, .cancelled),
            (.authRejected, .http(status: 401, contentType: nil, bodyPrefix: "")),
            (.validation("bad path"), .invalidRequest),
        ]
        for (scripted, expected) in cases {
            sdk.scriptFilePuts([scripted])
            do {
                _ = try await service(store).putMediaFile(url: fileURI, fileURL: file)
                Issue.record("expected \(expected)")
            } catch {
                #expect(error == expected)
            }
        }
    }

    /// Only the SDK's "absent" (its answer for a 404 or a 410) may lead to a rollback; every failure is `.unknown`.
    @Test(arguments: [
        (Result<Bool, SessionCallError>.success(false), MediaFilePresence.absent),
        (.success(true), .present),
        (.failure(.server(status: 500)), .unknown),
        (.failure(.network), .unknown),
        (.failure(.recordUnresolved), .unknown),
        (.failure(.homeserverUnreachable), .unknown),
        (.failure(.unauthorized), .unknown),
        (.failure(.authRejected), .unknown),
        (.failure(.forbidden), .unknown),
        (.failure(.rateLimited), .unknown),
        (.failure(.notFound), .unknown),
        (.failure(.validation("bad path")), .unknown),
        (.failure(.cancelled), .unknown),
    ])
    func aHeadIsAbsentOnlyWhenTheSDKSaysSo(answer: Result<Bool, SessionCallError>, expected: MediaFilePresence) async throws {
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: wellFormedSecret))
        sdk.scriptFilePresences([answer])
        #expect(await service(store).mediaFilePresence(url: fileURI) == expected)
        #expect(sdk.filePresenceCalls == [fileURI], "one HEAD, at the file's own URL")
    }

    @Test func aHeadWithoutTheLoginItWasPinnedToIsUnknownAndSendsNothing() async throws {
        #expect(await service(InMemorySessionStore()).mediaFilePresence(url: fileURI) == .unknown, "no session")

        let holder = SessionHolder(installed: FakeAppSession(pubky: viewer, secret: wellFormedSecret, sdk: sdk))
        let pinned = try await SocialWriteService(sdk: sdk, holder: holder, pubky: viewer).pinned()
        await holder.drop()
        #expect(await pinned.mediaFilePresence(url: fileURI) == .unknown, "signed out")
        await holder.install(FakeAppSession(pubky: NexusFixtures.author, secret: "next", sdk: sdk))
        #expect(await pinned.mediaFilePresence(url: fileURI) == .unknown, "another account")
        await holder.install(FakeAppSession(pubky: viewer, secret: "again", sdk: sdk))
        #expect(await pinned.mediaFilePresence(url: fileURI) == .unknown, "the same account, signed in again")
        #expect(sdk.filePresenceCalls.isEmpty, "the holder stops the HEAD before the session")
    }

    @Test func v1FileObjectComesFromTheSpecs() throws {
        let store = InMemorySessionStore()
        let file = try service(store).v1FileObject(data: jpegHeader, contentType: "image/jpeg")
        #expect(file.id == "F9YN1FRPBR0WHXM88VKZAQ49ER")
        #expect(file.filename == "F9YN1FRPBR0WHXM88VKZAQ49ER.jpg")
        #expect(file.url == "pubky://\(viewer)/pub/social/v1/files/F9YN1FRPBR0WHXM88VKZAQ49ER.jpg")
        #expect(file.contentHash == "en1QvxZeAcj2iEbn9VyJdl+DBW6rpwZ7xctPG3hDwqA=")
        #expect(sdk.writeCalls.isEmpty, "building writes nothing")

        #expect(throws: SocialWriteError.self) { try service(store).v1FileObject(data: Data(), contentType: "image/jpeg") }
    }

    @Test func aPostObjectCarriesItsAttachmentsInOrder() throws {
        let files = [
            "pubky://\(viewer)/pub/social/v1/files/F9YN1FRPBR0WHXM88VKZAQ49ER.jpg",
            "pubky://\(viewer)/pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.png",
        ]
        let attachments = files.map { V1Attachment(uri: $0, alt: nil, name: nil) }
        let object = try service(InMemorySessionStore()).postObject(content: "", kind: "image", parent: nil, attachments: attachments)
        let json = try #require(JSONSerialization.jsonObject(with: Data(object.json.utf8)) as? [String: Any])
        let decodedURIs = (json["attachments"] as? [[String: Any]])?.compactMap { $0["uri"] as? String }
        #expect(decodedURIs == files)
        #expect(json["kind"] as? String == "image")

        let none = try service(InMemorySessionStore()).postObject(content: "hi", kind: "note", parent: nil, attachments: [])
        let plain = try #require(JSONSerialization.jsonObject(with: Data(none.json.utf8)) as? [String: Any])
        #expect(plain["attachments"] == nil || (plain["attachments"] as? [Any])?.isEmpty == true, "an empty list writes no attachments")
    }

    // MARK: Profile

    @Test func aProfileWritesV1ProfileAndKeepsTheStatus() throws {
        let service = service(InMemorySessionStore())
        let bare = try service.profileObject(name: "Satoshi", bio: "", image: nil, links: [], status: nil)
        #expect(bare.url == "pubky://\(viewer)/pub/social/v1/profile.json")
        #expect(bare.url == SocialWriteService.profileURI(viewer))

        let away = try service.profileObject(name: "Satoshi", bio: "", image: nil, links: [], status: "🌴 Vacationing")
        #expect(away.json == #"{"name":"Satoshi","bio":null,"image":null,"links":[],"status":"🌴 Vacationing"}"#)
        let empty = try service.profileObject(name: "Satoshi", bio: "", image: "", links: [], status: "")
        #expect(empty.json == bare.json, "an empty status is left out (web `status || undefined`), and an empty image")
        #expect(sdk.writeCalls.isEmpty, "building writes nothing")
    }

    @Test func aProfileCarriesItsImageAndSpecsNormalisedLinks() throws {
        let image = "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"
        let object = try service(InMemorySessionStore()).profileObject(
            name: "  Satoshi  ", bio: " Bitcoin ", image: image,
            links: [SpecsUserLink(title: "WEBSITE", url: "https://example.com")], status: nil
        )
        let json = try #require(JSONSerialization.jsonObject(with: Data(object.json.utf8)) as? [String: Any])
        #expect(json["name"] as? String == "Satoshi" && json["bio"] as? String == "Bitcoin", "trimmed by specs")
        #expect(json["image"] as? String == image)
        let links = try #require(json["links"] as? [[String: String]])
        #expect(links == [["title": "WEBSITE", "url": "https://example.com"]], "specs validates the URL")

        #expect(throws: SocialWriteError.self) { try service(InMemorySessionStore()).profileObject(name: "ab", bio: "", image: nil, links: [], status: nil) }
    }

    @Test func deleteGoesThroughTheHeldSession() async throws {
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
