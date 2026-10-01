import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

/// An image as it will be uploaded: a new file with no metadata and a random name.
struct PreparedImage: Equatable, Sendable {
    /// The sanitized file, in the preparer's output directory. The caller owns it (deletes it when done).
    let fileURL: URL
    /// `<uuid without dashes, lower-case>.<jpg|png|gif>`: the file record's `name` (web `generateObfuscatedImageFileName`).
    let fileName: String
    /// `image/jpeg`, `image/png` or `image/gif`: the file record's `content_type`.
    let contentType: String
    let byteCount: Int
}

/// Why an image cannot be attached. `ComposeFailure` has the web's copy for each.
enum ImagePreparationError: Error, Equatable, Sendable {
    /// Not a JPEG, PNG, GIF, still WebP or HEIC/HEIF (TIFF, DNG/RAW, BMP, animated WebP, not an image at all).
    case unsupportedType
    /// Over `ImagePreparer.maxRawBytes` before processing (web size-limit kind `raw`).
    case tooLarge
    /// A GIF over `ImagePreparer.maxUploadBytes`: GIFs are passed through, never compressed (web kind `gif`).
    case gifTooLarge
    /// No step of the ladder came under `ImagePreparer.maxUploadBytes` (web kind `raster`).
    case cannotCompress
    /// The file could not be read, decoded or written.
    case unreadable
}

/// The web's upload sanitization (`stripImageMetadata.ts`), with ImageIO instead of a canvas (lean upload plan §1.1, §2):
/// - JPEG, HEIC/HEIF and still WebP are re-encoded as JPEG (a still WebP with alpha as PNG: ImageIO cannot write WebP);
///   PNG stays PNG. Longest edge 2048 → 1536 → 1280 → 1024 → 768, never upscaled; for JPEG, quality 0.82 → 0.72 →
///   0.62 → 0.52 at each edge. The first result of at most 5 MiB wins.
/// - Orientation is baked into the pixels. No source property is written (no EXIF, GPS, TIFF, IPTC or XMP), and
///   `kCGImageDestinationOptimizeColorForSharing` converts to sRGB, so the source ICC profile (which can name the
///   device) is not carried over, as with a canvas re-encode.
/// - GIF bytes pass through unchanged, refused over 5 MiB. Animated WebP, TIFF, DNG/RAW, BMP and anything else are
///   refused.
///
/// One image at a time, nonisolated and async: it runs off the main actor. Each call opens its own `CGImageSource`.
/// It never deletes its input; the owner of the draft item does.
struct ImagePreparer: Sendable {
    /// Web `IMAGE_MAX_RAW_SIZE`.
    static let maxRawBytes = 20 * 1024 * 1024
    /// Web `IMAGE_MAX_UPLOAD_SIZE`.
    static let maxUploadBytes = 5 * 1024 * 1024
    /// Web `IMAGE_COMPRESSION_DIMENSION_STEPS`.
    static let dimensionSteps = [2048, 1536, 1280, 1024, 768]
    /// Web `IMAGE_COMPRESSION_QUALITY_STEPS`.
    static let qualitySteps = [0.82, 0.72, 0.62, 0.52]

    /// Where sanitized files are written.
    let outputDirectory: URL

    init(outputDirectory: URL = ImagePreparer.defaultOutputDirectory) {
        self.outputDirectory = outputDirectory
    }

    /// `tmp/PubkyMedia/`: the composer's scratch directory.
    static var defaultOutputDirectory: URL {
        FileManager.default.temporaryDirectory.appending(path: "PubkyMedia", directoryHint: .isDirectory)
    }

    /// One re-encoding to try: the longest edge and, for JPEG, the quality.
    struct Attempt: Equatable, Sendable {
        let edge: Int
        let quality: Double?
    }

    /// The re-encodings tried, in order: every quality at the largest edge, then the next edge (web
    /// `sanitizeRasterImage`). A PNG has one try per edge. Edges are capped at the image's own longest edge, so
    /// nothing is upscaled.
    static func attempts(longestEdge: Int, lossy: Bool) -> [Attempt] {
        let qualities: [Double?] = lossy ? qualitySteps.map { Optional($0) } : [nil]
        return dimensionSteps.flatMap { step in
            qualities.map { Attempt(edge: min(step, max(longestEdge, 1)), quality: $0) }
        }
    }

