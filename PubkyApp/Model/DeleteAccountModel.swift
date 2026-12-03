import Foundation
import Observation
import os

/// The Delete Account dialog's state (web `useDeleteAccount`): a deletion under way and its progress, or the failure of
/// the last one.
///
/// A deletion (web `handleDeleteAccount`) runs in a task the model keeps, inside a background activity, and holds the
/// session's profile lock (`LocalProfileModel.withWriteLock`, web `withProfileLock`) from the Nexus cache's wipe to the
/// last DELETE: a status write or a profile save that was in flight finishes first, and one made during the deletion
/// finds `profile.json` gone and is refused. It reads the session once. On success it calls `onDeleted`, which signs out,
/// and stays busy until the screen goes with it. A failure keeps the dialog open for a retry, which lists what is left:
/// nothing is rolled back. Only the background time running out cancels it, before its next DELETE.
///
/// Before anything else it asks `SocialEpochProbe` whether the account moved to the social v1 layout on pubky.app:
/// deleting only the 0.x copy would leave the v1 account live while the user believes it gone. Migrated: nothing is
/// deleted and `onMigrated` signs out with the explanation. No answer: the usual failure, nothing deleted.
@MainActor
@Observable
final class DeleteAccountModel {
    /// Web "Failed to delete account. Please try again.".
    static let failureMessage = "Failed to delete account. Please try again."

    private static let logger = Logger(subsystem: "app.pubky.mobile", category: "account")

    private(set) var isDeleting = false
    /// 0–100, the web's percentage.
    private(set) var progress = 0
    /// The last deletion's failure, for the dialog to show (web: the error toast).
    private(set) var failure: ProfileSaveError?

    /// Web's confirm label.
    var confirmTitle: String { isDeleting ? "Deleting... \(progress)%" : "Delete Account" }

    @ObservationIgnored private let viewer: String
    @ObservationIgnored private let writes: SocialWriteService
    @ObservationIgnored private let transport: any BlobTransport
    @ObservationIgnored private let localProfile: LocalProfileModel
    @ObservationIgnored private let localData: any AccountScopedStore
    @ObservationIgnored private let backgroundActivity: any BackgroundActivity
    @ObservationIgnored private let policy: TransportSecurityPolicy
    @ObservationIgnored private let sleep: DebounceSleep
    @ObservationIgnored private let onDeleted: @MainActor () async -> Void
    /// The account turned out to be migrated (`SocialEpochProbe`): sign out with the explanation.
    @ObservationIgnored private let onMigrated: @MainActor () async -> Void
    /// The deletion under way.
    @ObservationIgnored private var deleteTask: Task<Void, Never>?
    @ObservationIgnored private var backgroundToken: BackgroundActivityToken?

    init(
        viewer: String,
        writes: SocialWriteService,
        transport: any BlobTransport,
        localProfile: LocalProfileModel,
        localData: any AccountScopedStore,
        backgroundActivity: any BackgroundActivity,
        policy: TransportSecurityPolicy = .production,
        sleep: @escaping DebounceSleep = systemSleep,
        onDeleted: @escaping @MainActor () async -> Void,
        onMigrated: @escaping @MainActor () async -> Void
    ) {
        self.viewer = viewer
        self.writes = writes
        self.transport = transport
        self.localProfile = localProfile
        self.localData = localData
        self.backgroundActivity = backgroundActivity
        self.policy = policy
        self.sleep = sleep
        self.onDeleted = onDeleted
        self.onMigrated = onMigrated
    }

    /// Web `handleDeleteAccount`: "Deleting... 0%", then the deletion in a task the model keeps, which it returns. Nothing
    /// happens (nil) while one is under way (web `inFlight`).
    @discardableResult
    func delete() -> Task<Void, Never>? {
        guard deleteTask == nil else { return nil }
        isDeleting = true
        progress = 0
        failure = nil
        let task = Task { await run() }
        deleteTask = task
        return task
    }

    /// Takes `failure` down, unless a newer one has replaced it.
    func dismissFailure(_ failure: ProfileSaveError) {
        if self.failure?.id == failure.id { self.failure = nil }
    }

