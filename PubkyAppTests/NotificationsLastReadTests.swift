import Foundation
import Testing
@testable import PubkyApp

/// Clearing notifications is shared with the web and other devices through `last_read` on the homeserver
/// (`PubkyAppLastRead`, Unix ms), as the web's `markAllAsRead` and bootstrap read and write it.
@MainActor
struct NotificationsLastReadTests {
    private let viewer = SDKFixtures.pubky
    /// The newest of the three notifications Nexus lists.
    private let newest: NexusTimestamp = 1_789_600_000_000

    private func nexus() -> NexusRepository {
        let notifications = NexusFixtures.data((0..<3).map { ["timestamp": newest - Int64($0) * 1_000, "body": ["type": "follow", "followed_by": NexusFixtures.author]] as [String: Any] })
        let http = FakeHTTPClient { request in
            guard let url = request.url, url.path.hasSuffix("/notifications") else { return NexusFixtures.responder()(request) }
            return .http(status: 200, body: notifications)
        }
        return NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
    }

    private func sync(_ sdk: FakePubkySDKClient) -> PreferencesSyncService {
        PreferencesSyncService(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret)), pubky: viewer)
    }

    private func seedLastRead(_ sdk: FakePubkySDKClient, _ timestamp: NexusTimestamp) {
        let service = sync(sdk)
        sdk.seedPublic(directory: "pubky://\(viewer)/pub/pubky.app/", files: [service.lastReadURL: #"{"timestamp":\#(timestamp)}"#])
    }

    private func lastReadWrites(_ sdk: FakePubkySDKClient) -> [String] {
        let url = sync(sdk).lastReadURL
        return sdk.writeCalls.filter { $0.method == "PUT" && $0.url == url }.map(\.content)
    }

    @Test func theMarkLivesAtTheWebsPath() {
        #expect(sync(FakePubkySDKClient()).lastReadURL == "pubky://\(viewer)/pub/pubky.app/last_read")
    }

    @Test func notificationsReadOnAnotherDeviceAreNotNewHere() async {
        let sdk = FakePubkySDKClient()
        seedLastRead(sdk, newest - 1_000)
        let model = NotificationsModel(repository: nexus(), pubky: viewer, defaults: nil, sync: sync(sdk))
        await model.onAppear()
        #expect(model.items.count == 3)
        #expect(model.lastSeen == newest - 1_000)
        #expect(model.unreadCount == 1, "only the one newer than the shared mark")
    }

    @Test func anEarlierSharedMarkDoesNotBringBackWhatWasReadHere() async {
        let sdk = FakePubkySDKClient()
        seedLastRead(sdk, newest - 2_000)
        let defaults = UserDefaults(suiteName: #function)!
        defaults.removePersistentDomain(forName: #function)
        defaults.set(Int64(newest), forKey: AccountDefaults.notificationsLastSeenKey(viewer))
        let model = NotificationsModel(repository: nexus(), pubky: viewer, defaults: defaults, sync: sync(sdk))
        await model.onAppear()
        #expect(model.lastSeen == newest)
        #expect(model.unreadCount == 0)
    }

    @Test func openingTheListWritesTheNewestNotificationsTimestamp() async {
        let sdk = FakePubkySDKClient()
        let model = NotificationsModel(repository: nexus(), pubky: viewer, defaults: nil, sync: sync(sdk))
        await model.onAppear()
        #expect(model.unreadCount == 3, "no shared mark yet")

        model.markSeen()
        await model.lastReadWrite?.value
        #expect(model.unreadCount == 0)
        #expect(lastReadWrites(sdk) == [#"{"timestamp":\#(newest)}"#])
    }

    @Test func aLaterSharedMarkIsNotMovedBack() async {
        let sdk = FakePubkySDKClient()
        let model = NotificationsModel(repository: nexus(), pubky: viewer, defaults: nil, sync: sync(sdk))
        await model.onAppear()
        // Another device read further while this one was open.
        seedLastRead(sdk, newest + 5_000)

        model.markSeen()
        await model.lastReadWrite?.value
        #expect(lastReadWrites(sdk).isEmpty)
    }

    @Test func whenTheMarkCannotBeReadNothingIsWrittenAndThisDeviceStillMarksItsOwn() async {
        let sdk = FakePubkySDKClient()
        sdk.setReadFailure("Request failed: 503", forURLsContaining: "last_read")
        let model = NotificationsModel(repository: nexus(), pubky: viewer, defaults: nil, sync: sync(sdk))
        await model.onAppear()
        #expect(model.items.count == 3, "the list does not wait on the mark")

        model.markSeen()
        await model.lastReadWrite?.value
        #expect(model.unreadCount == 0)
        #expect(lastReadWrites(sdk).isEmpty)
    }

    @Test func comingBackAdoptsWhatTheWebMarkedMeanwhile() async {
        let sdk = FakePubkySDKClient()
        let model = NotificationsModel(repository: nexus(), pubky: viewer, defaults: nil, sync: sync(sdk))
        await model.onAppear()
        #expect(model.unreadCount == 3)

        seedLastRead(sdk, newest)
        await model.syncLastRead()
        #expect(model.unreadCount == 0)
    }
}
