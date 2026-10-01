import CoreGraphics
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

private let viewer = SDKFixtures.pubky

/// The viewer as Nexus has them in the fixtures: one link (`bitcoin.org`), no avatar, status "🌴 Vacationing". `links`
/// replaces the saved links when given.
private func fixtureUser(name: String = "Satoshi", links: [[String: String]]? = nil, image: String? = nil) throws -> NexusUser {
    var object = NexusFixtures.userJSON(id: viewer, name: name, image: image)
    if let links, var details = object["details"] as? [String: Any] {
        details["links"] = links
        object["details"] = details
    }
    return try JSONDecoder().decode(NexusUser.self, from: NexusFixtures.data(object))
}

/// A form over the fixture Nexus, counting its requests. Crops go to a scratch directory of its own: the test host
/// empties the app's at launch.
@MainActor
private struct Rig {
    let http = FakeHTTPClient(NexusFixtures.responder())
    let directory = FileManager.default.temporaryDirectory.appending(path: "EditProfileModelTests-\(UUID().uuidString)", directoryHint: .isDirectory)
    let repository: NexusRepository
    let model: EditProfileModel

    init() {
        repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        model = EditProfileModel(viewer: viewer, nexus: repository, scratch: MediaScratch(directory: directory.appending(path: "scratch", directoryHint: .isDirectory)))
    }

    /// A picked file: a JPEG of `width`×`height`, as `PickedImageFile` leaves one.
    func pickedJPEG(width: Int = 400, height: Int = 300) throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(red: 0.2, green: 0.6, blue: 0.9, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        let data = NSMutableData()
        let destination = try #require(CGImageDestinationCreateWithData(data as CFMutableData, UTType.jpeg.identifier as CFString, 1, nil))
        CGImageDestinationAddImage(destination, context.makeImage()!, nil)
        _ = CGImageDestinationFinalize(destination)
        let url = directory.appending(path: "picked-\(UUID().uuidString).jpeg")
        try (data as Data).write(to: url)
        return url
    }

    /// A picked file that is not an image.
    func pickedText() throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appending(path: "picked-\(UUID().uuidString).jpeg")
        try Data("not an image".utf8).write(to: url)
        return url
    }

    /// Picks `file` and, when it decodes, crops its centred square.
    func pickAndCrop(_ file: URL) async {
        await model.pickAvatar { file }
        guard let source = model.pendingCrop else { return }
        let side = min(source.image.width, source.image.height)
        await model.cropFinished(rect: CGRect(x: (source.image.width - side) / 2, y: (source.image.height - side) / 2, width: side, height: side))
    }

    func cache(_ user: NexusUser) async {
        await repository.cache.write(user, key: NexusRepository.Key.userView(viewer, viewer: viewer))
    }

    var userRequests: Int { http.requests.filter { $0.url?.path.contains("/v0/user/") == true }.count }
}

// MARK: - Seed

@MainActor
struct EditProfileModelTests {
    @Test func aCachedProfileSeedsTheFormWithoutAFetch() async throws {
        let rig = Rig()
        await rig.cache(try fixtureUser(name: "Cached Satoshi"))
        await rig.model.load()

        #expect(rig.model.phase == .loaded)
        #expect(rig.model.name == "Cached Satoshi" && rig.model.bio == "")
        #expect(rig.model.links == [ProfileFormRules.Link(label: "BITCOIN.ORG", url: "https://bitcoin.org")], "titles upper-cased")
        #expect(rig.model.seedStatus == "🌴 Vacationing" && rig.model.seedImage == nil, "kept for the write")
        #expect(rig.userRequests == 0, "the web fetches only on a local miss")
        #expect(rig.model.nameError == nil && rig.model.canSubmit, "a seed is not an edit")
    }

    @Test func nothingCachedMeansOneFetch() async throws {
        let rig = Rig()
        await rig.model.load()
        #expect(rig.model.phase == .loaded)
        #expect(rig.model.name == "Satoshi")
        #expect(rig.userRequests == 1)
    }

