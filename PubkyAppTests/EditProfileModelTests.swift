import CoreGraphics
import Foundation
import ImageIO
import os
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

private let viewer = SDKFixtures.pubky

/// The viewer as Nexus has them in the fixtures: one link (`bitcoin.org`), no avatar, status "🌴 Vacationing". `links`
/// and `status` replace the fixture's when given.
private func fixtureUser(name: String = "Satoshi", links: [[String: String]]? = nil, image: String? = nil, status: String? = nil) throws -> NexusUser {
    var object = NexusFixtures.userJSON(id: viewer, name: name, image: image)
    if var details = object["details"] as? [String: Any] {
        if let links { details["links"] = links }
        if let status { details["status"] = status }
        object["details"] = details
    }
    return try JSONDecoder().decode(NexusUser.self, from: NexusFixtures.data(object))
}

/// The cache's clock, moved by hand to make an entry stale.
private final class TestClock: Sendable {
    private let time = OSAllocatedUnfairLock(initialState: Date(timeIntervalSince1970: 1_800_000_000))
    var now: Date { time.withLock { $0 } }
    func advance(_ seconds: TimeInterval) { time.withLock { $0 = $0.addingTimeInterval(seconds) } }

    /// Past `NexusPolicy.userTTL`: a cached user is stale from here.
    func passUserTTL() { advance(Double(NexusPolicy.userTTL.components.seconds) + 1) }
}

/// The session store, counting its reads (the wiring reads it once; a save holds the session and never reads it).
private final class CountingSessionStore: SessionStore {
    private let inner: InMemorySessionStore
    private let reads = OSAllocatedUnfairLock(initialState: 0)

    init(_ session: StoredSession?) {
        inner = InMemorySessionStore(initial: session)
    }

    var readCount: Int { reads.withLock { $0 } }

    func read() throws(SessionStoreError) -> SessionRecord? {
        reads.withLock { $0 += 1 }
        return try inner.read()
    }

    func write(_ session: StoredSession) throws(SessionStoreError) { try inner.write(session) }
    func delete() throws(SessionStoreError) { try inner.delete() }
}

/// A background activity whose time the test runs out by hand, as iOS does.
@MainActor
private final class ManualBackgroundActivity: BackgroundActivity {
    private(set) var begun: [String] = []
    private(set) var ended: [BackgroundActivityToken] = []
    private var expirations: [Int: @MainActor () -> Void] = [:]

    func begin(name: String, expiration: @escaping @MainActor () -> Void) -> BackgroundActivityToken? {
        begun.append(name)
        let token = BackgroundActivityToken(rawValue: begun.count)
        expirations[token.rawValue] = expiration
        return token
    }

    func end(_ token: BackgroundActivityToken) {
        ended.append(token)
        expirations[token.rawValue] = nil
    }

    func expire() {
        let pending = Array(expirations.values)
        pending.forEach { $0() }
    }
}

/// What `onFinish` reported.
@MainActor
private final class Outcomes {
    var list: [ProfileSaveOutcome] = []
}

/// A form over the fixture Nexus (counting its requests), a fake homeserver with the viewer's `profile.json` (as Nexus
/// has them) and a blob transport, and a session. Crops and sanitized files go to a directory of
/// its own: the test host empties the app's scratch at launch.
@MainActor
private struct Rig {
    let http: FakeHTTPClient
    let clock: TestClock
    let sdk = FakePubkySDKClient()
    let transport = FakeBlobTransport()
    let activity = ManualBackgroundActivity()
    let outcomes = Outcomes()
    let store: CountingSessionStore
    let directory = FileManager.default.temporaryDirectory.appending(path: "EditProfileModelTests-\(UUID().uuidString)", directoryHint: .isDirectory)
    let repository: NexusRepository
    let localProfile: LocalProfileModel
    let model: EditProfileModel

