import Foundation

/// The web's Terms of Service and Privacy Policy, pubky.app's public pages, which the app opens in Apple's in-app browser
/// (`legalDocumentSheet`, architecture.md, "Terms of Service and Privacy Policy").
enum LegalDocument: String, CaseIterable, Identifiable, Sendable {
    case terms
    case privacy

    var id: String { rawValue }

    /// The page on the web app at `webURL`: `https://pubky.app/terms-of-use` and `https://pubky.app/privacy-policy` in
    /// production.
    func pageURL(webURL: URL = AppConfiguration.production.webURL) -> URL {
        webURL.appending(path: path)
    }

    private var path: String {
        switch self {
        case .terms: return "terms-of-use"
        case .privacy: return "privacy-policy"
        }
    }

    /// The scheme of the in-app links to the pages. No URL type claims it, so such a link never leaves the app.
    static let scheme = "pubky-legal"

    /// The in-app link that opens this page from a `Text` with Markdown (`legalLinks()`): `pubky-legal://terms`,
    /// `pubky-legal://privacy`.
    var link: URL { URL(string: "\(Self.scheme)://\(rawValue)")! }

    /// The page an in-app link opens; nil for any other URL.
    init?(link: URL) {
        guard link.scheme?.lowercased() == Self.scheme,
              let host = link.host(percentEncoded: false)?.lowercased(),
              link.path(percentEncoded: false).isEmpty, link.query == nil, link.fragment == nil,
              let document = LegalDocument(rawValue: host)
        else { return nil }
        self = document
    }
}
