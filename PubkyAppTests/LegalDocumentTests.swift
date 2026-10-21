import Foundation
import Testing
@testable import PubkyApp

/// The web's Terms of Service and Privacy Policy, pubky.app's public pages, and the in-app links that open them.
struct LegalDocumentTests {
    @Test func eachDocumentIsItsPageOnPubkyApp() {
        #expect(LegalDocument.terms.pageURL().absoluteString == "https://pubky.app/terms-of-use")
        #expect(LegalDocument.privacy.pageURL().absoluteString == "https://pubky.app/privacy-policy")
    }

    @Test func thePagesFollowTheConfiguredWebApp() throws {
        let staging = try #require(URL(string: "https://staging.pubky.app"))
        #expect(LegalDocument.terms.pageURL(webURL: staging).absoluteString == "https://staging.pubky.app/terms-of-use")
        #expect(LegalDocument.privacy.pageURL(webURL: staging).absoluteString == "https://staging.pubky.app/privacy-policy")
    }

    @Test(arguments: LegalDocument.allCases)
    func aPageIsAWebLinkTheInAppBrowserCanOpen(_ document: LegalDocument) {
        // SFSafariViewController takes only http and https.
        #expect(document.pageURL().isWebURL)
    }

    // MARK: In-app links

    @Test(arguments: LegalDocument.allCases)
    func anInAppLinkOpensItsPage(_ document: LegalDocument) {
        #expect(LegalDocument(link: document.link) == document)
    }

    @Test func theInAppLinksMapToTheirPages() throws {
        // The links Fair Access's footer writes.
        #expect(LegalDocument(link: try #require(URL(string: "pubky-legal://terms"))) == .terms)
        #expect(LegalDocument(link: try #require(URL(string: "pubky-legal://privacy"))) == .privacy)
        #expect(LegalDocument(link: try #require(URL(string: "PUBKY-LEGAL://Terms"))) == .terms)
    }

    @Test(arguments: [
        "https://pubky.app/terms-of-use", "https://pubky.app/privacy-policy", "pubkyapp://terms", "pubky-legal://cookies",
        "pubky-legal://terms/more", "pubky-legal://terms?x=1", "pubky-legal://terms#top", "pubky-legal:terms",
    ])
    func anyOtherLinkIsNoPage(_ link: String) throws {
        #expect(LegalDocument(link: try #require(URL(string: link))) == nil)
    }
}
