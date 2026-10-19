import Foundation
import os
import Testing
@testable import PubkyApp

/// A `UserDefaults` that counts the writes it gets.
private final class CountingDefaults: UserDefaults {
    let writes = OSAllocatedUnfairLock(initialState: 0)

    override func set(_ value: Any?, forKey defaultName: String) {
        writes.withLock { $0 += 1 }
        super.set(value, forKey: defaultName)
    }
}

/// The profiles the moderation account flagged are noted from every user the repository decodes and kept on the device,
/// so a relaunch that shows cached pages (no user read at all) still blurs their pictures.
@MainActor
struct ModeratedUsersTests {
    private static let flagged = ModerationFixtures.flaggedAuthor
    private static let another = NexusFixtures.author
    private static let viewer = SDKFixtures.pubky

    private let suite = "ModeratedUsersTests.\(UUID().uuidString)"

    private func makeDefaults() throws -> UserDefaults {
        try #require(UserDefaults(suiteName: suite))
    }

    /// The ids the fake Nexus flags; tests change it between launches.
    private func flags(_ ids: String...) -> OSAllocatedUnfairLock<Set<String>> {
        OSAllocatedUnfairLock(initialState: Set(ids))
    }

    /// A fake Nexus: every user is answered with the moderation account's `nudity` tag while their id is in `flagged`; its
    /// timeline and posts are by the first flagged id's author.
    private func nexus(flagged: OSAllocatedUnfairLock<Set<String>>) -> FakeHTTPClient {
        let author = Self.flagged
        return FakeHTTPClient { request in
            guard let url = request.url else { return .http(status: 404, body: Data()) }
            let path = url.path
            func user(_ id: String) -> [String: Any] {
                var json = NexusFixtures.userJSON(id: id, name: "User")
                if flagged.withLock({ $0.contains(id) }) { json["tags"] = ModerationFixtures.moderatorTags }
                return json
            }
            let post = NexusFixtures.postJSON(id: "0035QMU000001", author: author, content: "A post", indexedAt: 1_789_620_000_000)
            if path.hasSuffix("/v0/stream/users/by_ids") {
                let body = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
                return .http(status: 200, body: NexusFixtures.data((body?["user_ids"] as? [String] ?? []).map(user)))
            }
            if path.hasSuffix("/v0/stream/posts") { return .http(status: 200, body: NexusFixtures.data([post])) }
            if path.contains("/v0/post/") { return .http(status: 200, body: NexusFixtures.data(post)) }
            if path.contains("/v0/user/") { return .http(status: 200, body: NexusFixtures.data(user(path.split(separator: "/").last.map(String.init) ?? ""))) }
            return .http(status: 404, body: Data())
        }
    }

    /// One launch of the app: a repository and its registry over `cache` and the device's saved `defaults`.
    private func launch(_ http: FakeHTTPClient, cache: NexusCache, defaults: UserDefaults) -> (repository: NexusRepository, users: ModeratedUsers) {
        let users = ModeratedUsers(defaults: defaults)
        let repository = NexusRepository(client: NexusClient(http: http), endpoints: NexusEndpoints(configuration: .production), cache: cache, moderatedUsers: users)
        return (repository, users)
    }

    private func savedUsers(_ defaults: UserDefaults) -> [String]? {
        defaults.stringArray(forKey: AccountDefaults.moderatedUsersKey)
    }

    @Test func hydratingNotesTheAuthorsTheModeratorFlagged() async throws {
        let defaults = try makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let http = nexus(flagged: flags(Self.flagged))
        let (repository, users) = launch(http, cache: .inMemoryOnly(), defaults: defaults)
        _ = try await repository.fetchTimeline(FeedFilter(reach: .all), viewer: Self.viewer, useBootstrap: false)
        #expect(users.flagged == [Self.flagged])
    }

    @Test func aCachedAuthorStaysFlaggedAfterARelaunch() async throws {
        let defaults = try makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let cache = NexusCache.inMemoryOnly()
        let flagging = flags(Self.flagged)
        let first = launch(nexus(flagged: flagging), cache: cache, defaults: defaults)
        _ = try await first.repository.fetchPost(author: Self.flagged, postID: "0035QMU000001", viewer: Self.viewer)
        #expect(first.users.flagged == [Self.flagged])

        let http = nexus(flagged: flagging)
        let second = launch(http, cache: cache, defaults: defaults)
        _ = try await second.repository.fetchPost(author: Self.flagged, postID: "0035QMU000001", viewer: Self.viewer)
        #expect(!http.requests.contains { $0.url?.path.hasSuffix("/users/by_ids") == true }, "the author came from the cache: no user read")
        #expect(second.users.flagged == [Self.flagged])
    }

    @Test func aCachedTimelineStillBlursAfterARelaunch() async throws {
        let defaults = try makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let cache = NexusCache.inMemoryOnly()
        let flagging = flags(Self.flagged)
        let first = launch(nexus(flagged: flagging), cache: cache, defaults: defaults)
        _ = try await first.repository.fetchTimeline(FeedFilter(reach: .all), viewer: Self.viewer, useBootstrap: false)

        let http = nexus(flagged: flagging)
        let second = launch(http, cache: cache, defaults: defaults)
        guard case .fresh(let page) = await second.repository.cachedTimeline(FeedFilter(reach: .all), viewer: Self.viewer) else {
            Issue.record("the first page should come from the cache")
            return
        }
        #expect(page.posts.first?.details.author == Self.flagged)
        #expect(http.requests.isEmpty, "a cached page needs no request at all")
        #expect(second.users.flagged == [Self.flagged])
    }

