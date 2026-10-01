import CoreGraphics
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

/// Images drawn and encoded here with CoreGraphics and ImageIO: no binary fixtures.
private enum TestImages {
    static let sRGB = CGColorSpace(name: CGColorSpace.sRGB)!

    /// White with a red top-left quarter (so orientation can be checked), in `space`.
    static func marked(width: Int, height: Int, space: CGColorSpace = sRGB, alpha: Bool = false) -> CGImage {
        let info = alpha ? CGImageAlphaInfo.premultipliedLast.rawValue : CGImageAlphaInfo.noneSkipLast.rawValue
        let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0, space: space, bitmapInfo: info)!
        context.setFillColor(CGColor(colorSpace: space, components: [1, 1, 1, alpha ? 0.5 : 1])!)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        context.setFillColor(CGColor(colorSpace: space, components: [1, 0, 0, 1])!)
        // CoreGraphics' origin is bottom-left: the top-left quarter is at y = height / 2.
        context.fill(CGRect(x: 0, y: height / 2, width: width / 2, height: height - height / 2))
        return context.makeImage()!
    }

    /// Random RGB pixels: incompressible, so a PNG or JPEG of it stays large.
    static func noise(width: Int, height: Int) -> CGImage {
        let count = width * height * 4
        let bytes = [UInt8](unsafeUninitializedCapacity: count) { buffer, initialized in
            arc4random_buf(buffer.baseAddress!, count)
            initialized = count
        }
        let provider = CGDataProvider(data: Data(bytes) as CFData)!
        return CGImage(width: width, height: height, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: width * 4, space: sRGB,
                       bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipLast.rawValue), provider: provider, decode: nil,
                       shouldInterpolate: false, intent: .defaultIntent)!
    }

    /// `images` encoded as `type` with `properties` on each frame; nil when ImageIO cannot encode that type here.
    static func encode(_ images: [CGImage], type: UTType, properties: [CFString: Any] = [:]) -> Data? {
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data as CFMutableData, type.identifier as CFString, images.count, nil) else { return nil }
        for image in images { CGImageDestinationAddImage(destination, image, properties as CFDictionary) }
        guard CGImageDestinationFinalize(destination) else { return nil }
        return data as Data
    }

    static func canEncode(_ type: UTType) -> Bool {
        encode([marked(width: 8, height: 8)], type: type) != nil
    }

    static func properties(of url: URL) -> [CFString: Any] {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return [:] }
        return CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any] ?? [:]
    }

    static func pixelSize(of url: URL) -> (width: Int, height: Int) {
        let properties = properties(of: url)
        return ((properties[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue ?? 0, (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue ?? 0)
    }

    static func frameCount(of url: URL) -> Int {
        CGImageSourceCreateWithURL(url as CFURL, nil).map(CGImageSourceGetCount) ?? 0
    }

    /// Whether the decoded pixel at (`x`, `y`), counted from the top-left, is red.
    static func isRed(_ url: URL, x: Int, y: Int) -> Bool {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil), let image = CGImageSourceCreateImageAtIndex(source, 0, nil) else { return false }
        let context = CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: sRGB, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        // Draw so that the wanted pixel lands on the 1×1 context. CoreGraphics' origin is bottom-left.
        context.draw(image, in: CGRect(x: -x, y: -(image.height - 1 - y), width: image.width, height: image.height))
        let pixel = context.data!.assumingMemoryBound(to: UInt8.self)
        return pixel[0] > 200 && pixel[1] < 60 && pixel[2] < 60
    }

    /// The text of sRGB's description, and a sentinel of the same length to put in its place.
    static let sRGBDescription = "sRGB IEC61966-2.1"
    static let sentinelDescription = "SENTINELDEVICE123"

    static func utf16BE(_ text: String) -> Data {
        Data(text.utf16.flatMap { [UInt8($0 >> 8), UInt8($0 & 0xFF)] })
    }

    /// A custom profile that names a "device", as a monitor profile does: sRGB's own profile with its description
    /// replaced by `sentinelDescription` (in both encodings ICC uses: ASCII in a v2 `desc`, UTF-16BE in a v4 `mluc`;
    /// same length, so no tag offset moves) and the profile ID zeroed (all zeros means "not computed").
    static func sentinelProfileSpace() -> CGColorSpace? {
        guard var icc = CGColorSpace(name: CGColorSpace.sRGB)?.copyICCData() as Data?, icc.count >= 128 else { return nil }
        var replaced = 0
        for (from, to) in [(Data(sRGBDescription.utf8), Data(sentinelDescription.utf8)), (utf16BE(sRGBDescription), utf16BE(sentinelDescription))] {
            var start = icc.startIndex
            while let range = icc.range(of: from, in: start..<icc.endIndex) {
                icc.replaceSubrange(range, with: to)
                start = range.upperBound
                replaced += 1
            }
        }
        guard replaced > 0 else { return nil }
        icc.replaceSubrange(icc.startIndex + 84 ..< icc.startIndex + 100, with: Data(count: 16))
        return CGColorSpace(iccData: icc as CFData)
    }

    /// The ICC profile the decoded image carries (also for PNG, where the file stores it compressed).
    static func embeddedICC(of url: URL) -> Data? {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil), let image = CGImageSourceCreateImageAtIndex(source, 0, nil) else { return nil }
        return image.colorSpace?.copyICCData() as Data?
    }

    static func containsSentinel(_ data: Data) -> Bool {
        data.range(of: Data(sentinelDescription.utf8)) != nil || data.range(of: utf16BE(sentinelDescription)) != nil
    }
}

