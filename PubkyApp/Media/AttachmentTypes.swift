import Foundation
import UniformTypeIdentifiers

/// The file types a post can carry, as iOS names them: the types `pubky-app-specs` accepts (its `VALID_MIME_TYPES`,
/// which the web's file input offers) that an iOS file can have. Matching is by exact `UTType`, never by conformance
/// (`.md`, `.swift` and `.csv` conform to `public.plain-text`, and the web refuses them) and never by
/// `preferredMIMEType` (iOS says `audio/vnd.wave` for a WAV, `text/javascript` for JavaScript and `application/xml` for
/// XML, none of which specs takes). The MIME string is the one browsers send. Pure: no IO.
enum AttachmentTypes {
    enum Category: Equatable, Sendable {
        /// JPEG, PNG, GIF or WebP: `ImagePreparer` re-encodes it at publish.
        case image
        /// Uploaded byte for byte with this specs MIME type.
        case file(mimeType: String)
    }

    /// Specs order (the web's "Supported:" order). Images are rows too, so the list and the importer come from one
    /// place. Left out: `application/octet-stream`, `application/x-www-form-urlencoded` and `multipart/form-data` (no
    /// file type on iOS maps to them; `UTType(mimeType: "application/octet-stream")` is `public.data`, which would
    /// admit everything), `application/xml` (the XML row uses `text/xml`) and `image/svg+xml`. QuickTime, M4V, M4A, HEIC
    /// and Markdown are not specs types, so they are refused, as on the web.
    static let rows: [(type: UTType, mimeType: String)] = [
        (.javaScript, "application/javascript"),
        (.json, "application/json"),
        (.pdf, "application/pdf"),
        (.zip, "application/zip"),
        (.mp3, "audio/mpeg"),
        (.wav, "audio/wav"),
        (.gif, "image/gif"),
        (.jpeg, "image/jpeg"),
        (.png, "image/png"),
        (.webP, "image/webp"),
        // No static constant; system-declared, the type of the extension `css`.
        (UTType(importedAs: "public.css"), "text/css"),
        (.html, "text/html"),
        (.plainText, "text/plain"),
        // `public.xml`: browsers send `text/xml`.
        (.xml, "text/xml"),
        (.mpeg4Movie, "video/mp4"),
        // `public.mpeg`: `.mpg` and `.mpeg`.
        (.mpeg, "video/mpeg"),
    ]

    /// `rows`, images only when files are off.
    static func rows(acceptsFiles: Bool) -> [(type: UTType, mimeType: String)] {
        acceptsFiles ? rows : rows.filter { $0.mimeType.hasPrefix("image/") }
    }

    /// The category of a file by its name's extension (case-insensitive), or nil.
    static func category(ofFileNamed name: String, acceptsFiles: Bool = FeatureFlags.postFileAttachments) -> Category? {
        guard let dot = name.lastIndex(of: "."), name.index(after: dot) < name.endIndex,
              let type = UTType(filenameExtension: name[name.index(after: dot)...].lowercased()),
              let row = rows(acceptsFiles: acceptsFiles).first(where: { $0.type == type })
        else { return nil }
        return row.mimeType.hasPrefix("image/") ? .image : .file(mimeType: row.mimeType)
    }

    /// What `fileImporter` offers.
    static func importableTypes(acceptsFiles: Bool = FeatureFlags.postFileAttachments) -> [UTType] {
        rows(acceptsFiles: acceptsFiles).map(\.type)
    }

    /// The subtypes of `rows(acceptsFiles:)` joined by ", " (web `POST_SUPPORTED_FILE_TYPES` format), duplicates
    /// included: "javascript, json, pdf, zip, mpeg, wav, gif, jpeg, png, webp, css, html, plain, xml, mp4, mpeg" with
    /// files on, "gif, jpeg, png, webp" with files off.
    static func supportedList(acceptsFiles: Bool = FeatureFlags.postFileAttachments) -> String {
        rows(acceptsFiles: acceptsFiles)
            .map { $0.mimeType.split(separator: "/").last.map(String.init) ?? $0.mimeType }
            .joined(separator: ", ")
    }

    /// Web `ATTACHMENT_MAX_OTHER_SIZE` (specs `maxFileSizeBytes`).
    static let maxFileBytes: Int = ComposeRules.specsLimit("maxFileSizeBytes") ?? 100 * 1024 * 1024

    /// Web `MAX_OTHER_SIZE_LABEL`: "100MB".
    static var maxFileSizeLabel: String { "\(Int((Double(maxFileBytes) / 1_048_576).rounded()))MB" }

    /// Web `FILE_HEADER_BYTES_LENGTH`: how much of a file `isUnsanitizableImage` looks at.
    static let headerLength = 512

    /// The web's magic-byte sniff (`stripImageMetadata.ts`) for the two image types it sanitizes and iOS cannot: WebP
    /// (`RIFF`, 4 bytes, `WEBP`; asked only after `ImagePreparer.isSupportedInput` said no, so an animated one) and SVG
    /// (UTF-8, leading BOM and whitespace dropped, lower-cased: starts with `<svg`, or with `<?xml` and contains `<svg`).
    static func isUnsanitizableImage(header: Data) -> Bool {
        let bytes = [UInt8](header.prefix(12))
        if bytes.count == 12, bytes[0..<4] == [0x52, 0x49, 0x46, 0x46], bytes[8..<12] == [0x57, 0x45, 0x42, 0x50] {
            return true
        }
        let scalars = String(decoding: header, as: UTF8.self).unicodeScalars
        let text = String(scalars.drop(while: { $0 == "\u{FEFF}" || $0.properties.isWhitespace })).lowercased()
        return text.hasPrefix("<svg") || (text.hasPrefix("<?xml") && text.contains("<svg"))
    }
}