    /// The sanitized copy of `input`, written to `outputDirectory`.
    func prepare(_ input: URL) async throws(ImagePreparationError) -> PreparedImage {
        guard let source = CGImageSourceCreateWithURL(input as CFURL, [kCGImageSourceShouldCache: false] as CFDictionary),
              let typeIdentifier = CGImageSourceGetType(source) as String?,
              let type = InputType(typeIdentifier)
        else { throw .unsupportedType }
        let frames = CGImageSourceGetCount(source)
        guard frames > 0 else { throw .unreadable }
        // An animated WebP would have to keep its frames, and the web strips its metadata chunks to do that
        // (lean upload plan Q5): refused until then.
        if type == .webP, frames > 1 { throw .unsupportedType }

        let size = try Self.fileSize(of: input)
        guard size <= Self.maxRawBytes else { throw .tooLarge }

        if type == .gif {
            guard size <= Self.maxUploadBytes else { throw .gifTooLarge }
            return try passThrough(input, size: size)
        }

        let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any] ?? [:]
        let width = (properties[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue ?? 0
        let height = (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue ?? 0
        let hasAlpha = (properties[kCGImagePropertyHasAlpha] as? NSNumber)?.boolValue ?? false
        let output: OutputType = type == .png || (type == .webP && hasAlpha) ? .png : .jpeg
        let longestEdge = max(width, height)
        guard longestEdge > 0 else { throw .unreadable }

        for attempt in Self.attempts(longestEdge: longestEdge, lossy: output == .jpeg) {
            guard let image = Self.thumbnail(source, maxPixelSize: attempt.edge) else { throw .unreadable }
            guard let data = Self.encode(image, as: output, quality: attempt.quality) else { throw .unreadable }
            if data.count <= Self.maxUploadBytes {
                return try write(data, as: output)
            }
        }
        throw .cannotCompress
    }

    // MARK: Types

    private enum InputType {
        case jpeg, png, gif, webP, heic

        init?(_ identifier: String) {
            switch identifier {
            case UTType.jpeg.identifier: self = .jpeg
            case UTType.png.identifier: self = .png
            case UTType.gif.identifier: self = .gif
            case UTType.webP.identifier: self = .webP
            case UTType.heic.identifier, UTType.heif.identifier: self = .heic
            default: return nil
            }
        }
    }

    private enum OutputType {
        case jpeg, png, gif

        var utType: UTType {
            switch self {
            case .jpeg: return .jpeg
            case .png: return .png
            case .gif: return .gif
            }
        }

        var mimeType: String {
            switch self {
            case .jpeg: return "image/jpeg"
            case .png: return "image/png"
            case .gif: return "image/gif"
            }
        }

        var fileExtension: String {
            switch self {
            case .jpeg: return "jpg"
            case .png: return "png"
            case .gif: return "gif"
            }
        }
    }

    // MARK: ImageIO

    /// The first frame, oriented (`CreateThumbnailWithTransform` applies the EXIF orientation), with its longest edge at
    /// most `maxPixelSize`.
    private static func thumbnail(_ source: CGImageSource, maxPixelSize: Int) -> CGImage? {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixelSize,
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }

    /// `image` encoded with no source properties: nothing but the pixels and an sRGB profile.
    private static func encode(_ image: CGImage, as output: OutputType, quality: Double?) -> Data? {
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data as CFMutableData, output.utType.identifier as CFString, 1, nil) else { return nil }
        var options: [CFString: Any] = [kCGImageDestinationOptimizeColorForSharing: true]
        if let quality { options[kCGImageDestinationLossyCompressionQuality] = quality }
        CGImageDestinationAddImage(destination, image, options as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return data as Data
    }

    // MARK: Files

    private static func fileSize(of url: URL) throws(ImagePreparationError) -> Int {
        do {
            guard let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize else { throw ImagePreparationError.unreadable }
            return size
        } catch {
            throw .unreadable
        }
    }

    private func outputURL(for output: OutputType) throws(ImagePreparationError) -> (url: URL, name: String) {
        do {
            try FileManager.default.createDirectory(at: outputDirectory, withIntermediateDirectories: true)
        } catch {
            throw .unreadable
        }
        let name = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased() + "." + output.fileExtension
        return (outputDirectory.appending(path: name, directoryHint: .notDirectory), name)
    }

    private func write(_ data: Data, as output: OutputType) throws(ImagePreparationError) -> PreparedImage {
        let (url, name) = try outputURL(for: output)
        do {
            try data.write(to: url, options: .atomic)
        } catch {
            throw .unreadable
        }
        return PreparedImage(fileURL: url, fileName: name, contentType: output.mimeType, byteCount: data.count)
    }

    /// A GIF keeps its bytes (and frames), under a new name.
    private func passThrough(_ input: URL, size: Int) throws(ImagePreparationError) -> PreparedImage {
        let (url, name) = try outputURL(for: .gif)
        do {
            try FileManager.default.copyItem(at: input, to: url)
        } catch {
            throw .unreadable
        }
        return PreparedImage(fileURL: url, fileName: name, contentType: OutputType.gif.mimeType, byteCount: size)
    }
}
