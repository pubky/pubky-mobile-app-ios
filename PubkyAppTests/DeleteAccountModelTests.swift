import Foundation
import os
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let directory = AccountDeletionService.appDirectory(owner)
private let profile = SocialWriteService.profileURI(owner)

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

/// Lets whatever else can run, on the main actor and off it, run. A check that something has NOT happened can only be
/// best effort, so the tests that use this also check what that thing would have changed.
private func settle() async {
    for _ in 0..<50 {
        await Task.detached {}.value
        await Task.yield()
    }
}

/// A task that holds the profile lock until the test opens the gate, standing in for a profile save in flight.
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

/// The local data store, recording when it was emptied relative to the listing, the writes and the stored profile.
private final class RecordingStore: AccountScopedStore {
    struct Removal: Equatable, Sendable {
        let listCalls: Int
        let writeCalls: Int
        /// The viewer's `profile.json` on the fake homeserver at that moment, nil when it is gone.
        let profile: String?
    }

    private let removals = OSAllocatedUnfairLock(initialState: [Removal]())
    private let transport: FakeBlobTransport
    private let sdk: FakePubkySDKClient

    init(transport: FakeBlobTransport, sdk: FakePubkySDKClient) {
        self.transport = transport
        self.sdk = sdk
    }

    var all: [Removal] { removals.withLock { $0 } }

    func activate(pubky: String) async {}

    func removeAll() async {
        let read = try? await sdk.getPublic(url: profile)
        let removal = Removal(listCalls: transport.listCalls.count, writeCalls: sdk.writeCalls.count, profile: read)
        removals.withLock { $0.append(removal) }
    }
}

/// What `onDeleted` saw.
@MainActor
private final class Events {
    var deleted = 0
    /// The model's progress each time `onDeleted` ran.
    var progressAtDeletion: [Int] = []
    var probe: @MainActor () -> Int = { -1 }
    /// How many times `onMigrated` ran.
    var migrated = 0
}

/// The messages of a status model's `onFailure`.
@MainActor
private final class Failures {
    var messages: [String] = []
}

/// A fake homeserver with a listing and the viewer's `profile.json`, a profile lock, and the model.
@MainActor
private final class Rig {
    let sdk = FakePubkySDKClient()
    let transport = FakeBlobTransport()
    let activity = ManualBackgroundActivity()
    let events = Events()
    let localProfile: LocalProfileModel
    let localData: RecordingStore
    let writes: SocialWriteService
    let model: DeleteAccountModel

    init(_ files: [String] = ["posts/0034A0X7NJ52G", "settings.json", "tags/00X8ZKQJ5PH4Q"], signedIn: Bool = true) {
        let store = InMemorySessionStore(initial: signedIn ? StoredSession(pubky: owner, sessionSecret: SDKFixtures.sessionSecret) : nil)
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let localProfile = LocalProfileModel(viewer: owner, repository: repository)
        let localData = RecordingStore(transport: transport, sdk: sdk)
        let writes = SocialWriteService(sdk: sdk, store: store, pubky: owner)
        let events = events
        self.localProfile = localProfile
        self.localData = localData
        self.writes = writes
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: owner)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        sdk.setPublicFile(SDKFixtures.profileJSON, at: profile)
        sdk.storeWrites(toURLsContaining: "/profile.json")
        transport.setListing(files.map { directory + $0 })
        model = DeleteAccountModel(
            viewer: owner,
            writes: writes,
            transport: transport,
            localProfile: localProfile,
            localData: localData,
            backgroundActivity: activity,
            sleep: { _ in },
            onDeleted: {
                events.deleted += 1
                events.progressAtDeletion.append(events.probe())
            },
            onMigrated: { events.migrated += 1 }
        )
        events.probe = { [model] in model.progress }
    }

    /// A status model over the same session and profile lock.
    func statusModel(_ failures: Failures) -> ProfileStatusModel {
        ProfileStatusModel(viewer: owner, writes: writes, localProfile: localProfile) { failures.messages.append($0) }
    }

    /// The URLs DELETEd, in order, failed attempts included.
    var deletes: [String] { sdk.writeCalls.filter { $0.method == "DELETE" }.map(\.url) }
    var puts: [String] { sdk.writeCalls.filter { $0.method == "PUT" }.map(\.url) }
}

/// The Delete Account dialog's model (architecture.md, Deleting the account; web `useDeleteAccount` and
/// `profile.test.ts`).
@MainActor
struct DeleteAccountModelTests {
    @Test func theCacheGoesFirstThenTheFilesThenSignOut() async {
        let rig = Rig()
        await rig.model.delete()?.value

        #expect(rig.localData.all == [RecordingStore.Removal(listCalls: 0, writeCalls: 0, profile: SDKFixtures.profileJSON)], "emptied before the first listing and the first DELETE")
        #expect(rig.deletes == ["tags/00X8ZKQJ5PH4Q", "settings.json", "posts/0034A0X7NJ52G"].map { directory + $0 } + [profile])
        #expect(rig.events.deleted == 1)
        #expect(rig.events.progressAtDeletion == [100], "signed out after the last file")
        #expect(rig.model.isDeleting && rig.model.failure == nil, "busy until the screen goes with the sign-out")
        #expect(rig.activity.begun == ["app.pubky.mobile.account-deletion"] && rig.activity.ended.count == 1)
    }