/// A scratch directory per test, removed afterwards.
private final class Scratch {
    let directory = FileManager.default.temporaryDirectory.appending(path: "ImagePreparerTests-\(UUID().uuidString)", directoryHint: .isDirectory)

    init() {
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    deinit {
        try? FileManager.default.removeItem(at: directory)
    }

    var preparer: ImagePreparer { ImagePreparer(outputDirectory: directory.appending(path: "out", directoryHint: .isDirectory)) }

    func file(_ data: Data, ext: String) throws -> URL {
        let url = directory.appending(path: "input-\(UUID().uuidString).\(ext)")
        try data.write(to: url)
        return url
    }
}

private func failure(of body: () async throws(ImagePreparationError) -> PreparedImage) async -> ImagePreparationError? {
    do {
        _ = try await body()
        return nil
    } catch {
        return error
    }
}

/// The web's upload sanitization with ImageIO (lean upload plan §1.1, §2; web `stripImageMetadata.ts`).
struct ImagePreparerTests {
    // MARK: The ladder

    @Test func theLadderTriesEveryQualityAtAnEdgeBeforeTheNextEdge() {
        let lossy = ImagePreparer.attempts(longestEdge: 4032, lossy: true)
        #expect(lossy.count == 20)
        #expect(lossy.prefix(5).map(\.edge) == [2048, 2048, 2048, 2048, 1536])
        #expect(lossy.prefix(5).map(\.quality) == [0.82, 0.72, 0.62, 0.52, 0.82])
        #expect(lossy.last == ImagePreparer.Attempt(edge: 768, quality: 0.52))

        let png = ImagePreparer.attempts(longestEdge: 4032, lossy: false)
        #expect(png.map(\.edge) == [2048, 1536, 1280, 1024, 768])
        #expect(png.allSatisfy { $0.quality == nil })
    }

    @Test func theLadderNeverUpscales() {
        #expect(ImagePreparer.attempts(longestEdge: 1000, lossy: false).map(\.edge) == [1000, 1000, 1000, 1000, 768])
        #expect(ImagePreparer.attempts(longestEdge: 300, lossy: false).map(\.edge) == [300, 300, 300, 300, 300])
    }

    // MARK: Metadata, orientation, colour

    @Test func metadataIsDroppedAndTheNameIsRandom() async throws {
        let scratch = Scratch()
        let properties: [CFString: Any] = [
            kCGImagePropertyGPSDictionary: [
                kCGImagePropertyGPSLatitude: 51.5007, kCGImagePropertyGPSLatitudeRef: "N",
                kCGImagePropertyGPSLongitude: 0.1246, kCGImagePropertyGPSLongitudeRef: "W",
            ] as [CFString: Any],
            kCGImagePropertyTIFFDictionary: [kCGImagePropertyTIFFMake: "SENTINELMAKE", kCGImagePropertyTIFFModel: "SENTINELMODEL"] as [CFString: Any],
            kCGImagePropertyExifDictionary: [kCGImagePropertyExifDateTimeOriginal: "2020:01:02 03:04:05", kCGImagePropertyExifUserComment: "SENTINELCOMMENT"] as [CFString: Any],
        ]
        let jpeg = try #require(TestImages.encode([TestImages.marked(width: 640, height: 480)], type: .jpeg, properties: properties))
        #expect(jpeg.range(of: Data("SENTINELMAKE".utf8)) != nil, "the input carries the metadata")
        let input = try scratch.file(jpeg, ext: "jpg")

        let prepared = try await scratch.preparer.prepare(input)
        let output = try Data(contentsOf: prepared.fileURL)
        for sentinel in ["SENTINELMAKE", "SENTINELMODEL", "SENTINELCOMMENT"] {
            #expect(output.range(of: Data(sentinel.utf8)) == nil, "\(sentinel) is gone")
        }
        let written = TestImages.properties(of: prepared.fileURL)
        #expect(written[kCGImagePropertyGPSDictionary] == nil)
        #expect((written[kCGImagePropertyTIFFDictionary] as? [CFString: Any])?[kCGImagePropertyTIFFMake] == nil)
        #expect((written[kCGImagePropertyExifDictionary] as? [CFString: Any])?[kCGImagePropertyExifDateTimeOriginal] == nil)

        #expect(prepared.contentType == "image/jpeg")
        #expect(prepared.byteCount == output.count)
        #expect(prepared.fileName.wholeMatch(of: #/[0-9a-f]{32}\.jpg/#) != nil, "\(prepared.fileName)")
        #expect(prepared.fileURL.lastPathComponent == prepared.fileName)
        #expect(FileManager.default.fileExists(atPath: input.path), "the input is the caller's to delete")

        let again = try await scratch.preparer.prepare(input)
        #expect(again.fileName != prepared.fileName, "a new name every time")
    }

