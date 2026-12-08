import Foundation
import Testing
@testable import PubkyApp

private let author = NexusFixtures.author

private func member(_ id: String) -> String { "pubky://\(author)/pub/pubky.app/posts/\(id)" }

private func envelope(items: [String] = []) throws -> CollectionRules.Envelope {
    try CollectionRules.normalize(name: "Reading list", description: "", items: items, coverImage: nil, layout: "grid")
}

private func failure(_ body: () throws(CollectionRules.Failure) -> Void) -> CollectionRules.Failure? {
    do throws(CollectionRules.Failure) { try body() } catch { return error }
    return nil
}

struct CollectionRulesTests {
    @Test func normalizeTrimsAndDefaultsLikeTheWeb() throws {
        let normalized = try CollectionRules.normalize(
            name: "  Reading list ",
            description: nil,
            items: [" \(member("0035Q4D3H1SF0")) ", member("0035Q4D3H1SF0"), "https://example.com/post"],
            coverImage: "   ",
            layout: "weird"
        )
        #expect(normalized.name == "Reading list", "trimmed")
        #expect(normalized.description == "", "a missing description is empty, as the web writes it")
        #expect(normalized.items == [member("0035Q4D3H1SF0"), "https://example.com/post"], "trimmed, the repeat dropped, in order")
        #expect(normalized.coverImage == nil, "an empty cover is left out")
        #expect(normalized.layout == .grid, "a layout that is none of the three is Cards")

        let covered = try CollectionRules.normalize(name: "A", description: " About ", items: [], coverImage: " pubky://\(author)/pub/pubky.app/files/0035Q4D3H1SF1 ", layout: "visual")
        #expect(covered.description == "About")
        #expect(covered.coverImage == "pubky://\(author)/pub/pubky.app/files/0035Q4D3H1SF1")
        #expect(covered.layout == .visual)
        #expect(CollectionRules.Layout.allCases.map(\.title) == ["Cards", "List", "Visual"])
        #expect(CollectionRules.Layout.grid.rawValue == "grid", "Cards is the wire value `grid`")
    }

    @Test func normalizeRefusesWithTheWebMessages() throws {
        func refusal(name: String = "A", description: String? = "", items: [String] = [], cover: String? = nil) -> CollectionRules.Failure? {
            failure { () throws(CollectionRules.Failure) in _ = try CollectionRules.normalize(name: name, description: description, items: items, coverImage: cover, layout: "grid") }
        }
        #expect(refusal(name: "  ") == .nameRequired)
        #expect(refusal(name: String(repeating: "n", count: 101)) == .nameTooLong)
        #expect(refusal(name: String(repeating: "n", count: 100)) == nil)
        #expect(refusal(description: String(repeating: "d", count: 501)) == .descriptionTooLong)
        #expect(refusal(description: String(repeating: "d", count: 500)) == nil)
        #expect(refusal(items: (0..<101).map { member(String(format: "%013d", $0)) }) == .tooManyItems)
        #expect(refusal(items: (0..<100).map { member(String(format: "%013d", $0)) }) == nil)
        #expect(refusal(items: [member("0035Q4D3H1SF0"), "  "]) == .itemRequired)
        #expect(refusal(items: ["https://example.com/" + String(repeating: "p", count: 1005)]) == .itemTooLong, "over 1024")
        #expect(refusal(items: ["ftp://example.com/post"]) == .itemInvalid)
        #expect(refusal(items: ["not a url"]) == .itemInvalid)
        #expect(refusal(cover: "https://example.com/" + String(repeating: "p", count: 281)) == .coverTooLong, "over 300")
        #expect(refusal(cover: "ftp://example.com/cover.png") == .coverInvalid)
        #expect(refusal(name: "", items: ["not a url"]) == .itemInvalid, "the web checks the members before the name")

        #expect(CollectionRules.Failure.nameRequired.message == "Collection name is required")
        #expect(CollectionRules.Failure.nameTooLong.message == "Collection name is too long")
        #expect(CollectionRules.Failure.descriptionTooLong.message == "Collection description is too long")
        #expect(CollectionRules.Failure.tooManyItems.message == "Collection has too many items")
        #expect(CollectionRules.Failure.itemRequired.message == "Collection item URI is required")
        #expect(CollectionRules.Failure.itemTooLong.message == "Collection item URI is too long")
        #expect(CollectionRules.Failure.itemInvalid.message == "Collection item URI is invalid")
        #expect(CollectionRules.Failure.coverTooLong.message == "Collection cover image URL is too long")
        #expect(CollectionRules.Failure.coverInvalid.message == "Collection cover image URL is invalid")
    }

    @Test func lengthsCountUnicodeScalarsAsSpecsDoes() {
        // A family emoji is one character on screen and five Unicode scalars.
        let family = "👨‍👩‍👧"
        #expect(family.count == 1 && family.unicodeScalars.count == 5)
        #expect(failure { () throws(CollectionRules.Failure) in _ = try CollectionRules.normalize(name: String(repeating: family, count: 20), description: "", items: [], coverImage: nil, layout: nil) } == nil, "20 × 5 = 100")
        #expect(failure { () throws(CollectionRules.Failure) in _ = try CollectionRules.normalize(name: String(repeating: family, count: 21), description: "", items: [], coverImage: nil, layout: nil) } == .nameTooLong, "105 scalars, 21 characters")
    }

