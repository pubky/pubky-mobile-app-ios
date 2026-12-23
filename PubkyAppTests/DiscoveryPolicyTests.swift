import Foundation
import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

/// The relays-only policy is in the crate before anything in the app can build the crate's client.
@MainActor
struct DiscoveryPolicyTests {
    private let session = AppSessionModelTests.Harness(store: InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)))

    /// The session under test in an otherwise ordinary set of dependencies.
    private func dependencies(setNetworkPolicy: @escaping @MainActor (NetworkPolicy) async throws -> Void) -> AppDependencies {
        let fixture = DebugFixture.signedOut.makeDependencies()
        return AppDependencies(
            model: session.model,
            nexus: fixture.nexus,
            linkPreviews: fixture.linkPreviews,
            preferences: fixture.preferences,
            feeds: fixture.feeds,
            writes: fixture.writes,
            preferencesSync: fixture.preferencesSync,
            backgroundActivity: fixture.backgroundActivity,
            support: fixture.support,
            homegate: fixture.homegate,
            setNetworkPolicy: setNetworkPolicy
        )
    }

    private var isAuthenticated: Bool {
        if case .authenticated = session.model.state { return true }
        return false
    }

    /// A callback URL and a scene activation that arrive while the policy is being set wait for it too.
    @Test func relaysOnlyIsSetBeforeTheSessionIsRestored() async {
        var policies: [NetworkPolicy] = []
        let dependencies = dependencies { policy in
            policies.append(policy)
            await session.model.handle(url: session.callback(.success, attempt: UUID()))
            await session.model.sceneDidBecomeActive()
            #expect(session.model.state == .launching)
            #expect(session.sdk.revalidateCalls.isEmpty)
        }

        await dependencies.start()

        #expect(policies == [NetworkPolicy(discovery: .relaysOnly, relays: [])])
        #expect(session.sdk.revalidateCalls.count == 1)
        #expect(isAuthenticated)
    }

    @Test func aPolicyThatCannotBeSetDoesNotStopTheStart() async {
        await dependencies { _ in throw AppError.Network }.start()

        #expect(isAuthenticated)
    }
}
