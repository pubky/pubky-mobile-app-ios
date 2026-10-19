import Foundation
import Testing
@testable import PubkyApp

/// A `UserDefaults` suite of its own, emptied before the test and removed when it ends.
private struct Suite {
    let name = "PendingInviteStoreTests.\(UUID().uuidString)"

    init() {
        remove()
    }

    var store: UserDefaultsPendingInviteStore { UserDefaultsPendingInviteStore(suiteName: name) }
    var defaults: UserDefaults? { UserDefaults(suiteName: name) }
    func remove() { defaults?.removePersistentDomain(forName: name) }
}

struct PendingInviteStoreTests {
    static let homeserver = AppConfiguration.production.homeserver
    static let savedAt = Date(timeIntervalSince1970: 1_790_000_000)
    static let invite = PendingInvite(homeserver: homeserver, code: "TEST-0000-0000", savedAt: savedAt)

    @Test func aSavedInviteReadsBack() {
        let suite = Suite()
        defer { suite.remove() }
        #expect(suite.store.read() == nil)

        suite.store.write(Self.invite)
        #expect(suite.store.read() == Self.invite, "a store made later over the same suite, as the next launch makes one")

        suite.store.remove()
        #expect(suite.store.read() == nil)
    }

    /// A launch with no session runs `AccountDefaults.removeAll`; the invite belongs to no account yet.
    @Test func signingOutDataDoesNotTakeIt() throws {
        let suite = Suite()
        defer { suite.remove() }
        suite.store.write(Self.invite)

        AccountDefaults.removeAll(from: try #require(suite.defaults))
        #expect(suite.store.read() == Self.invite)
    }

    @Test func isUsable() {
        let invite = Self.invite
        #expect(invite.isUsable(homeserver: Self.homeserver, now: Self.savedAt.addingTimeInterval(PendingInvite.maxAge - 1)))
        #expect(!invite.isUsable(homeserver: Self.homeserver, now: Self.savedAt.addingTimeInterval(PendingInvite.maxAge)))
        #expect(!invite.isUsable(homeserver: SDKFixtures.pubky, now: Self.savedAt), "a build with another homeserver drops it")
    }
}