    @Test func parseFollowsTheWeb() {
        let item = member("0035Q4D3H1SF0")
        let parsed = CollectionRules.parse(#"{"name":"Reading list","items":["\#(item)"],"layout":"list"}"#)
        #expect(parsed == CollectionRules.Envelope(name: "Reading list", description: "", items: [item], coverImage: nil, layout: .list), "a missing description is empty")

        #expect(CollectionRules.parse(#"{"name":"A","layout":"grid2"}"#)?.layout == .grid, "an unknown layout is Cards")
        let nullCover = CollectionRules.parse(#"{"name":"A","cover_image":null}"#)
        #expect(nullCover != nil && nullCover?.coverImage == nil, "a null cover is none")
        #expect(CollectionRules.parse(#"{"name":"A","cover_image":"https://example.com/c.png"}"#)?.coverImage == "https://example.com/c.png")

        #expect(CollectionRules.parse(#"{"name":7}"#) == nil, "the name must be a string")
        #expect(CollectionRules.parse(#"{"items":[]}"#) == nil)
        #expect(CollectionRules.parse(#"{"name":"A","description":3}"#) == nil)
        #expect(CollectionRules.parse(#"{"name":"A","description":null}"#) == nil, "the web only allows it missing")
        #expect(CollectionRules.parse(#"{"name":"A","items":"x"}"#) == nil)
        #expect(CollectionRules.parse(#"{"name":"A","items":["\#(item)",5]}"#) == nil)
        #expect(CollectionRules.parse(#"{"name":"A","cover_image":5}"#) == nil)
        #expect(CollectionRules.parse(#"{"name":"A","items":["ftp://x/y"]}"#) == nil, "what normalising refuses is no collection")
        #expect(CollectionRules.parse(#"{"name":"  "}"#) == nil)
        #expect(CollectionRules.parse("[DELETED]") == nil)
        #expect(CollectionRules.parse("[1,2]") == nil)
    }

    @Test func addingPrependsOnce() throws {
        let first = member("0035Q4D3H1SF0")
        let second = member("0035Q2WK2N3QG")
        let one = try CollectionRules.adding(first, to: try envelope())
        #expect(one.items == [first])
        let two = try CollectionRules.adding(" \(second) ", to: one)
        #expect(two.items == [second, first], "the newest first")
        #expect(try CollectionRules.adding(first, to: two) == two, "a member that is there is left alone")

        let full = try envelope(items: (0..<100).map { member(String(format: "%013d", $0)) })
        #expect(failure { () throws(CollectionRules.Failure) in _ = try CollectionRules.adding(first, to: full) } == .tooManyItems)
        #expect(failure { () throws(CollectionRules.Failure) in _ = try CollectionRules.adding("not a url", to: one) } == .itemInvalid)
    }

    @Test func removingDropsOnlyThatItem() throws {
        let first = member("0035Q4D3H1SF0")
        let second = member("0035Q2WK2N3QG")
        let third = member("0035Q1AAAAAAA")
        let all = try envelope(items: [first, second, third])
        #expect(try CollectionRules.removing(second, from: all).items == [first, third], "the order of the rest stays")
        #expect(try CollectionRules.removing(member("0035Q0C0LLECT"), from: all) == all, "a member that is not there changes nothing")
        let emptied = try CollectionRules.removing(first, from: try envelope(items: [first]))
        #expect(emptied.items.isEmpty)
        #expect(emptied.name == "Reading list", "the rest of the envelope stays")
    }

    @Test func removingMatchesByCompositeIDAcrossSpellings() throws {
        let canonical = member("0035Q4D3H1SF0")
        let other = member("0035Q2WK2N3QG")
        let v1 = "pubky://\(author)/pub/social/v1/posts/0035Q4D3H1SF0"
        let v1Version = "pubky://\(author)/pub/social/v1/posts/0035Q4D3H1SF0/0035Q4D3H1SF1.json"
        let nonCanonicalV0 = "PUBKY://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0?ref=web"
        let webLink = "https://example.com/post"

        #expect(try CollectionRules.removing(canonical, from: try envelope(items: [v1, other, webLink])).items == [other, webLink], "removes a v1 string")
        #expect(try CollectionRules.removing(canonical, from: try envelope(items: [v1Version, other])).items == [other], "removes a v1 version URI")
        #expect(try CollectionRules.removing(canonical, from: try envelope(items: [nonCanonicalV0, other])).items == [other], "removes a non-canonical v0 URI")
        #expect(try CollectionRules.removing(canonical, from: try envelope(items: [canonical, v1, nonCanonicalV0, other])).items == [other], "drops every spelling of the same post")
        #expect(try CollectionRules.removing(webLink, from: try envelope(items: [v1, webLink])).items == [v1], "non-post items still match exactly")
        #expect(try CollectionRules.adding(canonical, to: try envelope(items: [v1])).items == [v1], "adding does not duplicate an existing v1 member")
    }
}
