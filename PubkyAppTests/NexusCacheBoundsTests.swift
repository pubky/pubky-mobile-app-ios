import Foundation
import Testing
import UIKit
@testable import PubkyApp

/// `NexusCache`'s memory layer was an unbounded dictionary for the life of the process (review L12). It is bounded in
/// bytes now, and what it drops is still on disk.
struct NexusCacheBoundsTests {
    private func directory() -> URL {
        FileManager.default.temporaryDirectory.appending(path: "nexus-cache-bounds-\(UUID().uuidString)")
    }

    /// About 1 KB once encoded.
    private func value(_ tag: Int) -> String { "\(tag)-" + String(repeating: "x", count: 1000) }

    @Test func memoryStaysWithinItsBudget() async {
        let cache = NexusCache(directory: directory(), memoryLimit: 10_000)
        for tag in 0..<100 { await cache.write(value(tag), key: "k\(tag)") }
        let footprint = await cache.memoryFootprint
        #expect(footprint.bytes <= 10_000, "\(footprint)")
        #expect(footprint.entries < 100)
        #expect(footprint.entries > 0)
    }

    @Test func whatMemoryDroppedIsStillServedFromDisk() async {
        let cache = NexusCache(directory: directory(), memoryLimit: 10_000)
        for tag in 0..<50 { await cache.write(value(tag), key: "k\(tag)") }
        let oldest = await cache.read(String.self, key: "k0")
        #expect(oldest?.value == value(0), "evicted from memory, read back from its file")
        let newest = await cache.read(String.self, key: "k49")
        #expect(newest?.value == value(49))
        #expect(await cache.memoryFootprint.bytes <= 10_000, "and reading it back does not overrun the budget")
    }

    @Test func leastRecentlyUsedGoesFirst() async throws {
        let directory = directory()
        let cache = NexusCache(directory: directory, memoryLimit: 6_000)
        for tag in 0..<5 { await cache.write(value(tag), key: "k\(tag)") }
        // Touch k0 so k1 is the oldest, then overrun the budget.
        _ = await cache.read(String.self, key: "k0")
        for tag in 5..<8 { await cache.write(value(tag), key: "k\(tag)") }
        // With the files gone, only what memory kept can answer.
        for file in try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) where file.pathExtension == "json" {
            try FileManager.default.removeItem(at: file)
        }
        #expect(await cache.read(String.self, key: "k0")?.value == value(0), "the entry read most recently stayed")
        #expect(await cache.read(String.self, key: "k7")?.value == value(7), "and so did the newest")
        #expect(await cache.read(String.self, key: "k1") == nil, "the least recently used was dropped")
    }

    @Test func aMemoryWarningEmptiesMemoryButNotTheCache() async {
        let center = NotificationCenter()
        let cache = NexusCache(directory: directory())
        let observers = cache.observeMemoryWarnings(center: center)
        await cache.write(value(1), key: "k")
        #expect(await cache.memoryFootprint.entries == 1)
        center.post(name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
        for _ in 0..<100 where await cache.memoryFootprint.entries != 0 { try? await Task.sleep(for: .milliseconds(10)) }
        #expect(await cache.memoryFootprint.entries == 0)
        #expect(await cache.read(String.self, key: "k")?.value == value(1), "the file still answers")
        withExtendedLifetime(observers) {}
    }

    @Test func anEntryBiggerThanTheBudgetIsKeptOnlyOnDisk() async {
        let cache = NexusCache(directory: directory(), memoryLimit: 500)
        await cache.write(value(1), key: "big")
        #expect(await cache.memoryFootprint.entries == 0)
        #expect(await cache.read(String.self, key: "big")?.value == value(1))
    }

    @Test func removingAnEntryFreesItsBytes() async {
        let cache = NexusCache(directory: directory())
        await cache.write(value(1), key: "a")
        await cache.write(value(2), key: "b")
        let before = await cache.memoryFootprint.bytes
        await cache.remove(key: "a")
        let after = await cache.memoryFootprint
        #expect(after.entries == 1 && after.bytes < before)
        await cache.removeAll()
        #expect(await cache.memoryFootprint.bytes == 0)
    }
}
