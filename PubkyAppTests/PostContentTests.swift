import Foundation
import Testing
@testable import PubkyApp

struct PostContentParserTests {
    private func links(in content: String) -> [(String, URL)] {
        let attributed = PostContentParser.attributedString(for: content)
        return attributed.runs.compactMap { run in
            guard let link = run.link else { return nil }
            return (String(attributed[run.range].characters), link)
        }
    }

    @Test func bareURLsBecomeCompactExternalLinks() throws {
        let result = links(in: "Read https://www.github.com/pubky/pubky-app-ios now")
        #expect(result.count == 1)
        #expect(result[0].0 == "github.com")
        #expect(result[0].1.absoluteString == "https://www.github.com/pubky/pubky-app-ios")
        #expect(PostLink(url: result[0].1) == .external(result[0].1))
    }

    @Test func hashtagsRouteToTagFeeds() throws {
        let result = links(in: "Loving #pubky and #bitcoin, but not#this")
        #expect(result.map(\.0) == ["#pubky", "#bitcoin"])
        #expect(PostLink(url: result[0].1) == .tag(label: "pubky"))
        #expect(PostLink(url: result[1].1) == .tag(label: "bitcoin"), "the label stops at ','")
    }

    @Test func mentionsRouteToProfiles() throws {
        let pubky = SDKFixtures.pubky
        let result = links(in: "cc pk:\(pubky) and pubky\(pubky)")
        #expect(result.count == 2)
        #expect(PostLink(url: result[0].1) == .profile(pubky: pubky))
        #expect(PostLink(url: result[1].1) == .profile(pubky: pubky))
        #expect(result[0].0 == "@" + pubky.shortPubky)
    }

    @Test func aCopiedKeyIsPrefixedAsTheWebCopiesIt() throws {
        let pubky = SDKFixtures.pubky
        #expect(pubky.prefixedPubky == "pubky" + pubky)
        #expect(("pubky" + pubky).prefixedPubky == "pubky" + pubky, "already prefixed")
        #expect(("pk:" + pubky).prefixedPubky == "pubky" + pubky, "the legacy prefix is replaced")
        #expect("".prefixedPubky == "")
        let pasted = links(in: "follow \(pubky.prefixedPubky)")
        try #require(pasted.count == 1, "a pasted copy is a mention")
        #expect(PostLink(url: pasted[0].1) == .profile(pubky: pubky))
        #expect(links(in: "follow \(pubky)").isEmpty, "the bare key is not")
    }

    @Test func markdownLinksAreNotHonouredButURLStaysVisible() {
        let result = links(in: "See [my site](https://example.com/path) today")
        #expect(result.count == 1)
        #expect(result[0].1.absoluteString == "https://example.com/path")
        let plain = String(PostContentParser.attributedString(for: "See [my site](https://example.com/path) today").characters)
        #expect(plain.contains("my site"))
    }

    @Test func inlineMarkdownSurvives() {
        let attributed = PostContentParser.attributedString(for: "This is **bold** and _italic_ #tag")
        #expect(String(attributed.characters) == "This is bold and italic #tag")
        #expect(attributed.runs.contains { $0.inlinePresentationIntent?.contains(.stronglyEmphasized) == true })
        #expect(links(in: "This is **bold** and _italic_ #tag").count == 1)
    }

    @Test func firstExternalURLSkipsNonHTTP() {
        // The data detector gives a scheme-less link `http` before iOS 27 and `https` since.
        let url = PostContentParser.firstExternalURL(in: "mail me mailto:a@b.co or visit www.pubky.app/x")
        #expect(url?.host == "www.pubky.app")
        #expect(url?.path == "/x")
        #expect(url?.scheme == "http" || url?.scheme == "https")
        #expect(PostContentParser.firstExternalURL(in: "no links here #tag") == nil)
    }

    @Test func postLinkURLRoundTrip() {
        #expect(PostLink(url: PostLink.tag(label: "bitcoin").url) == .tag(label: "bitcoin"))
        #expect(PostLink(url: PostLink.profile(pubky: "abc").url) == .profile(pubky: "abc"))
        #expect(PostLink(url: URL(string: "pubkyapp://unknown")!) == nil)
    }
}

struct TagColorTests {
    @Test func matchesWebSpecialCases() {
        #expect(TagColor.hex(for: "bitcoin") == "#FF9900")
        #expect(TagColor.hex(for: "Pubky") == "#C8FF00")
        #expect(TagColor.hex(for: "tether") == "#26A17B")
    }

    @Test func hashedColorsAreStableAndWellFormed() {
        let first = TagColor.hex(for: "satoshi")
        #expect(first == TagColor.hex(for: "satoshi"))
        #expect(first.count == 7 && first.hasPrefix("#"))
        #expect(TagColor.hex(for: "keys") != TagColor.hex(for: "satoshi"))
        // Vectors computed with the web implementation (generateRandomColor).
        #expect(first == "#FFcb00")
        #expect(TagColor.hex(for: "keys") == "#FF00f4")
        #expect(TagColor.hex(for: "traveler") == "#4700FF")
        #expect(TagColor.hex(for: "👀") == "#FF3d00", "first UTF-16 unit per code point, like Array.from + charCodeAt(0)")
    }
}

struct RelativeTimeTests {
    @Test func compactUnits() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        func ms(_ secondsAgo: Double) -> NexusTimestamp { NexusTimestamp((now.timeIntervalSince1970 - secondsAgo) * 1000) }
        #expect(RelativeTime.string(fromMilliseconds: ms(10), now: now) == "now")
        #expect(RelativeTime.string(fromMilliseconds: ms(15 * 60), now: now) == "15m")
        #expect(RelativeTime.string(fromMilliseconds: ms(3 * 3600), now: now) == "3h")
        #expect(RelativeTime.string(fromMilliseconds: ms(2 * 86_400), now: now) == "2d")
        // Past a week, an absolute date. Pinned to the US format and UTC so the device's region and zone do not matter.
        let usDate = Date.FormatStyle(
            date: .abbreviated, time: .omitted,
            locale: Locale(identifier: "en_US"), calendar: Calendar(identifier: .gregorian), timeZone: .gmt
        )
        #expect(RelativeTime.string(fromMilliseconds: ms(30 * 86_400), now: now, dateStyle: usDate) == "Dec 16, 2026")
    }
}

struct FeedFilterTests {
    @Test func queryMapsReachSortAndKind() throws {
        var filter = FeedFilter()
        filter.reach = .network
        filter.sort = .popularity
        filter.kind = .images
        let query = filter.query(viewer: "v")
        #expect(query.source == .wot)
        #expect(query.observerID == "v")
        #expect(query.sorting == .engagement)
        #expect(query.kind == "image")
        #expect(filter.pagesByOffset)

        filter.reach = .me
        #expect(filter.query(viewer: "v").authorID == "v")
        filter.reach = .all
        #expect(filter.query(viewer: "v").observerID == nil)

        filter.author = "someone"
        let authored = filter.query(viewer: "v")
        #expect(authored.source == .author)
        #expect(authored.authorID == "someone")
    }
}