    @Test func aUserNoLongerFlaggedIsNotBlurred() async throws {
        let defaults = try makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let flagging = flags(Self.flagged)
        let (repository, users) = launch(nexus(flagged: flagging), cache: .inMemoryOnly(), defaults: defaults)
        _ = try await repository.fetchUser(Self.flagged, viewer: Self.viewer)
        #expect(users.flagged == [Self.flagged])

        flagging.withLock { $0 = [] }
        _ = try await repository.fetchUser(Self.flagged, viewer: Self.viewer)
        #expect(users.flagged.isEmpty)
    }

    @Test func anUnflaggingSurvivesTheNextRelaunch() async throws {
        let defaults = try makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let cache = NexusCache.inMemoryOnly()
        let flagging = flags(Self.flagged)
        let first = launch(nexus(flagged: flagging), cache: cache, defaults: defaults)
        _ = try await first.repository.fetchUser(Self.flagged, viewer: Self.viewer)

        // The second launch decodes the user unflagged as its first decode: it starts from the saved set, not from nothing.
        flagging.withLock { $0 = [] }
        let second = launch(nexus(flagged: flagging), cache: cache, defaults: defaults)
        #expect(second.users.flagged == [Self.flagged], "restored before anything is decoded")
        _ = try await second.repository.fetchUser(Self.flagged, viewer: Self.viewer)
        #expect(second.users.flagged.isEmpty)

        #expect(ModeratedUsers(defaults: defaults).flagged.isEmpty, "and the next launch does not bring the flag back")
    }

    @Test func aNewFlagKeepsTheSavedOnes() async throws {
        let defaults = try makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let cache = NexusCache.inMemoryOnly()
        let first = launch(nexus(flagged: flags(Self.flagged)), cache: cache, defaults: defaults)
        _ = try await first.repository.fetchUser(Self.flagged, viewer: Self.viewer)

        // The second launch flags another user and never decodes the first.
        let second = launch(nexus(flagged: flags(Self.another)), cache: cache, defaults: defaults)
        _ = try await second.repository.fetchUser(Self.another, viewer: Self.viewer)

        #expect(ModeratedUsers(defaults: defaults).flagged == [Self.flagged, Self.another])
    }

    @Test func aFlagRecordedAfterASignOutIsSavedAgain() throws {
        let defaults = try makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let users = ModeratedUsers(defaults: defaults)
        users.record([Self.flagged: true])
        #expect(savedUsers(defaults) == [Self.flagged])

        AccountDefaults.removeAll(from: defaults)
        #expect(savedUsers(defaults) == nil, "the sign-out removed the saved set")
        #expect(users.flagged == [Self.flagged], "the registry outlives the session")

        users.record([Self.flagged: true])
        #expect(savedUsers(defaults) == [Self.flagged], "and saves it again with the next flag it hears")
        #expect(ModeratedUsers(defaults: defaults).flagged == [Self.flagged])
    }

    @Test func everyChangeIsSavedAtOnce() throws {
        let counting = try #require(CountingDefaults(suiteName: suite))
        defer { counting.removePersistentDomain(forName: suite) }
        let users = ModeratedUsers(defaults: counting)

        users.record(["x-user": true])
        #expect(savedUsers(counting) == ["x-user"], "saved before record returns, not later")
        users.record(["y-user": true])
        #expect(savedUsers(counting) == ["x-user", "y-user"], "sorted")
        users.record(["x-user": false])
        #expect(savedUsers(counting) == ["y-user"])

        let writes = counting.writes.withLock { $0 }
        users.record(["y-user": true])
        #expect(counting.writes.withLock { $0 } == writes, "nothing changed: nothing written")
    }

    @Test(.timeLimit(.minutes(1))) func aBatchThatFinishesLastKeepsTheOtherFlags() async throws {
        let defaults = try makeDefaults()
        defer { defaults.removePersistentDomain(forName: suite) }
        let http = nexus(flagged: flags(Self.flagged, Self.another))
        let heldPath = "/v0/user/\(Self.flagged)"
        http.hold { $0.url?.path.hasSuffix(heldPath) == true }
        let (repository, users) = launch(http, cache: .inMemoryOnly(), defaults: defaults)

        let slow = Task { try await repository.fetchUser(Self.flagged, viewer: Self.viewer) }
        await http.waitUntilHeld(1)
        _ = try await repository.fetchUser(Self.another, viewer: Self.viewer)
        #expect(users.flagged == [Self.another])
        http.releaseHeld()
        _ = try await slow.value

        #expect(users.flagged == [Self.flagged, Self.another], "the batch that finished last added to the set instead of replacing it")
        #expect(ModeratedUsers(defaults: defaults).flagged == [Self.flagged, Self.another])
    }
}
