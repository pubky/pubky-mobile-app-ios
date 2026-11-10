import Foundation
import Testing
@testable import PubkyApp

/// Only web links (and Pubky's own routes) may be tapped in author-written text: a `pubkyauth:` link
/// from a stranger's article must never hand an authorization request to Ring.
struct LinkSafetyTests {
    /// Destinations that act on the device or on another app with one tap.
    static let dangerous = [
        "pubkyauth:///?caps=/pub/pubky.app/:rw&relay=https://evil.example/inbox&secret=abc",
        "bitkit://pubky-auth/signin?caps=/pub/pubky.app/:rw&relay=https://evil.example/inbox&secret=abc",
        "pubkyring://sign?x=1",
        "tel:+15551234567",
        "sms:+15551234567",
        "facetime:someone@example.com",
        "mailto:someone@example.com",
        "javascript:alert(1)",
        "whatsapp://send?text=hi",
        "ftp://files.example.com/a.zip",
        "pubkyapp://profile/\(SDKFixtures.pubky)",
    ]

    private func links(in text: AttributedString) -> [(String, URL)] {
        text.runs.compactMap { run in
            guard let link = run.link else { return nil }
            return (String(text[run.range].characters), link)
        }
    }

    private func paragraph(_ markdown: String) -> AttributedString? {
        let blocks = MarkdownBlockParser.blocks(from: markdown)
        guard blocks.count == 1, case .paragraph(let text) = blocks[0] else {
            Issue.record("expected one paragraph, got \(blocks.map(\.id))")
            return nil
        }
        return text
    }

    // MARK: Short posts

    @Test(arguments: dangerous)
    func autolinkOfAnotherSchemeInAShortPostIsPlainText(_ destination: String) {
        let text = PostContentParser.attributedString(for: "Tap <\(destination)> now")
        #expect(links(in: text).isEmpty)
        #expect(String(text.characters) == "Tap \(destination) now", "what the author wrote stays visible")
    }

    /// A bare destination that embeds a web address (`relay=https://…`) legitimately links that address.
    @Test(arguments: dangerous.filter { !$0.contains("https://") })
    func bareDestinationOfAnotherSchemeInAShortPostIsPlainText(_ destination: String) {
        let text = PostContentParser.attributedString(for: "Tap \(destination) now")
        #expect(links(in: text).isEmpty)
        #expect(String(text.characters).contains(destination))
    }

    @Test func markdownLinkOfAnotherSchemeInAShortPostShowsItsDestinationAsText() {
        let text = PostContentParser.attributedString(for: "[Verify](pubkyauth://x?secret=abc) then [call](tel:+1555)")
        #expect(String(text.characters) == "Verify (pubkyauth://x?secret=abc) then call (tel:+1555)")
        #expect(links(in: text).isEmpty)
    }

    @Test func emailAutolinkInAShortPostIsPlainText() {
        let text = PostContentParser.attributedString(for: "Write to <someone@example.com> today")
        #expect(links(in: text).isEmpty)
        #expect(String(text.characters) == "Write to someone@example.com today")
    }

    @Test func webLinksInAShortPostStayLinked() {
        let text = PostContentParser.attributedString(for: "See <https://example.com/a> and http://example.org/b and www.example.net")
        let result = links(in: text)
        #expect(result.map(\.1.absoluteString) == ["https://example.com/a", "http://example.org/b", "http://www.example.net"])
        #expect(result.allSatisfy { PostLink(url: $0.1) == .external($0.1) })
    }

    @Test func appLinksInAShortPostStillRouteInApp() {
        let pubky = SDKFixtures.pubky
        let text = PostContentParser.attributedString(for: "<https://pubky.app/profile/\(pubky)> and pubky://\(pubky)/pub/pubky.app/posts/P1")
        #expect(links(in: text).map { PostLink(url: $0.1) } == [.profile(pubky: pubky), .post(author: pubky, id: "P1")])
    }

    // MARK: Articles

    @Test(arguments: dangerous)
    func markdownLinkOfAnotherSchemeInAnArticleShowsTextThenItsDestination(_ destination: String) throws {
        let text = try #require(paragraph("[Verify your account](\(destination))"))
        #expect(links(in: text).isEmpty)
        #expect(String(text.characters) == "Verify your account (\(URL(string: destination)?.absoluteString ?? destination))")
    }

