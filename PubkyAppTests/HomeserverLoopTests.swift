import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let feedsDirectory = CustomFeedsRepository.directory(for: viewer)

/// A fake SDK whose homeserver has the fixture's two saved feeds.
private func sdkWithFeeds() -> FakePubkySDKClient {
    let sdk = FakePubkySDKClient()
    sdk.seedPublic(directory: feedsDirectory, files: NexusFixtures.customFeedFiles)
    return sdk
}

private func fetchOutcome(_ repository: CustomFeedsRepository) -> Task<CustomFeedsError?, Never> {
    Task {
        do throws(CustomFeedsError) {
            _ = try await repository.fetch(viewer)
            return nil
        } catch {
            return error
        }
    }
}

/// The custom-feeds loop is one `list` and N sequential `get`s that cannot be interrupted, so it stops between
/// calls when its task is cancelled (a screen left, the account signed out).
struct CustomFeedsCancellationTests {
    @Test(.timeLimit(.minutes(1))) func cancelledWhileListingItReadsNothingAndCachesNothing() async {
        let sdk = sdkWithFeeds()
        let cache = NexusCache.inMemoryOnly()
        let repository = CustomFeedsRepository(sdk: sdk, cache: cache)
        sdk.holdReads()

        let task = fetchOutcome(repository)
        await sdk.waitUntilReadsHeld(1)
        task.cancel()
        sdk.releaseReads()

        #expect(await task.value == .cancelled)
        #expect(sdk.publicReadCalls == [feedsDirectory], "the listing was already in flight; no file was read after it")
        guard case .miss = await repository.cached(viewer) else { Issue.record("a cancelled fetch must cache nothing"); return }
    }

    /// A 404 writes an empty list to the cache, so the cancel check has to come before it.
    @Test(.timeLimit(.minutes(1))) func cancelledWhileListingAMissingDirectoryCachesNothing() async {
        let sdk = FakePubkySDKClient()
        let cache = NexusCache.inMemoryOnly()
        let repository = CustomFeedsRepository(sdk: sdk, cache: cache)
        sdk.holdReads()

        let task = fetchOutcome(repository)
        await sdk.waitUntilReadsHeld(1)
        task.cancel()
        sdk.releaseReads()

        #expect(await task.value == .cancelled)
        guard case .miss = await repository.cached(viewer) else { Issue.record("a cancelled fetch must cache nothing"); return }
    }

    @Test(.timeLimit(.minutes(1))) func cancelledBetweenFilesStopsBeforeTheNextOneAndDoesNotCacheHalfAList() async {
        let sdk = sdkWithFeeds()
        let cache = NexusCache.inMemoryOnly()
        let repository = CustomFeedsRepository(sdk: sdk, cache: cache)
        sdk.holdReads(afterCalls: 1)

        let task = fetchOutcome(repository)
        await sdk.waitUntilReadsHeld(1)
        task.cancel()
        sdk.releaseReads()

        #expect(await task.value == .cancelled)
        #expect(sdk.publicReadCalls.count == 2, "the listing and the file in flight, not the second file: \(sdk.publicReadCalls)")
        guard case .miss = await repository.cached(viewer) else { Issue.record("one feed of two must not pass for the list"); return }
    }

    @Test func uncancelledItReadsEveryFileOnce() async throws {
        let sdk = sdkWithFeeds()
        let feeds = try await CustomFeedsRepository(sdk: sdk, cache: .inMemoryOnly()).fetch(viewer)
        #expect(feeds.count == 2)
        #expect(sdk.publicReadCalls.count == 3, "one listing and two files")
    }

