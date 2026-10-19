import Foundation
import Testing
@testable import PubkyApp

private let viewer = SDKFixtures.pubky
private let lockURL = "pubky://\(NexusFixtures.author)/pub/locks/abc"

/// A Nexus post, as JSON, with a `lock` link in its details when one is given.
private func postData(id: String = "0035Q4D3H1SF0", lock: String? = nil) -> Data {
    var object = NexusFixtures.postJSON(id: id, author: viewer, content: "Some post", indexedAt: 1_789_530_927_344)
    if let lock, var details = object["details"] as? [String: Any] {
        details["lock"] = lock
        object["details"] = details
    }
    return NexusFixtures.data(object)
}

struct NexusLockLinkTests {
    @Test func aPostsLockLinkIsReadAndOldCacheFilesStillDecode() throws {
        let locked = try JSONDecoder().decode(NexusPost.self, from: postData(lock: lockURL))
        #expect(locked.details.lock == lockURL)
        let plain = try JSONDecoder().decode(NexusPost.self, from: postData())
        #expect(plain.details.lock == nil, "a post without the field decodes, as every cache file written before it does")

        let again = try JSONDecoder().decode(NexusPost.self, from: JSONEncoder().encode(locked))
        #expect(again.details.lock == lockURL, "and the lock survives the cache")
        #expect(!String(decoding: try JSONEncoder().encode(plain), as: UTF8.self).contains("lock"), "an unlocked post is cached without it")
    }

    @Test func aCacheFromBeforeTheLockLinkIsWipedAtSignIn() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: "NexusCacheFormat-\(UUID().uuidString)", directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: directory) }
        let locked = TimelinePost(post: try JSONDecoder().decode(NexusPost.self, from: postData(lock: lockURL)), author: nil, attachments: [])

        // What the builds before this one left: the post cached without its lock, and the owner file with the bare pubky.
        let before = NexusCache(directory: directory)
        await before.write(locked, key: "post")
        try Data(viewer.utf8).write(to: directory.appending(path: "owner"), options: .atomic)

        let cache = NexusCache(directory: directory)
        await cache.activate(pubky: viewer)
        #expect(await cache.read(TimelinePost.self, key: "post") == nil, "the same account, but an older format: wiped, so no unlocked copy of a locked post is shown")

        await cache.write(locked, key: "post")
        await cache.activate(pubky: viewer)
        #expect(await cache.read(TimelinePost.self, key: "post")?.value == locked, "a second activation keeps what the new format wrote")
        await NexusCache(directory: directory).activate(pubky: viewer)
        #expect(await NexusCache(directory: directory).read(TimelinePost.self, key: "post")?.value == locked, "and across a relaunch")
    }

    @Test func theFormatIsPartOfWhatTheOwnerFileRecords() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: "NexusCacheFormat-\(UUID().uuidString)", directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: directory) }
        let cache = NexusCache(directory: directory)
        await cache.activate(pubky: viewer)
        let owner = try String(contentsOf: directory.appending(path: "owner"), encoding: .utf8)
        #expect(owner == "\(viewer)\n\(NexusCache.format)")
        #expect(NexusCache.format >= 2)
    }
}