    @Test(arguments: dangerous)
    func autolinkOfAnotherSchemeInAnArticleIsPlainText(_ destination: String) throws {
        let text = try #require(paragraph("Open <\(destination)> please"))
        #expect(links(in: text).isEmpty)
        #expect(String(text.characters).contains(destination))
    }

    @Test func referenceLinkOfAnotherSchemeInAnArticleShowsItsDestination() throws {
        let text = try #require(paragraph("[Verify][ring]\n\n[ring]: pubkyauth://x?secret=abc"))
        #expect(links(in: text).isEmpty)
        #expect(String(text.characters) == "Verify (pubkyauth://x?secret=abc)")
    }

    @Test(arguments: ["example.com/page", "/relative/path", "//evil.example/x", "#top"])
    func schemelessTargetInAnArticleIsNotALink(_ destination: String) throws {
        let text = try #require(paragraph("[Read this](\(destination))"))
        #expect(links(in: text).isEmpty)
        #expect(String(text.characters) == "Read this (\(destination))")
    }

    @Test func webLinksInAnArticleStayLinked() throws {
        let text = try #require(paragraph("See [the docs](https://example.com/docs), [old site](http://example.org) and <https://example.net/x>"))
        #expect(links(in: text).map(\.1.absoluteString) == ["https://example.com/docs", "http://example.org", "https://example.net/x"])
        #expect(String(text.characters) == "See the docs, old site and example.net")
    }

    @Test func appLinksInAnArticleStillRouteInApp() throws {
        let pubky = SDKFixtures.pubky
        let text = try #require(paragraph("[me](https://pubky.app/profile/\(pubky)) [post](pubky://\(pubky)/pub/pubky.app/posts/P1) <https://pubky.app/search?tags=art>"))
        #expect(links(in: text).map { PostLink(url: $0.1) } == [.profile(pubky: pubky), .post(author: pubky, id: "P1"), .tag(label: "art")])
    }

    // MARK: Link types

    @Test func onlyWebURLsAndPubkyRoutesAreLinks() {
        for destination in Self.dangerous where !destination.hasPrefix("pubkyapp:") {
            #expect(PostLink(url: URL(string: destination)!) == nil, "\(destination)")
        }
        #expect(PostLink(url: URL(string: "https://example.com")!) == .external(URL(string: "https://example.com")!))
        #expect(PostLink(url: URL(string: "HTTP://Example.com")!) != nil)
        #expect(PostLink(url: URL(string: "https:///no-host")!) == nil)
        #expect(PostLink(url: URL(string: "pubkyapp://profile/\(SDKFixtures.pubky)")!) == .profile(pubky: SDKFixtures.pubky))
        #expect(PostLink(url: URL(string: "PUBKYAPP://tag?label=art")!) == .tag(label: "art"))
    }
}

/// The app-wide `openURL` action refuses whatever the parsers should have caught.
struct ExternalLinkPolicyTests {
    @Test(arguments: LinkSafetyTests.dangerous.filter { !$0.hasPrefix("pubkyapp:") })
    func otherSchemesAreDiscardedWhateverThePrivacySetting(_ destination: String) throws {
        let url = try #require(URL(string: destination))
        #expect(ExternalLinkPolicy.decision(for: url, showConfirm: true) == .discard)
        #expect(ExternalLinkPolicy.decision(for: url, showConfirm: false) == .discard)
    }

    @Test func webLinksAskFirstWhenTheSettingIsOn() throws {
        let https = try #require(URL(string: "https://example.com/a?b=c#d"))
        let http = try #require(URL(string: "http://example.com"))
        #expect(ExternalLinkPolicy.decision(for: https, showConfirm: true) == .confirm(https), "the full URL goes to the prompt")
        #expect(ExternalLinkPolicy.decision(for: http, showConfirm: true) == .confirm(http))
        #expect(ExternalLinkPolicy.decision(for: https, showConfirm: false) == .openInBrowser)
    }