    @Test(.timeLimit(.minutes(1))) @MainActor func aCancelledLoadIsNotAFailureAndTheNextAppearanceLoadsAgain() async {
        let sdk = sdkWithFeeds()
        let model = CustomFeedsModel(repository: CustomFeedsRepository(sdk: sdk, cache: .inMemoryOnly()), pubky: viewer)
        sdk.holdReads(afterCalls: 1)

        // The home screen's task is cancelled whenever a screen is pushed over it.
        let first = Task { await model.onAppear() }
        await sdk.waitUntilReadsHeld(1)
        first.cancel()
        sdk.releaseReads()
        await first.value

        #expect(model.phase == .idle, "not `.failed`, not stuck in `.loading`: the next appearance may start again")
        #expect(model.feeds.isEmpty)

        await model.onAppear()
        #expect(model.phase == .loaded)
        #expect(model.feeds.map(\.name) == ["Mining", "Bitcoin"])
    }
}

private func syncService(_ sdk: FakePubkySDKClient) -> PreferencesSyncService {
    PreferencesSyncService(sdk: sdk, store: InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret)), pubky: viewer)
}

/// Settings sync is up to three homeserver calls; cancelled, it stops after the one in flight and shows nothing.
@MainActor
struct PreferencesSyncCancellationTests {
    private let remoteSettings = #"{"notifications":{"follow":false},"privacy":{"showConfirm":false},"updatedAt":9999999999999,"version":1}"#

    @Test(.timeLimit(.minutes(1))) func cancelledWhileReadingSettingsItAdoptsNothingAndCallsNothingElse() async {
        let sdk = FakePubkySDKClient()
        let service = syncService(sdk)
        sdk.seedPublic(directory: "pubky://\(viewer)/pub/pubky.app/", files: [service.settingsURL: remoteSettings])
        sdk.seedPublic(directory: service.mutesDirectory, files: [service.mutesDirectory + NexusFixtures.author: "{}"])
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: viewer, sync: service)
        sdk.holdReads()

        let task = Task { await model.syncFromHomeserver() }
        await sdk.waitUntilReadsHeld(1)
        task.cancel()
        sdk.releaseReads()
        await task.value

        #expect(sdk.publicReadCalls == [service.settingsURL], "the mute listing was never asked for")
        #expect(sdk.writeCalls.isEmpty)
        #expect(model.preferences.notifications.follow, "the remote document was not adopted")
        #expect(model.preferences.muted.isEmpty)
        #expect(model.lastError == nil, "cancellation is not a failure to show")
        #expect(!model.isSyncing)
    }

    @Test(.timeLimit(.minutes(1))) func cancelledWhileListingMutesItDoesNotReplaceTheLocalList() async {
        let sdk = FakePubkySDKClient()
        let service = syncService(sdk)
        // Seed private settings so the sync reads it once, then lists the mutes directory.
        sdk.setPublicFile(remoteSettings, at: service.settingsURL)
        sdk.seedPublic(directory: service.mutesDirectory, files: [service.mutesDirectory + NexusFixtures.author + ".json": "{}"])
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: viewer, sync: service)
        sdk.holdReads(afterCalls: 1)

        let task = Task { await model.syncFromHomeserver() }
        await sdk.waitUntilReadsHeld(1)
        task.cancel()
        sdk.releaseReads()
        await task.value

        #expect(sdk.publicReadCalls == [service.settingsURL, service.mutesDirectory])
        #expect(model.preferences.muted.isEmpty, "a listing that arrived after the caller left changes nothing")
        #expect(model.lastError == nil)
        #expect(!model.isSyncing)
    }

    @Test func uncancelledItStillAdoptsTheRemoteSettingsAndMutes() async {
        let sdk = FakePubkySDKClient()
        let service = syncService(sdk)
        sdk.seedPublic(directory: "pubky://\(viewer)/pub/pubky.app/", files: [service.settingsURL: remoteSettings])
        sdk.seedPublic(directory: service.mutesDirectory, files: [service.mutesDirectory + NexusFixtures.author: "{}"])
        let model = PreferencesModel(store: InMemoryPreferencesStore(), pubky: viewer, sync: service)

        await model.syncFromHomeserver()

        #expect(model.preferences.notifications.follow == false)
        #expect(model.preferences.muted == [NexusFixtures.author])
    }
}
