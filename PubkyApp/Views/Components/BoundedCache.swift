import Foundation
import os

/// Lookups a cache answered from memory and lookups that had to compute.
struct CacheStats: Equatable, Sendable {
    var hits = 0
    var misses = 0
}

/// A small least-recently-used memo for results that are costly to work out and cheap to keep. Bounded by a
/// total cost the caller assigns (here: the characters of the input) so a long browsing session cannot grow
/// it without limit. Counts hits and misses so a test can tell a parse from a lookup.
final class BoundedCache<Key: Hashable & Sendable, Value: Sendable>: Sendable {
    private struct Entry {
        let value: Value
        let cost: Int
        var lastUsed: UInt64
    }

    private struct State {
        var entries: [Key: Entry] = [:]
        var totalCost = 0
        var clock: UInt64 = 0
        var stats = CacheStats()
    }

    private let costLimit: Int
    private let state = OSAllocatedUnfairLock(initialState: State())

    init(costLimit: Int) {
        self.costLimit = max(1, costLimit)
    }

    var stats: CacheStats { state.withLock { $0.stats } }
    var count: Int { state.withLock { $0.entries.count } }
    var totalCost: Int { state.withLock { $0.totalCost } }

    /// The remembered value for `key`, counted as a hit (and made the most recently used) or a miss.
    func lookup(_ key: Key) -> Value? {
        state.withLock { state in
            guard var entry = state.entries[key] else {
                state.stats.misses += 1
                return nil
            }
            state.stats.hits += 1
            state.clock += 1
            entry.lastUsed = state.clock
            state.entries[key] = entry
            return entry.value
        }
    }

    /// Remembers `value`, trimming the least recently used entries if that overruns the budget.
    func store(_ value: Value, for key: Key, cost: Int) {
        let cost = max(1, cost)
        // Something larger than the whole budget would only evict everything else: it is not kept.
        guard cost <= costLimit else { return }
        state.withLock { state in
            if let existing = state.entries[key] { state.totalCost -= existing.cost }
            state.clock += 1
            state.entries[key] = Entry(value: value, cost: cost, lastUsed: state.clock)
            state.totalCost += cost
            evict(&state)
        }
    }

    /// The remembered value for `key`, or `make()` stored under it. `make` runs outside the lock, so two
    /// callers racing on one key may both compute; the results are equal by construction.
    func value(for key: Key, cost: Int, make: () -> Value) -> Value {
        if let hit = lookup(key) { return hit }
        let made = make()
        store(made, for: key, cost: cost)
        return made
    }

    func removeAll() {
        state.withLock { state in
            state.entries.removeAll()
            state.totalCost = 0
        }
    }

    /// Drops the least recently used entries down to 90% of the budget, so a full cache is not trimmed on
    /// every insert.
    private func evict(_ state: inout State) {
        guard state.totalCost > costLimit else { return }
        let target = costLimit / 10 * 9
        for (key, entry) in state.entries.sorted(by: { $0.value.lastUsed < $1.value.lastUsed }) {
            guard state.totalCost > target else { break }
            state.entries[key] = nil
            state.totalCost -= entry.cost
        }
    }
}
