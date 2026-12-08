import Foundation
import Testing
@testable import PubkyApp

@MainActor
struct PreferencesModelTests {
    @Test func defaultsMatchTheWebSettingsState() {
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: SDKFixtures.pubky)
        #expect(model.preferences == .default)
        #expect(model.preferences.version == 1)
        #expect(model.preferences.privacy.showConfirm)
        #expect(model.preferences.privacy.blurCensored)
        #expect(!model.preferences.privacy.signOutInactive)
        #expect(model.preferences.notifications.follow)
        #expect(model.preferences.muted.isEmpty)
    }

    @Test func changesPersistPerPubkyAndStampUpdatedAt() {
        let store = InMemoryPreferencesStore()
        let model = PreferencesModel(store: store, pubky: SDKFixtures.pubky)
        model.update { $0.notifications.reply = false }
        model.setMuted(NexusFixtures.author, true)
        #expect(model.isMuted(NexusFixtures.author))
        #expect(model.preferences.updatedAt > 0)

        let reloaded = PreferencesModel(store: store, pubky: SDKFixtures.pubky)
        #expect(!reloaded.preferences.notifications.reply)
        #expect(reloaded.preferences.muted == [NexusFixtures.author])

        let other = PreferencesModel(store: store, pubky: NexusFixtures.author)
        #expect(other.preferences == .default, "another account on the device starts clean")
    }

    @Test func unmuteAndNoOpWritesDoNotStamp() {
        let store = InMemoryPreferencesStore()
        let model = PreferencesModel(store: store, pubky: SDKFixtures.pubky)
        model.update { _ in }
        #expect(model.preferences.updatedAt == 0, "no change, no write")
        model.setMuted(NexusFixtures.author, true)
        model.setMuted(NexusFixtures.author, true)
        #expect(model.preferences.muted == [NexusFixtures.author], "muting twice keeps one entry")
        model.setMuted(NexusFixtures.author, false)
        #expect(model.preferences.muted.isEmpty)
    }

    @Test func encodesWithTheWebFieldNames() throws {
        var prefs = LocalPreferences.default
        prefs.muted = ["abc"]
        let json = try JSONSerialization.jsonObject(with: JSONEncoder().encode(prefs)) as? [String: Any]
        #expect((json?["notifications"] as? [String: Any])?["tagProfile"] as? Bool == true)
        #expect((json?["privacy"] as? [String: Any])?["hideWhoToFollow"] as? Bool == false)
        #expect(json?["muted"] as? [String] == ["abc"])
        #expect(json?["version"] as? Int == 1)
    }

    @Test func userDefaultsStoreRoundTrips() {
        let suite = "PreferencesTests.\(UUID().uuidString)"
        let store = UserDefaultsPreferencesStore(suiteName: suite)
        defer { UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite) }
        #expect(store.read(pubky: "x") == nil)
        var prefs = LocalPreferences.default
        prefs.privacy.showConfirm = false
        store.write(prefs, pubky: "x")
        #expect(store.read(pubky: "x")?.privacy.showConfirm == false)
    }
}

private let syncViewer = SDKFixtures.pubky
private let syncTarget = NexusFixtures.author

private func syncService(_ sdk: FakePubkySDKClient) -> PreferencesSyncService {
    PreferencesSyncService(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: syncViewer, sessionSecret: SDKFixtures.sessionSecret)), pubky: syncViewer)
}

struct SettingsDocumentTests {
    @Test func encodesTheWebDocumentWithoutMutedAndKeepsModerationBot() throws {
        var prefs = LocalPreferences.default
        prefs.muted = ["x"]
        prefs.privacy.moderationBot = "bot"
        prefs.updatedAt = 42
        let json = try JSONSerialization.jsonObject(with: JSONEncoder().encode(SettingsDocument(prefs))) as? [String: Any]
        #expect(json?["muted"] == nil)
        #expect((json?["privacy"] as? [String: Any])?["moderationBot"] as? String == "bot")
        #expect(json?["updatedAt"] as? Int == 42)
        #expect(json?["version"] as? Int == 1)

        let plain = try JSONSerialization.jsonObject(with: JSONEncoder().encode(SettingsDocument(.default))) as? [String: Any]
        #expect((plain?["privacy"] as? [String: Any])?["moderationBot"] == nil, "absent when unset")
    }