    @Test func theAppsOwnRoutesAreRoutedInApp() throws {
        let pubky = SDKFixtures.pubky
        #expect(ExternalLinkPolicy.decision(for: PostLink.profile(pubky: pubky).url, showConfirm: true) == .route(.profile(pubky: pubky)))
        #expect(ExternalLinkPolicy.decision(for: PostLink.tag(label: "art").url, showConfirm: false) == .route(.tag(label: "art")))
        #expect(ExternalLinkPolicy.decision(for: PostLink.post(author: pubky, id: "P1").url, showConfirm: true) == .route(.post(author: pubky, id: "P1")))
    }

    @Test(arguments: [
        ("mailto:someone@example.com", true),
        ("tel:+15551234567", true),
        ("https://pubky.app/profile/\(SDKFixtures.pubky)", true),
        ("https://www.pubky.app/about", true),
        ("http://PUBKY.app", true),
        ("https://pubky.app:8443/x", true),
        ("https://staging.pubky.app", false),
        ("https://pubky.app.evil.example", false),
        ("https://pubky.app@evil.example", false),
        ("https://evilpubky.app", false),
        ("https://example.com", false),
        ("sms:+15551234567", false),
        ("pubkyapp://profile/\(SDKFixtures.pubky)", false),
    ])
    func theProfilesLinksSkipTheConfirmationOnlyWhereTheWebDoes(_ destination: String, bypasses: Bool) throws {
        let url = try #require(URL(string: destination))
        #expect(ExternalLinkPolicy.bypassesConfirmation(url) == bypasses, "web shouldBypassLinkConfirmation on https://pubky.app")
    }

    @Test(arguments: [
        ("https://pubky.app/profile/\(SDKFixtures.pubky)", PostLink.profile(pubky: SDKFixtures.pubky)),
        ("https://www.pubky.app/profile/\(SDKFixtures.pubky)/", .profile(pubky: SDKFixtures.pubky)),
        ("https://pubky.app/post/\(SDKFixtures.pubky)/0035Q4D3H1SF0", .post(author: SDKFixtures.pubky, id: "0035Q4D3H1SF0")),
        ("http://PUBKY.app/post/\(SDKFixtures.pubky)/0035Q4D3H1SF0/", .post(author: SDKFixtures.pubky, id: "0035Q4D3H1SF0")),
        ("https://pubky.app/profile/pubky\(SDKFixtures.pubky)", .profile(pubky: SDKFixtures.pubky)),
        ("https://pubky.app/profile/pk:\(SDKFixtures.pubky)", .profile(pubky: SDKFixtures.pubky)),
    ] as [(String, PostLink)])
    func aPubkyAppProfileOrPostLinkOpensItsScreen(_ destination: String, screen: PostLink) throws {
        let url = try #require(URL(string: destination))
        #expect(ExternalLinkPolicy.appScreen(for: url) == screen)
    }

    @Test(arguments: [
        "https://pubky.app/about",
        "https://pubky.app/",
        "https://pubky.app/profile/\(SDKFixtures.pubky)/posts",
        "https://pubky.app/post/\(SDKFixtures.pubky)",
        "https://pubky.app/profile/not-a-pubky",
        "https://pubky.app/profile/\(SDKFixtures.pubky.dropLast())",
        "https://pubky.app/post/\(SDKFixtures.pubky.uppercased())/0035Q4D3H1SF0",
        "https://pubky.app/post/pubky\(SDKFixtures.pubky)/0035Q4D3H1SF0",
        "https://pubky.app/profile/pubky\(SDKFixtures.pubky.dropLast())",
        "https://staging.pubky.app/profile/\(SDKFixtures.pubky)",
        "https://example.com/profile/\(SDKFixtures.pubky)",
        "pubky://\(SDKFixtures.pubky)",
        "mailto:someone@example.com",
    ])
    func anyOtherLinkHasNoScreen(_ destination: String) throws {
        let url = try #require(URL(string: destination))
        #expect(ExternalLinkPolicy.appScreen(for: url) == nil, "\(destination)")
    }

