import Foundation
import os
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let legacyDirectory = "pubky://\(owner)/pub/pubky.app/"
private let v1PublicDirectory = "pubky://\(owner)/pub/social/v1/"
private let v1PrivateDirectory = "pubky://\(owner)/priv/social/v1/"
private let appPrivateDirectory = "pubky://\(owner)/priv/app.pubky/v1/"
private let legacyProfile = "\(legacyDirectory)profile.json"
private let v1Profile = SocialWriteService.profileURI(owner)

/// A homeserver's 404 for a file that is already gone, as the FFI words it.
private let notFound = "Failed to delete: Request failed: Server responded with an error: 404 Not Found - Not Found"

/// The waits between DELETE attempts, recorded and not slept.
private final class RecordedSleep: Sendable {
    private let durations = OSAllocatedUnfairLock(initialState: [Duration]())
    var requested: [Duration] { durations.withLock { $0 } }
    var sleep: DebounceSleep { { [self] duration in durations.withLock { $0.append(duration) } } }
}

/// What `deleteAll` reported.
@MainActor
private final class ReportedProgress {
    var values: [Int] = []
}

/// Waits in `wait()` until the test opens it, so a task can be cancelled before it goes on.
@MainActor
private final class Gate {
    private var isOpen = false
    private var isWaiting = false
    private var waiter: CheckedContinuation<Void, Never>?
    private var arrival: CheckedContinuation<Void, Never>?

    func wait() async {
        guard !isOpen else { return }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            waiter = continuation
            isWaiting = true
            arrival?.resume()
            arrival = nil
        }
    }

    func untilWaiting() async {
        guard !isWaiting else { return }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            arrival = continuation
        }
    }

    func open() {
        isOpen = true
        waiter?.resume()
        waiter = nil
    }
}

/// Minimal session stub for injecting raw malformed/scripted `list` responses.
private final class ScriptedListSession: AuthenticatedSession {
    let pubky = owner
    let capabilities = AuthPolicy.production.capabilities.split(separator: ",").map(String.init)
    private let handler: @Sendable (String, String?, UInt16?) async throws -> [String]

    init(handler: @escaping @Sendable (String, String?, UInt16?) async throws -> [String]) {
        self.handler = handler
    }

    func exportSecret() async throws -> String { SDKFixtures.sessionSecret }
    func signOut() async throws {}
    func putText(path: String, text: String) async throws {}
    func putFile(path: String, fileURL: URL) async throws {}
    func delete(path: String) async throws {}
    func getText(path: String) async throws -> String? { nil }
    func exists(path: String) async throws -> Bool { false }
    func readMigrationFlag() async throws -> UInt32? { SocialMigrationConstants.transformRev }
    func hasLegacySocialData() async throws -> Bool { false }
    func runSocialV1Migration(stopOnLegacyData: Bool, onProgress: @escaping @Sendable (SocialMigrationProgress) -> Void) async throws -> SocialMigrationReport {
        .done()
    }

    func list(path: String, cursor: String?, limit: UInt16?, reverse: Bool, shallow: Bool) async throws -> [String] {
        try await handler(path, cursor, limit)
    }
}

/// The fake homeserver of the viewer, seeded across one or more of the four owned capability trees, and a session.
private struct Rig: Sendable {
    let sdk = FakePubkySDKClient()
    let transport = FakeBlobTransport()
    let store = InMemorySessionStore(initial: StoredSession(pubky: owner, sessionSecret: SDKFixtures.sessionSecret))
    let sleeper = RecordedSleep()

    /// Seeds `files` under `base` (defaults to `/pub/social/v1/`).
    init(_ files: [String] = [], under base: String = v1PublicDirectory) {
        seed(files, under: base)
    }

    func seed(_ files: [String], under base: String) {
        for relative in files {
            sdk.setPublicFile("{}", at: base + relative)
        }
    }

    var writes: SocialWriteService { SocialWriteService(sdk: sdk, store: store, pubky: owner) }