    @Test func orientationIsBakedIntoThePixels() async throws {
        let scratch = Scratch()
        // Landscape pixels tagged "rotate 90° clockwise to display" (orientation 6): shown as portrait.
        let jpeg = try #require(TestImages.encode([TestImages.marked(width: 400, height: 200)], type: .jpeg, properties: [kCGImagePropertyOrientation: 6]))
        let prepared = try await scratch.preparer.prepare(try scratch.file(jpeg, ext: "jpg"))

        let size = TestImages.pixelSize(of: prepared.fileURL)
        #expect(size.width == 200 && size.height == 400, "upright portrait: \(size)")
        let orientation = (TestImages.properties(of: prepared.fileURL)[kCGImagePropertyOrientation] as? NSNumber)?.intValue
        #expect(orientation == nil || orientation == 1, "no orientation left to apply")
        // Rotating 90° clockwise moves the red top-left quarter to the top-right. With the 200×400 size, a red top-right
        // and white top-left and bottom-left rule out the other rotations and the flips (5, 7, 8).
        let url = prepared.fileURL
        #expect(TestImages.isRed(url, x: 190, y: 10), "top-right is red")
        #expect(!TestImages.isRed(url, x: 10, y: 10), "top-left is white")
        #expect(!TestImages.isRed(url, x: 10, y: 390), "bottom-left is white")
    }

    @Test(arguments: [CGColorSpace.adobeRGB1998 as String, CGColorSpace.displayP3 as String])
    func aNonSRGBProfileComesOutAsSRGB(spaceName: String) async throws {
        let scratch = Scratch()
        let space = try #require(CGColorSpace(name: spaceName as CFString))
        let jpeg = try #require(TestImages.encode([TestImages.marked(width: 300, height: 200, space: space)], type: .jpeg))
        let input = try scratch.file(jpeg, ext: "jpg")
        let source = TestImages.properties(of: input)[kCGImagePropertyProfileName] as? String
        #expect(source?.contains("sRGB") == false, "the input carries its own profile: \(source ?? "none")")

        let prepared = try await scratch.preparer.prepare(input)
        let profile = TestImages.properties(of: prepared.fileURL)[kCGImagePropertyProfileName] as? String
        #expect(profile == "sRGB IEC61966-2.1", "\(profile ?? "no profile")")
    }

    /// The privacy case behind the colour rule (lean upload plan §2, big plan §4.9): a profile close to sRGB whose
    /// description names a device must not reach the output. This is the brief's gate for the sRGB redraw fallback.
    @Test(arguments: ["public.jpeg", "public.png"])
    func aCustomDeviceProfileIsNotCarriedOver(identifier: String) async throws {
        let scratch = Scratch()
        let type = try #require(UTType(identifier))
        let space = try #require(TestImages.sentinelProfileSpace(), "sRGB's profile with a sentinel description (ColorSync accepted it)")
        let data = try #require(TestImages.encode([TestImages.marked(width: 300, height: 200, space: space)], type: type))
        let input = try scratch.file(data, ext: type.preferredFilenameExtension ?? "img")
        try #require(TestImages.embeddedICC(of: input).map(TestImages.containsSentinel) == true, "the input carries the custom profile")

        let prepared = try await scratch.preparer.prepare(input)
        #expect(!TestImages.containsSentinel(try Data(contentsOf: prepared.fileURL)), "not in the file")
        #expect(!TestImages.containsSentinel(TestImages.embeddedICC(of: prepared.fileURL) ?? Data()), "not in the decoded profile")
        let profile = TestImages.properties(of: prepared.fileURL)[kCGImagePropertyProfileName] as? String
        #expect(profile?.contains("SENTINEL") != true, "\(profile ?? "no profile")")
        if type == .jpeg {
            #expect(profile == "sRGB IEC61966-2.1", "\(profile ?? "no profile")")
        }
    }