    @Test func aMigratedAccountDeletesNothingAndSignsOut() async {
        let rig = Rig()
        rig.sdk.setPublicFile("{}", at: SocialEpochProbe.profileURL(owner))
        await rig.model.delete()?.value

        #expect(rig.events.migrated == 1, "signed out with the explanation")
        #expect(rig.events.deleted == 0)
        #expect(!rig.model.isDeleting, "never left busy if sign-out did not dismiss the dialog")
        #expect(rig.localData.all.isEmpty, "the local copy stays: the probe runs before the wipe")
        #expect(rig.deletes.isEmpty && rig.puts.isEmpty, "nothing is deleted: the v1 account would stay live")
        #expect(rig.transport.listCalls.isEmpty)
        #expect(rig.sdk.publicReadCalls == [SocialEpochProbe.profileURL(owner)], "the probe is the first thing")
        #expect(rig.activity.ended.count == 1)
    }

    @Test(.timeLimit(.minutes(1))) func backgroundExpiryDuringTheProbeStopsBeforeWipingLocalData() async {
        let rig = Rig()
        rig.sdk.holdReads()
        let deleting = rig.model.delete()
        await rig.sdk.waitUntilReadsHeld(1)

        rig.activity.expire()
        rig.sdk.releaseReads()
        await deleting?.value

        #expect(rig.localData.all.isEmpty, "the local copy is untouched when background time ran out during the probe")
        #expect(rig.deletes.isEmpty && rig.puts.isEmpty)
        #expect(rig.transport.listCalls.isEmpty)
        #expect(rig.model.failure?.message == DeleteAccountModel.failureMessage)
        #expect(!rig.model.isDeleting && rig.model.progress == 0)
        #expect(rig.events.deleted == 0 && rig.events.migrated == 0)
        #expect(rig.activity.ended.count == 1, "ended once, by the expiry")
    }

    @Test(.timeLimit(.minutes(1))) func backgroundExpiryWhileWaitingForTheProfileLockStopsBeforeWipingLocalData() async {
        let rig = Rig()
        let gate = Gate()
        let holding = Task {
            await rig.localProfile.withWriteLock { await gate.wait() }
        }
        await gate.untilWaiting()

        let deleting = rig.model.delete()
        await settle()
        #expect(rig.sdk.publicReadCalls == [SocialEpochProbe.profileURL(owner)], "the probe finished; deletion is waiting for the lock")
        #expect(rig.localData.all.isEmpty && rig.transport.listCalls.isEmpty)

        rig.activity.expire()
        gate.open()
        await holding.value
        await deleting?.value

        #expect(rig.localData.all.isEmpty, "the local copy is untouched when background time ran out waiting for the lock")
        #expect(rig.deletes.isEmpty && rig.puts.isEmpty)
        #expect(rig.transport.listCalls.isEmpty)
        #expect(rig.model.failure?.message == DeleteAccountModel.failureMessage)
        #expect(!rig.model.isDeleting && rig.model.progress == 0)
        #expect(rig.events.deleted == 0 && rig.events.migrated == 0)
        #expect(rig.activity.ended.count == 1, "ended once, by the expiry")
    }

    @Test func noAnswerFromTheProbeFailsWithNothingDeleted() async {
        let rig = Rig()
        rig.sdk.setReadFailure(.unreachable, forURLsContaining: "/pub/social/v1/")
        await rig.model.delete()?.value

        #expect(rig.model.failure?.message == DeleteAccountModel.failureMessage)
        #expect(!rig.model.isDeleting && rig.model.progress == 0)
        #expect(rig.events.deleted == 0 && rig.events.migrated == 0)
        #expect(rig.localData.all.isEmpty && rig.deletes.isEmpty)
        #expect(rig.activity.ended.count == 1)
    }

    @Test(.timeLimit(.minutes(1))) func theButtonReadsTheWebsProgress() async {
        let rig = Rig()
        #expect(rig.model.confirmTitle == "Delete Account")
        rig.sdk.holdWrites()
        let deleting = rig.model.delete()
        #expect(rig.model.confirmTitle == "Deleting... 0%")
        await rig.sdk.waitUntilWritesHeld(1)

        rig.sdk.releaseNextWrite()
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.confirmTitle == "Deleting... 25%", "the first of four DELETEs is done and the second is under way")

