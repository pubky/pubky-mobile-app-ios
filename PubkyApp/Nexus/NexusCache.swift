import CryptoKit
import Foundation
import UIKit

/// A cached value with the moment it was stored.
struct CacheEntry<Value: Sendable>: Sendable {
    let value: Value
    let storedAt: Date

    func isFresh(ttl: Duration, now: Date) -> Bool {
        now.timeIntervalSince(storedAt) < Double(ttl.components.seconds) + Double(ttl.components.attoseconds) / 1e18
    }
}

/// Local-first read cache with TTL, the iOS counterpart of the web app's Dexie tables plus
/// `*_ttl` rows. Entries are JSON files in the app's Caches directory (the OS may purge them)
/// fronted by an in-memory dictionary bounded in bytes (least recently used out first, emptied on a memory
/// warning), so a long session does not keep everything it ever read. Reads never touch the network; `NexusRepository` decides
/// when a stale entry must be refreshed.
actor NexusCache {
    private struct Envelope<Value: Codable>: Codable {
        let value: Value
        let storedAt: Date
    }

    /// What the in-memory layer may hold, in bytes of encoded JSON.
    static let defaultMemoryLimit = 16 * 1024 * 1024

    /// The layout of what the files hold. 2: post details carry `lock`. 3: v1 attachments are synthesised (build 8
    /// cached pages of migrated users' posts without their media). 4: bootstrap hydrates repost originals and missing
    /// 0.x files (build 9 cached bootstrap pages without repost originals). Bump it when a cached type gains a field
    /// that an edit writes back, or cached pages lack what a fix now reads: `activate(pubky:)` then wipes the files an
    /// older build wrote, once.
    static let format = 5

    private struct MemoryEntry {
        let data: Data
        let storedAt: Date
        var lastUsed: UInt64
    }

    private let directory: URL
    private let now: @Sendable () -> Date
    private let memoryLimit: Int
    private var memory: [String: MemoryEntry] = [:]
    private var memoryBytes = 0
    private var useCounter: UInt64 = 0

    init(directory: URL? = nil, memoryLimit: Int = NexusCache.defaultMemoryLimit, now: @escaping @Sendable () -> Date = Date.init) {
        self.now = now
        self.memoryLimit = max(1, memoryLimit)
        if let directory {
            self.directory = directory
        } else {
            let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first ?? FileManager.default.temporaryDirectory
            self.directory = caches.appending(path: "nexus-cache", directoryHint: .isDirectory)
        }
        try? FileManager.default.createDirectory(at: self.directory, withIntermediateDirectories: true)
    }

    /// Ephemeral cache for tests and fixtures.
    static func inMemoryOnly(now: @escaping @Sendable () -> Date = Date.init) -> NexusCache {
        NexusCache(directory: FileManager.default.temporaryDirectory.appending(path: "nexus-cache-\(UUID().uuidString)"), now: now)
    }

    func read<Value: Codable & Sendable>(_ type: Value.Type, key: String) -> CacheEntry<Value>? {
        if var hit = memory[key] {
            guard let value = try? JSONDecoder().decode(Value.self, from: hit.data) else { return nil }
            useCounter += 1
            hit.lastUsed = useCounter
            memory[key] = hit
            return CacheEntry(value: value, storedAt: hit.storedAt)
        }
        let url = fileURL(for: key)
        guard let data = try? Data(contentsOf: url),
              let envelope = try? JSONDecoder().decode(Envelope<Value>.self, from: data)
        else { return nil }
        if let valueData = try? JSONEncoder().encode(envelope.value) {
            remember(valueData, storedAt: envelope.storedAt, for: key)
        }
        return CacheEntry(value: envelope.value, storedAt: envelope.storedAt)
    }

    func write<Value: Codable & Sendable>(_ value: Value, key: String) {
        let storedAt = now()
        guard let valueData = try? JSONEncoder().encode(value) else { return }
        remember(valueData, storedAt: storedAt, for: key)
        if let data = try? JSONEncoder().encode(Envelope(value: value, storedAt: storedAt)) {
            try? data.write(to: fileURL(for: key), options: .atomic)
        }
    }

    func remove(key: String) {
        forget(key)
        try? FileManager.default.removeItem(at: fileURL(for: key))
    }

    func removeAll() {
        trimMemory()
        fileSources = [:]
        fileTableGeneration += 1
        try? FileManager.default.removeItem(at: directory)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    /// Entries and bytes in the memory layer (not the files), for tests and diagnostics.
    var memoryFootprint: (entries: Int, bytes: Int) { (memory.count, memoryBytes) }

    /// Drops the memory layer; every entry is still on disk.
    func trimMemory() {
        memory.removeAll()
        memoryBytes = 0
    }

    // MARK: File records (web `FileDetailsModel`, as `FileApplication.commitDelete` reads it)

    /// `src` (the blob URI) by file record URI, for each record of the account's own blobs that Nexus returned or that was
    /// uploaded since launch. In memory only. Not dropped on a memory warning: a forgotten record could let a blob another
    /// post still shows be deleted. `removeAll()` empties it.
    private var fileSources: [String: String] = [:]

    /// Bumped by `removeAll()` (sign-out, account switch). A file cleanup reads it before its post DELETE and stops once it
    /// changed: the emptied table no longer protects a shared blob.
    private(set) var fileTableGeneration = 0

    /// Records the files whose blob is `owner`'s; nil records nothing. Only those can ever share a blob the owner deletes.
    func recordFiles(_ files: [NexusFileDetails], blobsOf owner: String?) {
        guard let owner else { return }
        for file in files { recordFile(file.uri, source: file.src, blobsOf: owner) }
    }

    /// One record, kept when its blob is `owner`'s (`src` starts with `pubky://<owner>/`). An upload's, right after its
    /// record PUT (web `LocalFileService.create`).
    func recordFile(_ fileURI: String, source src: String, blobsOf owner: String) {
        guard src.hasPrefix("pubky://\(owner)/") else { return }
        fileSources[fileURI] = src
    }

    /// The blob a recorded file record points at.
    func fileSource(_ fileURI: String) -> String? { fileSources[fileURI] }

    /// Whether a recorded file other than those in `batch` points at `src` (web `hasOtherBlobReference`); nil when the
    /// table was emptied since `generation`.
    func isBlob(_ src: String, usedOutside batch: Set<String>, since generation: Int) -> Bool? {
        guard generation == fileTableGeneration else { return nil }
        return fileSources.contains { uri, source in source == src && !batch.contains(uri) }
    }

    /// Drops a record that was deleted (web `LocalFileService.deleteById`).
    func forgetFile(_ fileURI: String) { fileSources[fileURI] = nil }

    private func remember(_ data: Data, storedAt: Date, for key: String) {
        forget(key)
        // An entry bigger than the whole budget would only push everything else out: the file has it.
        guard data.count <= memoryLimit else { return }
        useCounter += 1
        memory[key] = MemoryEntry(data: data, storedAt: storedAt, lastUsed: useCounter)
        memoryBytes += data.count
        guard memoryBytes > memoryLimit else { return }
        // Down to 90% of the budget, least recently used first, so a full layer is not trimmed on every write.
        let target = memoryLimit / 10 * 9
        for (oldKey, entry) in memory.sorted(by: { $0.value.lastUsed < $1.value.lastUsed }) where memoryBytes > target {
            memory[oldKey] = nil
            memoryBytes -= entry.data.count
        }
    }

    private func forget(_ key: String) {
        if let entry = memory.removeValue(forKey: key) { memoryBytes -= entry.data.count }
    }

    /// Ties the cache to one account and one `format`. Entries recorded for a different account, in an older format,
    /// or for none that is known (a cache from before owners were recorded), are wiped first, so a sign-in never reads
    /// the previous account's data even when that account's sign-out was cut short, and a post cached before it
    /// carried a field is never shown as if it lacked it. Local files only, no network.
    func activate(pubky: String) {
        let owner = "\(pubky)\n\(Self.format)"
        guard (try? String(contentsOf: ownerURL, encoding: .utf8)) != owner else { return }
        removeAll()
        try? Data(owner.utf8).write(to: ownerURL, options: .atomic)
    }

    /// Named so it cannot collide with a hashed entry file (`<sha256>.json`).
    private var ownerURL: URL { directory.appending(path: "owner") }

    private func fileURL(for key: String) -> URL {
        let digest = SHA256.hash(data: Data(key.utf8)).map { String(format: "%02x", $0) }.joined()
        return directory.appending(path: digest + ".json")
    }
}

extension NexusCache {
    /// Empties the memory layer when the system asks for memory back (the files still answer). Hold the result for
    /// as long as the cache lives.
    nonisolated func observeMemoryWarnings(center: NotificationCenter = .default) -> NotificationObservers {
        NotificationObservers(center: center, [.init(UIApplication.didReceiveMemoryWarningNotification) {
            Task { await self.trimMemory() }
        }])
    }
}

/// Outcome of a local-first read: what to show now and whether a refresh is still needed.
enum LocalFirstRead<Value: Sendable>: Sendable {
    /// Fresh cache hit; no network call is made.
    case fresh(Value)
    /// Stale cache hit; show it while the refresh runs.
    case stale(Value)
    case miss
}

extension NexusCache {
    func localFirst<Value: Codable & Sendable>(_ type: Value.Type, key: String, ttl: Duration) -> LocalFirstRead<Value> {
        guard let entry = read(type, key: key) else { return .miss }
        return entry.isFresh(ttl: ttl, now: now()) ? .fresh(entry.value) : .stale(entry.value)
    }
}
