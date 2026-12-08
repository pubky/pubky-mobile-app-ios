import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let otherViewer = "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"
private let author = NexusFixtures.author

/// Records what the session model asked of the account-scoped store; `probe` is read when `removeAll` arrives, to
/// show what the rest of the app looked like at that moment.
@MainActor
private final class RecordingAccountStore: AccountScopedStore {
    private(set) var events: [String] = []
    var probe: () -> String = { "" }

    func activate(pubky: String) async { events.append("activate:\(pubky)") }
    func removeAll() async { events.append("removeAll\(probe())") }
}

/// A store whose `activate` waits until the test releases it: a saved sign-in still getting the account's cache ready.
@MainActor
private final class HeldActivationStore: AccountScopedStore {
    private var held: CheckedContinuation<Void, Never>?
    private var waiter: CheckedContinuation<Void, Never>?

    func activate(pubky: String) async {
        await withCheckedContinuation { continuation in
            held = continuation
            waiter?.resume()
            waiter = nil
        }
    }

    func removeAll() async {}

    func waitUntilHeld() async {
        guard held == nil else { return }
        await withCheckedContinuation { waiter = $0 }
    }

    func release() {
        held?.resume()
        held = nil
    }
}

/// A store whose `removeAll` waits until the test releases it: a sign-out with its cache cleanup still out.
@MainActor
private final class HeldAccountStore: AccountScopedStore {
    private var held: CheckedContinuation<Void, Never>?
    private var waiter: CheckedContinuation<Void, Never>?

    func activate(pubky: String) async {}

    func removeAll() async {
        await withCheckedContinuation { continuation in
            held = continuation
            waiter?.resume()
            waiter = nil
        }
    }

    /// Suspends until `removeAll` is waiting. A test that never gets there is stopped by its time limit.
    func waitUntilHeld() async {
        guard held == nil else { return }
        await withCheckedContinuation { waiter = $0 }
    }

    func release() {
        held?.resume()
        held = nil
    }
}

private func signedIn(as pubky: String = viewer) -> InMemorySessionStore {
    InMemorySessionStore(initial: StoredSession(pubky: pubky, sessionSecret: SDKFixtures.sessionSecret))
}

// MARK: - Session lifecycle

@MainActor
struct AccountDataLifecycleTests {
    @Test func signOutClearsTheStoreLocallyBeforeAnythingIsSentToTheNetwork() async {
        let sdk = FakePubkySDKClient()
        let accountData = RecordingAccountStore()
        let h = AppSessionModelTests.Harness(sdk: sdk, store: signedIn(), accountData: accountData)
        accountData.probe = { "(signedOut=\(h.model.state == .signedOut(notice: nil)), keychain=\(h.store.hasRecord), remoteSignOuts=\(sdk.signOutCalls.count))" }
        await h.model.start()
        #expect(accountData.events == ["activate:\(viewer)"])

        await h.model.signOut()
        #expect(h.model.state == .signedOut(notice: nil))
        #expect(accountData.events == ["activate:\(viewer)", "removeAll(signedOut=true, keychain=false, remoteSignOuts=0)"], "the screen is signed out, the login is gone and the request has not been sent when the cache goes")
        #expect(sdk.signOutCalls == [SDKFixtures.sessionSecret], "the remote revoke still happens")
        #expect(!h.store.hasRecord)
    }

    @Test(.timeLimit(.minutes(1))) func aPublishStepDuringTheCacheCleanupIsNotSignedIn() async throws {
        let sdk = FakePubkySDKClient()
        let accountData = HeldAccountStore()
        let h = AppSessionModelTests.Harness(sdk: sdk, store: signedIn(), accountData: accountData)
        await h.model.start()
        let pinned = try await SocialWriteService(sdk: sdk, holder: h.holder, pubky: viewer).pinned()

        let signingOut = Task { await h.model.signOut() }
        await accountData.waitUntilHeld()

        await #expect(throws: SocialWriteError.notSignedIn) { try await pinned.put(url: "/pub/x", json: "{}") }
        #expect(sdk.writeCalls.isEmpty, "the step never reached the session")
        #expect(!h.store.hasRecord)
        #expect(sdk.signOutCalls.isEmpty, "the network still comes last")

        accountData.release()
        await signingOut.value
        #expect(sdk.signOutCalls == [SDKFixtures.sessionSecret])
    }

