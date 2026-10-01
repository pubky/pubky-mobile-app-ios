import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

/// The avatar's picture between the picker and the upload (web `DialogCropImage` and `cropImage.ts`): the picked file
/// is downsampled once and deleted, then the crop's rect is cut from that image and written as a square, metadata-free
/// JPEG or PNG in the scratch directory. The circle is only the on-screen mask, as on the web (a square canvas).
///
/// Custom code (about ten lines of ImageIO) so the output is pixel-exact and testable, and the crop screen renders
/// nothing that would be thrown away. Off the main actor.
enum AvatarCrop {
    /// What the crop is written as (web: the source's MIME type, PNG for what a canvas cannot encode). HEIC is the iOS
    /// mapping to JPEG; WebP follows lean upload plan §2 (ImageIO cannot write it). A picture with alpha in either stays
    /// PNG, as `ImagePreparer` keeps it, so its transparency does not turn black.
    enum Family: Equatable, Sendable {
        case jpeg
        case png
    }

    /// A picked picture, downsampled: oriented up, at scale 1, so its points are its pixels (the crop rect's space).
    /// `CGImage` is immutable, hence `@unchecked Sendable`.
    struct Source: @unchecked Sendable {
        let image: CGImage
        let family: Family
    }

    /// The longest side the picked picture is decoded at (a 48 MP original would take about 190 MB).
    static let maxPixelSize = 2048
    /// A canvas's `toBlob` default for JPEG.
    static let jpegQuality = 0.92

    /// Decodes `file` with its orientation applied and its longest side at most `maxPixelSize` (never larger than it
    /// is), notes its family, and deletes `file` either way (a picked original can carry GPS). Nil when ImageIO cannot
    /// decode it.
    static func downsample(_ file: URL) async -> Source? {
        defer { try? FileManager.default.removeItem(at: file) }
        guard let source = CGImageSourceCreateWithURL(file as CFURL, [kCGImageSourceShouldCache: false] as CFDictionary),
              CGImageSourceGetCount(source) > 0
        else { return nil }
        let primary = CGImageSourceGetPrimaryImageIndex(source)
        let properties = CGImageSourceCopyPropertiesAtIndex(source, primary, nil) as? [CFString: Any] ?? [:]
        let width = (properties[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue ?? 0
        let height = (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue ?? 0
        let longest = max(width, height)
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: longest > 0 ? min(maxPixelSize, longest) : maxPixelSize,
        ]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, primary, options as CFDictionary) else { return nil }
        let hasAlpha = (properties[kCGImagePropertyHasAlpha] as? NSNumber)?.boolValue ?? false
        return Source(image: image, family: family(of: CGImageSourceGetType(source) as String?, hasAlpha: hasAlpha))
    }

    /// JPEG for JPEG, and for HEIC/HEIF or a still WebP without alpha; PNG for everything else (PNG, GIF, HEIC or WebP
    /// with alpha, TIFF, …).
    static func family(of typeIdentifier: String?, hasAlpha: Bool) -> Family {
        switch typeIdentifier {
        case UTType.jpeg.identifier: return .jpeg
        case UTType.heic.identifier, UTType.heif.identifier, UTType.webP.identifier: return hasAlpha ? .png : .jpeg
        default: return .png
        }
    }

    /// `square(_:rect:family:scratch:)` for a downsampled pick.
    static func square(_ source: Source, rect: CGRect, scratch: MediaScratch = .app) async -> URL? {
        await square(source.image, rect: rect, family: source.family, scratch: scratch)
    }

    /// Cuts a square from `rect` (in `image`'s pixels, as TOCrop's `didCropImageToRect` gives it for a scale-1 image) and
    /// writes it as `family` with no metadata. The rect is rounded (the web's canvas is `Math.round` of the area), its
    /// side capped at the image's, and moved inside the image when it overhangs, so the output stays square (TOCrop can
    /// hand over a rect a pixel past the edge). Nil when the rect misses the image or nothing can be written.
    static func square(_ image: CGImage, rect: CGRect, family: Family, scratch: MediaScratch = .app) async -> URL? {
        let width = CGFloat(image.width)
        let height = CGFloat(image.height)
        guard rect.intersects(CGRect(x: 0, y: 0, width: width, height: height)) else { return nil }
        let side = min(rect.width.rounded(), rect.height.rounded(), width, height)
        guard side >= 1 else { return nil }
        let cut = CGRect(
            x: min(max(0, rect.minX.rounded()), width - side),
            y: min(max(0, rect.minY.rounded()), height - side),
            width: side,
            height: side
        )
        guard let cropped = image.cropping(to: cut) else { return nil }

        let data = NSMutableData()
        let type = family == .jpeg ? UTType.jpeg : UTType.png
        guard let destination = CGImageDestinationCreateWithData(data as CFMutableData, type.identifier as CFString, 1, nil) else { return nil }
        let options: [CFString: Any] = family == .jpeg ? [kCGImageDestinationLossyCompressionQuality: jpegQuality] : [:]
        CGImageDestinationAddImage(destination, cropped, options as CFDictionary)
        guard CGImageDestinationFinalize(destination),
              let url = try? scratch.newFileURL(pathExtension: family == .jpeg ? "jpg" : "png")
        else { return nil }
        do {
            try (data as Data).write(to: url, options: .atomic)
            return url
        } catch {
            return nil
        }
    }
}
