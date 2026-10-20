import Foundation

/// The web's Terms of Service and Privacy Policy (its `DialogTerms` and `DialogPrivacy`), bundled as the Markdown that
/// `scripts/import-legal-texts.py` writes from their JSX (architecture.md, "Terms of Service and Privacy Policy").
enum LegalDocument: String, CaseIterable, Identifiable, Sendable {
    case terms
    case privacy

    var id: String { rawValue }

    /// The scheme of the in-app links to the texts. No URL type claims it, so such a link never leaves the app.
    static let scheme = "pubky-legal"

    /// The in-app link that opens this text from a `Text` with Markdown (`legalLinks()`): `pubky-legal://terms`,
    /// `pubky-legal://privacy`.
    var url: URL { URL(string: "\(Self.scheme)://\(rawValue)")! }

    /// The text an in-app link opens; nil for any other URL.
    init?(url: URL) {
        guard url.scheme?.lowercased() == Self.scheme,
              let host = url.host(percentEncoded: false)?.lowercased(),
              url.path(percentEncoded: false).isEmpty, url.query == nil, url.fragment == nil,
              let document = LegalDocument(rawValue: host)
        else { return nil }
        self = document
    }

    /// The bundled Markdown file, `<name>.md`.
    var resourceName: String {
        switch self {
        case .terms: return "terms-of-service"
        case .privacy: return "privacy-policy"
        }
    }

    /// The Markdown as bundled, its import comment included; nil when the file is missing.
    func markdown(in bundle: Bundle = .main) -> String? {
        guard let url = bundle.url(forResource: resourceName, withExtension: "md") else { return nil }
        return try? String(contentsOf: url, encoding: .utf8)
    }

    /// The text as the reader shows it, parsed the first time it is asked for.
    var text: LegalText {
        switch self {
        case .terms: return Self.termsText
        case .privacy: return Self.privacyText
        }
    }

    private static let termsText = LegalText(markdown: LegalDocument.terms.markdown() ?? "")
    private static let privacyText = LegalText(markdown: LegalDocument.privacy.markdown() ?? "")
}

/// A legal text in blocks: the web dialog's title, then the headings, paragraphs and list items under it, with the bold,
/// italics and links Foundation's Markdown parser reads. Nothing is enriched: these are the app's own texts.
struct LegalText: Sendable {
    /// A block, and whether it is a list item right after another, which the web's list draws without a gap.
    struct Row: Identifiable, Sendable {
        let item: MarkdownBlockItem
        let continuesList: Bool
        var id: String { item.id }
    }

    let title: String
    let rows: [Row]

    init(markdown: String) {
        // The first line names the web file and the revision it was imported from: not part of the text.
        let body = markdown.hasPrefix("<!--") ? String(markdown.drop { $0 != "\n" }) : markdown
        var items = MarkdownBlockParser.identify(MarkdownBlockParser.blocks(from: body) { $0 } ?? [])
        if case .heading(1, let title)? = items.first?.block {
            self.title = String(title.characters)
            items.removeFirst()
        } else {
            self.title = ""
        }
        rows = items.indices.map { index in
            let isListItem = { (block: MarkdownBlock) in if case .listItem = block { return true } else { return false } }
            return Row(item: items[index], continuesList: index > 0 && isListItem(items[index].block) && isListItem(items[index - 1].block))
        }
    }
}
