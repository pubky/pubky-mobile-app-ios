import SafariServices
import SwiftUI

extension AccessibilityID {
    static func legalDocument(_ document: LegalDocument) -> String { "screen.legal.\(document.rawValue)" }
    static let settingsTerms = "settings.legal.terms"
    static let settingsPrivacy = "settings.legal.privacy"
}

extension View {
    /// `document`'s page on pubky.app in Apple's in-app browser, as a sheet, while it is set; its Done closes it. The
    /// reader never leaves the app, so nothing asks "Leave Pubky?".
    func legalDocumentSheet(_ document: Binding<LegalDocument?>) -> some View {
        sheet(item: document) { document in
            SafariView(url: document.pageURL())
                .ignoresSafeArea()
                .accessibilityIdentifier(AccessibilityID.legalDocument(document))
        }
    }

    /// The in-app links to the pages (`LegalDocument.link`) in this view's `Text`s open their sheet; every other link goes
    /// on to the `openURL` around this view.
    func legalLinks() -> some View {
        modifier(LegalLinks())
    }
}

/// `SFSafariViewController`, Apple's in-app browser with its Done button, for a sheet. `url` must be a web link.
struct SafariView: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> SFSafariViewController {
        SFSafariViewController(url: url)
    }

    func updateUIViewController(_ controller: SFSafariViewController, context: Context) {}
}

private struct LegalLinks: ViewModifier {
    @Environment(\.openURL) private var openURL
    @State private var document: LegalDocument?

    func body(content: Content) -> some View {
        content
            .environment(\.openURL, OpenURLAction { url in
                if let document = LegalDocument(link: url) {
                    self.document = document
                } else {
                    openURL(url)
                }
                return .handled
            })
            .legalDocumentSheet($document)
    }
}
