import Foundation
import os
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let directory = AccountDeletionService.appDirectory(owner)
private let profile = "\(directory)profile.json"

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

    /// Suspends until something is inside `wait()`.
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

/// A transport whose listing is scripted page by page and ignores the cursor; the last page repeats for ever.
private final class ScriptedTransport: BlobTransport {
    let inner = FakeBlobTransport()
    private let pages: [Result<[String], BlobTransportError>]
    private let served = OSAllocatedUnfairLock(initialState: 0)

    init(pages: [Result<[String], BlobTransportError>]) {
        self.pages = pages
    }

    func info(at endpoint: HomeserverEndpoint) async -> ProbeResponse { await inner.info(at: endpoint) }
    func head(_ upload: BlobUpload, at storage: ResolvedStorage) async -> ProbeResponse { await inner.head(upload, at: storage) }
    func put(_ upload: BlobUpload, cookie: SessionCookie, at storage: ResolvedStorage, progress: UploadProgress?) async throws(BlobTransportError) -> PutOutcome {
        try await inner.put(upload, cookie: cookie, at: storage, progress: progress)
    }
    func listPage(owner: String, cursor: String?, limit: Int, at storage: ResolvedStorage) async throws(BlobTransportError) -> [String] {
        let index = served.withLock { (count: inout Int) -> Int in
            defer { count += 1 }
            return min(count, pages.count - 1)
        }
        return try pages[index].get()
    }
}

/// The fake homeserver of the viewer (its key and records resolve to a storage), a listing and a session.
private struct Rig: Sendable {
    let sdk = FakePubkySDKClient()
    let transport = FakeBlobTransport()
    let store = InMemorySessionStore(initial: StoredSession(pubky: owner, sessionSecret: SDKFixtures.sessionSecret))
    let sleeper = RecordedSleep()