    /// One deletion inside a background activity: if its time runs out, the deletion is cancelled, then the activity ends.
    private func run() async {
        backgroundToken = backgroundActivity.begin(name: "app.pubky.mobile.account-deletion") { [weak self] in
            self?.backgroundTimeExpired()
        }
        // Before `pinned()` and the local wipe: a migrated account loses nothing here.
        switch await SocialEpochProbe(sdk: writes.sdk).isMigrated(pubky: viewer) {
        case true?:
            endBackgroundActivity()
            deleteTask = nil
            Self.logger.notice("Account deletion stopped: the account moved to social v1")
            await onMigrated()
            isDeleting = false
            return
        case nil:
            endBackgroundActivity()
            deleteTask = nil
            Self.logger.error("Account deletion stopped: the social v1 check had no answer")
            isDeleting = false
            progress = 0
            failure = ProfileSaveError(message: Self.failureMessage)
            return
        case false?:
            break
        }
        guard !Task.isCancelled else {
            endBackgroundActivity()
            deleteTask = nil
            Self.logger.error("Account deletion stopped: cancelled")
            isDeleting = false
            progress = 0
            failure = ProfileSaveError(message: Self.failureMessage)
            return
        }
        let error = await localProfile.withWriteLock { () async -> AccountDeletionError? in
            let pinned: SocialWriteService
            do {
                pinned = try await Self.pin(writes)
            } catch {
                return .notSignedIn
            }
            guard !Task.isCancelled else { return .cancelled }
            // Web `LocalProfileService.deleteAll()`: the local copy of the account's data goes first.
            await localData.removeAll()
            do throws(AccountDeletionError) {
                try await AccountDeletionService(writes: pinned, transport: transport, policy: policy, sleep: sleep)
                    .deleteAll { [weak self] in self?.progress = $0 }
                return nil
            } catch {
                return error
            }
        }
        endBackgroundActivity()
        deleteTask = nil
        if let error {
            Self.logger.error("Account deletion stopped: \(Self.reason(error), privacy: .public)")
            isDeleting = false
            progress = 0
            failure = ProfileSaveError(message: Self.failureMessage)
        } else {
            // The dialog stays busy until sign-out takes the screen away.
            await onDeleted()
        }
    }

    /// The login a deletion runs in, read once, off the main actor.
    private nonisolated static func pin(_ writes: SocialWriteService) async throws(SocialWriteError) -> SocialWriteService {
        try await writes.pinned()
    }

    /// What stopped it, without a URL or a message.
    private static func reason(_ error: AccountDeletionError) -> String {
        switch error {
        case .notSignedIn: "no session"
        case .storage: "storage not resolved"
        case .listing: "listing failed"
        case .malformedListing: "malformed listing"
        case .delete(let failure): "a delete failed, status \(failure.httpStatus ?? 0)"
        case .cancelled: "cancelled"
        }
    }

    private func backgroundTimeExpired() {
        deleteTask?.cancel()
        endBackgroundActivity()
    }

    private func endBackgroundActivity() {
        guard let token = backgroundToken else { return }
        backgroundToken = nil
        backgroundActivity.end(token)
    }
}

/// What Settings needs to make a `DeleteAccountModel` for each dialog (a struct of values, so no closure has to capture
/// the background activity, which is not `Sendable`).
@MainActor
struct DeleteAccountFactory {
    let viewer: String
    let writes: SocialWriteService
    let transport: any BlobTransport
    let localProfile: LocalProfileModel
    let localData: any AccountScopedStore
    let backgroundActivity: any BackgroundActivity
    let onDeleted: @MainActor () async -> Void
    let onMigrated: @MainActor () async -> Void

    func make() -> DeleteAccountModel {
        DeleteAccountModel(
            viewer: viewer,
            writes: writes,
            transport: transport,
            localProfile: localProfile,
            localData: localData,
            backgroundActivity: backgroundActivity,
            onDeleted: onDeleted,
            onMigrated: onMigrated
        )
    }
}