    @Test(.timeLimit(.minutes(1))) func aSignInCompletedDuringTheCacheCleanupSurvivesTheSignOut() async throws {
        let sdk = FakePubkySDKClient()
        let accountData = HeldAccountStore()
        let h = AppSessionModelTests.Harness(sdk: sdk, store: signedIn(), accountData: accountData)
        await h.model.start()

        let signingOut = Task { await h.model.signOut() }
        await accountData.waitUntilHeld()

        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        await h.approve(attempt, with: SDKFixtures.sessionResponse(sessionSecret: "newer-login"))
        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        let login = try #require(await h.holder.login(owner: viewer))

        accountData.release()
        await signingOut.value

        #expect(await h.holder.login(owner: viewer) == login, "the new login is still held")
        #expect(h.store.storedSession == StoredSession(pubky: viewer, sessionSecret: "newer-login"), "and still stored")
        #expect(sdk.signOutCalls == [SDKFixtures.sessionSecret], "only the old session is revoked")
    }

    @Test(.timeLimit(.minutes(1))) func aCancelAfterTheLoginIsSavedDoesNotUndoIt() async throws {
        let sdk = FakePubkySDKClient()
        let accountData = HeldActivationStore()
        let h = AppSessionModelTests.Harness(sdk: sdk, accountData: accountData)
        await h.launchSignedOut()
        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)