        rig.sdk.releaseWrites()
        await deleting?.value
        #expect(rig.model.confirmTitle == "Deleting... 100%")
    }

    @Test(.timeLimit(.minutes(1))) func aSecondTapWhileDeletingDoesNothing() async {
        let rig = Rig()
        rig.sdk.holdWrites()
        let first = rig.model.delete()
        #expect(first != nil)
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.delete() == nil, "the web's inFlight")

        rig.sdk.releaseWrites()
        await first?.value
        #expect(rig.localData.all.count == 1 && rig.events.deleted == 1)
        #expect(rig.deletes.count == 4, "one deletion: three files and profile.json")
    }

    @Test func aFailureShowsTheWebsMessageAndAllowsARetry() async {
        let rig = Rig(["posts/0034A0X7NJ52G"])
        rig.sdk.failNextWrites(3, forURLsContaining: "/posts/")
        await rig.model.delete()?.value

        #expect(!rig.model.isDeleting && rig.model.progress == 0)
        #expect(rig.model.failure?.message == DeleteAccountModel.failureMessage)
        #expect(rig.model.failure?.message == "Failed to delete account. Please try again.")
        #expect(rig.model.confirmTitle == "Delete Account")
        #expect(rig.events.deleted == 0, "no sign-out")
        #expect(rig.activity.ended.count == 1)
        #expect(!rig.deletes.contains(profile), "profile.json is still there")

        // Retry: the failures are used up, so it starts over and finishes.
        let first = rig.model.failure
        await rig.model.delete()?.value
        #expect(rig.model.failure == nil, "a new deletion takes the old message down")
        #expect(first != nil)
        #expect(rig.events.deleted == 1)
        #expect(rig.localData.all.count == 2, "it lists and wipes again")
        #expect(rig.deletes.last == profile)
    }

    @Test func dismissingAFailureTakesDownOnlyThatOne() async throws {
        let rig = Rig(signedIn: false)
        await rig.model.delete()?.value
        let failure = try #require(rig.model.failure)
        rig.model.dismissFailure(ProfileSaveError(message: failure.message))
        #expect(rig.model.failure == failure, "another failure's id leaves it")
        rig.model.dismissFailure(failure)
        #expect(rig.model.failure == nil)
    }

    @Test(.timeLimit(.minutes(1))) func aStatusSetDuringTheDeletionIsRefused() async {
        let rig = Rig()
        rig.sdk.holdWrites()
        let deleting = rig.model.delete()
        await rig.sdk.waitUntilWritesHeld(1)

        let failures = Failures()
        let status = rig.statusModel(failures)
        let setting = status.set("away", over: 100)
        await settle()
        rig.sdk.releaseWrites()
        await deleting?.value
        await setting.value

        #expect(failures.messages == [ProfileStatusModel.deletedProfileMessage], "it read a 404")
        #expect(rig.puts.isEmpty, "profile.json is not written back")
        #expect(rig.deletes.last == profile)
        #expect(status.saved == nil && status.pending == nil)
    }

    @Test(.timeLimit(.minutes(1))) func theDeletionWaitsForAStatusWriteInFlight() async {
        let rig = Rig()
        rig.sdk.holdWrites()
        let failures = Failures()
        let setting = rig.statusModel(failures).set("away", over: 100)
        await rig.sdk.waitUntilWritesHeld(1)

        let deleting = rig.model.delete()
        await settle()
        #expect(rig.localData.all.isEmpty && rig.transport.listCalls.isEmpty, "nothing is wiped or listed while the status is being written")
        #expect(rig.deletes.isEmpty)

        rig.sdk.releaseWrites()
        await setting.value
        await deleting?.value
        #expect(failures.messages.isEmpty)
        #expect(rig.puts == [profile], "the status was written first")
        #expect(rig.localData.all.first?.profile?.contains(#""status":"away""#) == true, "and was stored before the cache was wiped")
        #expect(rig.deletes.last == profile && rig.events.deleted == 1)
    }

    @Test(.timeLimit(.minutes(1))) func backgroundExpiryCancelsAndReportsAFailure() async {
        let rig = Rig()
        rig.sdk.holdWrites()
        let deleting = rig.model.delete()
        await rig.sdk.waitUntilWritesHeld(1)

        rig.activity.expire()
        rig.sdk.releaseWrites()
        await deleting?.value

        #expect(rig.deletes.count == 1, "the DELETE under way finished; no other was sent")
        #expect(rig.model.failure?.message == DeleteAccountModel.failureMessage)
        #expect(!rig.model.isDeleting && rig.model.progress == 0)
        #expect(rig.events.deleted == 0)
        #expect(rig.activity.ended.count == 1, "ended once, by the expiry")
    }

    @Test func noSessionDeletesAndWipesNothing() async {
        let rig = Rig(signedIn: false)
        await rig.model.delete()?.value

        #expect(rig.localData.all.isEmpty, "the cache is kept")
        #expect(rig.sdk.writeCalls.isEmpty && rig.transport.listCalls.isEmpty)
        #expect(rig.model.failure?.message == DeleteAccountModel.failureMessage)
        #expect(!rig.model.isDeleting)
        #expect(rig.events.deleted == 0)
    }
}
