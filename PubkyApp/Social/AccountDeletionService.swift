import Foundation
import os

/// Why an account deletion stopped. The cases carry what the layer below reported, for tests; nothing here is shown to
/// the user or logged.
enum AccountDeletionError: Error, Equatable, Sendable {
    /// No session for the account: nothing was wiped or deleted.
    case notSignedIn
    /// The homeserver's storage could not be resolved: nothing was deleted.
    case storage(HomeserverStorageResolver.Failure)
    /// A page of the listing could not be read: nothing was deleted.
    case listing(BlobTransportError)
    /// A listed URL outside the owner's app directory, or a non-empty page that listed nothing new: nothing was deleted.
    case malformedListing
    /// A file kept failing its DELETE (three attempts). Whatever came before it is gone.
    case delete(SocialWriteError)
    /// The task was cancelled (the background time ran out). Whatever came before is gone.
    case cancelled
}

/// Deleting every file of the account's app directory (web `ProfileApplication.commitDelete` after its local wipe): list
/// the whole directory, delete it in the web's order, and `profile.json` last. The homeserver account, the key and the
/// session stay; the caller signs out after.
///
/// The listing goes over the upload session (`BlobTransport.listPage`), unauthenticated; the DELETEs go through the held
/// session in one login (`writes` is pinned). Nothing is rolled back: a deletion that
/// stops leaves what is left, and the next one lists that.
struct AccountDeletionService: Sendable {
    /// Web `LIST_DEFAULT_LIMIT`.
    static let listPageLimit = 500
    /// Web `DELETE_FILE_MAX_ATTEMPTS`.
    static let deleteAttempts = 3
    /// Web `DELETE_FILE_RETRY_DELAY_MS`: the wait after attempt n is n × this.
    static let deleteBackoff: Duration = .milliseconds(500)

    private static let logger = Logger(subsystem: "app.pubky.mobile", category: "account")

    /// Pinned to the account's session.
    let writes: SocialWriteService
    let transport: any BlobTransport
    let policy: TransportSecurityPolicy
    /// The wait between DELETE attempts; tests end it by hand.
    let sleep: DebounceSleep

    init(writes: SocialWriteService, transport: any BlobTransport, policy: TransportSecurityPolicy = .production, sleep: @escaping DebounceSleep = systemSleep) {
        self.writes = writes
        self.transport = transport
        self.policy = policy
        self.sleep = sleep
    }

    /// All four capability trees owned by this app (web `listAllTrees`): legacy 0.x plus social v1 public/private and
    /// app-private settings/read marks.
    static func deletionTrees(_ owner: String) -> [String] {
        [
            "pubky://\(owner)/pub/pubky.app/",
            "pubky://\(owner)/pub/social/v1/",
            "pubky://\(owner)/priv/social/v1/",
            "pubky://\(owner)/priv/app.pubky/v1/",
        ]
    }

    /// `pubky://<owner>/pub/pubky.app/` (kept for tests).
    static func appDirectory(_ owner: String) -> String {
        "pubky://\(owner)/pub/pubky.app/"
    }

    /// Every file across all four owned trees via the held authenticated session (web `listAllTrees`).
    /// Missing directories (404) are treated as empty. Nothing is deleted here.
    func listAll() async throws(AccountDeletionError) -> [String] {
        let owner = writes.pubky
        let trees = Self.deletionTrees(owner)
        var listed: [String] = []
        var seen = Set<String>()
        for tree in trees {
            guard !Task.isCancelled else { throw .cancelled }
            let entries: [String]
            do {
                entries = try await writes.holder.perform(owner: owner, epoch: writes.pinnedEpoch) { session in
                    try await session.listAll(path: tree, limit: UInt16(Self.listPageLimit))
                }
            } catch SessionCallError.notSignedIn, SessionCallError.authRejected {
                throw .notSignedIn
            } catch SessionCallError.cancelled {
                throw .cancelled
            } catch {
                throw .listing(BlobTransportError(sessionFailure: error))
            }
            guard entries.allSatisfy({ $0.hasPrefix(tree) && $0.utf8.count > tree.utf8.count }) else {
                throw .malformedListing
            }
            for url in entries where seen.insert(url).inserted {
                listed.append(url)
            }
        }
        return listed
    }

    /// Lists every tree, deletes all non-profile files in `deletionOrder`, then deletes legacy `/pub/pubky.app/profile.json`
    /// and `/pub/social/v1/profile.json` last (404 ignored). `progress` reports 0–100%.
    func deleteAll(progress: @MainActor (Int) -> Void) async throws(AccountDeletionError) {
        let listed = try await listAll()
        let legacyProfile = "pubky://\(writes.pubky)/pub/pubky.app/profile.json"
        let v1Profile = SocialWriteService.profileURI(writes.pubky)
        let profiles = Set([legacyProfile, v1Profile])
        let files = Self.deletionOrder(listed, excluding: profiles)
        let finalProfiles = [legacyProfile, v1Profile].filter { listed.contains($0) || $0 == v1Profile }
        let total = max(1, files.count + finalProfiles.count)
        var done = 0
        for url in files {
            try await deleteFile(url)
            done += 1
            await progress(Self.percent(done, of: total))
        }
        for profile in finalProfiles {
            try await deleteFile(profile)
            done += 1
            await progress(Self.percent(done, of: total))
        }
    }

    /// Web `deleteFile`: up to `deleteAttempts` attempts, `deleteBackoff × attempt` apart; a 404 is done; the last error
    /// aborts the deletion. A failure is logged with its attempt and status only, never the URL.
    private func deleteFile(_ url: String) async throws(AccountDeletionError) {
        for attempt in 1...Self.deleteAttempts {
            guard !Task.isCancelled else { throw .cancelled }
            do {
                try await writes.delete(url: url)
                return
            } catch {
                if error.httpStatus == 404 { return }
                Self.logger.error("Account DELETE failed: attempt \(attempt, privacy: .public), status \(error.httpStatus ?? 0, privacy: .public)")
                guard attempt < Self.deleteAttempts else { throw .delete(error) }
                do {
                    try await sleep(Self.deleteBackoff * attempt)
                } catch {
                    throw .cancelled
                }
            }
        }
    }

    /// Web: drop `profile.json`, `sort()` (JavaScript compares UTF-16 code units) and `reverse()`. At the top level that
    /// is tags, settings, posts (newest id first), mutes, last_read, follows, files, feeds, bookmarks and blobs: a tag
    /// goes before its post and a reply before its parent, so Nexus has nothing left to keep as a `[DELETED]` tombstone.
    static func deletionOrder(_ listed: [String], excluding profile: String) -> [String] {
        deletionOrder(listed, excluding: Set([profile]))
    }

    static func deletionOrder(_ listed: [String], excluding excluded: Set<String>) -> [String] {
        let files = listed.filter { !excluded.contains($0) }
        return files.sorted { $0.utf16.lexicographicallyPrecedes($1.utf16) }.reversed()
    }

    /// Web `Math.round((done / total) * 100)`.
    static func percent(_ done: Int, of total: Int) -> Int {
        Int((Double(done) / Double(total) * 100).rounded())
    }
}
