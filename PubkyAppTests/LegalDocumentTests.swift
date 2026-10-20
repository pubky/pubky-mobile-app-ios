import Foundation
import Testing
@testable import PubkyApp

/// The web's Terms of Service and Privacy Policy as the app bundles them (`scripts/import-legal-texts.py` from
/// `DialogTerms` and `DialogPrivacy`), and the in-app links that open them.
struct LegalDocumentTests {
    /// Each block's text, as the reader shows it.
    private func lines(_ document: LegalDocument) -> [String] {
        document.text.rows.map { row in
            switch row.item.block {
            case .heading(_, let text), .paragraph(let text), .listItem(_, _, let text), .quote(let text):
                return String(text.characters)
            case .code(let code):
                return code
            case .image, .rule:
                return ""
            }
        }
    }

    /// Each link's text and destination (a text linked twice goes to the same place).
    private func links(_ document: LegalDocument) -> [String: URL] {
        var links: [String: URL] = [:]
        for row in document.text.rows {
            let text: AttributedString
            switch row.item.block {
            case .heading(_, let block), .paragraph(let block), .listItem(_, _, let block): text = block
            default: continue
            }
            for run in text.runs {
                if let link = run.link { links[String(text[run.range].characters)] = link }
            }
        }
        return links
    }

    // MARK: Bundled

    @Test(arguments: LegalDocument.allCases)
    func theTextIsInTheAppBundle(_ document: LegalDocument) throws {
        let app = try #require(Bundle(identifier: "app.pubky.ios"), "the tests run hosted in the app")
        let markdown = try #require(document.markdown(in: app), "\(document.resourceName).md is an app resource")
        // The comment line names the web file and the revision it was read at.
        let comment = try #require(markdown.split(separator: "\n").first)
        #expect(comment.hasPrefix("<!-- Imported from pubky-app src/components/organisms/"))
        #expect(comment.contains(try Regex(" at [0-9a-f]{7} ")))
        #expect(!document.text.rows.isEmpty)
    }

    @Test func eachStartsWithTheWebsTitleAndEffectiveDate() {
        #expect(LegalDocument.terms.text.title == "Terms of Service")
        #expect(lines(.terms).prefix(2) == ["TERMS AND CONDITIONS", "Effective Date: January 29, 2026"])
        #expect(LegalDocument.privacy.text.title == "Privacy Policy")
        #expect(lines(.privacy).first == "Effective Date: January 29, 2026")
    }

    // MARK: Word for word

    @Test func theTermsReadAsTheWebsDialog() {
        let text = lines(.terms).joined(separator: "\n")
        #expect(text.contains("If you have any doubt over the meaning of these Terms, please contact us at info@synonym.to before you use the Platform."))
        #expect(text.contains("between you (referred to as “you”, “your”, or “User”) and Synonym Software, S.A. de C.V., a company operating under the laws of the Republic of El Salvador"))
        #expect(text.contains("To report any violation of our Terms, please email report@synonym.to. Please use the word “Complaint” in the subject line"))
        #expect(text.contains("JURY TRIAL WAIVER:\nTO THE FULLEST EXTENT PERMITTED BY APPLICABLE LAW"))
        #expect(lines(.terms).last == "You acknowledge and agree that we shall not be liable to you or any third-party for any termination or suspension of your access to the Platform.")
    }

    @Test func thePrivacyPolicyReadsAsTheWebsDialog() {
        let text = lines(.privacy).joined(separator: "\n")
        #expect(text.contains("This Privacy Policy (“Policy“) describes how Synonym Software, S.A. de C.V. treats personal information"))
        #expect(text.contains("Your phone number (stored in hashed form)"))
        #expect(text.contains("Please mark your inquiries “COPPA Information Request.”"))
        #expect(text.contains("or wish to update your information, please feel free to contact us at privacy@synonym.to."))
        #expect(lines(.privacy).last == "From time to time, we may change our Policy. We will notify you of any material changes to our Policy as required by law. We will also post an updated copy on our Platform. Please check our Platform periodically for updates.")
    }

