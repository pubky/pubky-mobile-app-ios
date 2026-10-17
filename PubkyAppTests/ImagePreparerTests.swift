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

    /// One colour, `components` (RGB) in `space`, filling the whole image.
    static func solid(width: Int, height: Int, space: CGColorSpace, components: [CGFloat]) -> CGImage {
        let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0, space: space, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(CGColor(colorSpace: space, components: components + [1])!)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        return context.makeImage()!
    }

    /// The decoded pixel at (`x`, `y`), counted from the top-left, drawn into a 1×1 8-bit context in `space`; nil
    /// `space` means the image's own, so its stored values come out unconverted.
    static func pixel(of url: URL, x: Int, y: Int, in space: CGColorSpace? = nil) -> [Int]? {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil), let image = CGImageSourceCreateImageAtIndex(source, 0, nil),
              let space = space ?? image.colorSpace, space.model == .rgb,
              let context = CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: space, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)
        else { return nil }
        context.draw(image, in: CGRect(x: -x, y: -(image.height - 1 - y), width: image.width, height: image.height))
        let pixel = context.data!.assumingMemoryBound(to: UInt8.self)
        return [Int(pixel[0]), Int(pixel[1]), Int(pixel[2])]
    }

    /// Pure green with a red top-left quarter in `space`: colours outside sRGB when `space` is wide.
    static func saturated(width: Int, height: Int, space: CGColorSpace) -> CGImage {
        let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0, space: space, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        context.setFillColor(CGColor(colorSpace: space, components: [0, 1, 0, 1])!)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        context.setFillColor(CGColor(colorSpace: space, components: [1, 0, 0, 1])!)
        context.fill(CGRect(x: 0, y: height / 2, width: width / 2, height: height - height / 2))
        return context.makeImage()!
    }

    /// `space`'s own profile with its description overwritten in place (ASCII and UTF-16BE, same length, so no tag
    /// offset moves) by `SENTINEL…`, and the profile ID zeroed: a custom profile that names a "device", as a monitor
    /// profile does. Built from Adobe RGB, its colours are not sRGB's, so encoders keep it (a PNG writes `iCCP`).
    static func sentinelProfileSpace(from name: CFString = CGColorSpace.adobeRGB1998) -> CGColorSpace? {
        guard var icc = CGColorSpace(name: name)?.copyICCData() as Data?,
              let original = ColorTags.description(ofICC: icc), original.count >= 8
        else { return nil }
        let sentinel = "SENTINEL" + String(repeating: "X", count: original.utf8.count - 8)
        var replaced = 0
        for (from, to) in [(Data(original.utf8), Data(sentinel.utf8)), (ColorTags.utf16BE(original), ColorTags.utf16BE(sentinel))] {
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
}

/// The colour tag a JPEG or PNG file really carries, read from its bytes. Not ImageIO's reader: in the simulator it
/// reports Apple's wide-colour sharing profile as "sRGB IEC61966-2.1".
private enum EmbeddedColor: Equatable {
    case untagged
    /// A PNG `sRGB` chunk.
    case sRGBChunk
    /// An ICC profile: the JPEG `APP2 ICC_PROFILE` segments joined, or the PNG `iCCP` profile inflated.
    case icc(Data)
}

private enum ColorTags {
    static func utf16BE(_ text: String) -> Data {
        Data(text.utf16.flatMap { [UInt8($0 >> 8), UInt8($0 & 0xFF)] })
    }

    static func containsSentinel(_ data: Data) -> Bool {
        data.range(of: Data("SENTINEL".utf8)) != nil || data.range(of: utf16BE("SENTINEL")) != nil
    }

    /// `nil` when `data` is neither a JPEG nor a PNG this reader can walk.
    static func embedded(in data: Data) -> EmbeddedColor? {
        let bytes = [UInt8](data)
        if bytes.starts(with: [0xFF, 0xD8]) { return jpeg(bytes) }
        if bytes.starts(with: [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]) { return png(bytes) }
        return nil
    }

    /// Segments up to the start of scan; `APP2` segments starting `ICC_PROFILE\0` carry the profile in numbered parts.
    private static func jpeg(_ bytes: [UInt8]) -> EmbeddedColor? {
        let identifier = Array("ICC_PROFILE".utf8) + [0]
        var parts: [Int: [UInt8]] = [:]
        var index = 2
        while index + 4 <= bytes.count {
            guard bytes[index] == 0xFF else { return nil }
            let marker = bytes[index + 1]
            if marker == 0xFF { index += 1; continue }
            if marker == 0xDA || marker == 0xD9 { break }
            if marker == 0x01 || (0xD0...0xD7).contains(marker) { index += 2; continue }
            let length = Int(bytes[index + 2]) << 8 | Int(bytes[index + 3])
            guard length >= 2, index + 2 + length <= bytes.count else { return nil }
            let payload = Array(bytes[(index + 4)..<(index + 2 + length)])
            if marker == 0xE2, payload.starts(with: identifier), payload.count > 14 {
                parts[Int(payload[12])] = Array(payload[14...])
            }
            index += 2 + length
        }
        guard !parts.isEmpty else { return .untagged }
        return .icc(Data(parts.keys.sorted().flatMap { parts[$0]! }))
    }

    /// Chunks up to the first `IDAT`. `iCCP` is a name, a NUL, a method byte and a zlib stream.
    private static func png(_ bytes: [UInt8]) -> EmbeddedColor? {
        var index = 8
        var sawSRGB = false
        while index + 8 <= bytes.count {
            let length = Int(bytes[index]) << 24 | Int(bytes[index + 1]) << 16 | Int(bytes[index + 2]) << 8 | Int(bytes[index + 3])
            let type = String(decoding: bytes[(index + 4)..<(index + 8)], as: UTF8.self)
            let start = index + 8
            guard length >= 0, start + length + 4 <= bytes.count else { return nil }
            if type == "IDAT" { break }
            if type == "sRGB" { sawSRGB = true }
            if type == "iCCP", let nameEnd = bytes[start..<(start + length)].firstIndex(of: 0), nameEnd + 2 <= start + length {
                guard let profile = inflate(Data(bytes[(nameEnd + 2)..<(start + length)])) else { return nil }
                return .icc(profile)
            }
            index = start + length + 4
        }
        return sawSRGB ? .sRGBChunk : .untagged
    }

    /// A zlib stream (2-byte header, raw DEFLATE, Adler-32): Foundation's `.zlib` takes the raw DEFLATE part.
    private static func inflate(_ zlib: Data) -> Data? {
        guard zlib.count > 6 else { return nil }
        let raw = zlib.subdata(in: (zlib.startIndex + 2)..<(zlib.endIndex - 4)) as NSData
        return try? raw.decompressed(using: .zlib) as Data
    }

    private static func uint32(_ data: [UInt8], _ offset: Int) -> Int? {
        guard offset >= 0, offset + 4 <= data.count else { return nil }
        return Int(data[offset]) << 24 | Int(data[offset + 1]) << 16 | Int(data[offset + 2]) << 8 | Int(data[offset + 3])
    }

    /// The `desc` tag's text: a v2 `desc` (ASCII) or a v4 `mluc` (its first record, UTF-16BE).
    static func description(ofICC icc: Data) -> String? {
        let bytes = [UInt8](icc)
        guard let count = uint32(bytes, 128) else { return nil }
        for entry in 0..<count {
            let at = 132 + 12 * entry
            guard at + 12 <= bytes.count else { return nil }
            guard String(decoding: bytes[at..<(at + 4)], as: UTF8.self) == "desc", let offset = uint32(bytes, at + 4), offset + 12 <= bytes.count else { continue }
            let type = String(decoding: bytes[offset..<(offset + 4)], as: UTF8.self)
            if type == "desc", let length = uint32(bytes, offset + 8), offset + 12 + length <= bytes.count {
                return String(decoding: bytes[(offset + 12)..<(offset + 12 + length)].prefix { $0 != 0 }, as: UTF8.self)
            }
            if type == "mluc", let records = uint32(bytes, offset + 8), records > 0,
               let textLength = uint32(bytes, offset + 16 + 4), let textOffset = uint32(bytes, offset + 16 + 8),
               offset + textOffset + textLength <= bytes.count {
                let units = stride(from: offset + textOffset, to: offset + textOffset + textLength - 1, by: 2).map { UInt16(bytes[$0]) << 8 | UInt16(bytes[$0 + 1]) }
                return String(decoding: units, as: UTF16.self)
            }
            return nil
        }
        return nil
    }

    /// Why `url` is not plain sRGB, or nil when it is: untagged, an `sRGB` chunk, or an ICC profile described as sRGB,
    /// and a decoded colour space that is not wide gamut. Never the source's profile, never Apple's sharing profile.
    static func notSRGB(_ url: URL) -> String? {
        guard let data = try? Data(contentsOf: url), let tag = embedded(in: data) else { return "not a JPEG or PNG this reader can walk" }
        if case .icc(let icc) = tag {
            if containsSentinel(icc) { return "the source's custom profile is embedded" }
            let name = Self.description(ofICC: icc) ?? "no description"
            guard name.contains("sRGB") else { return "the embedded profile is \(name) (\(icc.count) bytes)" }
        }
        if let source = CGImageSourceCreateWithURL(url as CFURL, nil), let image = CGImageSourceCreateImageAtIndex(source, 0, nil),
           image.colorSpace?.isWideGamutRGB == true {
            return "the decoded colour space is wide gamut"
        }
        return nil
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

/// The web's upload sanitization with ImageIO (architecture.md, Binary uploads; web `stripImageMetadata.ts`).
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

    /// A wide-gamut source comes out sRGB (the web's canvas is sRGB), not wide and not tagged with its own or Apple's
    /// sharing profile. Read from the output's bytes.
    @Test(arguments: [CGColorSpace.adobeRGB1998 as String, CGColorSpace.displayP3 as String], ["public.jpeg", "public.png"])
    func aWideGamutSourceComesOutSRGB(spaceName: String, identifier: String) async throws {
        let scratch = Scratch()
        let type = try #require(UTType(identifier))
        let space = try #require(CGColorSpace(name: spaceName as CFString))
        let data = try #require(TestImages.encode([TestImages.saturated(width: 300, height: 200, space: space)], type: type))
        let input = try scratch.file(data, ext: type.preferredFilenameExtension ?? "img")
        guard case .icc(let sourceProfile)? = ColorTags.embedded(in: data) else {
            Issue.record("the input carries no ICC profile, so the test proves nothing")
            return
        }
        try #require(ColorTags.description(ofICC: sourceProfile)?.contains("sRGB") == false, "the input's profile is not sRGB")

        let prepared = try await scratch.preparer.prepare(input)
        let problem = ColorTags.notSRGB(prepared.fileURL)
        #expect(problem == nil, "\(problem ?? "")")
    }

    /// The privacy case behind the colour rule (a canvas re-encode never carries the source profile): a custom profile
    /// whose description names a device must not reach the output, in the file or in its (for PNG, compressed) profile.
    @Test(arguments: ["public.jpeg", "public.png"])
    func aCustomDeviceProfileIsNotCarriedOver(identifier: String) async throws {
        let scratch = Scratch()
        let type = try #require(UTType(identifier))
        let space = try #require(TestImages.sentinelProfileSpace(), "Adobe RGB's profile with a sentinel description (ColorSync accepted it)")
        let data = try #require(TestImages.encode([TestImages.saturated(width: 300, height: 200, space: space)], type: type))
        let input = try scratch.file(data, ext: type.preferredFilenameExtension ?? "img")
        guard case .icc(let sourceProfile)? = ColorTags.embedded(in: data), ColorTags.containsSentinel(sourceProfile) else {
            Issue.record("the input does not carry the sentinel profile, so the test proves nothing")
            return
        }

        let prepared = try await scratch.preparer.prepare(input)
        let output = try Data(contentsOf: prepared.fileURL)
        #expect(!ColorTags.containsSentinel(output), "not in the file's bytes")
        if case .icc(let profile)? = ColorTags.embedded(in: output) {
            #expect(!ColorTags.containsSentinel(profile), "not in its profile")
        }
        let problem = ColorTags.notSRGB(prepared.fileURL)
        #expect(problem == nil, "\(problem ?? "")")
    }

    /// A Display P3 colour that is not a primary is converted to sRGB, not relabelled: the output's stored pixel is
    /// what CoreGraphics makes of the source in an 8-bit sRGB context. (Pure primaries clip to the same sRGB values
    /// either way, so they cannot tell the two apart.)
    @Test(arguments: ["public.jpeg", "public.png"])
    func aDisplayP3ColourIsConvertedNotRelabelled(identifier: String) async throws {
        let scratch = Scratch()
        let type = try #require(UTType(identifier))
        let p3 = try #require(CGColorSpace(name: CGColorSpace.displayP3))
        let data = try #require(TestImages.encode([TestImages.solid(width: 300, height: 200, space: p3, components: [0.3, 0.7, 0.3])], type: type))
        let input = try scratch.file(data, ext: type.preferredFilenameExtension ?? "img")
        let reference = try #require(TestImages.pixel(of: input, x: 150, y: 100, in: TestImages.sRGB), "the source drawn into sRGB")
        let unconverted = [77, 179, 77]
        try #require(zip(reference, unconverted).contains { abs($0 - $1) > 20 }, "the conversion moves this colour (\(reference)), so the test can fail")

        let prepared = try await scratch.preparer.prepare(input)
        let problem = ColorTags.notSRGB(prepared.fileURL)
        #expect(problem == nil, "\(problem ?? "")")
        let output = try #require(TestImages.pixel(of: prepared.fileURL, x: 150, y: 100), "the output's stored values")
        #expect(zip(output, reference).allSatisfy { abs($0 - $1) <= 4 }, "output \(output), sRGB reference \(reference)")
    }

    @Test func theTagReaderSeesWhatImageIOWrote() throws {
        // Untagged output would make the colour tests pass for nothing: the reader must see a JPEG's profile.
        let p3 = try #require(CGColorSpace(name: CGColorSpace.displayP3))
        let jpeg = try #require(TestImages.encode([TestImages.saturated(width: 32, height: 32, space: p3)], type: .jpeg))
        guard case .icc(let profile)? = ColorTags.embedded(in: jpeg) else {
            Issue.record("no ICC profile found in a Display P3 JPEG")
            return
        }
        #expect(ColorTags.description(ofICC: profile)?.contains("P3") == true, "\(ColorTags.description(ofICC: profile) ?? "no description")")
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
        #expect((TestImages.properties(of: prepared.fileURL)[kCGImagePropertyHasAlpha] as? NSNumber)?.boolValue == true, "the transparency is kept")
    }

    /// An opaque PNG is redrawn without alpha: the output's IHDR colour type is 2 (RGB), not 6 (RGBA).
    @Test func anOpaquePNGComesOutWithoutAlpha() async throws {
        let scratch = Scratch()
        let png = try #require(TestImages.encode([TestImages.marked(width: 300, height: 200)], type: .png))
        let prepared = try await scratch.preparer.prepare(try scratch.file(png, ext: "png"))
        #expect(prepared.contentType == "image/png")
        let bytes = [UInt8](try Data(contentsOf: prepared.fileURL))
        // Signature (8), IHDR length (4) and type (4), width (4), height (4), bit depth (1): the colour type is byte 25.
        try #require(bytes.count > 25 && bytes[12..<16].elementsEqual("IHDR".utf8), "the first chunk is IHDR")
        #expect(bytes[25] == 2, "IHDR colour type \(bytes[25])")
        #expect((TestImages.properties(of: prepared.fileURL)[kCGImagePropertyHasAlpha] as? NSNumber)?.boolValue != true)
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

    @Test func aHEICWithAlphaBecomesPNG() async throws {
        let scratch = Scratch()
        guard let heic = TestImages.encode([TestImages.marked(width: 400, height: 300, alpha: true)], type: .heic) else {
            recordMissingHEICEncoder()
            return
        }
        let input = try scratch.file(heic, ext: "heic")
        try #require((TestImages.properties(of: input)[kCGImagePropertyHasAlpha] as? NSNumber)?.boolValue == true, "ImageIO wrote the HEIC with alpha")
        let prepared = try await scratch.preparer.prepare(input)
        #expect(prepared.contentType == "image/png")
        #expect(prepared.fileName.hasSuffix(".png"))
        #expect((TestImages.properties(of: prepared.fileURL)[kCGImagePropertyHasAlpha] as? NSNumber)?.boolValue == true)
    }

    @Test func aMultiImageHEICIsPreparedFromItsPrimaryImage() async throws {
        let scratch = Scratch()
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data as CFMutableData, UTType.heic.identifier as CFString, 2, nil) else {
            recordMissingHEICEncoder()
            return
        }
        // Index 0 is red; the primary, index 1, is blue. The key marks the image it is added with.
        let red = TestImages.solid(width: 200, height: 100, space: TestImages.sRGB, components: [1, 0, 0])
        let blue = TestImages.solid(width: 400, height: 300, space: TestImages.sRGB, components: [0, 0, 1])
        CGImageDestinationAddImage(destination, red, nil)
        CGImageDestinationAddImage(destination, blue, [kCGImagePropertyPrimaryImage: true] as CFDictionary)
        try #require(CGImageDestinationFinalize(destination), "ImageIO wrote the HEIC")
        let input = try scratch.file(data as Data, ext: "heic")
        let source = try #require(CGImageSourceCreateWithURL(input as CFURL, nil))
        guard CGImageSourceGetCount(source) == 2, CGImageSourceGetPrimaryImageIndex(source) == 1 else {
            recordUnwrittenPrimaryIndex(frames: CGImageSourceGetCount(source), primary: CGImageSourceGetPrimaryImageIndex(source))
            return
        }
        let prepared = try await scratch.preparer.prepare(input)
        // Not the size: ImageIO caps a thumbnail of a later HEIC image at the first image's dimensions (200×150 here).
        let pixel = try #require(TestImages.pixel(of: prepared.fileURL, x: 10, y: 10, in: TestImages.sRGB))
        #expect(pixel[2] > 200 && pixel[0] < 60 && pixel[1] < 60, "the primary image's pixels, not index 0's: \(pixel)")
    }

    /// Sync, so the synchronous `withKnownIssue` is the one called.
    private func recordUnwrittenPrimaryIndex(frames: Int, primary: Int) {
        withKnownIssue("ImageIO did not write the primary index, so the primary image is not exercised") {
            Issue.record("frames \(frames), primary index \(primary)")
        }
    }

    /// Sync, so the synchronous `withKnownIssue` is the one called.
    private func recordMissingHEICEncoder() {
        withKnownIssue("ImageIO cannot encode HEIC in this simulator, so the HEIC path is not exercised") {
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

    /// What the composer checks when a photo is added: the types `prepare` takes, from the bytes.
    @Test func theAddTimeTypeCheckMatchesWhatPrepareTakes() async throws {
        let scratch = Scratch()
        for (type, supported) in [(UTType.jpeg, true), (.png, true), (.gif, true), (.tiff, false), (.bmp, false)] {
            let data = try #require(TestImages.encode([TestImages.marked(width: 16, height: 16)], type: type))
            let url = try scratch.file(data, ext: type.preferredFilenameExtension ?? "img")
            #expect(await ImagePreparer.isSupportedInput(url) == supported, "\(type.identifier)")
        }
        let text = try scratch.file(Data("not an image".utf8), ext: "bin")
        #expect(await ImagePreparer.isSupportedInput(text) == false, "not an image")
    }

    @Test func theAddTimeTypeCheckTakesHEIC() async throws {
        let scratch = Scratch()
        guard let heic = TestImages.encode([TestImages.marked(width: 16, height: 16)], type: .heic) else {
            recordMissingHEICEncoder()
            return
        }
        let url = try scratch.file(heic, ext: "heic")
        #expect(await ImagePreparer.isSupportedInput(url))
    }

    @Test(.enabled(if: TestImages.canEncode(.webP), "ImageIO cannot encode WebP here, so no animated WebP can be made"))
    func theAddTimeTypeCheckRefusesAnAnimatedWebP() async throws {
        let scratch = Scratch()
        let animated = try #require(TestImages.encode([TestImages.marked(width: 16, height: 16), TestImages.marked(width: 16, height: 16, alpha: true)], type: .webP))
        let url = try scratch.file(animated, ext: "webp")
        try #require(TestImages.frameCount(of: url) > 1, "ImageIO wrote more than one frame")
        #expect(await ImagePreparer.isSupportedInput(url) == false)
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