    // MARK: Types

    @Test func aPNGStaysPNG() async throws {
        let scratch = Scratch()
        let png = try #require(TestImages.encode([TestImages.marked(width: 300, height: 200, alpha: true)], type: .png))
        let prepared = try await scratch.preparer.prepare(try scratch.file(png, ext: "png"))
        #expect(prepared.contentType == "image/png")
        #expect(prepared.fileName.hasSuffix(".png"))
        let size = TestImages.pixelSize(of: prepared.fileURL)
        #expect(size.width == 300 && size.height == 200)
    }

    @Test func aSmallImageIsNotUpscaled() async throws {
        let scratch = Scratch()
        let jpeg = try #require(TestImages.encode([TestImages.marked(width: 120, height: 60)], type: .jpeg))
        let prepared = try await scratch.preparer.prepare(try scratch.file(jpeg, ext: "jpg"))
        let size = TestImages.pixelSize(of: prepared.fileURL)
        #expect(size.width == 120 && size.height == 60, "\(size)")
    }

    @Test func aGIFPassesThroughByteForByte() async throws {
        let scratch = Scratch()
        let frames = [TestImages.marked(width: 64, height: 64), TestImages.marked(width: 64, height: 64, alpha: true)]
        let gif = try #require(TestImages.encode(frames, type: .gif))
        let input = try scratch.file(gif, ext: "gif")

        let prepared = try await scratch.preparer.prepare(input)
        #expect(try Data(contentsOf: prepared.fileURL) == gif)
        #expect(prepared.contentType == "image/gif")
        #expect(prepared.fileName.wholeMatch(of: #/[0-9a-f]{32}\.gif/#) != nil)
        #expect(prepared.byteCount == gif.count)
        #expect(TestImages.frameCount(of: prepared.fileURL) == 2, "the animation is kept")
    }

    @Test func heicBecomesJPEG() async throws {
        let scratch = Scratch()
        guard let heic = TestImages.encode([TestImages.marked(width: 400, height: 300)], type: .heic) else {
            recordMissingHEICEncoder()
            return
        }
        let prepared = try await scratch.preparer.prepare(try scratch.file(heic, ext: "heic"))
        #expect(prepared.contentType == "image/jpeg")
        #expect(prepared.fileName.hasSuffix(".jpg"))
        let size = TestImages.pixelSize(of: prepared.fileURL)
        #expect(size.width == 400 && size.height == 300)
    }

    /// Sync, so the synchronous `withKnownIssue` is the one called.
    private func recordMissingHEICEncoder() {
        withKnownIssue("U10: ImageIO cannot encode HEIC in this simulator, so the HEIC path is not exercised") {
            Issue.record("CGImageDestinationCreateWithData(public.heic) returned nil")
        }
    }

    @Test(.enabled(if: TestImages.canEncode(.webP), "ImageIO cannot encode WebP here"))
    func aStillWebPBecomesJPEGOrPNGWithAlpha() async throws {
        let scratch = Scratch()
        let opaque = try #require(TestImages.encode([TestImages.marked(width: 200, height: 100)], type: .webP))
        #expect(try await scratch.preparer.prepare(try scratch.file(opaque, ext: "webp")).contentType == "image/jpeg")
        let transparent = try #require(TestImages.encode([TestImages.marked(width: 200, height: 100, alpha: true)], type: .webP))
        #expect(try await scratch.preparer.prepare(try scratch.file(transparent, ext: "webp")).contentType == "image/png")
    }

    @Test(.enabled(if: TestImages.canEncode(.webP), "ImageIO cannot encode WebP here, so no animated WebP can be made"))
    func anAnimatedWebPIsRefused() async throws {
        let scratch = Scratch()
        let animated = try #require(TestImages.encode([TestImages.marked(width: 32, height: 32), TestImages.marked(width: 32, height: 32, alpha: true)], type: .webP))
        let input = try scratch.file(animated, ext: "webp")
        try #require(TestImages.frameCount(of: input) > 1, "ImageIO wrote more than one frame")
        #expect(await failure { () async throws(ImagePreparationError) -> PreparedImage in try await scratch.preparer.prepare(input) } == .unsupportedType)
    }