    func service() -> AccountDeletionService {
        AccountDeletionService(writes: writes, transport: transport, sleep: sleeper.sleep)
    }

    /// The URLs DELETEd, in order, failed attempts included.
    var deletes: [String] { sdk.writeCalls.filter { $0.method == "DELETE" }.map(\.url) }

    /// Why `deleteAll` stopped, nil when it finished; `progress` gets what it reported.
    @MainActor
    func deleteAll(_ service: AccountDeletionService? = nil, into progress: ReportedProgress = ReportedProgress()) async -> AccountDeletionError? {
        do {
            try await (service ?? self.service()).deleteAll { progress.values.append($0) }
            return nil
        } catch {
            return error
        }
    }
}

/// Deleting every file across all four owned capability trees (`AccountDeletionService`).
@MainActor
struct AccountDeletionServiceTests {
    @Test func filesAcrossAllFourTreesGoInWebOrderWithLegacyThenV1ProfileLast() async {
        let rig = Rig()
        rig.seed(["profile.json", "posts/0034A0X7NJ52G", "blobs/F9YN1FRPBR0WHXM88VKZAQ49ER"], under: legacyDirectory)
        rig.seed(["profile.json", "posts/0034A0X7NJ52H/0034A0X7NJ52H.json", "tags/00X8ZKQJ5PH4Q.json", "follows/\(NexusFixtures.author).json"], under: v1PublicDirectory)
        rig.seed(["mutes/\(NexusFixtures.author).json", "bookmarks/target.json", "feeds/00X8ZKQJ5PH4R.json"], under: v1PrivateDirectory)
        rig.seed(["settings.json", "last_read.json"], under: appPrivateDirectory)

        #expect(await rig.deleteAll() == nil)

        let expectedNonProfile = AccountDeletionService.deletionOrder([
            legacyDirectory + "posts/0034A0X7NJ52G",
            legacyDirectory + "blobs/F9YN1FRPBR0WHXM88VKZAQ49ER",
            v1PublicDirectory + "posts/0034A0X7NJ52H/0034A0X7NJ52H.json",
            v1PublicDirectory + "tags/00X8ZKQJ5PH4Q.json",
            v1PublicDirectory + "follows/\(NexusFixtures.author).json",
            v1PrivateDirectory + "mutes/\(NexusFixtures.author).json",
            v1PrivateDirectory + "bookmarks/target.json",
            v1PrivateDirectory + "feeds/00X8ZKQJ5PH4R.json",
            appPrivateDirectory + "settings.json",
            appPrivateDirectory + "last_read.json",
        ], excluding: Set([legacyProfile, v1Profile]))

        #expect(rig.deletes == expectedNonProfile + [legacyProfile, v1Profile], "all 4 trees deleted, then legacy profile.json, then v1 profile.json last")
    }

    @Test func theOrderIsJavaScriptsUTF16Order() async {
        // U+FF61 is one UTF-16 unit (0xFF61); U+1F600 is a pair starting 0xD83D. JavaScript's `sort()` puts the emoji
        // first; ordering by scalar value puts it last.
        let halfwidth = "\(v1PublicDirectory)files/x\u{FF61}"
        let emoji = "\(v1PublicDirectory)files/x\u{1F600}"
        #expect(AccountDeletionService.deletionOrder([emoji, halfwidth], excluding: v1Profile) == [halfwidth, emoji])

        let rig = Rig(["files/x\u{1F600}", "files/x\u{FF61}"])
        #expect(await rig.deleteAll() == nil)
        #expect(rig.deletes == [halfwidth, emoji, v1Profile])
    }