    @Test(arguments: LegalDocument.allCases)
    func noMarkdownIsLeftInTheText(_ document: LegalDocument) {
        for line in lines(document) {
            #expect(!line.contains("**") && !line.contains("](") && !line.contains("\\") && !line.hasPrefix("#") && !line.hasPrefix("- "), "\(line.prefix(60))")
        }
        // Only what the web's dialogs have: headings, paragraphs and list items.
        for row in document.text.rows {
            switch row.item.block {
            case .heading, .paragraph, .listItem: continue
            default: Issue.record("an unexpected block: \(row.item.id)")
            }
        }
    }

    @Test func theLinksAreTheWebs() {
        let terms = links(.terms)
        #expect(terms["info@synonym.to"] == URL(string: "mailto:info@synonym.to"))
        #expect(terms["report@synonym.to"] == URL(string: "mailto:report@synonym.to"))
        #expect(terms["Takedown Notice"] == URL(string: "https://pubky.app/copyright"))
        #expect(terms["Counter Notification"] == URL(string: "https://pubky.app/copyright"))
        // The web's Privacy Policy links go to its Privacy and Safety settings, the page its `PRIVACY_URL` names.
        #expect(terms["https://pubky.app/privacy"] == URL(string: "https://pubky.app/settings/privacy-safety"))
        let privacy = links(.privacy)
        #expect(privacy["privacy@synonym.to"] == URL(string: "mailto:privacy@synonym.to"))
        #expect(privacy["here"] == URL(string: "https://www.consumer.ftc.gov/articles/0031-protecting-your-childs-privacy-online"))
        #expect(privacy["click here"] == URL(string: "https://www.networkadvertising.org/understanding-online-advertising/what-are-my-options"))
    }

    @Test func headingsBoldAndListsAreKept() throws {
        let terms = LegalDocument.terms.text.rows.map(\.item.block)
        #expect(terms.contains { if case .heading(2, let text) = $0 { return String(text.characters) == "INTRODUCTION" } else { return false } })
        // "Content that:" holds the web's nested list.
        #expect(terms.contains { if case .listItem(nil, 2, let text) = $0 { return String(text.characters) == "Promotes, supports, or incites violence or unlawful acts;" } else { return false } })
        let complaint = try #require(terms.compactMap { block -> AttributedString? in
            if case .paragraph(let text) = block, String(text.characters).hasPrefix("To report any violation") { return text } else { return nil }
        }.first)
        let bold = complaint.runs.filter { $0.inlinePresentationIntent?.contains(.stronglyEmphasized) == true }.map { String(complaint[$0.range].characters) }
        #expect(bold == ["Complaint"])
        // The web's sub-headings of "Choices regarding your information".
        let privacy = LegalDocument.privacy.text.rows.map(\.item.block)
        #expect(privacy.contains { if case .heading(3, let text) = $0 { return String(text.characters) == "SMS Messages:" } else { return false } })
    }

    @Test func aListItemAfterAnotherContinuesTheList() {
        let rows = LegalDocument.privacy.text.rows
        let first = rows.firstIndex { if case .listItem = $0.item.block { return true } else { return false } }
        guard let first else { Issue.record("no list"); return }
        #expect(!rows[first].continuesList)
        #expect(rows[first + 1].continuesList)
    }

    // MARK: In-app links

    @Test(arguments: LegalDocument.allCases)
    func anInAppLinkOpensItsText(_ document: LegalDocument) {
        #expect(LegalDocument(url: document.url) == document)
    }

    @Test func theInAppLinksMapToTheirTexts() throws {
        // The links Fair Access's footer writes.
        #expect(LegalDocument(url: try #require(URL(string: "pubky-legal://terms"))) == .terms)
        #expect(LegalDocument(url: try #require(URL(string: "pubky-legal://privacy"))) == .privacy)
        #expect(LegalDocument(url: try #require(URL(string: "PUBKY-LEGAL://Terms"))) == .terms)
    }

    @Test(arguments: [
        "https://pubky.app/terms", "https://pubky.app/privacy", "pubkyapp://terms", "pubky-legal://cookies",
        "pubky-legal://terms/more", "pubky-legal://terms?x=1", "pubky-legal://terms#top", "pubky-legal:terms",
    ])
    func anyOtherLinkIsNoText(_ link: String) throws {
        #expect(LegalDocument(url: try #require(URL(string: link))) == nil)
    }
}