        let approving = Task { await h.approve(attempt, with: SDKFixtures.sessionResponse()) }
        await accountData.waitUntilHeld()
        h.model.cancelSignIn()
        accountData.release()
        await approving.value

        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated, got \(h.model.state)") }
        #expect(await h.holder.login(owner: SDKFixtures.pubky) != nil)
        #expect(sdk.signOutCalls.isEmpty)
    }

    @Test func signOutDeletesTheComposersPhotos() async throws {
        let scratch = MediaScratch(directory: FileManager.default.temporaryDirectory.appending(path: "AccountScopeTests-\(UUID().uuidString)", directoryHint: .isDirectory))
        let h = AppSessionModelTests.Harness(store: signedIn(), mediaScratch: scratch)
        await h.model.start()
        let photo = try scratch.newFileURL(pathExtension: "jpeg")
        try Data([0xFF, 0xD8]).write(to: photo)

        await h.model.signOut()
        #expect(!FileManager.default.fileExists(atPath: photo.path(percentEncoded: false)), "a draft's photo and the local copies of published ones go")
    }

    /// What the app keeps in `UserDefaults` per account, written the way the app writes it (the models and the store),
    /// for `pubky`: a recent search, a notifications "last seen" mark and preferences.
    private func recordDefaults(in suite: String, for pubky: String) async {
        let defaults = UserDefaults(suiteName: suite)
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        SearchModel(repository: repository, viewer: pubky, defaults: defaults).remember("bitcoin")
        let notifications = NotificationsModel(repository: repository, pubky: pubky, defaults: defaults)
        await notifications.onAppear()
        notifications.markSeen()
        var preferences = LocalPreferences.default
        preferences.privacy.showConfirm = false
        UserDefaultsPreferencesStore(suiteName: suite).write(preferences, pubky: pubky)
    }

    @Test func signOutRemovesEveryAccountsDefaultsAndNothingElse() async {
        let suite = "AccountDefaultsTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)
        defer { defaults?.removePersistentDomain(forName: suite) }
        await recordDefaults(in: suite, for: viewer)
        await recordDefaults(in: suite, for: otherViewer)
        defaults?.set("kept", forKey: "somethingElse")
        defaults?.set(["someone"], forKey: AccountDefaults.moderatedUsersKey)
        let keys = { Set(defaults?.dictionaryRepresentation().keys.filter { $0.contains(viewer) || $0.contains(otherViewer) } ?? []) }
        #expect(keys().count == 6, "a search list, a last-seen mark and preferences for each of the two accounts")

        let h = AppSessionModelTests.Harness(store: signedIn(), accountDefaults: defaults, checksProfile: true)
        await h.model.start()
        #expect(keys().count == 8, "signing in removes nothing, and records that the account has a profile and its migration status")
        await h.model.signOut()

        #expect(keys().isEmpty, "nothing recorded for any account stays on the device")
        #expect(defaults?.string(forKey: "somethingElse") == "kept")
        #expect(defaults?.stringArray(forKey: AccountDefaults.moderatedUsersKey) == nil, "the flagged users go with the session, as the web's logout empties its moderation table")
        #expect(UserDefaultsPreferencesStore(suiteName: suite).read(pubky: viewer) == nil)
        #expect(SearchModel(repository: NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly()), viewer: viewer, defaults: defaults).recent.isEmpty)
    }

    @Test func aSessionTheHomeserverRejectedAndALaunchWithoutOneKeepTheDefaults() async {
        let suite = "AccountDefaultsTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)
        defer { defaults?.removePersistentDomain(forName: suite) }
        await recordDefaults(in: suite, for: viewer)

        let rejected = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse(SDKFixtures.invalidatedMessage)))
        let h = AppSessionModelTests.Harness(sdk: rejected, store: signedIn(), accountDefaults: defaults)
        await h.model.start()
        #expect(h.model.state == .signedOut(notice: nil))
        #expect(defaults?.dictionaryRepresentation().keys.contains { $0.contains(viewer) } == true, "account data is kept (web parity)")

        let launched = AppSessionModelTests.Harness(accountDefaults: defaults)
        await launched.model.start()
        #expect(defaults?.dictionaryRepresentation().keys.contains { $0.contains(viewer) } == true, "a launch with no session is not a sign-out")
    }

    @Test func aTransientRestoreFailureKeepsTheAccountsDefaults() async {
        let suite = "AccountDefaultsTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)
        defer { defaults?.removePersistentDomain(forName: suite) }
        await recordDefaults(in: suite, for: viewer)
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse("Failed to revalidate session: 503")))
        let h = AppSessionModelTests.Harness(sdk: sdk, store: signedIn(), accountDefaults: defaults)
        await h.model.start()
        #expect(defaults?.dictionaryRepresentation().keys.filter { $0.contains(viewer) }.count == 3)
    }

    @Test func restoreActivatesTheRestoredAccountBeforeShowingIt() async {
        let accountData = RecordingAccountStore()
        let h = AppSessionModelTests.Harness(store: signedIn(), accountData: accountData)
        await h.model.start()
        if case .authenticated(let pubky, _) = h.model.state { #expect(pubky == viewer) } else { Issue.record("expected authenticated") }
        #expect(accountData.events == ["activate:\(viewer)"])
    }

    @Test func aFreshSignInActivatesTheNewAccount() async throws {
        let accountData = RecordingAccountStore()
        let h = AppSessionModelTests.Harness(accountData: accountData)
        await h.launchSignedOut()
        #expect(accountData.events.isEmpty, "a launch with no session removes nothing")

        await h.model.signIn()
        let attempt = try #require(h.liveAttempt)
        await h.approve(attempt)

        if case .authenticated = h.model.state {} else { Issue.record("expected authenticated") }
        #expect(accountData.events == ["activate:\(viewer)"])
    }

    @Test func aSessionTheHomeserverRejectedKeepsTheStore() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse(SDKFixtures.invalidatedMessage)))
        let accountData = RecordingAccountStore()
        let h = AppSessionModelTests.Harness(sdk: sdk, store: signedIn(), accountData: accountData)
        await h.model.start()
        #expect(h.model.state == .signedOut(notice: nil))
        #expect(accountData.events.isEmpty, "account data is kept (web parity)")
    }

    @Test func aTransientRestoreFailureKeepsTheAccountsData() async {
        let sdk = FakePubkySDKClient(revalidateBehavior: .respond(SDKFixtures.errorResponse("Failed to revalidate session: 503")))
        let accountData = RecordingAccountStore()
        let h = AppSessionModelTests.Harness(sdk: sdk, store: signedIn(), accountData: accountData)
        await h.model.start()
        if case .restoreFailed = h.model.state {} else { Issue.record("expected restoreFailed") }
        #expect(accountData.events.isEmpty, "the credentials are kept, so is what belongs to them (offline cache)")
    }

    @Test func aRealCacheHoldsNothingOfTheAccountThatSignedOut() async {
        let cache = NexusCache.inMemoryOnly()
        let h = AppSessionModelTests.Harness(store: signedIn(), accountData: cache)
        await h.model.start()
        await cache.write(TimelinePage(posts: []), key: NexusRepository.Key.timeline(FeedFilter(reach: .following), viewer: viewer))
        await cache.write(["feed"], key: CustomFeedsRepository.Key.feeds(viewer))

        await h.model.signOut()
        #expect(await cache.read(TimelinePage.self, key: NexusRepository.Key.timeline(FeedFilter(reach: .following), viewer: viewer)) == nil)
        #expect(await cache.read([String].self, key: CustomFeedsRepository.Key.feeds(viewer)) == nil)
    }
}