    @Test func theDeletionTreesCoverAllFourCapabilities() {
        #expect(AccountDeletionService.deletionTrees(owner) == [
            legacyDirectory,
            v1PublicDirectory,
            v1PrivateDirectory,
            appPrivateDirectory,
        ])
        #expect(SocialWriteService.profileURI(owner) == v1PublicDirectory + "profile.json")
    }

    @Test func theListingIsPagedAcrossPages() async throws {
        let files = (1...1203).map { String(format: "posts/%04d.json", $0) }
        let rig = Rig(files)
        let listed = try await rig.service().listAll()

        #expect(listed == files.map { v1PublicDirectory + $0 })
        // 4 trees: 3 empty trees (1 call each) + 1 tree with 1203 files paged at 500 (500, 500, 203 = 3 calls) = 6 calls.
        let v1Calls = rig.sdk.publicReadCalls.filter { $0 == v1PublicDirectory }
        #expect(v1Calls.count == 3, "paged in 500-item chunks until a short page ends the loop")
    }

    @Test func aMissingDirectoryDeletesOnlyV1ProfileJSON() async {
        let rig = Rig()
        let progress = ReportedProgress()
        #expect(await rig.deleteAll(into: progress) == nil)
        #expect(rig.deletes == [v1Profile])
        #expect(progress.values == [100])
    }

    @Test func progressIsTheWebsRoundedPercentage() async {
        let three = Rig(["posts/0034A0X7NJ52G.json", "posts/0034A0X7NJ52H.json", "tags/00X8ZKQJ5PH4Q.json"])
        let threeProgress = ReportedProgress()
        #expect(await three.deleteAll(into: threeProgress) == nil)
        #expect(threeProgress.values == [25, 50, 75, 100])

        let two = Rig(["posts/0034A0X7NJ52G.json", "posts/0034A0X7NJ52H.json"])
        let twoProgress = ReportedProgress()
        #expect(await two.deleteAll(into: twoProgress) == nil)
        #expect(twoProgress.values == [33, 67, 100], "Math.round, not floor")

        #expect(AccountDeletionService.percent(1, of: 8) == 13, "12.5 rounds up, as Math.round does")
        #expect(AccountDeletionService.percent(2, of: 3) == 67)
    }

    @Test func aDeleteIsTriedThreeTimesWithTheWebsBackoff() async {
        let post = "posts/0034A0X7NJ52G.json"
        let rig = Rig([post])
        rig.sdk.failNextWrites(2, forURLsContaining: post)
        #expect(await rig.deleteAll() == nil)

        #expect(rig.deletes == [v1PublicDirectory + post, v1PublicDirectory + post, v1PublicDirectory + post, v1Profile], "two failures, then the third attempt")
        #expect(rig.sleeper.requested == [.milliseconds(500), .milliseconds(1000)])
    }

    @Test func a404CountsAsDeleted() async {
        let post = "posts/0034A0X7NJ52G.json"
        let rig = Rig([post, "tags/00X8ZKQJ5PH4Q.json"])
        rig.sdk.failNextWrites(1, forURLsContaining: post, message: notFound)
        #expect(await rig.deleteAll() == nil)

        #expect(rig.deletes == [v1PublicDirectory + "tags/00X8ZKQJ5PH4Q.json", v1PublicDirectory + post, v1Profile], "no second attempt, and the rest goes on")
        #expect(rig.sleeper.requested.isEmpty)
    }

    @Test func aFileThatStillFailsStopsBeforeProfileJSON() async {
        let rig = Rig(["posts/0034A0X7NJ52G.json", "tags/00X8ZKQJ5PH4Q.json"])
        rig.seed(["settings.json"], under: appPrivateDirectory)
        rig.sdk.failNextWrites(3, forURLsContaining: "posts/0034A0X7NJ52G.json")
        let progress = ReportedProgress()
        let result = await rig.deleteAll(into: progress)

        #expect(result == .delete(.homeserver("Request failed: 503")))
        #expect(rig.deletes == [v1PublicDirectory + "tags/00X8ZKQJ5PH4Q.json"] + Array(repeating: v1PublicDirectory + "posts/0034A0X7NJ52G.json", count: 3), "nothing after the failing file, profile.json included")
        #expect(rig.sleeper.requested == [.milliseconds(500), .milliseconds(1000)], "no wait after the last attempt")
        #expect(progress.values == [25], "only the tag was deleted")
    }

    @Test func aForeignURLInTheListingDeletesNothing() async {
        let other = NexusFixtures.author
        let foreign: [String] = [
            "pubky://\(other)/pub/social/v1/posts/0034A0X7NJ52G.json",
            "pubky://\(owner)/pub/other.app/posts/0034A0X7NJ52G.json",
            "https://homeserver.pubky.app/storage/\(owner)/pub/social/v1/posts/0034A0X7NJ52G.json",
            v1PublicDirectory,
            "",
        ]
        for url in foreign {
            let holder = SessionHolder()
            let session = ScriptedListSession { path, _, _ in
                path == v1PublicDirectory ? [v1PublicDirectory + "posts/0034A0X7NJ52G.json", url] : []
            }
            await holder.install(session)
            let sdk = FakePubkySDKClient()
            let writes = SocialWriteService(sdk: sdk, holder: holder, pubky: owner)
            let service = AccountDeletionService(writes: writes, transport: FakeBlobTransport(), sleep: { _ in })
            let rig = Rig()
            #expect(await rig.deleteAll(service) == .malformedListing, "\(url)")
            #expect(sdk.writeCalls.isEmpty, "nothing was deleted: \(url)")
        }
    }

    @Test func aListingFailureDeletesNothing() async {
        let rig = Rig(["posts/0034A0X7NJ52G.json"])
        rig.sdk.setReadFailure(.status(500))
        #expect(await rig.deleteAll() == .listing(.http(status: 500, contentType: nil, bodyPrefix: "")))
        #expect(rig.sdk.writeCalls.isEmpty)

        let offline = Rig(["posts/0034A0X7NJ52G.json"])
        offline.sdk.setReadFailure(.unreachable)
        #expect(await offline.deleteAll() == .listing(.transport(.networkConnectionLost)))
        #expect(offline.sdk.writeCalls.isEmpty)

        let signedOut = Rig(["posts/0034A0X7NJ52G.json"])
        try? signedOut.store.delete()
        #expect(await signedOut.deleteAll() == .notSignedIn)
        #expect(signedOut.sdk.writeCalls.isEmpty)
    }

    @Test(.timeLimit(.minutes(1))) func cancellationStopsBeforeTheNextPage() async {
        let rig = Rig(["posts/0034A0X7NJ52G.json"])
        let service = rig.service()
        let gate = Gate()
        let listing = Task { () -> AccountDeletionError? in
            await gate.wait()
            do throws(AccountDeletionError) {
                _ = try await service.listAll()
                return nil
            } catch {
                return error
            }
        }
        await gate.untilWaiting()
        listing.cancel()
        gate.open()

        #expect(await listing.value == .cancelled)
        #expect(rig.sdk.publicReadCalls.isEmpty, "no page was asked for")
    }

    @Test func aCancelledWaitStopsTheRetries() async {
        let post = "posts/0034A0X7NJ52G.json"
        let rig = Rig([post])
        rig.sdk.failNextWrites(1, forURLsContaining: post)
        let service = AccountDeletionService(writes: rig.writes, transport: rig.transport, sleep: { _ in throw CancellationError() })

        #expect(await rig.deleteAll(service) == .cancelled)
        #expect(rig.deletes == [v1PublicDirectory + post], "no second attempt, and profile.json stays")
    }

    @Test(.timeLimit(.minutes(1))) func cancellationStopsBeforeTheNextDelete() async {
        let rig = Rig(["posts/0034A0X7NJ52G.json", "tags/00X8ZKQJ5PH4Q.json"])
        rig.sdk.holdWrites()
        let service = rig.service()
        let deleting = Task { await rig.deleteAll(service) }
        await rig.sdk.waitUntilWritesHeld(1)

        deleting.cancel()
        rig.sdk.releaseWrites()
        #expect(await deleting.value == .cancelled)
        #expect(rig.deletes == [v1PublicDirectory + "tags/00X8ZKQJ5PH4Q.json"], "the DELETE under way finished; no other was sent")
    }
}