    /// `mode: .create` is a form for an account with no `profile.json` yet: pass `profileJSON: nil` with it.
    init(
        signedIn: Bool = true,
        http: FakeHTTPClient = FakeHTTPClient(NexusFixtures.responder()),
        mode: EditProfileModel.Mode = .edit,
        profileJSON: String? = SDKFixtures.profileJSON
    ) {
        self.http = http
        let clock = TestClock()
        self.clock = clock
        let store = CountingSessionStore(signedIn ? StoredSession(pubky: viewer, sessionSecret: SDKFixtures.wellFormedSessionSecret) : nil)
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly(now: { clock.now }))
        let localProfile = LocalProfileModel(viewer: viewer, repository: repository)
        self.store = store
        self.repository = repository
        self.localProfile = localProfile
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: viewer)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        sdk.setPublicFile(profileJSON, at: Self.profileURI)
        model = Self.form(sdk: sdk, store: store, transport: transport, activity: activity, outcomes: outcomes, repository: repository, localProfile: localProfile, directory: directory, mode: mode)
    }

    /// Another form over the same session, Nexus and local profile (a second visit to the screen).
    func makeModel() -> EditProfileModel {
        Self.form(sdk: sdk, store: store, transport: transport, activity: activity, outcomes: outcomes, repository: repository, localProfile: localProfile, directory: directory, mode: .edit)
    }

    private static func form(
        sdk: FakePubkySDKClient,
        store: CountingSessionStore,
        transport: FakeBlobTransport,
        activity: ManualBackgroundActivity,
        outcomes: Outcomes,
        repository: NexusRepository,
        localProfile: LocalProfileModel,
        directory: URL,
        mode: EditProfileModel.Mode
    ) -> EditProfileModel {
        let writes = SocialWriteService(sdk: sdk, store: store, pubky: viewer)
        let media = MediaWriteService(
            writes: writes,
            transport: transport,
            preparer: ImagePreparer(outputDirectory: directory.appending(path: "out", directoryHint: .isDirectory)),
            sleep: { _ in }
        )
        return EditProfileModel(
            viewer: viewer,
            nexus: repository,
            writes: writes,
            media: media,
            backgroundActivity: activity,
            localProfile: localProfile,
            scratch: MediaScratch(directory: directory.appending(path: "scratch", directoryHint: .isDirectory)),
            mode: mode,
            onFinish: { outcomes.list.append($0) }
        )
    }

    static let profileURI = SocialWriteService.profileURI(viewer)

    var profilePuts: [(method: String, url: String, content: String)] {
        sdk.writeCalls.filter { $0.method == "PUT" && $0.url == Self.profileURI }
    }

    /// Replaces the viewer's `profile.json` on the homeserver, as a save on another client does.
    func publish(
        name: String = "Satoshi",
        bio: String = "",
        image: String? = nil,
        links: [[String: String]] = [["title": "bitcoin.org", "url": "https://bitcoin.org"]],
        status: String? = "🌴 Vacationing"
    ) {
        var object: [String: Any] = ["name": name, "bio": bio, "links": links]
        if let image { object["image"] = image }
        if let status { object["status"] = status }
        sdk.setPublicFile(String(decoding: NexusFixtures.data(object), as: UTF8.self), at: Self.profileURI)
    }

    var uploadedFileURIs: [String] {
        transport.putCalls.compactMap(\.upload.v1Filename).map { "pubky://\(viewer)/pub/social/v1/files/\($0)" }
    }

    /// The body of the last profile PUT.
    func lastProfileJSON() throws -> [String: Any] {
        let put = try #require(profilePuts.last)
        return try #require(JSONSerialization.jsonObject(with: Data(put.content.utf8)) as? [String: Any])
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

    var userRequests: Int { http.requests.filter { $0.url?.path.contains("/v1/user/") == true }.count }

    /// The `PUT …/v1/ingest/<viewer>` requests Nexus saw.
    var ingestRequests: [URLRequest] {
        http.requests.filter { $0.httpMethod == "PUT" && $0.url?.path.hasSuffix("/v1/ingest/\(viewer)") == true }
    }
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
        #expect(rig.userRequests == 0, "the web fetches only on a local miss")
        #expect(rig.model.nameError == nil && rig.model.canSubmit, "a seed is not an edit")
    }

    @Test func aStaleCacheIsRefreshedBeforeTheSeed() async throws {
        let rig = Rig()
        await rig.cache(try fixtureUser(name: "Old Name", status: "Old status"))
        rig.clock.passUserTTL()
        await rig.model.load()

        #expect(rig.userRequests == 1, "stale: fetched first")
        #expect(rig.model.name == "Satoshi" && rig.model.seedDetails?.status == "🌴 Vacationing", "seeded from the fetch, once")
    }

    @Test func aStaleCacheIsTheFallbackWhenTheFetchFails() async throws {
        let rig = Rig(http: FakeHTTPClient { _ in .failure })
        await rig.cache(try fixtureUser(name: "Cached Name"))
        rig.clock.passUserTTL()
        await rig.model.load()
        #expect(rig.userRequests == 1)
        #expect(rig.model.phase == .loaded && rig.model.name == "Cached Name", "what is there, rather than nothing")
    }

    @Test func aStaleSeedStillShowsTheProfileSavedThisSession() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.name = "Saved Name"
        await rig.model.save()?.value
        // Nexus has not caught up: what it returns, cached or fetched, is the old profile.
        await rig.cache(try fixtureUser(name: "Old Name"))
        rig.clock.passUserTTL()
        let next = rig.makeModel()
        await next.load()
        #expect(next.name == "Saved Name")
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
        let model = Rig(http: failing).model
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

    /// A save sends what changed against the seed: a form that never seeded has nothing to compare with.
    @Test func aFormThatNeverSeededIsNotSaved() async throws {
        let rig = Rig(http: FakeHTTPClient { _ in .failure })
        await rig.model.load()
        guard case .failed = rig.model.phase else {
            Issue.record("expected a failure, got \(rig.model.phase)")
            return
        }
        rig.model.name = "Satoshi"
        #expect(rig.model.canSubmit, "a typed name alone passes the field checks")
        let task = rig.model.save()
        await task?.value
        #expect(task == nil, "nothing is saved before the form has its profile")
        #expect(rig.profilePuts.isEmpty, "no profile.json written")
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

    @Test func deletingARowKeepsTheIdentityOfTheRowsBelow() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.addLink(label: "Blog", url: "https://blog.example")
        rig.model.addLink(label: "Shop", url: "https://shop.example")
        let below = rig.model.links[1...].map(\.id)
        rig.model.removeLink(at: 0)
        #expect(rig.model.links.map(\.id) == below, "the rows below move up with their fields, so typing stays in its own row")
        #expect(rig.model.links.map(\.url) == ["https://blog.example", "https://shop.example"])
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

    // MARK: Save

    private func ffiError(_ status: String) -> String {
        "Failed to put: Request failed: Server responded with an error: \(status) - x"
    }

    @Test func aSaveReadsTheProfileThenPUTsItOnceAsTheWebWritesIt() async throws {
        let rig = Rig()
        await rig.model.load()
        #expect(rig.model.addLink(label: "Twitter", url: "https://x.com/someone"))
        rig.model.setLinkURL("@satoshi", at: 1)
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.saved])
        #expect(rig.sdk.publicReadCalls == [Rig.profileURI], "one fresh read of profile.json")
        #expect(rig.profilePuts.count == 1, "one PUT")
        #expect(rig.sdk.writeCalls.count == 1, "nothing else: no file")
        let json = try rig.lastProfileJSON()
        #expect(json["name"] as? String == "Satoshi")
        #expect((json["bio"] as? String ?? "").isEmpty, "empty bio is omitted or empty in v1")
        #expect(json["status"] as? String == "🌴 Vacationing", "the published status is kept")
        #expect(json["image"] == nil || json["image"] is NSNull, "no avatar")
        let links = try #require(json["links"] as? [[String: String]])
        #expect(links == [
            ["title": "BITCOIN.ORG", "url": "https://bitcoin.org"],
            ["title": "Twitter", "url": "https://x.com/satoshi"],
        ], "loaded titles upper-cased, the handle normalised, specs' URLs")
    }

    @Test(arguments: [nil, ""] as [String?])
    func anEmptyOrMissingStatusIsLeftOut(status: String?) async throws {
        let rig = Rig()
        rig.publish(status: status)
        await rig.model.load()
        rig.model.bio = "Edited"
        await rig.model.save()?.value
        #expect(rig.outcomes.list == [.saved])
        let statusValue = try rig.lastProfileJSON()["status"]
        #expect(statusValue == nil || statusValue is NSNull)
    }

    @Test func clearingEveryLinkWritesAnEmptyArray() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.model.setLinkURL("", at: 0)
        await rig.model.save()?.value
        let put = try #require(rig.profilePuts.last)
        #expect(put.content.contains(#""links":[]"#), "\(put.content)")
    }

    @Test func anUntouchedAvatarKeepsTheHomeserversImage() async throws {
        let rig = Rig()
        // Nexus still has the old picture; the homeserver has the one set since on another client.
        await rig.cache(try fixtureUser(image: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"))
        let current = "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF1"
        rig.publish(image: current)
        await rig.model.load()
        rig.model.bio = "Edited"
        await rig.model.save()?.value
        #expect(try rig.lastProfileJSON()["image"] as? String == current, "byte for byte, not the seed's")
        #expect(rig.transport.putCalls.isEmpty, "nothing uploaded")
        #expect(rig.localProfile.entry?.image == current && rig.localProfile.entry?.avatar == .unchanged)
    }

    @Test func aStatusSetElsewhereSurvivesABioOnlySave() async throws {
        let rig = Rig()
        await rig.model.load()
        #expect(rig.model.seedDetails?.status == "🌴 Vacationing", "what Nexus has")
        rig.publish(name: "Satoshi", status: "Set on the web")
        rig.model.bio = "Only the bio"
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.saved])
        let json = try rig.lastProfileJSON()
        #expect(json["status"] as? String == "Set on the web", "the homeserver's, not the seed's")
        #expect(json["bio"] as? String == "Only the bio")
    }

    @Test func fieldsTheFormLeftAloneKeepTheirPublishedValues() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.publish(name: "Renamed Elsewhere", links: [["title": "blog", "url": "https://blog.example/"]])
        rig.model.bio = "Only the bio"
        await rig.model.save()?.value

        let json = try rig.lastProfileJSON()
        #expect(json["name"] as? String == "Renamed Elsewhere")
        #expect(json["links"] as? [[String: String]] == [["title": "blog", "url": "https://blog.example/"]], "as published, title and all")
        #expect(rig.localProfile.entry?.name == "Renamed Elsewhere", "the local entry is what was sent")
    }

    @Test func anEditedNameIsSentEvenWhenTheRestIsLeftAlone() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.publish(bio: "Bio set elsewhere")
        rig.model.name = "  New Name  "
        await rig.model.save()?.value
        let json = try rig.lastProfileJSON()
        #expect(json["name"] as? String == "New Name")
        #expect(json["bio"] as? String == "Bio set elsewhere")
    }

    @Test func editedRowsThatSaveTheSeedsLinksAreNotAChange() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.publish(links: [["title": "blog", "url": "https://blog.example/"]])
        // Edited, then back to what the seed had (with spaces the save trims).
        rig.model.setLinkURL("https://example.com", at: 0)
        rig.model.setLinkURL(" https://bitcoin.org ", at: 0)
        rig.model.bio = "Edited"
        await rig.model.save()?.value
        #expect(try rig.lastProfileJSON()["links"] as? [[String: String]] == [["title": "blog", "url": "https://blog.example/"]])
    }

    /// A stored link the form's rules would rewrite (a bare X handle) is sent only once its row is edited, as on the web:
    /// left alone, the published link is kept as it is, and specs refuses it, as it refuses it on the web.
    @Test func aStoredLinkTheRowsWouldRewriteIsSentOnlyWhenItsRowIsEdited() async throws {
        let rig = Rig()
        let handle = [["title": "twitter", "url": "@satoshi"]]
        await rig.cache(try fixtureUser(links: handle))
        rig.publish(links: handle)
        await rig.model.load()
        #expect(rig.model.links == [ProfileFormRules.Link(label: "TWITTER", url: "@satoshi")])

        rig.model.bio = "Only the bio"
        await rig.model.save()?.value
        #expect(rig.outcomes.list == [.failed(message: "Could not update profile")], "the published handle is not rewritten behind the user's back")
        #expect(rig.profilePuts.isEmpty)

        rig.model.setLinkURL("satoshi", at: 0)
        await rig.model.save()?.value
        #expect(rig.outcomes.list.last == .saved)
        #expect(try rig.lastProfileJSON()["links"] as? [[String: String]] == [["title": "TWITTER", "url": "https://x.com/satoshi"]], "edited: the row's normalised URL")
    }

    @Test func aDeletedProfileIsRefusedAndNothingIsSent() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.sdk.setPublicFile(nil, at: Rig.profileURI)
        rig.model.bio = "Edited"
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.failed(message: "Could not update profile")], "the web's toast for its \"Cannot update a deleted profile\"")
        #expect(rig.sdk.publicReadCalls == [Rig.profileURI])
        #expect(rig.profilePuts.isEmpty, "no PUT: the profile is not recreated")
        #expect(rig.model.submitText == .tryAgain && rig.localProfile.entry == nil)
    }

    @Test func aDeletedProfileIsRefusedEvenWhenTheSaveHasAName() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.sdk.setPublicFile(nil, at: Rig.profileURI)
        rig.model.name = "New Name"
        rig.model.bio = "Edited"
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.failed(message: "Could not update profile")])
        #expect(rig.profilePuts.isEmpty, "a name to write does not make the 404 a new, empty profile to fill in")
        #expect(rig.localProfile.entry == nil)
    }

    @Test(arguments: [PublicReadError.status(503), .unreachable])
    func aFailedReadSendsNoPUT(failure: PublicReadError) async throws {
        let rig = Rig()
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        rig.sdk.setReadFailure(failure)
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.failed(message: "Could not update profile")])
        #expect(rig.transport.putCalls.count == 1, "the avatar went up first, as on the web")
        #expect(rig.profilePuts.isEmpty, "the PUT waits for a read that worked")
        #expect(rig.model.submitText == .tryAgain)
    }

    @Test func anUnreadableProfileSendsNoPUT() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.sdk.setPublicFile(#"{"bio":"no name"}"#, at: Rig.profileURI)
        rig.model.bio = "Edited"
        await rig.model.save()?.value
        #expect(rig.outcomes.list == [.failed(message: "Could not update profile")])
        #expect(rig.profilePuts.isEmpty)
    }

    @Test func anEarlierSavesEntryCannotRevertAnAvatarChangedElsewhere() async throws {
        let rig = Rig()
        rig.sdk.storeWrites(toURLsContaining: "/profile.json")
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        await rig.model.save()?.value
        let uploaded = try #require(rig.uploadedFileURIs.first)
        #expect(rig.localProfile.entry?.image == uploaded)

        // The picture is changed on another client; Nexus has not caught up, so the next form seeds from this
        // session's entry.
        let elsewhere = "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF1"
        rig.publish(name: "Satoshi", image: elsewhere)
        let next = rig.makeModel()
        await next.load()
        #expect(next.seedDetails?.image == uploaded, "the form still shows this session's picture")
        next.bio = "Only the bio"
        await next.save()?.value

        #expect(try rig.lastProfileJSON()["image"] as? String == elsewhere, "the other client's picture stays")
        #expect(rig.localProfile.entry?.image == elsewhere)
        #expect(rig.localProfile.entry?.avatar == .unchanged, "and Nexus's copy of it is shown, not this session's file")
    }

    @Test(.timeLimit(.minutes(1))) func aSecondFormsSaveWaitsForTheFirstsPUTBeforeItReads() async throws {
        let rig = Rig()
        rig.sdk.storeWrites(toURLsContaining: "/profile.json")
        await rig.model.load()
        rig.model.name = "First Name"
        rig.sdk.holdWrites()
        let first = try #require(rig.model.save())
        await rig.sdk.waitUntilWritesHeld(1)

        // The first form was left while saving; a second one seeds from the same old profile and saves the bio.
        let second = rig.makeModel()
        await second.load()
        second.bio = "Second bio"
        let saving = try #require(second.save())
        while second.submitText != .savingProfile { await Task.yield() }
        for _ in 0..<20 { await Task.yield() }
        #expect(rig.sdk.publicReadCalls.count == 1, "the second save has not read profile.json yet")

        rig.sdk.releaseWrites()
        await first.value
        await saving.value
        #expect(rig.sdk.publicReadCalls.count == 2 && rig.profilePuts.count == 2)
        let json = try rig.lastProfileJSON()
        #expect(json["name"] as? String == "First Name", "read after the first PUT, so it keeps the first save's name")
        #expect(json["bio"] as? String == "Second bio")
        #expect(rig.outcomes.list == [.saved, .saved])
    }

    @Test func aDeletedAvatarWritesNoImage() async throws {
        let rig = Rig()
        await rig.cache(try fixtureUser(image: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"))
        rig.publish(image: "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0")
        await rig.model.load()
        rig.model.deleteAvatar()
        await rig.model.save()?.value
        #expect(try rig.lastProfileJSON()["image"] == nil || rig.lastProfileJSON()["image"] is NSNull)
        #expect(rig.localProfile.entry?.avatar == .deleted)
        #expect(rig.sdk.writeCalls.allSatisfy { $0.method == "PUT" }, "the old avatar is not deleted")
    }

    @Test func aPickedAvatarIsUploadedThenWritten() async throws {
        let rig = Rig()
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        guard case .picked(let crop) = rig.model.avatar else {
            Issue.record("expected a picked avatar")
            return
        }
        await rig.model.save()?.value
        #expect(!Self.exists(crop), "the crop is not needed once uploaded")

        #expect(rig.outcomes.list == [.saved])
        #expect(rig.transport.putCalls.count == 1, "one v1 file upload")
        let uploaded = try #require(rig.uploadedFileURIs.first)
        #expect(try rig.lastProfileJSON()["image"] as? String == uploaded, "the new v1 file URI")
        #expect(rig.sdk.writeCalls.map(\.url) == [Rig.profileURI], "the profile PUT")
        guard case .replaced(let local)? = rig.localProfile.entry?.avatar else {
            Issue.record("expected the uploaded file as the local avatar")
            return
        }
        #expect(local == rig.transport.putCalls.first?.upload.fileURL, "the sanitized file that went up")
        #expect(rig.model.avatar == .unchanged(local), "the form shows the saved picture, not the deleted crop")
        #expect(rig.store.readCount == 1, "only the wiring read the store: the upload and the PUT did not")
    }

    @Test(.timeLimit(.minutes(1))) func theSubmitTextFollowsTheWebWithAnAvatar() async throws {
        let rig = Rig()
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        #expect(rig.model.submitText == .saveProfile)
        rig.transport.hold()
        rig.sdk.holdWrites()
        let saving = try #require(rig.model.save())
        #expect(rig.model.submitText == .saving && rig.model.isSaving && !rig.model.canSubmit)

        await rig.transport.waitUntilPutsHeld(1)
        #expect(rig.model.submitText == .uploadingAvatar)
        rig.transport.release()
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.submitText == .savingProfile)
        rig.sdk.releaseWrites()
        await saving.value
        #expect(rig.outcomes.list == [.saved])
    }

    @Test(.timeLimit(.minutes(1))) func theSubmitTextFollowsTheWebWithoutAnAvatar() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.sdk.holdWrites()
        let saving = try #require(rig.model.save())
        #expect(rig.model.submitText == .saving)
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.submitText == .savingProfile)
        rig.sdk.releaseWrites()
        await saving.value

        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"))
        let second = rig.makeModel()
        await second.load()
        await second.save()?.value
        #expect(second.submitText == .tryAgain && !second.isSaving && second.canSubmit, "Try again! submits it all again")
    }

    @Test func theFullValidationStopsASave() async throws {
        let rig = Rig()
        await rig.cache(try fixtureUser(links: [["title": "files", "url": "ftp://files.example"]]))
        await rig.model.load()
        #expect(rig.model.save() == nil, "the full validation found the link")
        #expect(rig.model.submitText == .saveProfile && !rig.model.isSaving)
        #expect(rig.model.linkErrors == [0: "Invalid URL"])
        #expect(rig.sdk.writeCalls.isEmpty && rig.outcomes.list.isEmpty)
    }

    @Test(arguments: [
        ("401 Unauthorized", "Session expired. Please sign in."),
        ("403 Forbidden", "Could not save profile"),
        ("507 Insufficient Storage", "Could not update profile"),
        ("503 Service Unavailable", "Could not update profile"),
    ])
    func aFailedPUTReportsTheWebsMessage(status: String, message: String) async throws {
        let rig = Rig()
        await rig.model.load()
        rig.sdk.setWriteFailure(ffiError(status))
        await rig.model.save()?.value
        #expect(rig.outcomes.list == [.failed(message: message)])
        #expect(rig.model.submitText == .tryAgain)
    }

    @Test func noSessionIsSessionExpired() async throws {
        let rig = Rig(signedIn: false)
        await rig.model.load()
        await rig.model.save()?.value
        #expect(rig.outcomes.list == [.failed(message: "Session expired. Please sign in.")])
        #expect(rig.sdk.writeCalls.isEmpty)
    }

    @Test func aSpecsRefusalIsCouldNotUpdateProfile() async throws {
        let rig = Rig()
        await rig.model.load()
        // Rows have no length check, as on the web: specs refuses a URL over 300 characters.
        rig.model.setLinkURL("https://example.com/" + String(repeating: "a", count: 300), at: 0)
        #expect(rig.model.canSubmit)
        await rig.model.save()?.value
        #expect(rig.outcomes.list == [.failed(message: "Could not update profile")])
        #expect(rig.sdk.writeCalls.isEmpty, "nothing was sent")
    }

    @Test func aSizeLimitKeepsItsCopy() {
        // A crop cannot exceed the limits, so the mapping is checked on its own.
        #expect(ComposeFailure.media(.preparation(.tooLarge)).profileMessage == ComposeFailure.rawSizeLimitMessage)
        #expect(ComposeFailure.media(.preparation(.cannotCompress)).profileMessage == ComposeFailure.rasterSizeLimitMessage)
        #expect(ComposeFailure.media(.preparation(.gifTooLarge)).profileMessage == ComposeFailure.gifSizeLimitMessage)
        #expect(ComposeFailure.cancelled.profileMessage == "Could not update profile")
        #expect(ComposeFailure.write(.notSignedIn).profileMessage == "Session expired. Please sign in.")
    }

    @Test func aNewAvatarNeverDeletesTheOldOne() async throws {
        let rig = Rig()
        let old = "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"
        await rig.cache(try fixtureUser(image: old))
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.saved])
        #expect(!rig.sdk.writeCalls.contains { $0.method == "DELETE" }, "the old avatar's blob and file stay, as on the web")
        let image = try #require(try rig.lastProfileJSON()["image"] as? String)
        #expect(image != old && image == rig.uploadedFileURIs.first, "the new file is written")
    }

    @Test(.timeLimit(.minutes(1))) func backgroundTimeRunningOutDuringTheProfileReadSendsNoProfile() async throws {
        let rig = Rig()
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        rig.sdk.holdReads()
        let saving = try #require(rig.model.save())
        await rig.sdk.waitUntilReadsHeld(1)

        rig.activity.expire()
        rig.sdk.releaseReads()
        await saving.value
        #expect(rig.profilePuts.isEmpty, "the check before the profile PUT stops it")
        #expect(rig.outcomes.list == [.failed(message: "Could not update profile")])
        #expect(rig.model.submitText == .tryAgain)
        #expect(rig.activity.ended.count == 1)
    }

    @Test func aFailedPUTAfterTheUploadKeepsItAndARetryUploadsAgain() async throws {
        let rig = Rig()
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"), forURLsContaining: "/profile.json")
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.failed(message: "Could not update profile")])
        #expect(rig.transport.putCalls.count == 1, "the v1 file went up")
        #expect(!rig.sdk.writeCalls.contains { $0.method == "DELETE" }, "and stays: no rollback")
        #expect(rig.localProfile.entry == nil)

        rig.sdk.setWriteFailure(nil)
        await rig.model.save()?.value
        #expect(rig.outcomes.list.last == .saved)
        #expect(rig.transport.putCalls.count == 2, "uploaded again")
        #expect(rig.uploadedFileURIs.count == 2 && rig.uploadedFileURIs[0] == rig.uploadedFileURIs[1], "content-addressed v1 URI is deterministic")
        #expect(try rig.lastProfileJSON()["image"] as? String == rig.uploadedFileURIs[1])
    }

    @Test(.timeLimit(.minutes(1))) func backgroundTimeRunningOutDuringTheUploadSendsNoProfile() async throws {
        let rig = Rig()
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        rig.transport.hold()
        let saving = try #require(rig.model.save())
        await rig.transport.waitUntilPutsHeld(1)

        rig.activity.expire()
        #expect(rig.activity.ended.count == 1, "the activity ends at once")
        rig.transport.release()
        await saving.value
        #expect(rig.profilePuts.isEmpty, "nothing more was sent")
        #expect(rig.outcomes.list == [.failed(message: "Could not update profile")])
        #expect(rig.activity.begun == ["app.pubky.mobile.profile-save"] && rig.activity.ended.count == 1, "ended once")
    }

    @Test func aNewFormSeedsFromTheSavedProfileNotTheStaleCache() async throws {
        let rig = Rig()
        await rig.cache(try fixtureUser(name: "Old Name"))
        await rig.model.load()
        rig.model.name = "New Name"
        rig.model.bio = "Fresh"
        await rig.model.save()?.value

        // Nexus has not caught up: the cache still has the old profile.
        await rig.cache(try fixtureUser(name: "Old Name"))
        let next = rig.makeModel()
        await next.load()
        #expect(next.name == "New Name" && next.bio == "Fresh")
        #expect(next.links == [ProfileFormRules.Link(label: "BITCOIN.ORG", url: "https://bitcoin.org")], "what specs wrote")
    }

    // MARK: Review fixes

    @Test func twoOverlappingLoadsSeedOnce() async throws {
        let rig = Rig()
        async let first: Void = rig.model.load()
        async let second: Void = rig.model.load()
        _ = await (first, second)
        #expect(rig.userRequests == 1, "the second call found it under way")
        #expect(rig.model.phase == .loaded)
    }

    @Test(.timeLimit(.minutes(1))) func leavingTheScreenMidFetchDoesNotStopTheSeed() async throws {
        let rig = Rig()
        rig.http.hold(matching: { $0.url?.path.contains("/v1/user/") == true })
        let leaving = Task { await rig.model.load() }
        await rig.http.waitUntilHeld(1)
        #expect(rig.model.phase == .loading)
        leaving.cancel()  // the screen's `.task`, cancelled as it leaves
        let reappearing = Task { await rig.model.load() }  // and its next appearance, while the fetch is still out

        rig.http.releaseHeld()
        await leaving.value
        await reappearing.value
        #expect(rig.model.phase == .loaded, "the seed was not cancelled with its caller")
        #expect(rig.userRequests == 1, "one fetch for both")
        #expect(rig.model.name == "Satoshi")
    }

    @Test func anEmptySeedImageIsNoAvatar() async throws {
        let rig = Rig()
        await rig.cache(try fixtureUser(image: ""))
        rig.publish(image: "")
        await rig.model.load()
        #expect(rig.model.avatar == .unchanged(nil) && !rig.model.hasAvatarPreview)
        await rig.model.save()?.value
        #expect(rig.outcomes.list == [.saved], "specs refuses an empty image URI: none is written")
        #expect(try rig.lastProfileJSON()["image"] == nil || rig.lastProfileJSON()["image"] is NSNull)
    }

    @Test(.timeLimit(.minutes(1))) func aPickStillLoadingHoldsSave() async throws {
        let rig = Rig()
        await rig.model.load()
        let (stream, delivery) = AsyncStream.makeStream(of: URL?.self)
        let picking = Task { await rig.model.pickAvatar { await stream.first { _ in true } ?? nil } }
        while !rig.model.isPreparingAvatar { await Task.yield() }
        #expect(!rig.model.canSubmit)
        #expect(rig.model.save() == nil, "Save waits for the picture (it can take seconds from iCloud)")

        delivery.yield(try rig.pickedJPEG())
        delivery.finish()
        await picking.value
        #expect(!rig.model.isPreparingAvatar && rig.model.pendingCrop != nil)
        #expect(!rig.model.canSubmit, "and for its crop")
        await rig.model.cropFinished(rect: CGRect(x: 0, y: 0, width: 300, height: 300))
        #expect(rig.model.canSubmit)
        #expect(rig.sdk.writeCalls.isEmpty)
    }

    @Test(.timeLimit(.minutes(1))) func anOlderPickNeverOverwritesANewerOne() async throws {
        let rig = Rig()
        await rig.model.load()
        let (stream, delivery) = AsyncStream.makeStream(of: URL?.self)
        let older = Task { await rig.model.pickAvatar { await stream.first { _ in true } ?? nil } }
        while !rig.model.isPreparingAvatar { await Task.yield() }

        let newer = try rig.pickedJPEG(width: 400, height: 300)
        await rig.model.pickAvatar { newer }
        #expect(rig.model.pendingCrop?.image.width == 400)

        let late = try rig.pickedJPEG(width: 640, height: 480)
        delivery.yield(late)
        delivery.finish()
        await older.value
        #expect(rig.model.pendingCrop?.image.width == 400, "the newer pick stays")
        #expect(!Self.exists(late), "the late one's file is gone")
        #expect(!rig.model.isPreparingAvatar)
    }

    @Test(.timeLimit(.minutes(1))) func linksStayEditableWhileSaving() async throws {
        let rig = Rig()
        await rig.model.load()
        rig.sdk.holdWrites()
        let saving = try #require(rig.model.save())
        await rig.sdk.waitUntilWritesHeld(1)

        rig.model.removeLink(at: 0)
        #expect(rig.model.links.isEmpty, "the web leaves the fields active while saving")
        rig.sdk.releaseWrites()
        await saving.value
        #expect(rig.outcomes.list == [.saved])
        let links = try #require(try rig.lastProfileJSON()["links"] as? [[String: String]])
        #expect(links.count == 1, "the save sent what it validated")
    }

    // MARK: Create (onboarding)

    /// A created account: one `profile.json` written by a first save, as `name` says. The homeserver stores writes, so
    /// a revisit reads what was sent.
    private func created(_ rig: Rig, name: String = "Alpha Name") async throws {
        rig.sdk.storeWrites(toURLsContaining: "/profile.json")
        await rig.model.load()
        rig.model.name = name
        await rig.model.save()?.value
        try #require(rig.outcomes.list == [.saved], "the create worked")
    }

    @Test func aCreateFormSeedsARandomNameAndTheDefaultRowsWithoutNexus() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        await rig.model.load()

        #expect(rig.model.phase == .loaded && rig.model.mode == .create)
        let parts = rig.model.name.split(separator: "-").map(String.init)
        #expect(parts.count == 3 && ProfileFormRules.usernameAdjectives.contains(parts[0]), "Adjective-Noun-Noun: \(rig.model.name)")
        #expect(rig.model.nameError == nil && rig.model.canSubmit, "the random name is valid")
        #expect(rig.model.bio == "" && rig.model.links == ProfileFormRules.defaultLinks)
        #expect(rig.model.avatar == .unchanged(nil) && !rig.model.hasAvatarPreview)
        #expect(rig.model.submitText == .continue, "the onboarding's idle text")
        #expect(rig.http.requests.isEmpty, "Nexus does not know the account: nothing is fetched")
        #expect(rig.sdk.publicReadCalls.isEmpty && rig.model.seedDetails == nil)
    }

    @Test func aCreateSavePUTsTheWholeProfileWithoutReadingIt() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        await rig.model.load()
        rig.model.name = "  Satoshi  "
        rig.model.setLinkURL("https://bitcoin.org", at: 0)
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.saved])
        #expect(rig.sdk.publicReadCalls.isEmpty, "no read of profile.json before the PUT: there is none to merge into")
        #expect(rig.profilePuts.count == 1 && rig.sdk.writeCalls.count == 1, "one PUT, nothing else")
        let json = try rig.lastProfileJSON()
        #expect(json["name"] as? String == "Satoshi")
        #expect((json["bio"] as? String ?? "").isEmpty, "empty bio is omitted or empty in v1")
        #expect(json["links"] as? [[String: String]] == [["title": "WEBSITE", "url": "https://bitcoin.org"]], "the empty X row is dropped, the title upper-case")
        #expect(json["image"] == nil || json["image"] is NSNull, "no avatar")
        #expect(json["status"] == nil || json["status"] is NSNull, "a new profile has no status")
        #expect(rig.localProfile.entry?.name == "Satoshi")
    }

    @Test func aCreateWithAnAvatarUploadsItThenWritesItsFileURI() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        guard case .picked(let crop) = rig.model.avatar else {
            Issue.record("expected a picked avatar")
            return
        }
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.saved])
        #expect(rig.transport.putCalls.count == 1, "one v1 file upload")
        let uploaded = try #require(rig.uploadedFileURIs.first)
        #expect(try rig.lastProfileJSON()["image"] as? String == uploaded, "the new v1 file URI")
        #expect(rig.sdk.writeCalls.map(\.url).last == Rig.profileURI, "the profile PUT")
        #expect(rig.sdk.publicReadCalls.isEmpty, "still no read")
        #expect(!Self.exists(crop), "the crop is not needed once uploaded")
        guard case .replaced(let local)? = rig.localProfile.entry?.avatar else {
            Issue.record("expected the uploaded file as the local avatar")
            return
        }
        #expect(rig.model.avatar == .unchanged(local), "the form shows the saved picture")
        #expect(rig.store.readCount == 1, "only the wiring read the store: the upload and the PUT did not")
    }

    @Test(.timeLimit(.minutes(1))) func theCreateSubmitTextIsContinueThenTheWebsSteps() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        await rig.model.load()
        await rig.pickAndCrop(try rig.pickedJPEG())
        #expect(rig.model.submitText == .continue)
        rig.transport.hold()
        rig.sdk.holdWrites()
        let saving = try #require(rig.model.save())
        #expect(rig.model.submitText == .saving && rig.model.isSaving && !rig.model.canSubmit)

        await rig.transport.waitUntilPutsHeld(1)
        #expect(rig.model.submitText == .uploadingAvatar)
        rig.transport.release()
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.submitText == .savingProfile)
        rig.sdk.releaseWrites()
        await saving.value
        #expect(rig.outcomes.list == [.saved])
        #expect(rig.model.submitText == .continue && !rig.model.isSaving, "ready for its revisit")
    }

    @Test(arguments: [
        ("503 Service Unavailable", "Could not refresh profile"),
        ("403 Forbidden", "Could not save profile"),
        ("401 Unauthorized", "Session expired. Please sign in."),
    ])
    func aFailedCreateSaysCouldNotRefreshProfileAndTryAgain(status: String, message: String) async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        await rig.model.load()
        rig.sdk.setWriteFailure(ffiError(status))
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.failed(message: message)])
        #expect(rig.model.submitText == .tryAgain && !rig.model.isSaving && rig.model.canSubmit)
        #expect(rig.model.mode == .create && rig.localProfile.entry == nil)
        await rig.model.ingestTask?.value
        #expect(rig.ingestRequests.isEmpty, "Nexus is asked once the profile is written")

        rig.sdk.setWriteFailure(nil)
        await rig.model.save()?.value
        #expect(rig.outcomes.list.last == .saved, "Try again! writes it")
        #expect(rig.model.mode == .edit)
    }

    @Test func aCreateWithoutASessionSaysSessionExpired() async throws {
        let rig = Rig(signedIn: false, mode: .create, profileJSON: nil)
        await rig.model.load()
        await rig.model.save()?.value
        #expect(rig.outcomes.list == [.failed(message: "Session expired. Please sign in.")])
        #expect(rig.sdk.writeCalls.isEmpty)
    }

    @Test(.timeLimit(.minutes(1))) func aCreateRecordsTheLocalProfileAndAsksNexusToIngest() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        rig.http.hold(matching: { $0.httpMethod == "PUT" && $0.url?.path.hasSuffix("/v1/ingest/\(viewer)") == true })
        await rig.model.load()
        rig.model.name = "Satoshi"
        await rig.model.save()?.value
        await rig.http.waitUntilHeld(1)

        #expect(rig.ingestRequests.count == 1, "PUT /v1/ingest/<viewer>, held")
        #expect(rig.ingestRequests.first?.httpBody == nil)
        #expect(rig.localProfile.entry?.name == "Satoshi", "what was sent, shown at once")
        #expect(rig.outcomes.list == [.saved], "the save does not wait for Nexus")
        rig.http.releaseHeld()
    }

    @Test func afterACreateTheFormIsAnEditOfWhatWasSent() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        try await created(rig, name: "Satoshi")

        #expect(rig.model.mode == .edit)
        #expect(!rig.model.isDirty, "nothing changed since the save")
        #expect(!rig.model.isSaving && rig.model.submitText == .continue)
        #expect(rig.model.seedDetails?.name == "Satoshi" && rig.model.name == "Satoshi")
        #expect(rig.model.links == ProfileFormRules.defaultLinks, "no links were sent: the default rows")
    }

    @Test func aRevisitWithChangesMergesIntoTheCreatedProfile() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        try await created(rig, name: "Satoshi")
        #expect(rig.sdk.publicReadCalls.isEmpty)

        rig.model.bio = "Edited"
        #expect(rig.model.isDirty)
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.saved, .saved])
        #expect(rig.sdk.publicReadCalls == [Rig.profileURI], "a revisit is an edit: it reads, then PUTs once")
        #expect(rig.profilePuts.count == 2)
        let json = try rig.lastProfileJSON()
        #expect(json["name"] as? String == "Satoshi" && json["bio"] as? String == "Edited")
    }

    @Test func anOnboardingEditSaveLeavesTheFormUsable() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        try await created(rig, name: "Satoshi")
        rig.model.bio = "Edited"
        await rig.model.save()?.value

        #expect(!rig.model.isSaving && rig.model.submitText == .continue && rig.model.canSubmit, "not left busy, as /settings/edit is")
        #expect(rig.model.bio == "Edited" && !rig.model.isDirty)
    }

    @Test func afterARevisitSaveTheFormIsAnEditOfThatSave() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        try await created(rig, name: "Alpha Name")
        rig.model.name = "Beta Name"
        await rig.model.save()?.value
        #expect(!rig.model.isDirty && rig.model.seedDetails?.name == "Beta Name")

        await rig.pickAndCrop(try rig.pickedJPEG())
        #expect(rig.model.isDirty, "a picked avatar is a change")
        await rig.model.save()?.value
        guard case .unchanged(let saved?) = rig.model.avatar else {
            Issue.record("expected the saved picture, got \(rig.model.avatar)")
            return
        }
        #expect(!rig.model.isDirty && rig.model.hasAvatarPreview)
        #expect(rig.localProfile.entry?.avatar == .replaced(saved))

        rig.model.deleteAvatar()
        #expect(rig.model.isDirty)
        await rig.model.save()?.value
        #expect(rig.model.avatar == .unchanged(nil) && !rig.model.isDirty, "a deleted picture is none now, not a pending change")
        #expect(try rig.lastProfileJSON()["image"] == nil || rig.lastProfileJSON()["image"] is NSNull)
    }

    @Test func aRevisitBackToTheFirstNameIsDirtyAndSavesIt() async throws {
        let rig = Rig(mode: .create, profileJSON: nil)
        try await created(rig, name: "Alpha Name")
        rig.model.name = "Beta Name"
        await rig.model.save()?.value
        rig.model.name = "Alpha Name"
        #expect(rig.model.isDirty, "compared with the last save (Beta), not the first")
        await rig.model.save()?.value

        #expect(rig.profilePuts.count == 3)
        #expect(try rig.lastProfileJSON()["name"] as? String == "Alpha Name", "Alpha, not left as Beta")
    }

    @Test func anEditIsDirtyOnlyWhenSomethingDiffersFromTheSeed() async throws {
        let rig = Rig()
        #expect(!rig.model.isDirty, "nothing seeded")
        await rig.model.load()
        #expect(!rig.model.isDirty)
        rig.model.name = "Other"
        #expect(rig.model.isDirty)
        rig.model.name = "Satoshi"
        #expect(!rig.model.isDirty)
        rig.model.bio = "Hello"
        #expect(rig.model.isDirty)
        rig.model.bio = ""
        rig.model.setLinkURL("https://example.com", at: 0)
        #expect(rig.model.isDirty)
        rig.model.setLinkURL("https://bitcoin.org", at: 0)
        #expect(!rig.model.isDirty)
        rig.model.deleteAvatar()
        #expect(rig.model.isDirty)

        let creating = Rig(mode: .create, profileJSON: nil)
        await creating.model.load()
        creating.model.name = "Changed"
        #expect(!creating.model.isDirty, "a create has no seed to differ from")
    }

    @Test func profileCreateMessageFallsBackToCouldNotRefreshProfile() {
        #expect(ComposeFailure.cancelled.profileCreateMessage == "Could not refresh profile")
        #expect(ComposeFailure.write(.homeserver(ffiError("503 Service Unavailable"))).profileCreateMessage == "Could not refresh profile")
        #expect(ComposeFailure.write(.homeserver(ffiError("403 Forbidden"))).profileCreateMessage == "Could not save profile")
        #expect(ComposeFailure.write(.notSignedIn).profileCreateMessage == "Session expired. Please sign in.")
        #expect(ComposeFailure.media(.preparation(.tooLarge)).profileCreateMessage == ComposeFailure.rawSizeLimitMessage)
        #expect(ComposeFailure.cancelled.profileMessage == "Could not update profile", "an edit keeps its own fallback")
    }

    @Test func editPreservesUnknownProfileMembers() async throws {
        let rig = Rig()
        let withExtra = #"{"name":"Satoshi","bio":"Old","links":[],"status":"working","custom_ext":{"k":42}}"#
        rig.sdk.setPublicFile(withExtra, at: Rig.profileURI)
        await rig.model.load()
        rig.model.bio = "Updated bio"
        await rig.model.save()?.value

        #expect(rig.outcomes.list == [.saved])
        let written = try rig.lastProfileJSON()
        #expect(written["bio"] as? String == "Updated bio")
        let extra = try #require(written["custom_ext"] as? [String: Any])
        #expect(extra["k"] as? Int == 42, "ADR-0027: unknown top-level profile fields survive edits")
    }
}
