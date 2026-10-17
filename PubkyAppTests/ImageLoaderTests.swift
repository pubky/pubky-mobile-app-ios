import Foundation
import Testing
import UIKit
@testable import PubkyApp

/// Images used to reload on scroll: `AsyncImage` on a 512 KB `URLCache`, no decoded-image cache (review M10).
/// The loader keeps decoded pictures in a bounded memory cache and shares one download between callers.
struct ImageLoaderTests {
    private let url = URL(string: "https://cdn.example/files/a/1/feed")!

    private func png(width: Int, height: Int) -> Data {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: width, height: height), format: format)
        return renderer.pngData { context in
            UIColor.systemTeal.setFill()
            context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        }
    }

    private func loader(serving data: Data, memoryLimit: Int = ImageLoader.defaultMemoryLimit) -> (ImageLoader, FakeHTTPClient) {
        let http = FakeHTTPClient(status: 200, body: data)
        return (ImageLoader(http: http, memoryLimit: memoryLimit), http)
    }

    private func pixels(_ image: UIImage?) -> (Int, Int)? {
        guard let cgImage = image?.cgImage else { return nil }
        return (cgImage.width, cgImage.height)
    }

    // MARK: A second render is served from the cache

    @Test func theSecondLoadOfAPictureIsServedFromMemory() async throws {
        let (loader, http) = loader(serving: png(width: 600, height: 400))
        let request = ImageRequest(url: url, maxPixelSize: 512)
        #expect(loader.cachedImage(for: request) == nil, "nothing yet: the first render has to fetch")

        let first = try #require(await loader.image(for: request))
        let second = try #require(await loader.image(for: request))

        #expect(http.requests.count == 1, "one download for two renders")
        #expect(first === second, "the very same decoded image")
        #expect(loader.cachedImage(for: request) === first, "and a view can draw it in its first frame, without an async hop")
    }

    @Test func concurrentLoadsOfOnePictureShareOneDownload() async throws {
        let (loader, http) = loader(serving: png(width: 300, height: 300))
        http.hold(matching: { _ in true })
        let request = ImageRequest(url: url, maxPixelSize: 256)
        async let a = loader.image(for: request)
        async let b = loader.image(for: request)
        async let c = loader.image(for: request)
        await http.waitUntilHeld(1)
        http.releaseHeld()
        let images = await [a, b, c]
        #expect(images.allSatisfy { $0 != nil })
        #expect(http.requests.count == 1)
    }

    @Test func aFailureIsNotRememberedSoTheNextAppearanceTriesAgain() async throws {
        let data = png(width: 200, height: 100)
        let attempts = Attempts()
        let http = FakeHTTPClient { _ in attempts.next() == 1 ? .failure : .http(status: 200, body: data) }
        let loader = ImageLoader(http: http)
        let request = ImageRequest(url: url, maxPixelSize: 256)
        #expect(await loader.image(for: request) == nil)
        #expect(loader.cachedImage(for: request) == nil)
        #expect(await loader.image(for: request) != nil)
        #expect(http.requests.count == 2)
    }

    @Test func anErrorStatusOrAnUndecodableBodyIsAFailure() async {
        let notFound = FakeHTTPClient(status: 404, body: png(width: 10, height: 10))
        #expect(await ImageLoader(http: notFound).image(for: ImageRequest(url: url, maxPixelSize: 64)) == nil)
        let junk = FakeHTTPClient(status: 200, body: Data("not an image".utf8))
        #expect(await ImageLoader(http: junk).image(for: ImageRequest(url: url, maxPixelSize: 64)) == nil)
    }

    // MARK: A view's load

    @Test(.timeLimit(.minutes(1))) func aCancelledViewLoadRecordsNothing() async throws {
        let (loader, http) = loader(serving: png(width: 300, height: 300))
        http.hold(matching: { _ in true })
        let request = ImageRequest(url: url, maxPixelSize: 256)
        let load = Task { await loader.outcome(for: request) }
        await http.waitUntilHeld(1)
        load.cancel()  // the view's `.task(id:)`, cancelled when its request changes
        http.releaseHeld()
        #expect(await load.value == nil, "a superseded load must not overwrite the current request's outcome")
        #expect(loader.cachedImage(for: request) != nil, "the download still lands in memory for the next request")
    }

    @Test func aViewLoadOfAPictureInMemoryStillRecordsIt() async throws {
        let (loader, http) = loader(serving: png(width: 300, height: 300))
        let request = ImageRequest(url: url, maxPixelSize: 256)
        let cached = try #require(await loader.image(for: request))
        let outcome = try #require(await loader.outcome(for: request))
        #expect(try outcome.get() === cached, "recorded, so a view whose first draw found nothing redraws")
        #expect(http.requests.count == 1)
    }

    @Test func aViewLoadThatFailsIsAFailure() async throws {
        let loader = ImageLoader(http: FakeHTTPClient(status: 404, body: Data()))
        let outcome = try #require(await loader.outcome(for: ImageRequest(url: url, maxPixelSize: 64)))
        #expect(throws: ImageLoadError.self) { try outcome.get() }
    }

    // MARK: Local files

    @Test func aFileInTheScratchDirectoryIsReadWithoutTheNetwork() async throws {
        let scratch = MediaScratch(directory: FileManager.default.temporaryDirectory.appending(path: "ImageLoaderTests-\(UUID().uuidString)", directoryHint: .isDirectory))
        defer { scratch.purge() }
        let file = try scratch.newFileURL(pathExtension: "png")
        try png(width: 600, height: 400).write(to: file)
        let http = FakeHTTPClient(status: 200, body: png(width: 10, height: 10))
        let loader = ImageLoader(http: http, scratch: scratch)

        let image = await loader.image(for: ImageRequest(url: file, maxPixelSize: 256))
        let size = try #require(pixels(image), "read from the file")
        #expect(max(size.0, size.1) == 256, "decoded at the size drawn, like a download: \(size)")
        #expect(http.requests.isEmpty)
    }

    @Test func noOtherFileIsRead() async throws {
        let scratch = MediaScratch(directory: FileManager.default.temporaryDirectory.appending(path: "ImageLoaderTests-\(UUID().uuidString)", directoryHint: .isDirectory))
        let outside = FileManager.default.temporaryDirectory.appending(path: "ImageLoaderTests-outside-\(UUID().uuidString).png")
        try png(width: 40, height: 40).write(to: outside)
        defer { try? FileManager.default.removeItem(at: outside) }
        let http = FakeHTTPClient(status: 200, body: png(width: 10, height: 10))
        let loader = ImageLoader(http: http, scratch: scratch)

        #expect(await loader.image(for: ImageRequest(url: outside, maxPixelSize: 64)) == nil, "a file outside the scratch directory")
        let escaping = scratch.directory.appending(path: "../\(outside.lastPathComponent)")
        #expect(await loader.image(for: ImageRequest(url: escaping, maxPixelSize: 64)) == nil, "`..` out of it")
        #expect(http.requests.isEmpty, "none of them reached the session")
    }

    // MARK: Size

    @Test func pictureIsDecodedNoBiggerThanItIsDrawn() async throws {
        let (loader, _) = loader(serving: png(width: 1600, height: 1000))
        let image = try #require(await loader.image(for: ImageRequest(url: url, maxPixelSize: 512)))
        let size = try #require(pixels(image))
        #expect(max(size.0, size.1) == 512, "scaled down to the request: \(size)")
        #expect(size.0 > size.1, "keeping its proportions")
    }

    @Test func aSmallPictureIsNeverScaledUp() async throws {
        let (loader, _) = loader(serving: png(width: 100, height: 50))
        let image = try #require(await loader.image(for: ImageRequest(url: url, maxPixelSize: 1024)))
        let size = try #require(pixels(image))
        #expect(size.0 == 100 && size.1 == 50)
    }

    @Test func requestsRoundUpToAFewStepsSoAvatarsShareEntries() {
        func pixels(points: CGFloat, scale: CGFloat) -> Int { ImageRequest(url: URL(string: "https://x.test/a")!, points: points, scale: scale).maxPixelSize }
        // The avatar drawn at 24, 32 and 40 points (at 3x: 72, 96, 120 px) is one entry; 48 points is the next step.
        #expect(pixels(points: 24, scale: 3) == 128)
        #expect(pixels(points: 32, scale: 3) == 128)
        #expect(pixels(points: 40, scale: 3) == 128)
        #expect(pixels(points: 48, scale: 3) == 256)
        #expect(pixels(points: 320, scale: 3) == 1024, "a feed card's picture on a 3x screen")
        #expect(pixels(points: 320, scale: 2) == 768)
        #expect(pixels(points: 360, scale: 3) == 1280)
        #expect(pixels(points: 4000, scale: 3) == 2048, "capped at the largest step")
        #expect(pixels(points: 0, scale: 0) == 64, "never below the smallest")
        #expect(ImageRequest(url: URL(string: "https://x.test/a")!, points: 40, scale: 3) == ImageRequest(url: URL(string: "https://x.test/a")!, points: 24, scale: 3))
    }

    // MARK: Bounds

    @Test func memoryStaysWithinItsBudgetAndLeastRecentlyUsedGoesFirst() async throws {
        // 256x256 decodes to about 256 KB; the budget holds three.
        let data = png(width: 256, height: 256)
        let (loader, _) = loader(serving: data, memoryLimit: 800_000)
        let urls = (0..<8).map { URL(string: "https://cdn.example/files/a/\($0)/feed")! }
        for url in urls {
            #expect(await loader.image(for: ImageRequest(url: url, maxPixelSize: 256)) != nil)
        }
        let stats = loader.memoryStats
        #expect(stats.bytes <= 800_000, "\(stats)")
        #expect(stats.count < urls.count, "older pictures were dropped")
        #expect(loader.cachedImage(for: ImageRequest(url: urls[7], maxPixelSize: 256)) != nil, "the newest is still there")
        #expect(loader.cachedImage(for: ImageRequest(url: urls[0], maxPixelSize: 256)) == nil, "the oldest is gone")
    }

    @MainActor
    @Test func aMemoryWarningDropsTheDecodedImages() async throws {
        let center = NotificationCenter()
        let http = FakeHTTPClient(status: 200, body: png(width: 200, height: 200))
        let loader = ImageLoader(http: http, center: center)
        let request = ImageRequest(url: url, maxPixelSize: 256)
        #expect(await loader.image(for: request) != nil)
        #expect(loader.memoryStats.count == 1)
        center.post(name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
        // The observer runs on the main queue.
        for _ in 0..<50 where loader.memoryStats.count != 0 { try await Task.sleep(for: .milliseconds(20)) }
        #expect(loader.memoryStats.count == 0)
    }

    // MARK: The sized URLCache

    @Test func theImageSessionHasASizedURLCache() throws {
        let session = ImageLoader.makeSession()
        let cache = try #require(session.configuration.urlCache)
        #expect(cache.memoryCapacity >= 32 * 1024 * 1024)
        #expect(cache.diskCapacity >= 256 * 1024 * 1024)
        #expect(cache !== URLCache.shared, "not the 512 KB / 10 MB default that drops every photo")
    }
}

private final class Attempts: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0

    func next() -> Int {
        lock.lock()
        defer { lock.unlock() }
        count += 1
        return count
    }
}
