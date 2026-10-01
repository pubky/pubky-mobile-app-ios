import Foundation
import Observation

/// The viewer's profile as they last saved it in this session, shown everywhere at once while Nexus catches up (web:
/// the `localFiles` avatar override in `AvatarWithFallback`, and the local user row the save writes). One entry for the
/// app session, with no expiry and no reconcile, as the web's avatar override. Unlike the web's user row (IndexedDB,
/// reconciled with Nexus) it is not persisted (lean upload plan §2: iOS has no local user database): on record the
/// viewer's user cache entries are dropped, so the next read goes to Nexus. One per signed-in session, in the
/// environment like `LocalPostsModel`.
///
/// The entry is filled from the `profile.json` the PUT sent (specs' output: trimmed, URLs normalised), not from the
/// form, so the next form seed and the profile page show what Nexus will show.
@MainActor
@Observable
final class LocalProfileModel {
    /// What the last save did to the picture.
    enum Avatar: Equatable, Sendable {
        /// A new picture: the sanitized file that was uploaded. This model owns it.
        case replaced(URL)
        /// Removed: the initial placeholder.
        case deleted
        /// Left as it was: whatever Nexus shows.
        case unchanged
    }

    struct Entry: Equatable, Sendable {
        let name: String
        let bio: String
        let links: [NexusUserDetails.Link]
        /// The written `image` URI, nil when there is none.
        let image: String?
        let avatar: Avatar
    }

    let viewer: String
    private(set) var entry: Entry?

    @ObservationIgnored private let repository: NexusRepository

    init(viewer: String, repository: NexusRepository) {
        self.viewer = viewer
        self.repository = repository
    }

    /// Records a save. `json` is the `profile.json` that was PUT; `avatar` what the save did to the picture. The entry
    /// replaces the last one; an unchanged picture keeps the last entry's. A replaced file the entry no longer uses is
    /// deleted. The entry is in place before the first suspension, so views update at once; then the viewer's user cache
    /// entries are dropped, also when `json` cannot be read (then the entry is left as it was).
    func record(json: String, avatar: Avatar) async {
        if let written = try? JSONDecoder().decode(WrittenProfile.self, from: Data(json.utf8)) {
            let previous = entry?.avatar
            let kept = avatar == .unchanged ? (previous ?? .unchanged) : avatar
            if case .replaced(let old)? = previous, kept != previous {
                try? FileManager.default.removeItem(at: old)
            }
            entry = Entry(name: written.name, bio: written.bio ?? "", links: written.links ?? [], image: written.image, avatar: kept)
        }
        await repository.cache.remove(key: NexusRepository.Key.user(viewer))
        await repository.cache.remove(key: NexusRepository.Key.userView(viewer, viewer: viewer))
    }

    /// `details` with the saved name, bio, links and `image` when they are the viewer's and there is an entry;
    /// otherwise `details` unchanged. The status and `indexedAt` stay Nexus's.
    func details(_ details: NexusUserDetails) -> NexusUserDetails {
        guard details.id == viewer, let entry else { return details }
        return NexusUserDetails(
            id: details.id,
            name: entry.name,
            bio: entry.bio,
            image: entry.image,
            links: entry.links,
            status: details.status,
            indexedAt: details.indexedAt
        )
    }

    /// The saved picture for `pubky`: nil for anyone but the viewer, or before a save.
    func avatar(for pubky: String?) -> Avatar? {
        guard pubky == viewer else { return nil }
        return entry?.avatar
    }

    /// `profile.json` as specs writes it.
    private struct WrittenProfile: Decodable {
        let name: String
        let bio: String?
        let image: String?
        let links: [NexusUserDetails.Link]?
    }
}
