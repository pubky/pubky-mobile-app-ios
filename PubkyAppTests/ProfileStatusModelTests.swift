import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let profileURI = "pubky://\(viewer)/pub/pubky.app/profile.json"

private func ffiError(_ status: String) -> String {
    "Failed to put: Request failed: Server responded with an error: \(status) - x"
}

/// The messages `onFailure` was given.
@MainActor
private final class Failures {
    var messages: [String] = []
}

/// Lets whatever else can run, on the main actor and off it, run. A check that something has NOT happened can only be
/// best effort, so the tests that use this also check what that thing would have changed.
private func settle() async {
    for _ in 0..<50 {
        await Task.detached {}.value
        await Task.yield()
    }
}

/// A task that holds the profile lock until the test opens the gate, standing in for an Edit profile save in flight.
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

/// A fake homeserver holding the viewer's `profile.json` (written PUTs are stored), a session, a profile lock and a model.
@MainActor
private struct Rig {
    let sdk = FakePubkySDKClient()
    let writes: SocialWriteService
    let localProfile: LocalProfileModel
    let failures = Failures()
    let model: ProfileStatusModel

    init(signedIn: Bool = true, published: String? = SDKFixtures.profileJSON) {
        let store = InMemorySessionStore(initial: signedIn ? StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret) : nil)
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let localProfile = LocalProfileModel(viewer: viewer, repository: repository)
        let writes = SocialWriteService(sdk: sdk, store: store, pubky: viewer)
        self.localProfile = localProfile
        self.writes = writes
        sdk.setPublicFile(published, at: profileURI)
        sdk.storeWrites(toURLsContaining: "/profile.json")
        let failures = failures
        model = ProfileStatusModel(viewer: viewer, writes: writes, localProfile: localProfile) { failures.messages.append($0) }
    }

    /// The viewer as Nexus serves them.
    func details(_ status: String?, _ indexedAt: Int64) -> NexusUserDetails {
        NexusUserDetails(id: viewer, name: "Satoshi", bio: "", image: nil, links: nil, status: status, indexedAt: indexedAt)
    }

    var profilePuts: [(method: String, url: String, content: String)] {
        sdk.writeCalls.filter { $0.method == "PUT" && $0.url == profileURI }
    }

    /// The `status` of each profile PUT, in order.
    var putStatuses: [String?] { puts(field: "status") }

    /// The `name` of each profile PUT, in order.
    var putNames: [String?] { puts(field: "name") }

    private func puts(field: String) -> [String?] {
        profilePuts.map { (try? JSONSerialization.jsonObject(with: Data($0.content.utf8)) as? [String: Any])?[field] as? String }
    }
}

/// Setting the viewer's status (architecture.md, Profile status; web `profile.test.ts` `commitUpdateStatus`).
@MainActor
struct ProfileStatusModelTests {
    @Test func aStatusChangesOnlyStatusInAFreshRead() async throws {
        let image = "pubky://\(viewer)/pub/pubky.app/files/0035Q4D3H1SF0"
        let published = #"{"name":"Test User","bio":"Test bio","image":"\#(image)","links":[{"title":"WEBSITE","url":"https://example.com/"}],"status":"working"}"#
        let rig = Rig(published: published)
        // Only the homeserver's copy counts: Nexus is not asked at all.
        await rig.model.set("🪚building", over: 100).value

        let put = try #require(rig.profilePuts.first)
        #expect(rig.profilePuts.count == 1)
        let json = try #require(JSONSerialization.jsonObject(with: Data(put.content.utf8)) as? [String: Any])
        #expect(json["name"] as? String == "Test User")
        #expect(json["bio"] as? String == "Test bio")
        #expect(json["image"] as? String == image)
        #expect(json["links"] as? [[String: String]] == [["title": "WEBSITE", "url": "https://example.com/"]])
        #expect(json["status"] as? String == "🪚building")
        #expect(rig.sdk.publicReadCalls == [profileURI], "one fresh read of profile.json")
        #expect(rig.failures.messages.isEmpty, "a success shows nothing")
    }

    @Test func theSavedStatusShowsUntilNexusHasANewerProfile() async {
        let rig = Rig()
        let task = rig.model.set("working", over: 100)
        #expect(rig.model.pending == "working")
        #expect(rig.model.shown(rig.details("🌴 Vacationing", 100)) == "working", "at once, before the write")

        await task.value
        #expect(rig.model.pending == nil)
        #expect(rig.model.saved == ProfileStatusModel.Saved(status: "working", over: 100))
        #expect(rig.model.shown(rig.details("🌴 Vacationing", 100)) == "working", "Nexus has not indexed the save yet")
        #expect(rig.localProfile.entry == nil, "the session's profile entry is left alone")

        #expect(rig.model.shown(rig.details("away", 101)) == "away", "a newer Nexus profile: a status set on another client")
        #expect(rig.model.shown(rig.details("working", 101)) == "working", "or the save, once indexed")
    }

    @Test func noStatusIsWrittenAsItsKey() async {
        let rig = Rig()
        await rig.model.set("noStatus", over: 100).value
        #expect(rig.putStatuses == ["noStatus"])
    }

    @Test func aDeletedProfileIsNotRecreated() async {
        let rig = Rig(published: nil)
        await rig.model.set("away", over: 100).value
        #expect(rig.sdk.writeCalls.isEmpty, "no PUT")
        #expect(rig.failures.messages == [ProfileStatusModel.deletedProfileMessage])
        #expect(rig.model.pending == nil && rig.model.saved == nil)
        #expect(rig.model.shown(rig.details("🌴 Vacationing", 100)) == "🌴 Vacationing")
    }

