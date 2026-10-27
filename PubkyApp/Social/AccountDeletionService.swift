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
/// The listing goes over the upload session (`BlobTransport.listPage`), because the pinned FFI cannot page a listing; the
/// DELETEs go through the FFI with the session read once (`writes` is pinned). Nothing is rolled back: a deletion that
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

    /// `pubky://<owner>/pub/pubky.app/` (specs' `baseUriBuilder`, built by hand like `CustomFeedsRepository.directory`).
    static func appDirectory(_ owner: String) -> String {
        "pubky://\(owner)/pub/pubky.app/"
    }

    /// Every file under the owner's app directory (web `HomeserverService.listAll`): pages of `listPageLimit`, each
    /// starting after the last URL of the one before, until a page is empty. A missing directory (a 404) is what has been
    /// listed so far. Nothing is deleted here.
    func listAll() async throws(AccountDeletionError) -> [String] {
        let owner = writes.pubky
        let storage: ResolvedStorage
        do {
            storage = try await HomeserverStorageResolver(sdk: writes.sdk, transport: transport, policy: policy).storage(for: owner)
        } catch {
            throw .storage(error)
        }

        let directory = Self.appDirectory(owner)
        var listed: [String] = []
        var seen = Set<String>()
        var cursor: String?
        while true {
            guard !Task.isCancelled else { throw .cancelled }
            let page: [String]
            do {
                page = try await transport.listPage(owner: owner, cursor: cursor, limit: Self.listPageLimit, at: storage)
            } catch {
                if case .http(status: 404, contentType: _, bodyPrefix: _) = error { return listed }
                if error == .cancelled { throw .cancelled }
                throw .listing(error)
            }
            guard page.allSatisfy({ $0.hasPrefix(directory) && $0.utf8.count > directory.utf8.count }) else { throw .malformedListing }
            guard let last = page.last else { return listed }
            var added = false
            for url in page {
                if seen.insert(url).inserted {
                    listed.append(url)
                    added = true
                }
            }
            // A homeserver that ignores the cursor would answer the same page for ever.
            guard added else { throw .malformedListing }
            cursor = last
        }
    }

    /// Lists everything, then deletes it in `deletionOrder` and `profile.json` last. `progress` gets the web's
    /// percentage after each file and 100 after `profile.json`.
    func deleteAll(progress: @MainActor (Int) -> Void) async throws(AccountDeletionError) {
        let listed = try await listAll()
        let profile = SocialWriteService.profileURI(writes.pubky)
        let files = Self.deletionOrder(listed, excluding: profile)
        let total = files.count + 1
        for (index, url) in files.enumerated() {
            try await deleteFile(url)
            await progress(Self.percent(index + 1, of: total))
        }
        try await deleteFile(profile)
        await progress(100)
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
        let files = listed.filter { $0 != profile }
        return files.sorted { $0.utf16.lexicographicallyPrecedes($1.utf16) }.reversed()
    }

    /// Web `Math.round((done / total) * 100)`.
    static func percent(_ done: Int, of total: Int) -> Int {
        Int((Double(done) / Double(total) * 100).rounded())
    }
}
