import Foundation
import Observation

/// The onboarding's "Follow your best matches" step (web `FollowBestMatchesForm` over `useStarterPackSuggestions` and
/// `useFollowAll`): up to ten people for the interests picked, and "Follow all". Follows go through the app's
/// `FollowModel`, so the optimistic state, its rollback and the cache invalidation are the app's, and the follows made
/// here carry over into the signed-in shell.
@MainActor
@Observable
final class SuggestionsModel {
    /// A suggested person with the profile tags that are among the interests (web `SuggestedUser.matchingTags`).
    struct Suggestion: Identifiable, Equatable {
        let user: NexusUser
        let matchingTags: [String]

        var id: String { user.details.id }
    }

    enum Phase: Equatable {
        case idle
        case loading
        case loaded
        /// Nexus could not be reached or did not answer as expected: "unavailable", not "no suggestions yet".
        case failed
    }

    private(set) var phase: Phase = .idle
    /// In Nexus's order, as loaded. A person followed during the visit stays listed.
    private(set) var suggestions: [Suggestion] = []
    /// "Follow all" is running.
    private(set) var isFollowingAll = false
    /// The people followed so far of those "Follow all" set out to follow, for "Following x/y".
    private(set) var progress: (completed: Int, total: Int) = (completed: 0, total: 0)

    let viewer: String
    @ObservationIgnored private let nexus: NexusRepository
    /// The interests of the latest load (the web's stream id is its reset key).
    @ObservationIgnored private var requested: [String]?
    @ObservationIgnored private var generation = 0
    /// The fetch of the latest load, shared by every `load` call.
    @ObservationIgnored private var loadTask: Task<Void, Never>?

    init(viewer: String, nexus: NexusRepository) {
        self.viewer = viewer
        self.nexus = nexus
    }

    // MARK: Loading

    /// Loads the people for `interests`: the starter pack for these tags, in order, or with none the most active users
    /// this month. It loads again only when the interests differ from the last load (or the last one failed), so
    /// going Back and Continue again keeps the list. Leaves out the viewer and the users Nexus reports as followed (web
    /// `excludeFollowing`), in Nexus's order. The fetch is the model's own: a screen that goes away does not stop it.
    func load(interests: [String]) async {
        if requested != interests || phase == .failed {
            requested = interests
            generation += 1
            let current = generation
            phase = .loading
            suggestions = []
            loadTask = Task { await fetch(interests, generation: current) }
        }
        await loadTask?.value
    }

    private func fetch(_ interests: [String], generation current: Int) async {
        let users: [NexusUser]?
        if interests.isEmpty {
            users = try? await nexus.mostActiveThisMonth(viewer: viewer)
        } else {
            users = try? await nexus.starterPack(tags: interests, viewer: viewer)
        }
        // A newer load took over while this one ran.
        guard current == generation else { return }
        guard let users else {
            suggestions = []
            phase = .failed
            return
        }
        suggestions = users
            .filter { $0.details.id != viewer && !$0.relationship.following }
            .map { Suggestion(user: $0, matchingTags: Self.matchingTags($0.tags.map(\.label), interests: interests)) }
        phase = .loaded
    }

    // MARK: Following

    /// The suggestions the viewer does not follow now, counting the follows made here (web `unfollowedUsers`).
    func unfollowed(_ follows: FollowModel) -> [Suggestion] {
        suggestions.filter { !follows.isFollowing($0.id, nexus: $0.user.relationship.following) }
    }

    /// Web `useFollowAll`: follows the unfollowed suggestions one at a time through `follows.toggle`, so a run is
    /// deterministic and never bursts the homeserver. The result is read back from `follows.isFollowing`: a refused write
    /// rolls its override back. Each follow's own error banner is dismissed; one summary comes back instead. Nil when
    /// there is nothing to follow or a run is under way.
    func followAll(_ follows: FollowModel) async -> (message: String, isError: Bool)? {
        guard !isFollowingAll else { return nil }
        let targets = unfollowed(follows).filter { $0.id != viewer }
        guard !targets.isEmpty else { return nil }
        isFollowingAll = true
        progress = (completed: 0, total: targets.count)
        defer {
            isFollowingAll = false
            progress = (completed: 0, total: 0)
        }
        var followed = 0
        var failed = 0
        for target in targets {
            let nexusFollowing = target.user.relationship.following
            await follows.toggle(target.id, nexus: nexusFollowing)
            if follows.isFollowing(target.id, nexus: nexusFollowing) {
                followed += 1
            } else {
                failed += 1
            }
            follows.dismissError()
            progress.completed += 1
        }
        return Self.followAllSummary(followed: followed, failed: failed)
    }

    // MARK: Pure rules

    /// Web `selectMatchingTags`: the user's tags that are among the interests, canonical, in the user's order, without
    /// repeats, at most `max`. None when either list is empty.
    static func matchingTags(_ userTags: [String], interests: [String], max: Int = OnboardingPolicy.suggestionCardMaxTags) -> [String] {
        guard !userTags.isEmpty, !interests.isEmpty else { return [] }
        let wanted = Set(interests.map(ComposeRules.canonicalLabel))
        var matching: [String] = []
        for tag in userTags {
            let canonical = ComposeRules.canonicalLabel(tag)
            guard wanted.contains(canonical), !matching.contains(canonical) else { continue }
            matching.append(canonical)
            if matching.count >= max { break }
        }
        return matching
    }

    /// Web `formatFollowAllSummary` and its toasts: "Following N person|people"; with failures "Followed X of Y
    /// person|people, Z failed" (a warning, so not an error); and when none was followed "Failed to follow suggested
    /// people" (an error).
    static func followAllSummary(followed: Int, failed: Int) -> (message: String, isError: Bool) {
        guard followed > 0 else { return (message: "Failed to follow suggested people", isError: true) }
        guard failed > 0 else { return (message: "Following \(followed) \(followed == 1 ? "person" : "people")", isError: false) }
        let attempted = followed + failed
        return (message: "Followed \(followed) of \(attempted) \(attempted == 1 ? "person" : "people"), \(failed) failed", isError: false)
    }
}
