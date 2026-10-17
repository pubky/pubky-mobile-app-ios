import ImageIO
import os
import SwiftUI
import UIKit

/// One picture at one size: the largest side it is drawn at, in pixels, rounded up to a few steps so an
/// avatar drawn at 24, 32, 40 and 48 points shares its entries instead of making one each.
struct ImageRequest: Hashable, Sendable {
    let url: URL
    let maxPixelSize: Int

    static let steps = [64, 128, 256, 512, 768, 1024, 1280, 1536, 2048]

    init(url: URL, maxPixelSize: Int) {
        self.url = url
        self.maxPixelSize = maxPixelSize
    }

    /// `points` is the longest side the view draws; `scale` is its `@Environment(\.displayScale)`.
    init(url: URL, points: CGFloat, scale: CGFloat) {
        let pixels = Int((max(points, 1) * max(scale, 1)).rounded(.up))
        self.init(url: url, maxPixelSize: Self.steps.first { $0 >= pixels } ?? Self.steps[Self.steps.count - 1])
    }
}

struct ImageLoadError: Error {}

/// Downloads, downsamples and remembers the pictures cards show (avatars, media, article and link-preview
/// images), so scrolling back to a row shows its picture in the first frame instead of fetching it again.
///
/// Two layers: decoded images in a byte-bounded memory cache, and the HTTP responses in a sized `URLCache` on
/// the session it fetches through (the default cache is about 512 KB of memory and 10 MB of disk, and does not
/// keep anything bigger than a twentieth of that, which is most photos). A picture that is decoded at the size
/// it is drawn at costs a fraction of the full image. Concurrent requests for one picture share one download.
///
/// A `file:` URL is read only inside the scratch directory: the photos of a post the viewer just published
/// (`LocalPostsModel`). Any other file URL loads nothing, and is never handed to the session.
final class ImageLoader: Sendable {
    /// In-memory budget for decoded images, in bytes.
    static let defaultMemoryLimit = 64 * 1024 * 1024
    static let defaultURLCacheMemory = 32 * 1024 * 1024
    static let defaultURLCacheDisk = 256 * 1024 * 1024

    /// The app's loader: its own session, with the sized `URLCache`.
    static let shared = ImageLoader(http: URLSessionHTTPClient(session: makeSession()))

    static func makeSession(memoryCapacity: Int = defaultURLCacheMemory, diskCapacity: Int = defaultURLCacheDisk) -> URLSession {
        let configuration = URLSessionConfiguration.default
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first ?? FileManager.default.temporaryDirectory
        configuration.urlCache = URLCache(memoryCapacity: memoryCapacity, diskCapacity: diskCapacity, directory: caches.appending(path: "image-cache", directoryHint: .isDirectory))
        configuration.requestCachePolicy = .useProtocolCachePolicy
        configuration.timeoutIntervalForRequest = 30
        return URLSession(configuration: configuration)
    }

    private let http: any HTTPClient
    /// The one directory `file:` URLs may point into.
    private let scratch: MediaScratch
    private let memory: BoundedCache<ImageRequest, UIImage>
    private let inFlight = OSAllocatedUnfairLock(initialState: [ImageRequest: Task<UIImage?, Never>]())
    /// Decoded images are dropped on a memory warning; the `URLCache` still has their bytes.
    private let warnings: NotificationObservers

    init(http: any HTTPClient, memoryLimit: Int = ImageLoader.defaultMemoryLimit, center: NotificationCenter = .default, scratch: MediaScratch = .app) {
        self.http = http
        self.scratch = scratch
        let memory = BoundedCache<ImageRequest, UIImage>(costLimit: memoryLimit)
        self.memory = memory
        warnings = NotificationObservers(center: center, [.init(UIApplication.didReceiveMemoryWarningNotification) { memory.removeAll() }])
    }

    /// Entries and bytes held in memory, for tests and diagnostics.
    var memoryStats: (count: Int, bytes: Int) { (memory.count, memory.totalCost) }

    /// The decoded picture if it is already in memory. Cheap enough to call from `body`: a card that scrolls
    /// back draws it in its first frame.
    func cachedImage(for request: ImageRequest) -> UIImage? {
        memory.lookup(request)
    }

