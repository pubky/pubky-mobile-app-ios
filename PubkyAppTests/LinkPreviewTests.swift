import Foundation
import os
import SwiftUI
import Testing
@testable import PubkyApp

/// Link previews come from pubky.app's proxy, like the web's `useOgMetadata`: the device never asks
/// the linked site for anything.
struct LinkPreviewServiceTests {
    static let web = URL(string: "https://pubky.app")!
    static let endpoint = web.appending(path: "api/og-metadata")
    static let github = URL(string: "https://github.com/pubky")!
    static let example = URL(string: "https://example.com/a")!
    static let other = URL(string: "https://example.org/b")!

    private func json(_ object: Any) -> Data { NexusFixtures.data(object) }

    private func page(_ url: URL, title: String = "Pubky") -> Data {
        json(["url": url.absoluteString, "title": title, "image": "https://cdn.example/x.png", "type": "website"])
    }

    private func service(_ http: FakeHTTPClient, capacity: Int = 200, now: @escaping @Sendable () -> Date = { Date() }) -> LinkPreviewService {
        LinkPreviewService(http: http, webURL: Self.web, capacity: capacity, now: now)
    }

    /// Answers every proxy request with a page titled after the requested link's host.
    private func proxy() -> FakeHTTPClient {
        FakeHTTPClient { request in
            let requested = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "url" }?.value ?? ""
            let object: [String: Any] = ["url": requested, "title": URL(string: requested)?.host ?? "?", "image": NSNull(), "type": "website"]
            return .http(status: 200, body: NexusFixtures.data(object))
        }
    }

    // MARK: Request

    @Test func requestGoesToTheProxyWithTheURLEncodedLikeTheWeb() throws {
        let request = try #require(LinkPreviewService.request(for: Self.github, endpoint: Self.endpoint))
        #expect(request.url?.absoluteString == "https://pubky.app/api/og-metadata?url=https%3A%2F%2Fgithub.com%2Fpubky")
        #expect(request.httpMethod == "GET")
        #expect(request.value(forHTTPHeaderField: "Accept") == "application/json")
        #expect(request.timeoutInterval == LinkPreviewService.requestTimeout)
    }

    @Test func reservedCharactersAreEscapedSoTheLinkStaysOneParameter() throws {
        let tricky = try #require(URL(string: "https://example.com/a%20b?x=1&y=2#frag"))
        let request = try #require(LinkPreviewService.request(for: tricky, endpoint: Self.endpoint))
        #expect(request.url?.absoluteString == "https://pubky.app/api/og-metadata?url=https%3A%2F%2Fexample.com%2Fa%2520b%3Fx%3D1%26y%3D2%23frag")
        let items = URLComponents(url: try #require(request.url), resolvingAgainstBaseURL: false)?.queryItems
        #expect(items?.count == 1)
        #expect(items?.first?.value == tricky.absoluteString, "the proxy decodes it back to the exact link")
        #expect(LinkPreviewService.encodeURIComponent("AZaz09-_.!~*'()") == "AZaz09-_.!~*'()", "encodeURIComponent leaves these alone")
        #expect(LinkPreviewService.encodeURIComponent("a b&c=d/é") == "a%20b%26c%3Dd%2F%C3%A9")
    }

    @Test func onlyWebLinksAreEverSent() throws {
        for text in ["tel:+1555", "pubkyauth://x", "javascript:alert(1)", "mailto:a@b.co", "https:///nohost"] {
            #expect(LinkPreviewService.request(for: try #require(URL(string: text)), endpoint: Self.endpoint) == nil, "\(text)")
        }
    }

    // MARK: Decoding

    @Test func decodesTitleImageAndHTMLEntities() throws {
        let data = json([
            "url": "https://github.com/pubky",
            "title": "Pubky &amp; friends &#39;quoted&#39; &lt;3 &#x1F600; &quot;hi&quot;",
            "image": "https://avatars.githubusercontent.com/u/155569201?s=280&amp;v=4",
            "type": "website",
        ])
        let preview = try #require(LinkPreviewService.decode(data, for: Self.github))
        #expect(preview.title == "Pubky & friends 'quoted' <3 😀 \"hi\"")
        #expect(preview.imageURL?.absoluteString == "https://avatars.githubusercontent.com/u/155569201?s=280&v=4", "the &amp; from the live proxy is decoded so the image loads")
        #expect(preview.kind == .website)
        #expect(preview.url == Self.github, "a tap opens the link as written, not the proxy's echo")
    }

    @Test func decodesTheLiveProxyAnswers() throws {
        let github = Data(#"{"url":"https://github.com/pubky","title":"Pubky","image":"https://avatars.githubusercontent.com/u/155569201?s=280&amp;v=4","type":"website"}"#.utf8)
        #expect(LinkPreviewService.decode(github, for: Self.github)?.imageURL?.absoluteString.hasSuffix("?s=280&v=4") == true)
        let example = Data(#"{"url":"https://example.com/","title":"Example Domain","image":null,"type":"website"}"#.utf8)
        #expect(LinkPreviewService.decode(example, for: Self.example) == LinkPreview(url: Self.example, title: "Example Domain", imageURL: nil, kind: .website))
        let media = Data(#"{"url":"https://example.com/a.png","type":"image"}"#.utf8)
        #expect(LinkPreviewService.decode(media, for: Self.example) == LinkPreview(url: Self.example, title: nil, imageURL: nil, kind: .image))
    }

    @Test func unknownTypesAreWebsitesAndOddFieldsAreDropped() throws {
        let odd = json(["title": 42, "image": "javascript:alert(1)", "type": "hologram"])
        #expect(LinkPreviewService.decode(odd, for: Self.example) == LinkPreview(url: Self.example, title: nil, imageURL: nil, kind: .website))
        for image in ["data:image/png;base64,AAAA", "/relative.png", "ftp://x.example/i.png", "  "] {
            let preview = LinkPreviewService.decode(json(["title": "T", "image": image]), for: Self.example)
            #expect(preview?.imageURL == nil, "\(image)")
        }
        #expect(LinkPreviewService.decode(json(["title": "  \n "]), for: Self.example)?.title == nil)
        #expect(LinkPreviewService.decode(json(["title": " Padded \n"]), for: Self.example)?.title == "Padded")
    }

    @Test func invalidJSONDecodesToNothing() {
        #expect(LinkPreviewService.decode(Data("<html>captive portal</html>".utf8), for: Self.example) == nil)
        #expect(LinkPreviewService.decode(Data("[]".utf8), for: Self.example) == nil)
        #expect(LinkPreviewService.decode(Data("\"title\"".utf8), for: Self.example) == nil)
        #expect(LinkPreviewService.decode(Data(), for: Self.example) == nil)
    }

    @Test func entitiesDecodeInOnePass() {
        #expect(HTMLEntities.decode("Q&amp;A") == "Q&A")
        #expect(HTMLEntities.decode("&amp;lt;") == "&lt;", "not decoded twice")
        #expect(HTMLEntities.decode("a &nbsp;b&hellip; &ndash; &copy;") == "a \u{00A0}b\u{2026} \u{2013} \u{00A9}")
        #expect(HTMLEntities.decode("&#65;&#x42;&#X43;") == "ABC")
        #expect(HTMLEntities.decode("R&D & &unknown; &#0; &#xD800; &amp") == "R&D & &unknown; &#0; &#xD800; &amp", "anything that is not an entity is left alone")
        #expect(HTMLEntities.decode("plain") == "plain")
        #expect(HTMLEntities.decode("") == "")
    }

    // MARK: Service

    @Test func loadsThroughTheProxyAndNeverContactsTheLinkedSite() async throws {
        let http = FakeHTTPClient(status: 200, body: page(Self.github, title: "Pubky &amp; co"))
        let outcome = await service(http).load(Self.github)
        guard case .preview(let preview) = outcome else { Issue.record("expected a preview, got \(outcome)"); return }
        #expect(preview.title == "Pubky & co")
        #expect(preview.imageURL?.absoluteString == "https://cdn.example/x.png")
        #expect(http.requests.count == 1)
        #expect(http.requests.allSatisfy { $0.url?.host == "pubky.app" && $0.url?.path == "/api/og-metadata" })
    }

    @Test func aRememberedLinkDoesNotHitTheNetworkAgain() async {
        let http = proxy()
        let previews = service(http)
        #expect(previews.cachedOutcome(for: Self.example) == nil, "nothing known before the first load")
        let first = await previews.load(Self.example)
        let second = await previews.load(Self.example)
        #expect(first == second)
        #expect(http.requests.count == 1, "scrolling back reuses the cache")
        #expect(previews.cachedOutcome(for: Self.example) == first, "and a card can read it synchronously")
        _ = await previews.load(Self.other)
        #expect(http.requests.count == 2)
    }

    @Test func concurrentLookupsOfOneLinkShareOneRequest() async {
        let http = proxy()
        let previews = service(http)
        let outcomes = await withTaskGroup(of: LinkPreviewOutcome.self) { group in
            for _ in 0..<8 { group.addTask { await previews.load(Self.example) } }
            return await group.reduce(into: []) { $0.append($1) }
        }
        #expect(outcomes.count == 8 && outcomes.allSatisfy { $0 == outcomes[0] })
        #expect(http.requests.count == 1)
    }

    @Test(arguments: [
        FakeHTTPClient.Response.http(status: 404, body: Data()),
        .http(status: 400, body: Data(#"{"error":"Invalid URL"}"#.utf8)),
        .http(status: 500, body: Data("oops".utf8)),
        .http(status: 204, body: Data()),
        .http(status: 200, body: Data("<html></html>".utf8)),
        .http(status: 200, body: Data("[1,2]".utf8)),
        .failure,
    ])
    func failuresBecomeTheCompactFallbackWithoutTouchingTheLinkedSite(_ response: FakeHTTPClient.Response) async {
        let http = FakeHTTPClient { _ in response }
        let outcome = await service(http).load(Self.example)
        #expect(outcome == .unavailable)
        #expect(LinkPreviewContent(outcome) == .compact)
        #expect(http.requests.allSatisfy { $0.url?.host == "pubky.app" }, "no fallback fetches the third-party page from the device")
        #expect(http.requests.count == 1)
    }

    @Test func nonWebLinksAreUnavailableWithoutAnyRequest() async throws {
        let http = proxy()
        #expect(await service(http).load(try #require(URL(string: "tel:+15551234567"))) == .unavailable)
        #expect(http.requests.isEmpty)
    }

    @Test func failuresAreRetriedAfterAWhileAndSuccessesRefreshedAfterAnHour() async {
        let clock = OSAllocatedUnfairLock(initialState: Date(timeIntervalSince1970: 1_800_000_000))
        let online = OSAllocatedUnfairLock(initialState: false)
        let http = FakeHTTPClient { _ in
            let isOnline = online.withLock { $0 }
            return isOnline ? .http(status: 200, body: NexusFixtures.data(["url": "x", "title": "Back", "type": "website"])) : .failure
        }
        let previews = service(http) { clock.withLock { $0 } }

        #expect(await previews.load(Self.example) == .unavailable)
        clock.withLock { $0.addTimeInterval(LinkPreviewService.failureLifetime - 1) }
        online.withLock { $0 = true }
        #expect(await previews.load(Self.example) == .unavailable, "a failure is remembered briefly so a scroll does not hammer the proxy")
        #expect(http.requests.count == 1)

        clock.withLock { $0.addTimeInterval(2) }
        guard case .preview = await previews.load(Self.example) else { Issue.record("expected the retry to succeed"); return }
        #expect(http.requests.count == 2)

        clock.withLock { $0.addTimeInterval(LinkPreviewService.successLifetime - 1) }
        _ = await previews.load(Self.example)
        #expect(http.requests.count == 2)
        clock.withLock { $0.addTimeInterval(2) }
        _ = await previews.load(Self.example)
        #expect(http.requests.count == 3, "the web's one-hour TTL")
    }

    @Test func theCacheIsBoundedAndDropsTheLeastRecentlyUsed() async throws {
        let http = proxy()
        let previews = service(http, capacity: 2)
        let a = Self.example, b = Self.other, c = try #require(URL(string: "https://example.net/c"))
        _ = await previews.load(a)
        _ = await previews.load(b)
        _ = await previews.load(a) // a is now the most recent
        _ = await previews.load(c) // evicts b
        #expect(http.requests.count == 3)
        #expect(previews.cachedOutcome(for: a) != nil)
        #expect(previews.cachedOutcome(for: c) != nil)
        #expect(previews.cachedOutcome(for: b) == nil)
        _ = await previews.load(b)
        #expect(http.requests.count == 4, "the evicted link is fetched again")
    }

    // MARK: Card

    @Test func contentFollowsTheWebsGenericPreviewByType() {
        func outcome(_ kind: LinkPreview.Kind, title: String? = nil, image: URL? = nil) -> LinkPreviewOutcome {
            .preview(LinkPreview(url: Self.example, title: title, imageURL: image, kind: kind))
        }
        let image = URL(string: "https://cdn.example/x.png")
        #expect(LinkPreviewContent(outcome(.website, title: "T", image: image)) == .page(title: "T", image: image))
        #expect(LinkPreviewContent(outcome(.website, title: "T")) == .page(title: "T", image: nil))
        #expect(LinkPreviewContent(outcome(.website)) == .compact, "a page that told us nothing is the compact link")
        #expect(LinkPreviewContent(outcome(.image)) == .image(Self.example), "the link is the image")
        #expect(LinkPreviewContent(outcome(.video, title: "T")) == .compact, "never fetched from here")
        #expect(LinkPreviewContent(outcome(.audio)) == .compact)
        #expect(LinkPreviewContent(.unavailable) == .compact)
    }

    @MainActor
    @Test func tappingHandsTheLinkAsWrittenToOpenURL() throws {
        let written = try #require(URL(string: "https://Example.com/a?b=c#d"))
        let opened = OSAllocatedUnfairLock(initialState: [URL]())
        let action = OpenURLAction { url in
            opened.withLock { $0.append(url) }
            return .handled
        }
        LinkPreviewView.open(written, using: action)
        #expect(opened.withLock { $0 } == [written])
        // ...and the app's action then asks before leaving, with the full destination.
        #expect(ExternalLinkPolicy.decision(for: written, showConfirm: true) == .confirm(written))
    }
}

/// YouTube links keep their cover when the proxy cannot describe the video (seen live for
/// `watch?v=CVvJp3d8xGQ`: the proxy answers `"- YouTube"` with no image).
struct YouTubeCoverTests {
    static let zhu = URL(string: "https://www.youtube.com/watch?v=CVvJp3d8xGQ")!
    static let cover = "https://i.ytimg.com/vi/CVvJp3d8xGQ/hqdefault.jpg"

    private func service(_ http: FakeHTTPClient) -> LinkPreviewService {
        LinkPreviewService(http: http, webURL: LinkPreviewServiceTests.web)
    }

    private func answer(title: Any, image: Any, for url: URL) -> Data {
        NexusFixtures.data(["url": url.absoluteString, "title": title, "image": image, "type": "website"])
    }

    @Test func thePlaceholderAnswerGetsTheCoverFromTheVideoIDAndNoTitle() async {
        let http = FakeHTTPClient(status: 200, body: answer(title: "- YouTube", image: NSNull(), for: Self.zhu))
        let outcome = await service(http).load(Self.zhu)
        guard case .preview(let preview) = outcome else { Issue.record("expected a preview, got \(outcome)"); return }
        #expect(preview.title == nil, "the card shows the host instead of \"- YouTube\"")
        #expect(preview.imageURL?.absoluteString == Self.cover)
        #expect(http.requests.count == 1 && http.requests.allSatisfy { $0.url?.host == "pubky.app" }, "only the proxy is asked")
        #expect(LinkPreviewContent(outcome) == .page(title: nil, image: URL(string: Self.cover)))
    }

    @Test func aDescribedVideoKeepsTheProxysTitleAndImage() async {
        let image = "https://i.ytimg.com/vi/CVvJp3d8xGQ/maxresdefault.jpg"
        let http = FakeHTTPClient(status: 200, body: answer(title: "ZHU - Faded (Official Music Video)", image: image, for: Self.zhu))
        guard case .preview(let preview) = await service(http).load(Self.zhu) else { Issue.record("expected a preview"); return }
        #expect(preview.title == "ZHU - Faded (Official Music Video)")
        #expect(preview.imageURL?.absoluteString == image)
    }

    @Test func aFailedProxyStillShowsTheCoverOfAYouTubeLink() async throws {
        let short = try #require(URL(string: "https://youtu.be/CVvJp3d8xGQ?t=10"))
        guard case .preview(let preview) = await service(FakeHTTPClient(status: 500, body: Data())).load(short) else { Issue.record("expected a preview"); return }
        #expect(preview.url == short && preview.title == nil && preview.imageURL?.absoluteString == Self.cover)
    }

    @Test func otherLinksAreLeftAsTheProxyAnswers() async throws {
        let page = try #require(URL(string: "https://example.com/watch?v=CVvJp3d8xGQ"))
        let http = FakeHTTPClient(status: 200, body: answer(title: "- YouTube", image: NSNull(), for: page))
        guard case .preview(let preview) = await service(http).load(page) else { Issue.record("expected a preview"); return }
        #expect(preview.title == "- YouTube" && preview.imageURL == nil)
        #expect(await service(FakeHTTPClient(status: 500, body: Data())).load(page) == .unavailable)
    }

    @Test func videoIDsComeOnlyFromYouTubeVideoURLs() {
        #expect(ComposeRules.youTubeVideoID("https://www.youtube.com/watch?v=CVvJp3d8xGQ") == "CVvJp3d8xGQ")
        #expect(ComposeRules.youTubeVideoID("https://m.youtube.com/watch?v=dQw4w9WgXcQ&t=1") == "dQw4w9WgXcQ")
        #expect(ComposeRules.youTubeVideoID("youtu.be/dQw4w9WgXcQ") == "dQw4w9WgXcQ")
        #expect(ComposeRules.youTubeVideoID("https://YouTube.com/shorts/aBcDeFgHiJk") == "aBcDeFgHiJk", "the id keeps its case")
        #expect(ComposeRules.youTubeVideoID("https://notyoutube.com/watch?v=dQw4w9WgXcQ") == nil)
        #expect(ComposeRules.youTubeVideoID("https://www.youtube.com/@pubky") == nil, "a channel is not a video")
        #expect(ComposeRules.youTubeVideoID("https://vimeo.com/76979871") == nil)
    }

    @Test func placeholderTitles() {
        for title in [nil, "", "- YouTube", "YouTube", " — YouTube ", "youtube"] as [String?] {
            #expect(LinkPreviewService.isPlaceholderTitle(title), "\(String(describing: title))")
        }
        for title in ["ZHU - Faded", "YouTube Rewind", "Best of - YouTube Music"] {
            #expect(!LinkPreviewService.isPlaceholderTitle(title), "\(title)")
        }
    }
}