    @Test func parsesLenientlyAndComparesLikeTheWeb() {
        let remote = SettingsDocument.parse(#"{"notifications":{"follow":false},"privacy":{"showConfirm":false,"moderationBot":"bot","legacyField":1},"updatedAt":10,"version":1,"language":"en"}"#)
        #expect(remote?.notifications.follow == false)
        #expect(remote?.notifications.reply == true, "missing fields keep defaults")
        #expect(remote?.privacy.showConfirm == false)
        #expect(remote?.privacy.moderationBot == "bot")
        var local = SettingsDocument(.default)
        local.updatedAt = 5
        #expect(remote!.isNewer(than: local))
        local.updatedAt = 20
        #expect(!remote!.isNewer(than: local))
        local.version = 0
        #expect(remote!.isNewer(than: local), "a higher version wins regardless of the stamp")
        #expect(SettingsDocument.parse("nope") == nil)
    }
}

@MainActor
struct PreferencesSyncTests {
    @Test func adoptsANewerRemoteDocumentAndTheHomeserverMuteList() async {
        let sdk = FakePubkySDKClient()
        let service = syncService(sdk)
        sdk.seedPublic(directory: "pubky://\(syncViewer)/pub/pubky.app/", files: [service.settingsURL: #"{"notifications":{"follow":false},"privacy":{"showConfirm":false},"updatedAt":9999999999999,"version":1}"#])
        sdk.seedPublic(directory: service.mutesDirectory, files: [service.mutesDirectory + syncTarget: #"{"created_at":1}"#])
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: syncViewer, sync: service)
        model.update { $0.notifications.reply = false }
        await model.syncFromHomeserver()
        #expect(model.preferences.notifications.follow == false, "remote toggles adopted")
        #expect(model.preferences.notifications.reply == true, "remote replaces local when newer")
        #expect(model.preferences.muted == [syncTarget], "homeserver mutes are the truth")
        #expect(model.lastError == nil)
    }

    @Test func pushesWhenLocalIsNewerCarryingTheModerationBot() async {
        let sdk = FakePubkySDKClient()
        let service = syncService(sdk)
        sdk.seedPublic(directory: "pubky://\(syncViewer)/pub/pubky.app/", files: [service.settingsURL: #"{"notifications":{},"privacy":{"moderationBot":"bot"},"updatedAt":1,"version":1}"#])
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: syncViewer, sync: service)
        model.update { $0.privacy.showConfirm = false }
        await model.syncFromHomeserver()
        let put = sdk.writeCalls.last { $0.url == service.settingsURL }
        #expect(put?.method == "PUT")
        #expect(put?.content.contains("\"moderationBot\":\"bot\"") == true)
        #expect(put?.content.contains("\"showConfirm\":false") == true)
        #expect(model.preferences.privacy.moderationBot == "bot")
    }

    @Test func firstRunWithoutARemoteDocumentPushesStampedDefaults() async {
        let sdk = FakePubkySDKClient()
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: syncViewer, sync: syncService(sdk))
        await model.syncFromHomeserver()
        #expect(model.preferences.updatedAt > 0)
        #expect(sdk.writeCalls.contains { $0.method == "PUT" && $0.url.hasSuffix("/settings.json") })
        #expect(model.preferences.muted.isEmpty)
    }

    // MARK: Mutes and the settings document

    /// The remote document of a device that changed a toggle at `updatedAt`.
    private static func remoteDocument(updatedAt: Int64, replyNotifications: Bool = true) -> String {
        #"{"notifications":{"reply":\#(replyNotifications)},"privacy":{},"updatedAt":\#(updatedAt),"version":1}"#
    }

    @Test(.timeLimit(.minutes(1))) func aMuteDoesNotMakeThisCopyNewerThanAnotherDevicesToggles() async {
        let sdk = FakePubkySDKClient()
        let service = syncService(sdk)
        // Another device turned reply notifications off at 200; this one last changed its toggles at 100 and has
        // been running since. The viewer then mutes someone here.
        sdk.seedPublic(directory: "pubky://\(syncViewer)/pub/pubky.app/", files: [service.settingsURL: Self.remoteDocument(updatedAt: 200, replyNotifications: false)])
        sdk.seedPublic(directory: service.mutesDirectory, files: [service.mutesDirectory + syncTarget: #"{"created_at":1}"#])
        var stale = LocalPreferences.default
        stale.updatedAt = 100
        let model = PreferencesModel(store: InMemoryPreferencesStore(initial: [syncViewer: stale]), pubky: syncViewer, sync: service)

        model.setMuted(syncTarget, true)
        await model.awaitIdle()
        #expect(model.preferences.updatedAt == 100, "mutes are not part of settings.json: they leave its stamp alone")

        await model.syncFromHomeserver()
        #expect(model.preferences.notifications.reply == false, "the other device's newer toggle is adopted")
        #expect(model.preferences.updatedAt == 200)
        #expect(!sdk.writeCalls.contains { $0.url == service.settingsURL }, "the stale toggles were not pushed over it")
        #expect(model.isMuted(syncTarget))
    }

    @Test func aToggleStillStampsTheDocumentAndAMuteAfterItKeepsTheStamp() {
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: syncViewer)
        model.update { $0.notifications.reply = false }
        let stamp = model.preferences.updatedAt
        #expect(stamp > 0)
        model.setMuted(syncTarget, true)
        model.setMuted(syncTarget, false)
        #expect(model.preferences.updatedAt == stamp)
        model.update { $0.privacy.showConfirm = false }
        #expect(model.preferences.updatedAt >= stamp, "a privacy toggle stamps like a notification one")
    }

    /// A sync stopped at its `mutes/` read (the settings read went through), with `documentUpdatedAt` remote.
    @MainActor
    private struct HeldListing {
        let sdk = FakePubkySDKClient()
        let service: PreferencesSyncService
        let model: PreferencesModel

        init(listing: [String], localMuted: [String] = []) {
            let service = syncService(sdk)
            // The same stamp on both sides and equal toggles: the sync has nothing to push or adopt.
            sdk.seedPublic(directory: "pubky://\(syncViewer)/pub/pubky.app/", files: [service.settingsURL: PreferencesSyncTests.remoteDocument(updatedAt: 0)])
            sdk.seedPublic(directory: service.mutesDirectory, files: Dictionary(uniqueKeysWithValues: listing.map { (service.mutesDirectory + $0, #"{"created_at":1}"#) }))
            var local = LocalPreferences.default
            local.muted = localMuted
            self.service = service
            model = PreferencesModel(store: InMemoryPreferencesStore(initial: [syncViewer: local]), pubky: syncViewer, sync: service)
            sdk.holdReads(afterCalls: 1)
        }
    }

    @Test(.timeLimit(.minutes(1))) func aMuteInFlightSurvivesASyncThatListsTheDirectoryWithoutIt() async {
        let rig = HeldListing(listing: [])
        let syncing = Task { await rig.model.syncFromHomeserver() }
        await rig.sdk.waitUntilReadsHeld(1)

        rig.sdk.holdWrites()
        rig.model.setMuted(syncTarget, true)
        await rig.sdk.waitUntilWritesHeld(1)
        #expect(rig.model.isMutePending(syncTarget))

        rig.sdk.releaseReads()
        await syncing.value
        #expect(rig.model.isMuted(syncTarget), "the listing predates the mute: it must not wipe it")

        rig.sdk.releaseWrites()
        await rig.model.awaitIdle()
        #expect(rig.model.isMuted(syncTarget))
        #expect(rig.model.lastError == nil)
    }

    @Test(.timeLimit(.minutes(1))) func anUnmuteInFlightSurvivesASyncThatStillListsTheTarget() async {
        let rig = HeldListing(listing: [syncTarget], localMuted: [syncTarget])
        let syncing = Task { await rig.model.syncFromHomeserver() }
        await rig.sdk.waitUntilReadsHeld(1)

        rig.sdk.holdWrites()
        rig.model.setMuted(syncTarget, false)
        await rig.sdk.waitUntilWritesHeld(1)

        rig.sdk.releaseReads()
        await syncing.value
        #expect(!rig.model.isMuted(syncTarget), "the listing still has the mutee: it must not bring the mute back")

        rig.sdk.releaseWrites()
        await rig.model.awaitIdle()
        #expect(!rig.model.isMuted(syncTarget))
    }

    @Test(.timeLimit(.minutes(1))) func aMuteWhoseWriteAlreadyFinishedSurvivesAListingReadBeforeIt() async {
        let rig = HeldListing(listing: [])
        let syncing = Task { await rig.model.syncFromHomeserver() }
        await rig.sdk.waitUntilReadsHeld(1)

        rig.model.setMuted(syncTarget, true)
        await rig.model.awaitIdle()
        #expect(!rig.model.isMutePending(syncTarget), "the write is done")

        rig.sdk.releaseReads()
        await syncing.value
        #expect(rig.model.isMuted(syncTarget), "the listing still predates it")
    }

    @Test(.timeLimit(.minutes(1))) func aFailedMuteInFlightDuringASyncRollsBackAndTheListingDoesNotResurrectIt() async {
        let rig = HeldListing(listing: [])
        let syncing = Task { await rig.model.syncFromHomeserver() }
        await rig.sdk.waitUntilReadsHeld(1)

        rig.sdk.setWriteFailure("Request failed: 500")
        rig.model.setMuted(syncTarget, true)
        rig.sdk.releaseReads()
        await syncing.value
        await rig.model.awaitIdle()
        #expect(!rig.model.isMuted(syncTarget), "the homeserver refused it")
        #expect(rig.model.lastError == .homeserver("Request failed: 500"))
    }

    @Test func theMergeKeepsTheListingOrderAndTheLocalAnswerForKeptTargets() {
        #expect(PreferencesModel.merged(listed: ["a", "b", "c"], local: ["z"], keeping: []) == ["a", "b", "c"], "nothing kept: the listing is the truth")
        #expect(PreferencesModel.merged(listed: ["a", "b"], local: ["b", "n"], keeping: ["n"]) == ["a", "b", "n"], "a new mute is added")
        #expect(PreferencesModel.merged(listed: ["a", "b"], local: ["a"], keeping: ["b"]) == ["a"], "an unmute in flight stays unmuted")
    }

    @Test(.timeLimit(.minutes(1))) func toggleChangesArePushedAfterADebounce() async {
        let sdk = FakePubkySDKClient()
        let sleeper = ManualSleeper()
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: syncViewer, sync: syncService(sdk), sleep: sleeper.sleep)
        model.update { $0.notifications.follow = false }
        model.update { $0.notifications.reply = false }
        await sleeper.waitUntilRequested(2)
        #expect(sleeper.requested == [PreferencesModel.pushDebounce, PreferencesModel.pushDebounce], "every toggle waits the debounce")
        #expect(sleeper.waiting == 1, "the second toggle replaced the first one's wait")
        #expect(sdk.writeCalls.isEmpty, "nothing is written inside the window")

        sleeper.fire()
        await model.awaitIdle()
        let puts = sdk.writeCalls.filter { $0.url.hasSuffix("/settings.json") }
        #expect(puts.count == 1, "coalesced into one document write")
        #expect(puts.first?.content.contains("\"reply\":false") == true)
        #expect(puts.first?.content.contains("\"follow\":false") == true)
    }

    @Test(.timeLimit(.minutes(1))) func muteWritesTheMuteObjectAndRollsBackOnFailure() async {
        let sdk = FakePubkySDKClient()
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: syncViewer, sync: syncService(sdk))
        model.setMuted(syncTarget, true)
        #expect(model.isMuted(syncTarget), "optimistic")
        await model.awaitIdle()
        let put = sdk.writeCalls.last
        #expect(put?.method == "PUT")
        #expect(put?.url == "pubky://\(syncViewer)/priv/social/v1/mutes/\(syncTarget).json")
        #expect(put?.content.contains("created_at") == true)

        model.setMuted(syncTarget, false)
        await model.awaitIdle()
        #expect(sdk.writeCalls.last?.method == "DELETE")
        #expect(!model.isMuted(syncTarget))

        sdk.setWriteFailure("Request failed: 500")
        model.setMuted(syncTarget, true)
        await model.awaitIdle()
        #expect(!model.isMuted(syncTarget), "rolled back")
        #expect(model.lastError == .homeserver("Request failed: 500"))
    }
}

@MainActor
struct MutedPagingTests {
    /// Regression: with the last loaded post hidden (muted author), the list must still page.
    @Test func loadMoreDoesNotDependOnTheLastRowBeingVisible() async {
        let http = FakeHTTPClient { request in
            let url = request.url!
            if url.path.hasSuffix("/v1/stream/posts") {
                let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
                if query.contains(where: { $0.name == "start" }) {
                    return .http(status: 200, body: NexusFixtures.data((0..<10).map { NexusFixtures.postJSON(id: "OLD\($0)", author: SDKFixtures.pubky, content: "older \($0)", indexedAt: 1_000_000 - Int64($0)) }))
                }
                return .http(status: 200, body: NexusFixtures.data((0..<10).map { NexusFixtures.postJSON(id: "NEW\($0)", content: "muted author \($0)", indexedAt: 2_000_000 - Int64($0)) }))
            }
            return NexusFixtures.responder()(request)
        }
        let repo = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let model = HomeTimelineModel(repository: repo, viewer: SDKFixtures.pubky, filter: FeedFilter(reach: .all))
        await model.onAppear()
        #expect(model.posts.count == 10)
        #expect(!model.reachedEnd)
        // The view hides all ten (muted author) and asks for more without naming the last row.
        await model.loadMore()
        #expect(model.posts.count == 20)
        #expect(model.posts.suffix(10).allSatisfy { $0.details.author == SDKFixtures.pubky })
        #expect(http.requests.filter { $0.url?.path.hasSuffix("/v1/stream/posts") == true }.count == 2)
    }
}