    @Test func aFailedReadOrUnreadableProfileSendsNothing() async {
        let failedRead = Rig()
        failedRead.sdk.setReadFailure(ffiError("503 Service Unavailable"))
        await failedRead.model.set("away", over: 100).value
        #expect(failedRead.sdk.writeCalls.isEmpty)
        #expect(failedRead.failures.messages == [ProfileStatusModel.failedMessage])

        let notJSON = Rig(published: "not json")
        await notJSON.model.set("away", over: 100).value
        #expect(notJSON.sdk.writeCalls.isEmpty)
        #expect(notJSON.failures.messages == [ProfileStatusModel.failedMessage])

        let noName = Rig(published: #"{"bio":"no name"}"#)
        await noName.model.set("away", over: 100).value
        #expect(noName.sdk.writeCalls.isEmpty)
        #expect(noName.failures.messages == [ProfileStatusModel.failedMessage])
        #expect(noName.model.pending == nil && noName.model.saved == nil)
    }

    @Test func aFailedPutKeepsTheOldStatus() async {
        let rig = Rig()
        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"))
        let task = rig.model.set("away", over: 100)
        #expect(rig.model.shown(rig.details("🌴 Vacationing", 100)) == "away", "while it is written")
        await task.value

        #expect(rig.failures.messages == [ProfileStatusModel.failedMessage])
        #expect(rig.model.saved == nil && rig.model.pending == nil)
        #expect(rig.model.shown(rig.details("🌴 Vacationing", 100)) == "🌴 Vacationing", "rolled back to what is published")
    }

    @Test func noSessionSaysCouldNotLoadProfile() async {
        let rig = Rig(signedIn: false)
        await rig.model.set("away", over: 100).value
        #expect(rig.failures.messages == [ProfileStatusModel.noProfileMessage])
        #expect(rig.sdk.publicReadCalls.isEmpty && rig.sdk.writeCalls.isEmpty)
        #expect(rig.model.pending == nil && rig.model.saved == nil)
    }

    @Test(.timeLimit(.minutes(1))) func overlappingChoicesRunInOrder() async {
        let rig = Rig()
        rig.sdk.holdReads()
        let first = rig.model.set("away", over: 100)
        let second = rig.model.set("sick", over: 100)
        await rig.sdk.waitUntilReadsHeld(1)
        await settle()
        #expect(rig.sdk.publicReadCalls.count == 1, "the second choice waits for the first's whole write")

        rig.sdk.releaseReads()
        await first.value
        await second.value
        #expect(rig.putStatuses == ["away", "sick"])
        #expect(rig.sdk.publicReadCalls.count == 2)
        #expect(rig.model.saved?.status == "sick")
    }

    @Test(.timeLimit(.minutes(1))) func aLaterChoiceStaysPendingWhenAnEarlierOneFinishes() async {
        let rig = Rig()
        rig.sdk.holdWrites()
        let first = rig.model.set("away", over: 100)
        let second = rig.model.set("sick", over: 100)
        await rig.sdk.waitUntilWritesHeld(1)
        rig.sdk.releaseNextWrite()
        await first.value

        #expect(rig.model.saved?.status == "away")
        #expect(rig.model.pending == "sick", "the later choice is still being written")
        #expect(rig.model.shown(rig.details("🌴 Vacationing", 100)) == "sick")

        rig.sdk.releaseWrites()
        await second.value
        #expect(rig.model.pending == nil)
        #expect(rig.model.saved?.status == "sick")
    }

    @Test func aFailureDoesNotStopTheNextWrite() async {
        let rig = Rig()
        rig.sdk.failNextWrites(1, forURLsContaining: "/profile.json")
        let first = rig.model.set("away", over: 100)
        let second = rig.model.set("sick", over: 100)
        await first.value
        await second.value

        #expect(rig.failures.messages == [ProfileStatusModel.failedMessage])
        #expect(rig.putStatuses == ["away", "sick"], "both were sent")
        #expect(rig.model.saved?.status == "sick")
        #expect(rig.model.pending == nil)
    }

    @Test func aFailedLaterChoiceShowsTheEarlierSave() async {
        let rig = Rig()
        await rig.model.set("away", over: 100).value
        rig.sdk.setWriteFailure(ffiError("503 Service Unavailable"))
        await rig.model.set("sick", over: 100).value

        #expect(rig.failures.messages == [ProfileStatusModel.failedMessage])
        #expect(rig.model.saved?.status == "away")
        #expect(rig.model.shown(rig.details("🌴 Vacationing", 100)) == "away")
    }

    @Test(.timeLimit(.minutes(1))) func theWriteWaitsForAProfileSaveInFlight() async {
        let rig = Rig()
        let gate = Gate()
        // An Edit profile save in flight: it holds the lock and, when let go, writes a new name.
        let renamed = #"{"name":"Edited","bio":"","links":[],"status":"🌴 Vacationing"}"#
        let editing = Task {
            await rig.localProfile.withWriteLock {
                await gate.wait()
                try? await rig.writes.put(url: profileURI, json: renamed)
            }
        }
        await gate.untilWaiting()

        let task = rig.model.set("away", over: 100)
        await settle()
        #expect(rig.sdk.publicReadCalls.isEmpty && rig.sdk.writeCalls.isEmpty, "nothing is read while another profile write holds the lock")
        #expect(rig.model.pending == "away")

        gate.open()
        await editing.value
        await task.value
        #expect(rig.putNames == ["Edited", "Edited"], "the status was written over the save's profile, which it read after the save")
        #expect(rig.putStatuses == ["🌴 Vacationing", "away"])
        #expect(rig.model.saved?.status == "away")
    }
}
