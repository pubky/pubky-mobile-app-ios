import Foundation

/// `GET {nexus}/v0/user/{id}/details` response, mirroring the web app's `NexusUserDetails`.
struct NexusUserDetails: Decodable, Equatable, Sendable {
    struct Link: Decodable, Equatable, Sendable {
        let title: String
        let url: String
    }

    let id: String
    let name: String
    let bio: String
    /// Presence flag for an uploaded avatar (a `pubky://` file URI). `nil` means no avatar.
    let image: String?
    let links: [Link]?
    let status: String?
    /// Epoch milliseconds; used as the avatar cache-busting version.
    let indexedAt: Int64

    enum CodingKeys: String, CodingKey {
        case id, name, bio, image, links, status
        case indexedAt = "indexed_at"
    }
}

/// What the profile screen renders. Kept in memory only.
struct UserProfile: Equatable, Sendable {
    let pubky: String
    /// `nil` when Nexus has no name for the user; the view shows a fallback.
    let name: String?
    /// `nil` when the user has no avatar; the view shows a placeholder.
    let avatarURL: URL?
}

enum ProfileFailure: Equatable, Sendable {
    case network
    case badStatus(Int)
    case decoding
    /// Nexus returned details for a different `id` than requested.
    case identityMismatch
}

enum ProfileFetchOutcome: Equatable, Sendable {
    case found(UserProfile)
    case notFound
    case failure(ProfileFailure)
}