    init(_ files: [String] = []) {
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: owner)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        transport.setListing(files.map { directory + $0 })
    }

    var writes: SocialWriteService { SocialWriteService(sdk: sdk, store: store, pubky: owner) }

    func service(over blobs: (any BlobTransport)? = nil) -> AccountDeletionService {
        AccountDeletionService(writes: writes, transport: blobs ?? transport, sleep: sleeper.sleep)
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

/// Deleting every file of the account (architecture.md, Deleting the account; web `ProfileApplication.commitDelete`).
@MainActor
struct AccountDeletionServiceTests {
    /// A listing with a file of every kind the app writes, in no order.
    private static let everyKind = [
        "profile.json", "posts/0034A0X7NJ52G", "blobs/F9YN1FRPBR0WHXM88VKZAQ49ER", "tags/00X8ZKQJ5PH4Q", "follows/\(NexusFixtures.author)",
        "settings.json", "files/0035Q4D3H1SF0", "posts/0034A0X7NJ52H", "mutes/\(NexusFixtures.author)", "last_read", "feeds/00X8ZKQJ5PH4R", "bookmarks/00X8ZKQJ5PH4S",
    ]

    @Test func filesGoInTheWebsOrderProfileJSONLast() async {
        let rig = Rig(Self.everyKind)
        #expect(await rig.deleteAll() == nil)

        #expect(rig.deletes == [
            "tags/00X8ZKQJ5PH4Q", "settings.json", "posts/0034A0X7NJ52H", "posts/0034A0X7NJ52G", "mutes/\(NexusFixtures.author)", "last_read",
            "follows/\(NexusFixtures.author)", "files/0035Q4D3H1SF0", "feeds/00X8ZKQJ5PH4R", "bookmarks/00X8ZKQJ5PH4S", "blobs/F9YN1FRPBR0WHXM88VKZAQ49ER",
            "profile.json",
        ].map { directory + $0 })
    }

    @Test func theOrderIsJavaScriptsUTF16Order() async {
        // U+FF61 is one UTF-16 unit (0xFF61); U+1F600 is a pair starting 0xD83D. JavaScript's `sort()` puts the emoji
        // first; ordering by scalar value puts it last.
        let halfwidth = "\(directory)files/x\u{FF61}"
        let emoji = "\(directory)files/x\u{1F600}"
        #expect(AccountDeletionService.deletionOrder([emoji, halfwidth], excluding: profile) == [halfwidth, emoji])

        let rig = Rig()
        rig.transport.setListing([emoji, halfwidth])
        #expect(await rig.deleteAll() == nil)
        #expect(rig.deletes == [halfwidth, emoji, profile])
    }

    @Test func theAppDirectoryIsTheSpecsBaseOfTheProfileURI() {
        #expect(SocialWriteService.profileURI(owner) == AccountDeletionService.appDirectory(owner) + "profile.json")
        #expect(AccountDeletionService.appDirectory(owner) == "pubky://\(owner)/pub/pubky.app/")
    }

    @Test func theListingIsPagedWithTheLastURLAsCursor() async throws {
        let files = (1...1203).map { String(format: "posts/%04d", $0) }
        let rig = Rig(files)
        let listed = try await rig.service().listAll()

        #expect(listed == files.map { directory + $0 })
        let calls = rig.transport.listCalls
        let sorted = files.map { directory + $0 }
        #expect(calls.map(\.cursor) == [nil, sorted[499], sorted[999], sorted[1202]], "each page starts after the last URL of the one before")
        #expect(calls.map(\.limit) == [500, 500, 500, 500])
        #expect(calls.allSatisfy { $0.owner == owner && $0.route == .pathAddressed })
        #expect(calls.count == 4, "the last page was empty, so that is where it ended")
    }

    @Test func aMissingDirectoryDeletesOnlyProfileJSON() async {
        let rig = Rig()
        let progress = ReportedProgress()
        #expect(await rig.deleteAll(into: progress) == nil)
        #expect(rig.transport.listCalls.count == 1, "a 404 ended the listing")
        #expect(rig.deletes == [profile])
        #expect(progress.values == [100])
    }

    @Test func progressIsTheWebsRoundedPercentage() async {
        let three = Rig(["posts/0034A0X7NJ52G", "posts/0034A0X7NJ52H", "tags/00X8ZKQJ5PH4Q"])
        let threeProgress = ReportedProgress()
        #expect(await three.deleteAll(into: threeProgress) == nil)
        #expect(threeProgress.values == [25, 50, 75, 100])

        let two = Rig(["posts/0034A0X7NJ52G", "posts/0034A0X7NJ52H"])
        let twoProgress = ReportedProgress()
        #expect(await two.deleteAll(into: twoProgress) == nil)
        #expect(twoProgress.values == [33, 67, 100], "Math.round, not floor")

        #expect(AccountDeletionService.percent(1, of: 8) == 13, "12.5 rounds up, as Math.round does")
        #expect(AccountDeletionService.percent(2, of: 3) == 67)
    }

    @Test func aDeleteIsTriedThreeTimesWithTheWebsBackoff() async {
        let post = "posts/0034A0X7NJ52G"
        let rig = Rig([post])
        rig.sdk.failNextWrites(2, forURLsContaining: post)
        #expect(await rig.deleteAll() == nil)

        #expect(rig.deletes == [directory + post, directory + post, directory + post, profile], "two failures, then the third attempt")
        #expect(rig.sleeper.requested == [.milliseconds(500), .milliseconds(1000)])
    }

    @Test func a404CountsAsDeleted() async {
        let post = "posts/0034A0X7NJ52G"
        let rig = Rig([post, "tags/00X8ZKQJ5PH4Q"])
        rig.sdk.failNextWrites(1, forURLsContaining: post, message: notFound)
        #expect(await rig.deleteAll() == nil)

        #expect(rig.deletes == [directory + "tags/00X8ZKQJ5PH4Q", directory + post, profile], "no second attempt, and the rest goes on")
        #expect(rig.sleeper.requested.isEmpty)
    }

    @Test func aFileThatStillFailsStopsBeforeProfileJSON() async {
        let rig = Rig(["posts/0034A0X7NJ52G", "settings.json", "tags/00X8ZKQJ5PH4Q"])
        rig.sdk.failNextWrites(3, forURLsContaining: "settings.json")
        let progress = ReportedProgress()
        let result = await rig.deleteAll(into: progress)

        #expect(result == .delete(.homeserver("Request failed: 503")))
        #expect(rig.deletes == [directory + "tags/00X8ZKQJ5PH4Q"] + Array(repeating: directory + "settings.json", count: 3), "nothing after the file, profile.json included")
        #expect(rig.sleeper.requested == [.milliseconds(500), .milliseconds(1000)], "no wait after the last attempt")
        #expect(progress.values == [25], "only the tag was deleted")
    }

    @Test func aForeignURLInTheListingDeletesNothing() async {
        let other = NexusFixtures.author
        let foreign: [String] = [
            "pubky://\(other)/pub/pubky.app/posts/0034A0X7NJ52G",
            "pubky://\(owner)/pub/other.app/posts/0034A0X7NJ52G",
            "https://homeserver.pubky.app/storage/\(owner)/pub/pubky.app/posts/0034A0X7NJ52G",
            directory,
            "",
        ]
        for url in foreign {
            let rig = Rig()
            rig.transport.setListing([directory + "posts/0034A0X7NJ52G", url])
            #expect(await rig.deleteAll() == .malformedListing, "\(url)")
            #expect(rig.sdk.writeCalls.isEmpty, "nothing was deleted: \(url)")
        }
    }

    @Test func aRepeatedPageDeletesNothing() async {
        let rig = Rig()
        let stuck = ScriptedTransport(pages: [.success([directory + "posts/0034A0X7NJ52G", directory + "tags/00X8ZKQJ5PH4Q"])])
        #expect(await rig.deleteAll(rig.service(over: stuck)) == .malformedListing)
        #expect(rig.sdk.writeCalls.isEmpty)
    }

    @Test func aMissingLaterPageEndsTheListing() async {
        let rig = Rig()
        let page = [directory + "posts/0034A0X7NJ52G", directory + "tags/00X8ZKQJ5PH4Q"]
        let ends = ScriptedTransport(pages: [.success(page), .failure(.http(status: 404, contentType: nil, bodyPrefix: ""))])
        #expect(await rig.deleteAll(rig.service(over: ends)) == nil, "a 404 is an empty directory, on any page")
        #expect(rig.deletes == [directory + "tags/00X8ZKQJ5PH4Q", directory + "posts/0034A0X7NJ52G", profile])
    }

    @Test func aListingFailureOnALaterPageDeletesNothing() async {
        let rig = Rig()
        let page = [directory + "posts/0034A0X7NJ52G"]
        let fails = ScriptedTransport(pages: [.success(page), .failure(.http(status: 500, contentType: nil, bodyPrefix: ""))])
        #expect(await rig.deleteAll(rig.service(over: fails)) == .listing(.http(status: 500, contentType: nil, bodyPrefix: "")))
        #expect(rig.sdk.writeCalls.isEmpty, "the files already listed are not deleted without the rest")
    }

    @Test func aListingFailureDeletesNothing() async {
        let rig = Rig(["posts/0034A0X7NJ52G"])
        rig.transport.scriptListingFailures([.http(status: 500, contentType: "text/plain", bodyPrefix: "Internal server error")])
        #expect(await rig.deleteAll() == .listing(.http(status: 500, contentType: "text/plain", bodyPrefix: "Internal server error")))
        #expect(rig.sdk.writeCalls.isEmpty)

        let offline = Rig(["posts/0034A0X7NJ52G"])
        offline.transport.scriptListingFailures([.transport(.notConnectedToInternet)])
        #expect(await offline.deleteAll() == .listing(.transport(.notConnectedToInternet)))
        #expect(offline.sdk.writeCalls.isEmpty)

        let cancelled = Rig(["posts/0034A0X7NJ52G"])
        cancelled.transport.scriptListingFailures([.cancelled])
        #expect(await cancelled.deleteAll() == .cancelled, "a cancelled request is a cancelled deletion")
        #expect(cancelled.sdk.writeCalls.isEmpty)
    }

    @Test func unresolvableStorageDeletesNothing() async {
        let rig = Rig(["posts/0034A0X7NJ52G"])
        rig.sdk.setHomeserverResponse(["true", HomeserverStorageResolver.noHomeserverMessage], for: owner)
        #expect(await rig.deleteAll() == .storage(.homeserverNotFound))
        #expect(rig.transport.listCalls.isEmpty && rig.sdk.writeCalls.isEmpty)
    }

    @Test(.timeLimit(.minutes(1))) func cancellationStopsBeforeTheNextPage() async {
        let rig = Rig(["posts/0034A0X7NJ52G"])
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
        #expect(rig.transport.listCalls.isEmpty, "no page was asked for")
    }

    @Test func aCancelledWaitStopsTheRetries() async {
        let post = "posts/0034A0X7NJ52G"
        let rig = Rig([post])
        rig.sdk.failNextWrites(1, forURLsContaining: post)
        let service = AccountDeletionService(writes: rig.writes, transport: rig.transport, sleep: { _ in throw CancellationError() })

        #expect(await rig.deleteAll(service) == .cancelled)
        #expect(rig.deletes == [directory + post], "no second attempt, and profile.json stays")
    }

    @Test(.timeLimit(.minutes(1))) func cancellationStopsBeforeTheNextDelete() async {
        let rig = Rig(["posts/0034A0X7NJ52G", "settings.json", "tags/00X8ZKQJ5PH4Q"])
        rig.sdk.holdWrites()
        let service = rig.service()
        let deleting = Task { await rig.deleteAll(service) }
        await rig.sdk.waitUntilWritesHeld(1)

        deleting.cancel()
        rig.sdk.releaseWrites()
        #expect(await deleting.value == .cancelled)
        #expect(rig.deletes == [directory + "tags/00X8ZKQJ5PH4Q"], "the DELETE under way finished; no other was sent")
    }
}
