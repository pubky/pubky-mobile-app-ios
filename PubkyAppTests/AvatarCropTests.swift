import CoreGraphics
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

/// Pictures drawn and encoded here with CoreGraphics and ImageIO: no binary fixtures.
private enum Pictures {
    static let sRGB = CGColorSpace(name: CGColorSpace.sRGB)!

    /// White (opaque, with an alpha channel when `alpha`) with a red top-left quarter, so orientation can be checked.
    static func marked(width: Int, height: Int, alpha: Bool = false) -> CGImage {
        let info = alpha ? CGImageAlphaInfo.premultipliedLast.rawValue : CGImageAlphaInfo.noneSkipLast.rawValue
        let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0, space: sRGB, bitmapInfo: info)!
        context.setFillColor(CGColor(colorSpace: sRGB, components: [1, 1, 1, 1])!)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        context.setFillColor(CGColor(colorSpace: sRGB, components: [1, 0, 0, 1])!)
        // CoreGraphics' origin is bottom-left: the top-left quarter is at y = height / 2.
        context.fill(CGRect(x: 0, y: height / 2, width: width / 2, height: height - height / 2))
        return context.makeImage()!
    }

    static func encode(_ image: CGImage, type: UTType, properties: [CFString: Any] = [:]) -> Data? {
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data as CFMutableData, type.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(destination, image, properties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return data as Data
    }

    static func properties(of url: URL) -> [CFString: Any] {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return [:] }
        return CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any] ?? [:]
    }

    static func typeIdentifier(of url: URL) -> String? {
        CGImageSourceCreateWithURL(url as CFURL, nil).flatMap { CGImageSourceGetType($0) as String? }
    }

    static func size(of url: URL) -> (width: Int, height: Int) {
        let properties = properties(of: url)
        return ((properties[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue ?? 0, (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue ?? 0)
    }

    /// The decoded RGBA of the pixel at (`x`, `y`), counted from the top-left, in an 8-bit sRGB context with alpha.
    static func pixel(_ url: URL, x: Int, y: Int) -> [Int]? {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil), let image = CGImageSourceCreateImageAtIndex(source, 0, nil),
              let context = CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: sRGB, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return nil }
        context.draw(image, in: CGRect(x: -x, y: -(image.height - 1 - y), width: image.width, height: image.height))
        let bytes = context.data!.assumingMemoryBound(to: UInt8.self)
        return [Int(bytes[0]), Int(bytes[1]), Int(bytes[2]), Int(bytes[3])]
    }

    static func isRed(_ pixel: [Int]?) -> Bool {
        guard let pixel else { return false }
        return pixel[0] > 200 && pixel[1] < 60 && pixel[2] < 60
    }
}

/// A directory per test for the picked files and the crops, removed afterwards.
private final class Folder {
    let directory = FileManager.default.temporaryDirectory.appending(path: "AvatarCropTests-\(UUID().uuidString)", directoryHint: .isDirectory)
    var scratch: MediaScratch { MediaScratch(directory: directory.appending(path: "scratch", directoryHint: .isDirectory)) }

    init() {
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    deinit {
        try? FileManager.default.removeItem(at: directory)
    }

    func picked(_ data: Data, ext: String) throws -> URL {
        let url = directory.appending(path: "picked-\(UUID().uuidString).\(ext)")
        try data.write(to: url)
        return url
    }
}

/// The avatar's downsample and square cut (lean upload plan §1.3; web `cropImage.ts`).
struct AvatarCropTests {
    @Test func anOpaquePNGCropIsASquarePNGWithOpaqueCorners() async throws {
        let folder = Folder()
        let png = try #require(Pictures.encode(Pictures.marked(width: 400, height: 300, alpha: true), type: .png))
        let sourceFile = try folder.picked(png, ext: "png")
        let source = try #require(await AvatarCrop.downsample(sourceFile))
        #expect(source.family == .png)
        #expect(source.image.width == 400 && source.image.height == 300, "not upscaled, points are pixels")

        let url = try #require(await AvatarCrop.square(source, rect: CGRect(x: 50, y: 0, width: 300, height: 300), scratch: folder.scratch))
        #expect(Pictures.typeIdentifier(of: url) == UTType.png.identifier)
        let size = Pictures.size(of: url)
        #expect(size.width == 300 && size.height == 300)
        for (x, y) in [(0, 0), (299, 0), (0, 299), (299, 299)] {
            #expect(Pictures.pixel(url, x: x, y: y)?[3] == 255, "corner (\(x), \(y)) is opaque: the circle is only the on-screen mask")
        }
        #expect(folder.scratch.contains(url), "written to the scratch directory")
    }

