import SwiftUI
import UIKit

extension AccessibilityID {
    static func legalDocument(_ document: LegalDocument) -> String { "screen.legal.\(document.rawValue)" }
    static let legalClose = "legal.close"
    static let settingsTerms = "settings.legal.terms"
    static let settingsPrivacy = "settings.legal.privacy"
}

/// The web's `DialogTerms` / `DialogPrivacy` as a sheet: the dialog's title with Close, then the text, which scrolls. An
/// email address opens Mail; a web link goes to `openWebLink`, which the presenter opens through the app's `openURL`
/// once the sheet is gone (`legalDocumentSheet`).
struct LegalDocumentView: View {
    let document: LegalDocument
    let openWebLink: (URL) -> Void

    @Environment(\.dismiss) private var dismiss
    /// The web's `ml-6` per list level, which holds the disc: it grows with the text.
    @ScaledMetric(relativeTo: .body) private var listIndent: CGFloat = 24
    /// `PubkyFont.body`'s size at the reader's text size, for the slanted italics.
    @ScaledMetric(relativeTo: .body) private var bodySize: CGFloat = 16

    var body: some View {
        let text = document.text
        VStack(alignment: .leading, spacing: 0) {
            header(text.title)
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    ForEach(text.rows) { row in
                        block(row.item.block)
                            .padding(.top, row.id == text.rows.first?.id ? 0 : row.continuesList ? Spacing.s1 : Spacing.s4)
                    }
                }
                .padding(.horizontal, Spacing.s4)
                .padding(.top, Spacing.s2)
                .padding(.bottom, Spacing.s8)
            }
            .environment(\.openURL, OpenURLAction { url in
                // The app-wide `openURL` lets only web links through, and the web never asks before an email address
                // (`shouldBypassLinkConfirmation`): Mail opens straight away, as from a profile's Links section.
                if url.scheme?.lowercased() == "mailto" {
                    UIApplication.shared.open(url)
                } else {
                    openWebLink(url)
                }
                return .handled
            })
        }
        .background(Color.baseBackground)
        .presentationDetents([.large])
        .presentationBackground(Color.baseBackground)
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.legalDocument(document))
    }

    /// Web `DialogHeader`: the title (`text-xl` bold) and the dialog's close button.
    private func header(_ title: String) -> some View {
        HStack {
            Text(title)
                .font(.custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3))
                .foregroundStyle(Color.baseForeground)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            Spacer(minLength: Spacing.s3)
            Button {
                dismiss()
            } label: {
                Image(.iconX)
                    .resizable()
                    .frame(width: 20, height: 20)
                    .foregroundStyle(Color.baseForeground)
                    .frame(width: 44, height: 44)
                    .contentShape(Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Close")
            .accessibilityIdentifier(AccessibilityID.legalClose)
        }
        .padding(.leading, Spacing.s4)
        .padding(.trailing, Spacing.s2)
        .padding(.top, Spacing.s3)
        .padding(.bottom, Spacing.s2)
    }

    /// Every block in the dialog's type, `text-base` in the muted colour, as the web draws headings too; they carry the
    /// header trait, so VoiceOver can move between sections. The import writes no quotes, code, images or rules.
    @ViewBuilder
    private func block(_ block: MarkdownBlock) -> some View {
        switch block {
        case .heading(_, let text):
            line(text)
                .accessibilityAddTraits(.isHeader)
        case .paragraph(let text):
            line(text)
        case .listItem(_, let depth, let text):
            HStack(alignment: .firstTextBaseline, spacing: 0) {
                Text(verbatim: "•")
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseMutedForeground)
                    .frame(width: listIndent)
                    .accessibilityHidden(true)
                line(text)
            }
            .padding(.leading, CGFloat(max(0, depth - 1)) * listIndent)
        case .quote, .code, .image, .rule:
            EmptyView()
        }
    }

    private func line(_ text: AttributedString) -> some View {
        Text(slantingItalics(text))
            .font(PubkyFont.body)
            .foregroundStyle(Color.baseMutedForeground)
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
            .textSelection(.enabled)
    }

    /// The web's italic paragraphs (each section's introduction, "in italicised text", as the Terms say). Inter Tight
    /// has no italic face, in the app or on the web (next/font loads the normal style only), so the browser slants the
    /// regular face by 14 degrees; this does the same.
    private func slantingItalics(_ text: AttributedString) -> AttributedString {
        var text = text
        for run in text.runs {
            guard var intent = run.inlinePresentationIntent, intent.contains(.emphasized) else { continue }
            let bold = intent.contains(.stronglyEmphasized)
            intent.remove([.emphasized, .stronglyEmphasized])
            text[run.range].inlinePresentationIntent = intent
            let face = UIFontDescriptor(name: bold ? PubkyFont.Family.bold : PubkyFont.Family.regular, size: bodySize)
                .withMatrix(CGAffineTransform(a: 1, b: 0, c: tan(14 * .pi / 180), d: 1, tx: 0, ty: 0))
            text[run.range].font = Font(UIFont(descriptor: face, size: bodySize) as CTFont)
        }
        return text
    }
}

extension View {
    /// `document`'s text in a sheet while it is set. A web link in it closes the sheet and then goes to the `openURL`
    /// around this view, so "Leave Pubky?" asks while that setting is on. The question belongs to the shell, under the
    /// sheet, and SwiftUI would take the sheet down to show it anyway; closing it first keeps the order the app's own, as
    /// Report post's Copyright Infringement does.
    func legalDocumentSheet(_ document: Binding<LegalDocument?>) -> some View {
        modifier(LegalDocumentPresentation(document: document))
    }

    /// The in-app links to the legal texts (`LegalDocument.url`) in this view's `Text`s open their sheet; every other link
    /// goes on to the `openURL` around this view.
    func legalLinks() -> some View {
        modifier(LegalLinks())
    }
}

private struct LegalDocumentPresentation: ViewModifier {
    @Binding var document: LegalDocument?

    @Environment(\.openURL) private var openURL
    /// The web link the sheet was closed for.
    @State private var pendingURL: URL?

    func body(content: Content) -> some View {
        content.sheet(item: $document, onDismiss: openPending) { document in
            LegalDocumentView(document: document) { url in
                pendingURL = url
                self.document = nil
            }
        }
    }

    private func openPending() {
        guard let url = pendingURL else { return }
        pendingURL = nil
        openURL(url)
    }
}

private struct LegalLinks: ViewModifier {
    @Environment(\.openURL) private var openURL
    @State private var document: LegalDocument?

    func body(content: Content) -> some View {
        content
            .environment(\.openURL, OpenURLAction { url in
                if let document = LegalDocument(url: url) {
                    self.document = document
                } else {
                    openURL(url)
                }
                return .handled
            })
            .legalDocumentSheet($document)
    }
}
