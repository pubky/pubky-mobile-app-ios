import Foundation
import Testing
@testable import PubkyApp

struct InAppLinkResolverTests {
    let resolver = InAppLinkResolver.production
    let pubky = SDKFixtures.pubky
    let other = NexusFixtures.author

    private func url(_ text: String) -> URL { URL(string: text)! }

    @Test func webAppRoutesResolveToScreens() {
        #expect(resolver.resolve(url("https://pubky.app/profile/\(pubky)")) == .profile(pubky: pubky))
        #expect(resolver.resolve(url("https://www.pubky.app/profile/\(pubky)/posts")) == .profile(pubky: pubky))
        #expect(resolver.resolve(url("https://pubky.app/post/\(pubky)/0035Q4D3H1SF0")) == .post(author: pubky, id: "0035Q4D3H1SF0"))
        #expect(resolver.resolve(url("https://pubky.app/collections/\(pubky)/0035Q4D3H1SF0")) == .post(author: pubky, id: "0035Q4D3H1SF0"))
        #expect(resolver.resolve(url("https://pubky.app/search?tags=bitcoin,pubky")) == .tag(label: "bitcoin"))
    }

    @Test func nonAppOrMalformedLinksStayExternal() {
        #expect(resolver.resolve(url("https://example.com/post/\(pubky)/1")) == nil)
        #expect(resolver.resolve(url("https://pubky.app/post/not-a-pubky/1")) == nil)
        #expect(resolver.resolve(url("https://pubky.app/post/\(pubky)")) == nil)
        #expect(resolver.resolve(url("https://pubky.app/hot")) == nil)
        #expect(resolver.resolve(url("https://pubky.app/search?q=hello")) == nil)
    }

    @Test func pubkyURIsResolve() {
        #expect(resolver.resolve(url("pubky://\(pubky)")) == .profile(pubky: pubky))
        #expect(resolver.resolve(url("pubky://\(pubky)/pub/pubky.app/profile.json")) == .profile(pubky: pubky))
        #expect(resolver.resolve(url("pubky://\(pubky)/pub/pubky.app/posts/0035Q4D3H1SF0")) == .post(author: pubky, id: "0035Q4D3H1SF0"))
        #expect(resolver.resolve(url("pubky://\(pubky)/pub/pubky.app/tags/abc")) == nil)
    }

    @Test func v1PubkyURIsResolveLikeTheirZeroXSpelling() {
        #expect(resolver.resolve(url("pubky://\(pubky)/pub/social/v1/profile.json")) == .profile(pubky: pubky))
        #expect(resolver.resolve(url("pubky://\(pubky)/pub/social/v1/posts/0035Q4D3H1SF0")) == .post(author: pubky, id: "0035Q4D3H1SF0"))
        #expect(resolver.resolve(url("pubky://\(pubky)/pub/social/v1/posts/0035Q4D3H1SF0/0035Q4D3H1SG2.json")) == .post(author: pubky, id: "0035Q4D3H1SF0"), "a version opens its post")
        #expect(resolver.resolve(url("pubky://\(pubky)/pub/social/v1/files/AKSZ57W2RFKHV1EHK007FQQ8TW.png")) == nil)
        #expect(resolver.resolve(url("pubky://\(pubky)/priv/social/v1/posts/0035Q4D3H1SF0")) == nil)
        #expect(resolver.resolve(url("pubky://\(pubky)/pub/social/v2/posts/0035Q4D3H1SF0")) == nil)
    }

    @Test func postTextRoutesAppLinksInApp() {
        let content = "See https://pubky.app/post/\(other)/0035Q4D3H1SF0 and pubky://\(pubky)/pub/pubky.app/posts/P1 and https://pubky.app/profile/\(pubky) plus https://example.com"
        let attributed = PostContentParser.attributedString(for: content)
        let links = attributed.runs.compactMap { run -> (String, PostLink?)? in
            guard let link = run.link else { return nil }
            return (String(attributed[run.range].characters), PostLink(url: link))
        }
        #expect(links.count == 4)
        #expect(links[0].1 == .post(author: other, id: "0035Q4D3H1SF0"))
        #expect(links[0].0 == "post by @" + other.shortPubky)
        #expect(links[1].1 == .post(author: pubky, id: "P1"))
        #expect(links[2].1 == .profile(pubky: pubky))
        #expect(links[2].0 == "@" + pubky.shortPubky)
        #expect(links[3].1 == .external(url("https://example.com")))

        #expect(PostContentParser.firstExternalURL(in: content)?.absoluteString == "https://example.com", "in-app links do not get a browser preview")
    }
}