    @Test func aJPEGStaysJPEGAndAGIFBecomesPNG() async throws {
        let folder = Folder()
        let jpeg = try #require(Pictures.encode(Pictures.marked(width: 200, height: 200), type: .jpeg))
        let fromJPEGFile = try folder.picked(jpeg, ext: "jpg")
        let fromJPEG = try #require(await AvatarCrop.downsample(fromJPEGFile))
        #expect(fromJPEG.family == .jpeg)
        let jpegCrop = try #require(await AvatarCrop.square(fromJPEG, rect: CGRect(x: 0, y: 0, width: 200, height: 200), scratch: folder.scratch))
        #expect(Pictures.typeIdentifier(of: jpegCrop) == UTType.jpeg.identifier)

        let gif = try #require(Pictures.encode(Pictures.marked(width: 200, height: 200), type: .gif))
        let fromGIFFile = try folder.picked(gif, ext: "gif")
        let fromGIF = try #require(await AvatarCrop.downsample(fromGIFFile))
        #expect(fromGIF.family == .png)
        let gifCrop = try #require(await AvatarCrop.square(fromGIF, rect: CGRect(x: 0, y: 0, width: 200, height: 200), scratch: folder.scratch))
        #expect(Pictures.typeIdentifier(of: gifCrop) == UTType.png.identifier)
    }

    /// The simulator cannot encode WebP (or always HEIC), so the type rule is checked on its own.
    @Test func theFamilyFollowsTheSourceType() {
        #expect(AvatarCrop.family(of: UTType.jpeg.identifier, hasAlpha: false) == .jpeg)
        #expect(AvatarCrop.family(of: UTType.heic.identifier, hasAlpha: false) == .jpeg)
        #expect(AvatarCrop.family(of: UTType.heif.identifier, hasAlpha: false) == .jpeg)
        #expect(AvatarCrop.family(of: UTType.heic.identifier, hasAlpha: true) == .png, "a HEIC with alpha keeps it, as ImagePreparer does")
        #expect(AvatarCrop.family(of: UTType.webP.identifier, hasAlpha: false) == .jpeg, "a still WebP without alpha")
        #expect(AvatarCrop.family(of: UTType.webP.identifier, hasAlpha: true) == .png, "a WebP with alpha")
        #expect(AvatarCrop.family(of: UTType.png.identifier, hasAlpha: false) == .png)
        #expect(AvatarCrop.family(of: UTType.gif.identifier, hasAlpha: false) == .png)
        #expect(AvatarCrop.family(of: UTType.tiff.identifier, hasAlpha: false) == .png)
        #expect(AvatarCrop.family(of: nil, hasAlpha: false) == .png)
    }

    @Test func anEXIFOrientation6SourceComesOutUpright() async throws {
        let folder = Folder()
        // Stored 300×200 with the red quarter top-left; orientation 6 shows it turned 90° clockwise: 200×300, red top-right.
        let jpeg = try #require(Pictures.encode(Pictures.marked(width: 300, height: 200), type: .jpeg, properties: [kCGImagePropertyOrientation: 6]))
        let sourceFile = try folder.picked(jpeg, ext: "jpg")
        let source = try #require(await AvatarCrop.downsample(sourceFile))
        #expect(source.image.width == 200 && source.image.height == 300, "upright")

        let url = try #require(await AvatarCrop.square(source, rect: CGRect(x: 0, y: 0, width: 200, height: 300), scratch: folder.scratch))
        #expect(Pictures.isRed(Pictures.pixel(url, x: 190, y: 10)), "top-right is red")
        #expect(!Pictures.isRed(Pictures.pixel(url, x: 10, y: 10)), "top-left is white")
        let orientation = (Pictures.properties(of: url)[kCGImagePropertyOrientation] as? NSNumber)?.intValue ?? 1
        #expect(orientation == 1, "no orientation left to apply")
    }

