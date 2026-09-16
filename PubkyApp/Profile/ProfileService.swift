import Foundation

/// Reads the signed-in user's public profile from Nexus. Profile failures never touch the session.
struct ProfileService: Sendable {
    let configuration: AppConfiguration
    let http: any HTTPClient

    init(configuration: AppConfiguration, http: any HTTPClient) {
        self.configuration = configuration
        self.http = http
    }

    func detailsURL(pubky: String) -> URL {
        configuration.nexusURL
            .appending(path: "v0/user")
            .appending(component: pubky)
            .appending(path: "details")
    }

    /// `{cdn}/avatar/{pubky}?v={indexed_at}`, matching the web app's `filesApi.getAvatarUrl`.
    func avatarURL(pubky: String, indexedAt: Int64) -> URL {
        var components = URLComponents(
            url: configuration.cdnURL.appending(path: "avatar").appending(component: pubky),
            resolvingAgainstBaseURL: false
        )
        components?.queryItems = [URLQueryItem(name: "v", value: String(indexedAt))]
        return components?.url ?? configuration.cdnURL
    }

    func fetchProfile(pubky: String) async -> ProfileFetchOutcome {
        var request = URLRequest(url: detailsURL(pubky: pubky))
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.timeoutInterval = 20

        let data: Data
        let response: HTTPURLResponse
        do {
            (data, response) = try await http.data(for: request)
        } catch {
            return .failure(.network)
        }

        switch response.statusCode {
        case 200:
            break
        case 404:
            return .notFound
        default:
            return .failure(.badStatus(response.statusCode))
        }

        guard let details = try? JSONDecoder().decode(NexusUserDetails.self, from: data) else {
            return .failure(.decoding)
        }
        guard details.id == pubky else { return .failure(.identityMismatch) }

        let trimmedName = details.name.trimmingCharacters(in: .whitespacesAndNewlines)
        return .found(UserProfile(
            pubky: pubky,
            name: trimmedName.isEmpty ? nil : trimmedName,
            avatarURL: details.image == nil ? nil : avatarURL(pubky: pubky, indexedAt: details.indexedAt)
        ))
    }
}
