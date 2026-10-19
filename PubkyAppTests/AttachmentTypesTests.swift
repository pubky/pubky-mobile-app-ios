import Foundation
import PubkyAppSpecsKit
import Testing
import UniformTypeIdentifiers
@testable import PubkyApp

/// File names and the category the table gives each, spelled out with their type so the compiler need not infer them.
private let categoryCases: [(String, AttachmentTypes.Category)] = [
    ("Report.pdf", .file(mimeType: "application/pdf")),
    ("REPORT.PDF", .file(mimeType: "application/pdf")),
    ("voice.wav", .file(mimeType: "audio/wav")),
    ("app.js", .file(mimeType: "application/javascript")),
    ("data.xml", .file(mimeType: "text/xml")),
    ("old.htm", .file(mimeType: "text/html")),
    ("page.html", .file(mimeType: "text/html")),
    ("notes.txt", .file(mimeType: "text/plain")),
    ("style.css", .file(mimeType: "text/css")),
    ("clip.mp4", .file(mimeType: "video/mp4")),
    ("clip.mpg", .file(mimeType: "video/mpeg")),
    ("clip.mpeg", .file(mimeType: "video/mpeg")),
    ("song.mp3", .file(mimeType: "audio/mpeg")),
    ("bundle.zip", .file(mimeType: "application/zip")),
    ("data.json", .file(mimeType: "application/json")),
    ("photo.jpg", .image),
    ("photo.png", .image),
    ("anim.gif", .image),
    ("still.webp", .image),
]

/// Headers `isUnsanitizableImage` is asked about, and its answer.
private let sniffCases: [(String, Data, Bool)] = [
    ("a WebP", Data("RIFF".utf8) + Data([0, 0, 0, 0]) + Data("WEBPVP8X".utf8), true),
    ("an SVG", Data(#"<svg xmlns="http://www.w3.org/2000/svg"/>"#.utf8), true),
    ("an SVG after a BOM and spaces", Data([0xEF, 0xBB, 0xBF]) + Data("  <SVG ".utf8), true),
    ("an SVG after an XML declaration", Data("<?xml version=\"1.0\"?>\n<svg width=\"1\"/>".utf8), true),
    ("an XML file", Data("<?xml version=\"1.0\"?><note/>".utf8), false),
    ("a PDF", Data("%PDF-1.7".utf8), false),
    ("a WAV, which is RIFF too", Data("RIFF".utf8) + Data([0, 0, 0, 0]) + Data("WAVEfmt ".utf8), false),
    ("nothing", Data(), false),
]

/// The type table, which names what a post can carry the way pubky-app-specs and the web do.
struct AttachmentTypesTests {
    private static let blobURI = blobUri(author: SDKFixtures.pubky, blobId: "F9YN1FRPBR0WHXM88VKZAQ49ER")

    @Test func theTableIsTheSpecsListInItsOrder() {
        let specs: [String] = [
            "application/javascript", "application/json", "application/pdf", "application/zip",
            "audio/mpeg", "audio/wav",
            "image/gif", "image/jpeg", "image/png", "image/webp",
            "text/css", "text/html", "text/plain", "text/xml",
            "video/mp4", "video/mpeg",
        ]
        #expect(AttachmentTypes.rows.map(\.mimeType) == specs)
    }

    @Test func everyMIMETypeIsOneSpecsAccepts() {
        for row in AttachmentTypes.rows {
            do {
                _ = try createFile(author: SDKFixtures.pubky, name: "a", src: Self.blobURI, contentType: row.mimeType, size: 1)
            } catch {
                Issue.record("specs refused \(row.mimeType): \(error)")
            }
        }
    }

    /// The names iOS gives these types are not specs types: a table built from `preferredMIMEType` would not post.
    @Test(arguments: [
        "audio/vnd.wave", "text/javascript", "video/quicktime", "image/heic", "video/x-m4v", "audio/x-m4a", "text/markdown",
    ])
    func theNamesIOSGivesAreOnesSpecsRefuses(mimeType: String) {
        #expect(throws: SpecsError.self) {
            try createFile(author: SDKFixtures.pubky, name: "a", src: Self.blobURI, contentType: mimeType, size: 1)
        }
    }

    @Test(arguments: categoryCases)
    func filesAreMatchedOnTheirExactType(name: String, category: AttachmentTypes.Category) {
        #expect(AttachmentTypes.category(ofFileNamed: name, acceptsFiles: true) == category)
    }

    /// Types that conform to a table type, or that iOS has and specs does not, are refused: `.md`, `.swift` and `.csv`
    /// conform to plain text, and a QuickTime movie conforms to a movie.
    @Test(arguments: ["notes.md", "main.swift", "table.csv", "memo.m4a", "clip.mov", "clip.m4v", "photo.heic", "drawing.svg", "blob.bin", "noextension", "archive.tar.gz", "trailing."])
    func otherTypesAreNotMatched(name: String) {
        #expect(AttachmentTypes.category(ofFileNamed: name, acceptsFiles: true) == nil)
    }

    @Test func withFilesOffOnlyImagesMatch() {
        #expect(AttachmentTypes.category(ofFileNamed: "Report.pdf", acceptsFiles: false) == nil)
        #expect(AttachmentTypes.category(ofFileNamed: "clip.mp4", acceptsFiles: false) == nil)
        #expect(AttachmentTypes.category(ofFileNamed: "photo.jpg", acceptsFiles: false) == .image)
    }

    @Test func theSupportedListIsTheWebsFormat() {
        #expect(AttachmentTypes.supportedList(acceptsFiles: true) == "javascript, json, pdf, zip, mpeg, wav, gif, jpeg, png, webp, css, html, plain, xml, mp4, mpeg")
        #expect(AttachmentTypes.supportedList(acceptsFiles: false) == "gif, jpeg, png, webp")
    }

    @Test func theImporterOffersTheTableTypes() throws {
        let css = try #require(UTType(filenameExtension: "css"))
        let all: [UTType] = [.javaScript, .json, .pdf, .zip, .mp3, .wav, .gif, .jpeg, .png, .webP, css, .html, .plainText, .xml, .mpeg4Movie, .mpeg]
        let images: [UTType] = [.gif, .jpeg, .png, .webP]
        #expect(AttachmentTypes.importableTypes(acceptsFiles: true) == all)
        #expect(AttachmentTypes.importableTypes(acceptsFiles: false) == images)
    }

    @Test func theFileLimitIsSpecs100MB() {
        #expect(AttachmentTypes.maxFileBytes == 104_857_600)
        #expect(AttachmentTypes.maxFileSizeLabel == "100MB")
    }

    /// The two image types the web sanitizes and iOS cannot, found by their first bytes whatever the file is named.
    @Test(arguments: sniffCases)
    func theWebsSniffFindsWebPAndSVG(label: String, header: Data, expected: Bool) {
        #expect(AttachmentTypes.isUnsanitizableImage(header: header) == expected, "\(label)")
    }
}
