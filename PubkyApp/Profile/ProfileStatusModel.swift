import Foundation
import Observation
import PubkyAppSpecsKit

/// Saving the viewer's status (web `useProfileActions.onStatusChange` → `ProfileApplication.commitUpdateStatus`, and
/// `StatusPickerWrapper`'s `localStatus`). One per signed-in session, in the environment like `LocalProfileModel`.
///
/// A status is one field of `profile.json`, and the PUT replaces the whole file, so a save reads `profile.json` fresh
/// and changes nothing but `status` (web `commitChanges`, pubky-app #2709), holding the session's profile lock
/// (`LocalProfileModel.withWriteLock`, web `withProfileLock`) so it never overlaps an Edit profile save or a deletion.
/// A profile that is gone (a 404) is not recreated.
///
/// The status being written shows at once (`pending`). Once saved it shows until Nexus serves a profile indexed after
/// the one it was chosen over (`saved`): a status set on another client since then wins. A failed save rolls back to
/// what is published. The saved status lives here and not in `LocalProfileModel`, whose entry lasts the session with no
/// reconcile and would hide a status set elsewhere for as long (architecture.md, Profile status).
@MainActor
@Observable
final class ProfileStatusModel {
    /// Web "Could not update status. Try again." (`profile.ts` and `useProfileActions.tsx`).
    static let failedMessage = "Could not update status. Try again."
    /// Web `GONE`: the profile was deleted.
    static let deletedProfileMessage = "Cannot update the status of a deleted profile"
    /// Web: no signed-in user.
    static let noProfileMessage = "Could not load profile. Try again."

    /// A status that was written, with the Nexus `indexedAt` of the profile it was chosen over.
    struct Saved: Equatable, Sendable {
        let status: String
        let over: Int64
    }

    /// The status being written (web `StatusPickerWrapper`'s `localStatus`), shown at once; nil when none is waiting.
    private(set) var pending: String?
    /// The last status saved this session.
    private(set) var saved: Saved?

    @ObservationIgnored private let viewer: String
    @ObservationIgnored private let writes: SocialWriteService
    /// Only for its lock.
    @ObservationIgnored private let localProfile: LocalProfileModel
    @ObservationIgnored private let onFailure: @MainActor (String) -> Void
    /// Which choice is the latest: an earlier one that finishes late does not clear `pending`.
    @ObservationIgnored private var generation = 0

    init(viewer: String, writes: SocialWriteService, localProfile: LocalProfileModel, onFailure: @escaping @MainActor (String) -> Void) {
        self.viewer = viewer
        self.writes = writes
        self.localProfile = localProfile
        self.onFailure = onFailure
    }

    /// What the own profile shows: the status being written; else the last one saved while Nexus has not indexed a newer
    /// profile than the one it was chosen over; else Nexus's. Both are Nexus's own `indexedAt` values, so the device
    /// clock plays no part.
    func shown(_ details: NexusUserDetails) -> String {
        if let pending { return pending }
        if let saved, details.indexedAt <= saved.over { return saved.status }
        return details.status ?? ""
    }

    /// A choice from the picker. `indexedAt` is the Nexus `indexedAt` of the profile on screen. The write runs in the
    /// returned task, which takes the profile lock before anything else can suspend it, so overlapping choices are
    /// written one at a time in the order they were made (web `profile.test.ts`). A failure is reported through
    /// `onFailure`; the next choice still runs.
    @discardableResult
    func set(_ status: String, over indexedAt: Int64) -> Task<Void, Never> {
        generation += 1
        let mine = generation
        pending = status
        return Task {
            let failure = await localProfile.withWriteLock { await write(status) }
            if failure == nil { saved = Saved(status: status, over: indexedAt) }
            if generation == mine { pending = nil }
            if let failure { onFailure(failure) }
        }
    }

    /// One session read, a fresh read of `profile.json`, the merge and the PUT. The failure message, or nil when saved.
    private func write(_ status: String) async -> String? {
        let pinned: SocialWriteService
        do {
            pinned = try await Self.pin(writes)
        } catch {
            return Self.noProfileMessage
        }

        let json: String
        do {
            json = try await pinned.publishedProfile()
        } catch {
            return error.httpStatus == 404 ? Self.deletedProfileMessage : Self.failedMessage
        }
        guard let published = try? JSONDecoder().decode(EditProfileModel.PublishedProfile.self, from: Data(json.utf8)) else {
            return Self.failedMessage
        }

        let object: SpecsObject
        do {
            object = try pinned.profileObject(
                name: published.name,
                bio: published.bio ?? "",
                image: published.image,
                links: (published.links ?? []).map { SpecsUserLink(title: $0.title, url: $0.url) },
                status: status,
                existingJSON: json
            )
        } catch {
            return Self.failedMessage
        }
        do {
            try await pinned.put(url: object.url, json: object.json)
        } catch {
            return Self.failedMessage
        }
        return nil
    }

    /// The login a save runs in, read once, off the main actor.
    private nonisolated static func pin(_ writes: SocialWriteService) async throws(SocialWriteError) -> SocialWriteService {
        try await writes.pinned()
    }
}
