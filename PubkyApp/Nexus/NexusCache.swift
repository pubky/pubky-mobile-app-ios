import CryptoKit
import Foundation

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
/// fronted by an in-memory dictionary. Reads never touch the network; `NexusRepository` decides
/// when a stale entry must be refreshed.
actor NexusCache {
    private struct Envelope<Value: Codable>: Codable {
        let value: Value
        let storedAt: Date
    }

    private let directory: URL
    private let now: @Sendable () -> Date
    private var memory: [String: (data: Data, storedAt: Date)] = [:]

    init(directory: URL? = nil, now: @escaping @Sendable () -> Date = Date.init) {
        self.now = now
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
        if let hit = memory[key] {
            guard let value = try? JSONDecoder().decode(Value.self, from: hit.data) else { return nil }
            return CacheEntry(value: value, storedAt: hit.storedAt)
        }
        let url = fileURL(for: key)
        guard let data = try? Data(contentsOf: url),
              let envelope = try? JSONDecoder().decode(Envelope<Value>.self, from: data)
        else { return nil }
        if let valueData = try? JSONEncoder().encode(envelope.value) {
            memory[key] = (valueData, envelope.storedAt)
        }
        return CacheEntry(value: envelope.value, storedAt: envelope.storedAt)
    }

    func write<Value: Codable & Sendable>(_ value: Value, key: String) {
        let storedAt = now()
        guard let valueData = try? JSONEncoder().encode(value) else { return }
        memory[key] = (valueData, storedAt)
        if let data = try? JSONEncoder().encode(Envelope(value: value, storedAt: storedAt)) {
            try? data.write(to: fileURL(for: key), options: .atomic)
        }
    }

    func remove(key: String) {
        memory[key] = nil
        try? FileManager.default.removeItem(at: fileURL(for: key))
    }

    func removeAll() {
        memory.removeAll()
        try? FileManager.default.removeItem(at: directory)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    /// Ties the cache to one account. Entries recorded for a different account, or for none that is known
    /// (a cache from before owners were recorded), are wiped first, so a sign-in never reads the previous
    /// account's data even when that account's sign-out was cut short. Local files only, no network.
    func activate(pubky: String) {
        guard (try? String(contentsOf: ownerURL, encoding: .utf8)) != pubky else { return }
        removeAll()
        try? Data(pubky.utf8).write(to: ownerURL, options: .atomic)
    }

    /// Named so it cannot collide with a hashed entry file (`<sha256>.json`).
    private var ownerURL: URL { directory.appending(path: "owner") }

    private func fileURL(for key: String) -> URL {
        let digest = SHA256.hash(data: Data(key.utf8)).map { String(format: "%02x", $0) }.joined()
        return directory.appending(path: digest + ".json")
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
