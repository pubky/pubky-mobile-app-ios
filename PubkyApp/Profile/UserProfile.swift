import Foundation

/// `GET {nexus}/v0/user/{id}/details` response, mirroring the web app's `NexusUserDetails`.
struct NexusUserDetails: Codable, Equatable, Sendable {
    struct Link: Codable, Equatable, Sendable {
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

extension NexusUserDetails {
    /// A null `bio` reads as empty, as on the web (`userDetails.bio ?? ''`): Nexus writes a stub without one when it
    /// ingests an account before reading its profile. In an extension so the memberwise initializer stays.
    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(String.self, forKey: .id)
        name = try container.decode(String.self, forKey: .name)
        bio = try container.decodeIfPresent(String.self, forKey: .bio) ?? ""
        image = try container.decodeIfPresent(String.self, forKey: .image)
        links = try container.decodeIfPresent([Link].self, forKey: .links)
        status = try container.decodeIfPresent(String.self, forKey: .status)
        indexedAt = try container.decode(Int64.self, forKey: .indexedAt)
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