    /// The picture at `request`'s size, or `nil` when it cannot be loaded (nothing is remembered about a
    /// failure, so the next appearance tries again).
    func image(for request: ImageRequest) async -> UIImage? {
        if let cached = memory.lookup(request) { return cached }
        let task: Task<UIImage?, Never> = inFlight.withLock { running in
            if let existing = running[request] { return existing }
            let task = Task { [self] in
                let image = await fetch(request)
                if let image { memory.store(image, for: request, cost: Self.bytes(of: image)) }
                inFlight.withLock { $0[request] = nil }
                return image
            }
            running[request] = task
            return task
        }
        return await task.value
    }

    /// A view's load of `request` (`CachedAsyncImage`): the picture, or `ImageLoadError` when it cannot be loaded. A
    /// picture already in memory is an outcome too. Nil when the calling task was cancelled meanwhile: its view moved on
    /// to a newer request or went away, and recording this outcome would overwrite the current request's.
    func outcome(for request: ImageRequest) async -> Result<UIImage, ImageLoadError>? {
        let image = await image(for: request)
        guard !Task.isCancelled else { return nil }
        guard let image else { return .failure(ImageLoadError()) }
        return .success(image)
    }

    private func fetch(_ request: ImageRequest) async -> UIImage? {
        if request.url.isFileURL {
            // Mapped, not read: a picked original can be large, and several thumbnails load at once.
            guard scratch.contains(request.url), let data = try? Data(contentsOf: request.url, options: .mappedIfSafe) else { return nil }
            return Self.decode(data, maxPixelSize: request.maxPixelSize)
        }
        var urlRequest = URLRequest(url: request.url)
        urlRequest.setValue("image/*", forHTTPHeaderField: "Accept")
        guard let (data, response) = try? await http.data(for: urlRequest), response.statusCode == 200 else { return nil }
        return Self.decode(data, maxPixelSize: request.maxPixelSize)
    }

    /// The picture scaled down to at most `maxPixelSize` on its longer side (never up), oriented, and decoded
    /// now instead of when it is first drawn.
    static func decode(_ data: Data, maxPixelSize: Int) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { return nil }
        var limit = maxPixelSize
        if let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
           let width = properties[kCGImagePropertyPixelWidth] as? Int, let height = properties[kCGImagePropertyPixelHeight] as? Int {
            limit = min(limit, max(width, height))
        }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: limit,
        ]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        return UIImage(cgImage: image)
    }

    private static func bytes(of image: UIImage) -> Int {
        guard let cgImage = image.cgImage else { return 1 }
        return cgImage.bytesPerRow * cgImage.height
    }
}

extension EnvironmentValues {
    /// The picture loader, installed by the app; the default is the shared one, so previews work too.
    @Entry var imageLoader: ImageLoader = .shared
}

/// `AsyncImage` with a memory: the picture comes from `ImageLoader`, which keeps it decoded at the size it is
/// drawn, so a row that scrolls back shows it at once instead of flashing its placeholder and fetching again.
/// Same phases and the same closure as `AsyncImage`.
struct CachedAsyncImage<Content: View>: View {
    let url: URL
    /// The longest side the picture is drawn at, in points: it is decoded no bigger than this times the display scale.
    var points: CGFloat = 320
    @ViewBuilder let content: (AsyncImagePhase) -> Content

    @Environment(\.imageLoader) private var loader
    @Environment(\.displayScale) private var displayScale
    @State private var finished: (request: ImageRequest, phase: AsyncImagePhase)?

    private var request: ImageRequest { ImageRequest(url: url, points: points, scale: displayScale) }

    var body: some View {
        content(phase)
            .task(id: request) { await load() }
    }

    private var phase: AsyncImagePhase {
        if let image = loader.cachedImage(for: request) { return .success(Image(uiImage: image)) }
        if let finished, finished.request == request { return finished.phase }
        return .empty
    }

    /// Records the outcome, also when the picture was already in memory: `phase` reads the loader's memory, which SwiftUI
    /// does not observe, so this is what redraws a view whose first draw found nothing (another avatar of the same
    /// picture can fill the memory in between). A cancelled load records nothing: a newer request's load has taken over.
    private func load() async {
        let request = request
        guard let outcome = await loader.outcome(for: request) else { return }
        // Again on the main actor, which writes `finished`: `outcome(for:)` checks before the hop back here.
        guard !Task.isCancelled else { return }
        switch outcome {
        case .success(let image): finished = (request, .success(Image(uiImage: image)))
        case .failure(let error): finished = (request, .failure(error))
        }
    }
}