// MARK: - The cache itself

struct NexusCacheAccountTests {
    private func makeDirectory() -> URL {
        FileManager.default.temporaryDirectory.appending(path: "nexus-cache-account-\(UUID().uuidString)")
    }

    @Test func removeAllClearsMemoryAndDisk() async {
        let directory = makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let cache = NexusCache(directory: directory)
        await cache.write(["a"], key: "k")
        #expect(await cache.read([String].self, key: "k") != nil)

        await cache.removeAll()
        #expect(await cache.read([String].self, key: "k") == nil, "memory")
        #expect(await NexusCache(directory: directory).read([String].self, key: "k") == nil, "disk")

        await cache.write(["b"], key: "k")
        #expect(await cache.read([String].self, key: "k")?.value == ["b"], "usable afterwards")
    }

    @Test func activatingTheSameAccountKeepsItsEntries() async {
        let directory = makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let cache = NexusCache(directory: directory)
        await cache.activate(pubky: viewer)
        await cache.write(["a"], key: "k")

        await cache.activate(pubky: viewer)
        #expect(await cache.read([String].self, key: "k")?.value == ["a"])
        #expect(await NexusCache(directory: directory).read([String].self, key: "k")?.value == ["a"], "and across a relaunch")
        await NexusCache(directory: directory).activate(pubky: viewer)
        #expect(await NexusCache(directory: directory).read([String].self, key: "k")?.value == ["a"], "a relaunch that restores the same account keeps the cache")
    }

    @Test func activatingADifferentAccountWipesTheOldOnesEntries() async {
        let directory = makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let cache = NexusCache(directory: directory)
        await cache.activate(pubky: viewer)
        await cache.write(["a"], key: "k")

        await cache.activate(pubky: otherViewer)
        #expect(await cache.read([String].self, key: "k") == nil, "memory")
        #expect(await NexusCache(directory: directory).read([String].self, key: "k") == nil, "disk")

        await cache.write(["b"], key: "k")
        await cache.activate(pubky: otherViewer)
        #expect(await cache.read([String].self, key: "k")?.value == ["b"], "the new owner keeps what it writes")
    }

    @Test func aCacheWithNoRecordedOwnerIsWipedOnFirstActivation() async {
        let directory = makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        await NexusCache(directory: directory).write(["from an older build"], key: "k")

        let cache = NexusCache(directory: directory)
        await cache.activate(pubky: viewer)
        #expect(await cache.read([String].self, key: "k") == nil, "nobody can say whose it was")
    }