    @Test func theCropCarriesNoGPSOrEXIF() async throws {
        let folder = Folder()
        let properties: [CFString: Any] = [
            kCGImagePropertyGPSDictionary: [
                kCGImagePropertyGPSLatitude: 51.5007, kCGImagePropertyGPSLatitudeRef: "N",
                kCGImagePropertyGPSLongitude: 0.1246, kCGImagePropertyGPSLongitudeRef: "W",
            ] as [CFString: Any],
            kCGImagePropertyTIFFDictionary: [kCGImagePropertyTIFFMake: "SENTINELMAKE"] as [CFString: Any],
            kCGImagePropertyExifDictionary: [kCGImagePropertyExifDateTimeOriginal: "2020:01:02 03:04:05", kCGImagePropertyExifUserComment: "SENTINELCOMMENT"] as [CFString: Any],
        ]
        let jpeg = try #require(Pictures.encode(Pictures.marked(width: 320, height: 240), type: .jpeg, properties: properties))
        #expect(jpeg.range(of: Data("SENTINELMAKE".utf8)) != nil, "the input carries the metadata")
        let sourceFile = try folder.picked(jpeg, ext: "jpg")
        let source = try #require(await AvatarCrop.downsample(sourceFile))
        let url = try #require(await AvatarCrop.square(source, rect: CGRect(x: 40, y: 0, width: 240, height: 240), scratch: folder.scratch))

        let output = try Data(contentsOf: url)
        for sentinel in ["SENTINELMAKE", "SENTINELCOMMENT"] {
            #expect(output.range(of: Data(sentinel.utf8)) == nil, "\(sentinel) is gone")
        }
        let written = Pictures.properties(of: url)
        #expect(written[kCGImagePropertyGPSDictionary] == nil)
        #expect((written[kCGImagePropertyTIFFDictionary] as? [CFString: Any])?[kCGImagePropertyTIFFMake] == nil)
        #expect((written[kCGImagePropertyExifDictionary] as? [CFString: Any])?[kCGImagePropertyExifDateTimeOriginal] == nil)
    }

    @Test func aRectOverhangingByOnePixelIsMovedInsideAndStaysSquare() async throws {
        let folder = Folder()
        let png = try #require(Pictures.encode(Pictures.marked(width: 400, height: 300), type: .png))
        let sourceFile = try folder.picked(png, ext: "png")
        let source = try #require(await AvatarCrop.downsample(sourceFile))
        let url = try #require(await AvatarCrop.square(source, rect: CGRect(x: 101, y: 0, width: 300, height: 300), scratch: folder.scratch))
        let size = Pictures.size(of: url)
        #expect(size.width == 300 && size.height == 300, "moved to x 100, still square: \(size)")
        #expect(Pictures.isRed(Pictures.pixel(url, x: 50, y: 10)), "source x 150: red, so the cut starts at x 100")
        #expect(!Pictures.isRed(Pictures.pixel(url, x: 150, y: 10)), "source x 250: white (red if the cut had stayed at x 0)")

        let fractional = try #require(await AvatarCrop.square(source, rect: CGRect(x: 50.4, y: 0.4, width: 250.4, height: 250.4), scratch: folder.scratch))
        let rounded = Pictures.size(of: fractional)
        #expect(rounded.width == 250 && rounded.height == 250, "rounded, as the web's canvas: \(rounded)")
        let tooBig = try #require(await AvatarCrop.square(source, rect: CGRect(x: 0, y: 0, width: 500, height: 500), scratch: folder.scratch))
        let capped = Pictures.size(of: tooBig)
        #expect(capped.width == 300 && capped.height == 300, "no side larger than the image's: \(capped)")
        #expect(await AvatarCrop.square(source, rect: CGRect(x: 500, y: 0, width: 300, height: 300), scratch: folder.scratch) == nil, "nothing left")
    }

    @Test func thePickedOriginalIsGoneAfterTheDownsample() async throws {
        let folder = Folder()
        let jpeg = try #require(Pictures.encode(Pictures.marked(width: 100, height: 100), type: .jpeg))
        let picked = try folder.picked(jpeg, ext: "jpg")
        #expect(await AvatarCrop.downsample(picked) != nil)
        #expect(!FileManager.default.fileExists(atPath: picked.path(percentEncoded: false)), "it may carry GPS")

        let text = try folder.picked(Data("not an image".utf8), ext: "jpg")
        #expect(await AvatarCrop.downsample(text) == nil)
        #expect(!FileManager.default.fileExists(atPath: text.path(percentEncoded: false)), "deleted when it cannot be decoded too")
    }

    @Test func aLargePictureIsDownsampledTo2048() async throws {
        let folder = Folder()
        let png = try #require(Pictures.encode(Pictures.marked(width: 4096, height: 3072), type: .png))
        let sourceFile = try folder.picked(png, ext: "png")
        let source = try #require(await AvatarCrop.downsample(sourceFile))
        #expect(max(source.image.width, source.image.height) == 2048, "\(source.image.width)×\(source.image.height)")
    }
}