    @Test(arguments: ["public.tiff", "com.microsoft.bmp"])
    func otherImageFormatsAreRefused(identifier: String) async throws {
        let scratch = Scratch()
        let type = try #require(UTType(identifier))
        let data = try #require(TestImages.encode([TestImages.marked(width: 32, height: 32)], type: type), "ImageIO encodes \(identifier)")
        let input = try scratch.file(data, ext: type.preferredFilenameExtension ?? "bin")
        #expect(await failure { () async throws(ImagePreparationError) -> PreparedImage in try await scratch.preparer.prepare(input) } == .unsupportedType)
    }

    @Test func somethingThatIsNotAnImageIsRefused() async throws {
        let scratch = Scratch()
        // ImageIO may take the extension as a hint and then fail to decode: refused either way, nothing written.
        for input in [try scratch.file(Data("not an image".utf8), ext: "jpg"), try scratch.file(Data((0..<512).map { UInt8($0 % 251) }), ext: "png")] {
            let error = await failure { () async throws(ImagePreparationError) -> PreparedImage in try await scratch.preparer.prepare(input) }
            #expect(error == .unsupportedType || error == .unreadable, "\(input.lastPathComponent): \(String(describing: error))")
        }
        let written = (try? FileManager.default.contentsOfDirectory(atPath: scratch.preparer.outputDirectory.path)) ?? []
        #expect(written.isEmpty)
    }

    // MARK: Sizes

    @Test func aRawFileOver20MiBIsRefusedBeforeDecoding() async throws {
        let scratch = Scratch()
        var jpeg = try #require(TestImages.encode([TestImages.marked(width: 64, height: 64)], type: .jpeg))
        jpeg.append(Data(count: ImagePreparer.maxRawBytes + 1 - jpeg.count))
        let input = try scratch.file(jpeg, ext: "jpg")
        #expect(await failure { () async throws(ImagePreparationError) -> PreparedImage in try await scratch.preparer.prepare(input) } == .tooLarge)
    }

    @Test func aGIFOver5MiBIsRefused() async throws {
        let scratch = Scratch()
        var gif = try #require(TestImages.encode([TestImages.marked(width: 64, height: 64)], type: .gif))
        gif.append(Data(count: ImagePreparer.maxUploadBytes + 1 - gif.count))
        let input = try scratch.file(gif, ext: "gif")
        #expect(await failure { () async throws(ImagePreparationError) -> PreparedImage in try await scratch.preparer.prepare(input) } == .gifTooLarge)
    }

    @Test func aLargePNGStepsDownUntilItFits() async throws {
        let scratch = Scratch()
        // ~12 MB of incompressible pixels: over 5 MiB at 2048 and 1536, under it at 1280.
        let png = try #require(TestImages.encode([TestImages.noise(width: 2048, height: 2048)], type: .png))
        try #require(png.count > ImagePreparer.maxUploadBytes && png.count <= ImagePreparer.maxRawBytes, "input size \(png.count)")

        let prepared = try await scratch.preparer.prepare(try scratch.file(png, ext: "png"))
        #expect(prepared.contentType == "image/png")
        #expect(prepared.byteCount <= ImagePreparer.maxUploadBytes)
        let size = TestImages.pixelSize(of: prepared.fileURL)
        #expect(max(size.width, size.height) < 2048, "stepped down: \(size)")
    }

    @Test func aLargeJPEGIsResizedUntilItFits() async throws {
        let scratch = Scratch()
        // Larger than 2048 px, over 5 MiB and at most 20 MiB. ImageIO's chroma subsampling and quality mapping are not
        // documented, so take the first noise size that lands in that range.
        var sizes: [Int] = []
        let jpeg = try #require([2600, 3000, 3400, 3800].lazy.compactMap { edge -> Data? in
            let data = TestImages.encode([TestImages.noise(width: edge, height: edge)], type: .jpeg, properties: [kCGImageDestinationLossyCompressionQuality: 0.85])
            sizes.append(data?.count ?? 0)
            return data
        }.first { $0.count > ImagePreparer.maxUploadBytes && $0.count <= ImagePreparer.maxRawBytes }, "no noise JPEG between 5 and 20 MiB: \(sizes)")
        let input = try scratch.file(jpeg, ext: "jpg")
        let source = TestImages.pixelSize(of: input)
        try #require(max(source.width, source.height) > 2048)

        let prepared = try await scratch.preparer.prepare(input)
        #expect(prepared.contentType == "image/jpeg")
        #expect(prepared.byteCount <= ImagePreparer.maxUploadBytes)
        let size = TestImages.pixelSize(of: prepared.fileURL)
        #expect(ImagePreparer.dimensionSteps.contains(max(size.width, size.height)), "resized to a ladder edge: \(size)")
    }
}