    @Test func aSignOutThatWasCutShortIsCaughtWhenAnotherAccountSignsIn() async {
        let directory = makeDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let before = NexusCache(directory: directory)
        await before.activate(pubky: viewer)
        await before.write(["a's browsing"], key: "k")
        // The app died before `removeAll` ran; the next launch signs in as someone else.

        let after = NexusCache(directory: directory)
        await after.activate(pubky: otherViewer)
        #expect(await after.read([String].self, key: "k") == nil)
    }
}

// MARK: - Keys

@MainActor
struct ViewerScopedKeyTests {
    private typealias Key = NexusRepository.Key

    @Test func everyViewerDependentKeyDiffersPerViewer() {
        let id = "\(author):0035Q4D3H1SF0"
        #expect(Key.post(id, viewer: viewer) != Key.post(id, viewer: otherViewer))
        #expect(Key.replies(id, viewer: viewer) != Key.replies(id, viewer: otherViewer))
        #expect(Key.collectionItems(id, viewer: viewer) != Key.collectionItems(id, viewer: otherViewer))
        #expect(Key.userView(author, viewer: viewer) != Key.userView(author, viewer: otherViewer))
        #expect(Key.users(.followers, of: author, viewer: viewer) != Key.users(.followers, of: author, viewer: otherViewer))
        #expect(Key.timeline(FeedFilter(reach: .all), viewer: viewer) != Key.timeline(FeedFilter(reach: .all), viewer: otherViewer))
        #expect(Key.discovery(viewer: viewer) != Key.discovery(viewer: otherViewer))
        #expect(Key.hotTags(.default, viewer: viewer) != Key.hotTags(.default, viewer: otherViewer))
        #expect(Key.hotUsers(.default, viewer: viewer) != Key.hotUsers(.default, viewer: otherViewer))
        #expect(Key.post(id, viewer: viewer) != Key.post(id, viewer: nil), "a request without a viewer is its own scope")
    }

    @Test func aViewerNeverReadsAnotherViewersRelationshipFields() async throws {
        let http = FakeHTTPClient(NexusFixtures.responder())
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())

        // The signed-in account looks at everything the screens cache.
        let post = try await repository.fetchPost(author: author, postID: "0035Q4D3H1SF0", viewer: viewer)
        _ = try await repository.fetchReplies(author: author, postID: "0035Q4D3H1SF0", viewer: viewer)
        _ = try await repository.fetchUser(author, viewer: viewer)
        _ = try await repository.fetchUsers(.followers, of: author, viewer: viewer)
        let collection = try #require(CollectionContent.parse(NexusFixtures.collectionContent))
        _ = try await repository.fetchCollectionItems(collection, compositeID: "\(author):0035Q0C0LLECT", viewer: viewer)

        guard case .fresh = await repository.cachedPost(post.id, viewer: viewer),
              case .fresh = await repository.cachedReplies(post.id, viewer: viewer),
              case .fresh = await repository.cachedUser(author, viewer: viewer),
              case .fresh = await repository.cachedUsers(.followers, of: author, viewer: viewer),
              case .fresh = await repository.cachedCollectionItems("\(author):0035Q0C0LLECT", viewer: viewer)
        else { Issue.record("the account's own entries should be there"); return }

        // Another account, same device, same TTL window.
        guard case .miss = await repository.cachedPost(post.id, viewer: otherViewer) else { Issue.record("post leaked across viewers"); return }
        guard case .miss = await repository.cachedReplies(post.id, viewer: otherViewer) else { Issue.record("replies leaked across viewers"); return }
        guard case .miss = await repository.cachedUser(author, viewer: otherViewer) else { Issue.record("user view leaked across viewers"); return }
        guard case .miss = await repository.cachedUsers(.followers, of: author, viewer: otherViewer) else { Issue.record("user list leaked across viewers"); return }
        guard case .miss = await repository.cachedCollectionItems("\(author):0035Q0C0LLECT", viewer: otherViewer) else { Issue.record("collection items leaked across viewers"); return }
    }

    @Test func detailsCachedByAnotherViewerAreStillShared() async throws {
        // `user:` holds public profile fields only; every account may reuse them.
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        _ = try await repository.fetchUser(author, viewer: viewer)
        let details = try await repository.fetchUserDetails([author], viewer: otherViewer)
        #expect(details[author]?.name == "Fixture Author")
    }
}

