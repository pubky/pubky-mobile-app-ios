import Foundation

/// Reads the signed-in user's public profile from Nexus. Profile failures never touch the session.
struct ProfileService: Sendable {
    let endpoints: NexusEndpoints
    let client: NexusClient

    init(configuration: AppConfiguration, http: any HTTPClient) {
        endpoints = NexusEndpoints(configuration: configuration)
        client = NexusClient(http: http)
    }

    func detailsURL(pubky: String) -> URL {
        endpoints.userDetails(pubky)
    }

    /// `{cdn}/avatar/{pubky}?v={indexed_at}`, matching the web app's `filesApi.getAvatarUrl`.
    func avatarURL(pubky: String, indexedAt: Int64) -> URL {
        endpoints.avatarURL(pubky: pubky, indexedAt: indexedAt)
    }

    /// Asks Nexus to index `pubky`, best-effort (web `NexusBootstrapService.ingest`).
    func ingest(pubky: String) async {
        await client.ingest(at: endpoints.ingest(pubky))
    }

    func fetchProfile(pubky: String) async -> ProfileFetchOutcome {
        let details: NexusUserDetails
        do {
            details = try await client.get(NexusUserDetails.self, from: detailsURL(pubky: pubky))
        } catch {
            switch error {
            case .notFound: return .notFound
            // A cancelled lookup's caller is gone; `AppSessionModel` drops the outcome of a cancelled task.
            case .network, .cancelled: return .failure(.network)
            case .badStatus(let status): return .failure(.badStatus(status))
            case .decoding, .encoding: return .failure(.decoding)
            }
        }
        guard details.id == pubky else { return .failure(.identityMismatch) }
        return .found(UserProfile(details: details, endpoints: endpoints))
    }
}

extension UserProfile {
    init(details: NexusUserDetails, endpoints: NexusEndpoints) {
        let trimmedName = details.name.trimmingCharacters(in: .whitespacesAndNewlines)
        self.init(
            pubky: details.id,
            name: trimmedName.isEmpty ? nil : trimmedName,
            avatarURL: details.image == nil ? nil : endpoints.avatarURL(pubky: details.id, indexedAt: details.indexedAt)
        )
    }
}