    @Test func aSecondLoadNeverSeedsOverEdits() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.name = "Edited"
        rig.model.setLinkURL("https://example.com", at: 0)
        await rig.model.load()
        #expect(rig.model.name == "Edited")
        #expect(rig.model.links.first?.url == "https://example.com")
        #expect(rig.userRequests == 1, "no second fetch")
    }

    @Test func aFailedFetchWithNothingCachedFailsAndCanBeRetried() async throws {
        let failing = FakeHTTPClient { _ in .failure }
        let model = EditProfileModel(viewer: viewer, nexus: NexusRepository(client: NexusClient(http: failing), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly()))
        await model.load()
        guard case .failed = model.phase else {
            Issue.record("expected a failure, got \(model.phase)")
            return
        }
        #expect(!model.canSubmit)
        await model.load()
        #expect(failing.requests.count == 1, "load() does not start over after a failure")
        await model.retry()
        #expect(failing.requests.count == 2, "the failure view's retry does")
    }

    // MARK: Validation

    @Test func theNameIsCheckedOnEveryChange() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.name = "ab"
        #expect(rig.model.nameError == "Name must be at least 3 characters" && !rig.model.canSubmit)
        rig.model.name = "[DELETED]"
        #expect(rig.model.nameError == "This name is reserved")
        rig.model.name = "Satoshi N"
        #expect(rig.model.nameError == nil && rig.model.canSubmit)
    }

    @Test func theBioIsCheckedWhenNotEmpty() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.bio = String(repeating: "b", count: 161)
        #expect(rig.model.bioError == "Bio must be no more than 160 characters" && !rig.model.canSubmit)
        rig.model.bio = ""
        #expect(rig.model.bioError == nil && rig.model.canSubmit)
    }

    @Test func aLinkIsCheckedWithItsRowsLabel() async throws {
        let rig = Rig()
        await rig.model.load()
        #expect(rig.model.addLink(label: "Twitter", url: "https://x.com/someone"))
        rig.model.setLinkURL("@satoshi", at: 1)
        #expect(rig.model.linkErrors.isEmpty, "a handle in the TWITTER row is fine")
        rig.model.setLinkURL("@satoshi", at: 0)
        #expect(rig.model.linkErrors == [0: "Invalid URL"], "not in BITCOIN.ORG")
        #expect(!rig.model.canSubmit)
        rig.model.setLinkURL("", at: 0)
        #expect(rig.model.linkErrors.isEmpty, "an empty row is fine")
    }

    @Test func deletingALinkClearsEveryLinkError() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.addLink(label: "Blog", url: "https://blog.example")
        rig.model.setLinkURL("not a url", at: 0)
        rig.model.setLinkURL("also not", at: 1)
        #expect(rig.model.linkErrors.count == 2)
        rig.model.removeLink(at: 1)
        #expect(rig.model.links.count == 1)
        #expect(rig.model.linkErrors.isEmpty, "web handleDeleteLink clears them all")
    }

    @Test func addLinkAppendsTrimmedUntilFive() async throws {
        let rig = Rig()
        await rig.model.load()
        #expect(rig.model.addLink(label: " Twitter ", url: " https://x.com/satoshi "))
        #expect(rig.model.links.last == ProfileFormRules.Link(label: "Twitter", url: "https://x.com/satoshi"))
        #expect(!rig.model.addLink(label: "My Site", url: "https://example.com"), "the dialog's rules")
        #expect(!rig.model.addLink(label: "Site", url: "example.com"))
        for index in 0..<3 { rig.model.addLink(label: "Link\(index)", url: "https://example.com/\(index)") }
        #expect(rig.model.links.count == 5)
        #expect(!rig.model.canAddLink, "the button is gone at 5")
        #expect(!rig.model.addLink(label: "Sixth", url: "https://example.com/6"))
    }

    // MARK: Submit validation

    @Test func theFullValidationReturnsWhatASaveWrites() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.name = "  Satoshi  "
        rig.model.bio = " Bitcoin "
        rig.model.addLink(label: "Twitter", url: "https://x.com/old")
        rig.model.setLinkURL("@satoshi", at: 1)
        rig.model.setLinkURL("", at: 0)

        let draft = try #require(rig.model.validatedDraft())
        #expect(draft.name == "Satoshi" && draft.bio == "Bitcoin")
        #expect(draft.links == [ProfileFormRules.Link(label: "Twitter", url: "https://x.com/satoshi")], "the empty row is dropped")
    }

    @Test func theFullValidationPutsALinkErrorUnderItsOwnRow() async throws {
        // A link saved elsewhere that the form's rules refuse: seeded rows are not checked until a submit.
        let rig = Rig()
        await rig.cache(try fixtureUser(links: [["title": "site", "url": "https://a.example"], ["title": "files", "url": "ftp://files.example"]]))
        await rig.model.load()
        rig.model.setLinkURL("", at: 0)
        #expect(rig.model.linkErrors.isEmpty && rig.model.canSubmit)

        #expect(rig.model.validatedDraft() == nil)
        #expect(rig.model.linkErrors == [1: "Invalid URL"], "under the FILES row (the web's validator would count only the non-empty rows and show it under row 0)")
    }

    @Test func theFullValidationChecksTheNameToo() async throws {
        let rig = Rig()
        await rig.cache(try fixtureUser(name: "ab"))
        await rig.model.load()
        #expect(rig.model.nameError == nil, "a seed is not checked")
        #expect(rig.model.validatedDraft() == nil)
        #expect(rig.model.nameError == "Name must be at least 3 characters")
    }

    @Test func theSubmitGate() async throws {
        let rig = Rig()
        #expect(!rig.model.canSubmit, "nothing seeded: no name")
        await rig.model.load()
        #expect(rig.model.canSubmit)
        rig.model.name = "  ab  "
        #expect(!rig.model.canSubmit)
        rig.model.name = "abc"
        #expect(rig.model.canSubmit)
    }

    // MARK: Avatar

    private static func exists(_ url: URL) -> Bool {
        FileManager.default.fileExists(atPath: url.path(percentEncoded: false))
    }

    @Test func theSeedsAvatarIsTheCDNOneOrNone() async throws {
        let none = Rig()
        await none.model.load()
        #expect(none.model.avatar == .unchanged(nil) && !none.model.hasAvatarPreview, "the fixture has no avatar: Choose file")

        let rig = Rig()
        await rig.cache(try fixtureUser(image: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"))
        await rig.model.load()
        #expect(rig.model.avatar == .unchanged(rig.repository.endpoints.avatarURL(pubky: viewer, indexedAt: 1_757_000_000_000)))
        #expect(rig.model.hasAvatarPreview, "Delete")
        #expect(rig.model.seedImage == "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0")
    }

    @Test func anUndecodablePickSetsTheErrorAndAGoodPickAndCropClearIt() async throws {
        let rig = Rig()
        await rig.model.load()
        let text = try rig.pickedText()
        await rig.model.pickAvatar { text }
        #expect(rig.model.avatarError == "Avatar must be an image file")
        #expect(rig.model.pendingCrop == nil && !rig.model.canSubmit)
        #expect(!Self.exists(text), "deleted")

        let jpeg = try rig.pickedJPEG()
        await rig.model.pickAvatar { jpeg }
        #expect(rig.model.avatarError == nil, "a new pick clears it")
        #expect(rig.model.pendingCrop?.family == .jpeg)
        #expect(!Self.exists(jpeg), "the picked original is gone once downsampled")

        await rig.model.cropFinished(rect: CGRect(x: 50, y: 0, width: 300, height: 300))
        guard case .picked(let file) = rig.model.avatar else {
            Issue.record("expected a picked avatar, got \(rig.model.avatar)")
            return
        }
        #expect(Self.exists(file) && file.pathExtension == "jpg")
        #expect(rig.model.pendingCrop == nil && rig.model.avatarError == nil)
        #expect(rig.model.canSubmit && rig.model.hasAvatarPreview)
    }

    @Test func deleteAfterAnUndecodablePickClearsTheError() async throws {
        let rig = Rig()
        await rig.model.load()
        let text = try rig.pickedText()
        await rig.model.pickAvatar { text }
        #expect(rig.model.avatarError != nil)
        rig.model.deleteAvatar()
        #expect(rig.model.avatarError == nil && rig.model.canSubmit)
        #expect(rig.model.avatar == .deleted && !rig.model.hasAvatarPreview)
    }

    @Test func cancellingACropKeepsThePreviousPick() async throws {
        let rig = Rig()
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        guard case .picked(let first) = rig.model.avatar else {
            Issue.record("expected a picked avatar")
            return
        }
        let second = try rig.pickedJPEG(width: 640, height: 480)
        await rig.model.pickAvatar { second }
        #expect(rig.model.pendingCrop != nil)
        rig.model.cropCancelled()
        #expect(rig.model.pendingCrop == nil)
        #expect(rig.model.avatar == .picked(first), "the form keeps the first pick")
        #expect(Self.exists(first))
    }

    @Test func aNewCropReplacesAndDeletesThePreviousPick() async throws {
        let rig = Rig()
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        guard case .picked(let first) = rig.model.avatar else {
            Issue.record("expected a picked avatar")
            return
        }
        await rig.pickAndCrop(try rig.pickedJPEG(width: 640, height: 480))
        guard case .picked(let second) = rig.model.avatar else {
            Issue.record("expected a picked avatar")
            return
        }
        #expect(second != first)
        #expect(!Self.exists(first), "replaced: deleted")

        rig.model.deleteAvatar()
        #expect(!Self.exists(second), "Delete deletes the picked file")
        #expect(rig.model.avatar == .deleted)
    }

    @Test func aLoadThatFailsChangesNothing() async throws {
        let rig = Rig()
        await rig.model.load()
        await rig.model.pickAvatar { nil }
        #expect(rig.model.avatar == .unchanged(nil) && rig.model.pendingCrop == nil && rig.model.avatarError == nil)
    }
}