// MARK: - Invalidation follows the new shapes

@MainActor
struct ViewerScopedInvalidationTests {
    private typealias Key = NexusRepository.Key
    private let postURI = SocialWriteService.postURI(author: author, id: "0035Q4D3H1SF0")
    private let postID = "\(author):0035Q4D3H1SF0"

    private func make() -> (TagModel, NexusRepository) {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
        return (TagModel(service: SocialWriteService(sdk: FakePubkySDKClient(), store: store, pubky: viewer), repository: repository), repository)
    }

    @Test func tagWriteDropsOnlyTheViewersPostEntry() async {
        let (model, repository) = make()
        await repository.cache.write(TimelinePage(posts: []), key: Key.post(postID, viewer: viewer))
        await repository.cache.write(TimelinePage(posts: []), key: Key.post(postID, viewer: otherViewer))

        await model.toggle(uri: postURI, label: "pubky", nexusRelationship: false)

        #expect(await repository.cache.read(TimelinePage.self, key: Key.post(postID, viewer: viewer)) == nil, "the tagger's view of the post is refetched")
        #expect(await repository.cache.read(TimelinePage.self, key: Key.post(postID, viewer: otherViewer)) != nil)
    }

    @Test func tagWriteOnAProfileDropsOnlyTheViewersUserView() async {
        let (model, repository) = make()
        let profileURI = SocialWriteService.profileURI(author)
        await repository.cache.write(TimelinePage(posts: []), key: Key.userView(author, viewer: viewer))
        await repository.cache.write(TimelinePage(posts: []), key: Key.userView(author, viewer: otherViewer))
        await repository.cache.write(TimelinePage(posts: []), key: Key.userView(otherViewer, viewer: viewer))

        await model.toggle(uri: profileURI, label: "friend", nexusRelationship: false)

        #expect(await repository.cache.read(TimelinePage.self, key: Key.userView(author, viewer: viewer)) == nil)
        #expect(await repository.cache.read(TimelinePage.self, key: Key.userView(author, viewer: otherViewer)) != nil)
        #expect(await repository.cache.read(TimelinePage.self, key: Key.userView(otherViewer, viewer: viewer)) != nil, "another profile is not affected")
    }

    @Test func followDropsTheViewersRelationshipEntriesOnly() async {
        let repository = NexusRepository(client: NexusClient(http: FakeHTTPClient(NexusFixtures.responder())), endpoints: NexusEndpoints(configuration: .production), cache: .inMemoryOnly())
        let store = InMemorySessionStore(initial: StoredSession(pubky: viewer, sessionSecret: SDKFixtures.sessionSecret))
        let model = FollowModel(service: SocialWriteService(sdk: FakePubkySDKClient(), store: store, pubky: viewer), repository: repository)

        let mine: [String] = [
            Key.userView(author, viewer: viewer), Key.userView(viewer, viewer: viewer),
            Key.users(.following, of: viewer, viewer: viewer), Key.users(.friends, of: viewer, viewer: viewer), Key.users(.followers, of: author, viewer: viewer),
        ]
        let others: [String] = [
            Key.userView(author, viewer: otherViewer), Key.users(.followers, of: author, viewer: otherViewer), Key.users(.following, of: viewer, viewer: otherViewer),
            Key.users(.followers, of: viewer, viewer: viewer), Key.userView(otherViewer, viewer: viewer),
        ]
        for key in mine + others { await repository.cache.write([String](), key: key) }

        await model.toggle(author, nexus: false)

        for key in mine { #expect(await repository.cache.read([String].self, key: key) == nil, "\(key) should be dropped") }
        for key in others { #expect(await repository.cache.read([String].self, key: key) != nil, "\(key) should stay") }
    }
}
