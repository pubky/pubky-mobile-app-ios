import Foundation
import Observation

/// Follow state for the signed-in user, layered over what Nexus reports: an optimistic override
/// per pubky while a write is in flight or until Nexus catches up, rolled back on failure. Lives in
/// the environment so every Follow button (profile header, user cards, discovery) agrees.
@MainActor
@Observable
final class FollowModel {
    /// Local truth after a write: `true` followed, `false` unfollowed. Nexus lags the homeserver by
    /// a few seconds, so these win over `relationship.following` until the entry is cleared.
    private(set) var overrides: [String: Bool] = [:]
    private(set) var pending: Set<String> = []
    /// Last failure, for a transient notice; cleared on the next attempt.
    private(set) var lastError: SocialWriteError?

    private let service: SocialWriteService
    private let repository: NexusRepository
    let pubky: String

    init(service: SocialWriteService, repository: NexusRepository) {
        self.service = service
        self.repository = repository
        self.pubky = service.pubky
    }

    /// Whether the viewer follows `target`, preferring a local write over the Nexus value.
    func isFollowing(_ target: String, nexus: Bool) -> Bool {
        overrides[target] ?? nexus
    }

    func isPending(_ target: String) -> Bool { pending.contains(target) }

    /// Flips the relationship optimistically, writes, and rolls back if the homeserver refuses.
    func toggle(_ target: String, nexus: Bool) async {
        guard target != pubky, !pending.contains(target) else { return }
        let wasFollowing = isFollowing(target, nexus: nexus)
        lastError = nil
        pending.insert(target)
        overrides[target] = !wasFollowing
        defer { pending.remove(target) }
        do {
            if wasFollowing {
                try await service.unfollow(target)
            } else {
                try await service.follow(target)
            }
            await invalidate(target)
        } catch {
            overrides[target] = wasFollowing == nexus ? nil : wasFollowing
            lastError = error
        }
    }

    /// Nexus caches that encode the relationship: both user views and the following/friends feeds.
    private func invalidate(_ target: String) async {
        await repository.cache.remove(key: NexusRepository.Key.userView(target, viewer: pubky))
        await repository.cache.remove(key: NexusRepository.Key.userView(pubky, viewer: pubky))
        await repository.cache.remove(key: NexusRepository.Key.discovery(viewer: pubky))
        for reach in [FeedReach.following, .friends, .network] {
            await repository.cache.remove(key: NexusRepository.Key.timeline(FeedFilter(reach: reach), viewer: pubky))
        }
        await repository.cache.remove(key: NexusRepository.Key.users(.following, of: pubky, viewer: pubky))
        await repository.cache.remove(key: NexusRepository.Key.users(.friends, of: pubky, viewer: pubky))
        await repository.cache.remove(key: NexusRepository.Key.users(.followers, of: target, viewer: pubky))
    }

    func dismissError() { lastError = nil }
}