    @Test func unknownAppRoutesAndHostlessWebURLsAreDiscarded() throws {
        #expect(ExternalLinkPolicy.decision(for: try #require(URL(string: "pubkyapp://unknown/x")), showConfirm: true) == .discard)
        #expect(ExternalLinkPolicy.decision(for: try #require(URL(string: "pubkyapp://profile")), showConfirm: true) == .discard)
        #expect(ExternalLinkPolicy.decision(for: try #require(URL(string: "https:///path")), showConfirm: true) == .discard)
    }
}

/// An article link whose text reads like one address but goes to another shows where it really goes.
struct DisguisedLinkTests {
    private func url(_ text: String) -> URL { URL(string: text)! }

    private func paragraph(_ markdown: String) -> AttributedString? {
        let blocks = MarkdownBlockParser.blocks(from: markdown)
        guard blocks.count == 1, case .paragraph(let text) = blocks[0] else {
            Issue.record("expected one paragraph, got \(blocks.map(\.id))")
            return nil
        }
        return text
    }

    @Test func domainTextThatDiffersFromTheDestinationShowsTheRealHost() throws {
        let text = try #require(paragraph("Log in at [paypal.com](https://evil.example/login) now"))
        #expect(String(text.characters) == "Log in at paypal.com (evil.example) now")
        let links = text.runs.compactMap(\.link)
        #expect(links == [url("https://evil.example/login")], "the label stays the link; the note is not tappable")
    }

    @Test func urlTextThatDiffersFromTheDestinationShowsTheRealHost() throws {
        let text = try #require(paragraph("[https://paypal.com/login](https://paypal.com.evil.example/login)"))
        #expect(String(text.characters) == "https://paypal.com/login (paypal.com.evil.example)")
    }

    @Test func theRealHostIsShownWithoutWWW() throws {
        let text = try #require(paragraph("[paypal.com/login](https://www.evil.example/login)"))
        #expect(String(text.characters) == "paypal.com/login (evil.example)")
    }

    @Test(arguments: [
        "[paypal.com](https://www.paypal.com/login)",
        "[www.paypal.com/login](https://paypal.com/x)",
        "[PayPal.com](https://paypal.com)",
        "[https://paypal.com/login](https://paypal.com/login?next=1)",
        "[Read more](https://evil.example)",
        "[the docs at paypal.com](https://evil.example)",
        "[v2.0 notes](https://example.com)",
        "[e.g.](https://example.com)",
    ])
    func honestOrNonAddressTextIsLeftAlone(_ markdown: String) throws {
        let text = try #require(paragraph(markdown))
        #expect(!String(text.characters).contains(" ("), "no note after \(markdown)")
        #expect(text.runs.compactMap(\.link).count == 1)
    }

    @Test func inAppLinksAreNotAnnotated() throws {
        let pubky = SDKFixtures.pubky
        let text = try #require(paragraph("[github.com](https://pubky.app/profile/\(pubky))"))
        #expect(String(text.characters) == "github.com")
        #expect(text.runs.compactMap(\.link).compactMap { PostLink(url: $0) } == [.profile(pubky: pubky)])
    }

    @Test func disguisedHostRule() {
        #expect(PostContentParser.disguisedHost(text: "paypal.com", destination: url("https://evil.example")) == "evil.example")
        #expect(PostContentParser.disguisedHost(text: " paypal.com ", destination: url("https://evil.example")) == "evil.example")
        #expect(PostContentParser.disguisedHost(text: "http://paypal.com:8080/x?y#z", destination: url("https://evil.example")) == "evil.example")
        #expect(PostContentParser.disguisedHost(text: "paypal.com", destination: url("https://sub.paypal.com")) == "sub.paypal.com", "a different host, even a subdomain, is spelled out")
        #expect(PostContentParser.disguisedHost(text: "paypal.com", destination: url("https://paypal.com/")) == nil)
        #expect(PostContentParser.disguisedHost(text: "paypal.com", destination: url("https://WWW.PayPal.com.")) == nil)
        #expect(PostContentParser.disguisedHost(text: "pay pal.com", destination: url("https://evil.example")) == nil)
        #expect(PostContentParser.disguisedHost(text: "1.2.3", destination: url("https://evil.example")) == nil)
        #expect(PostContentParser.disguisedHost(text: "paypal.com", destination: url("tel:123")) == nil)
    }
}
