import Foundation

/// The web's onboarding constants (`config/nexus.ts`, `config/tags.ts`). Nexus, not specs, fixes these.
enum OnboardingPolicy {
    /// `STARTER_PACK_MAX_TAGS`: the interests a new account picks.
    static let maxInterests = 5
    /// `ONBOARDING_INTERESTS_SUGGESTED_COUNT`: the popular interests offered.
    static let popularInterestsCount = 21
    /// `STARTER_PACK_SUGGESTIONS_LIMIT`: the people suggested to follow.
    static let suggestionsLimit = 10
    /// `SUGGESTED_USER_CARD_MAX_TAGS`: the tags a suggestion's card shows.
    static let suggestionCardMaxTags = 2
    /// The labels the popular interests leave out (web `STARTER_PACK_RESERVED_TAGS`).
    static let reservedInterestTags: Set<String> = [
        "hatespeech", "harassement", "terrorism", "violence", "illegal_activities", "il_adult_nu_sex_act",
    ]
}

extension NexusClient {
    /// Asks Nexus to index a pubky (web `NexusBootstrapService.ingest`): a PUT with no body whose every outcome is
    /// ignored. It never fails, as the web's never rejects: a Nexus that is down must not hold up a sign-in or a profile
    /// save, and the next session start sends it again while Nexus does not know the account.
    func ingest(at url: URL) async {
        var request = URLRequest(url: url)
        request.httpMethod = "PUT"
        request.timeoutInterval = 20
        _ = try? await http.data(for: request)
    }
}

extension NexusRepository {
    /// The popular interests: `v0/tags/hot?limit=21&timeframe=this_month` (web `useHotTags({ limit: 21 })`, whose
    /// timeframe defaults to this month). Not cached: the step reads it once.
    func interestTags() async throws(NexusError) -> [NexusHotTag] {
        try await client.getLossy(NexusHotTag.self, from: endpoints.hotTags(limit: OnboardingPolicy.popularInterestsCount, timeframe: .thisMonth))
    }

    /// The people to follow for `tags` (1–5, in the order picked): the starter-pack ids, then one `users/by_ids` with the
    /// viewer for their counts, relationships and tags (`depth: 0`, as `fetchUserDetails`), in the ids' order. Ids
    /// Nexus cannot hydrate are dropped. Not cached.
    func starterPack(tags: [String], viewer: String) async throws(NexusError) -> [NexusUser] {
        let ids = try await client.get([String].self, from: endpoints.starterPackUserIDs(tags: tags, viewerID: viewer, limit: OnboardingPolicy.suggestionsLimit))
            .uniqued(by: \.self)
        guard !ids.isEmpty else { return [] }
        let users = try await client.postLossy(NexusUser.self, to: endpoints.usersByIDs, body: NexusUsersByIDsBody(userIDs: ids, viewerID: viewer, depth: 0))
        let byID = Dictionary(users.map { ($0.details.id, $0) }, uniquingKeysWith: { first, _ in first })
        return ids.compactMap { byID[$0] }
    }

    /// The most active users this month, for an account that picked no interests (web `influencers:this_month:all`):
    /// `v0/stream/users?source=influencers&timeframe=this_month&viewer_id=…&limit=10`. Not cached.
    func mostActiveThisMonth(viewer: String) async throws(NexusError) -> [NexusUser] {
        let url = endpoints.userStream(source: .influencers, userID: nil, viewerID: viewer, limit: OnboardingPolicy.suggestionsLimit, timeframe: .thisMonth)
        return try await client.getLossy(NexusUser.self, from: url).uniqued(by: \.details.id)
    }

    /// Asks Nexus to index `pubky` (`client.ingest(at: endpoints.ingest(pubky))`).
    func ingest(_ pubky: String) async {
        await client.ingest(at: endpoints.ingest(pubky))
    }
}
