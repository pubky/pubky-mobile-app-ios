import Foundation
import Testing
@testable import PubkyApp

/// `SocialURI`, the port of the web's `pubky://` string helpers, over both data layouts.
struct SocialURITests {
    let author = NexusFixtures.author
    let other = SDKFixtures.pubky
    let postID = "0035Q4D3H1SF0"
    let editID = "0035Q4D3H1SG2"
    let hash = "AKSZ57W2RFKHV1EHK007FQQ8TW"

    @Test func parseSplitsAuthorityAndPathLikeTheWeb() {
        #expect(SocialURI.parse("pubky://\(author)/pub/social/v1/files/\(hash).png?v=1#x") == SocialURI.Parts(authority: author, path: "/pub/social/v1/files/\(hash).png"))
        #expect(SocialURI.parse("PUBKY://\(author)/pub/pubky.app/posts/\(postID)") == SocialURI.Parts(authority: author, path: "/pub/pubky.app/posts/\(postID)"), "the scheme is case-insensitive")
        #expect(SocialURI.parse("pubky://\(author)") == SocialURI.Parts(authority: author, path: ""), "a bare host")
        #expect(SocialURI.parse("pubky:///pub/pubky.app/posts/\(postID)") == nil, "no authority")
        #expect(SocialURI.parse("pubky://user@\(author)/pub/pubky.app/posts/\(postID)") == nil, "userinfo")
        #expect(SocialURI.parse("pubky://\(author):443/pub/pubky.app/posts/\(postID)") == nil, "a port")
        #expect(SocialURI.parse("https://pubky.app/post/\(author)/\(postID)") == nil)
        #expect(SocialURI.parse("") == nil)
    }

    @Test func postsOfBothLayoutsAndAVersionGiveTheSameCompositeID() {
        let expected = "\(author):\(postID)"
        #expect(SocialURI.compositeID("pubky://\(author)/pub/pubky.app/posts/\(postID)", domain: .posts) == expected)
        #expect(SocialURI.compositeID("pubky://\(author)/pub/social/v1/posts/\(postID)", domain: .posts) == expected)
        #expect(SocialURI.compositeID("pubky://\(author)/pub/social/v1/posts/\(postID)/\(editID).json", domain: .posts) == expected, "a versioned post")
        #expect(SocialURI.compositeID("pubky://\(other)/pub/social/v1/posts/\(postID)", domain: .posts) == "\(other):\(postID)", "another user's host")
        let versioned = SocialURI.post("pubky://\(author)/pub/social/v1/posts/\(postID)/\(editID).json")
        #expect(versioned?.author == author && versioned?.id == postID)
    }

    @Test func filesGiveTheHashOrTheZeroXID() {
        #expect(SocialURI.compositeID("pubky://\(author)/pub/social/v1/files/\(hash).png", domain: .files) == "\(author):\(hash)")
        #expect(SocialURI.compositeID("pubky://\(author)/priv/social/v1/files/\(hash).png", domain: .files) == "\(author):\(hash)", "the string helper reads /priv/ too")
        #expect(SocialURI.compositeID("pubky://\(author)/pub/pubky.app/files/0035Q4D3H1SG1", domain: .files) == "\(author):0035Q4D3H1SG1")
    }

    @Test func malformedOrForeignURIsGiveNoCompositeID() {
        #expect(SocialURI.compositeID("pubky://\(author)", domain: .posts) == nil, "a bare host")
        #expect(SocialURI.compositeID("pubky://\(author)/pub/pubky.app/posts", domain: .posts) == nil, "no id")
        #expect(SocialURI.compositeID("pubky://\(author)/pub/pubky.app/posts/", domain: .posts) == nil, "an empty id")
        #expect(SocialURI.compositeID("pubky://\(author)/pub/pubky.app/tags/ABC", domain: .posts) == nil)
        #expect(SocialURI.compositeID("pubky://\(author)/pub/social/v1/files/.png", domain: .files) == nil, "an empty hash")
        #expect(SocialURI.compositeID("https://pubky.app/post/\(author)/\(postID)", domain: .posts) == nil)
        #expect(SocialURI.compositeID("not a uri", domain: .posts) == nil)
    }

    @Test func isV1AddressIsAnyPathUnderTheV1Tree() {
        #expect(SocialURI.isV1Address("pubky://\(author)/pub/social/v1/files/\(hash).png"))
        #expect(SocialURI.isV1Address("pubky://\(author)/priv/social/v1/files/\(hash).png"))
        #expect(SocialURI.isV1Address("pubky://\(author)/pub/social/v1/files/not-a-hash"), "whether or not the data model accepts the name")
        #expect(SocialURI.isV1Address("PUBKY://\(author)/pub/social/v1/posts/\(postID)"))
        #expect(!SocialURI.isV1Address("pubky://\(author)/pub/pubky.app/files/0035Q4D3H1SG1"))
        #expect(!SocialURI.isV1Address("pubky://\(author)/pub/social/v2/files/\(hash).png"))
        #expect(!SocialURI.isV1Address("pubky://\(author)"))
        #expect(!SocialURI.isV1Address("https://example.com/pub/social/v1/files/x.png"))
    }

    @Test func compositeIDsReadMixedLayoutsInOrderWithoutRepeats() {
        let ids = NexusRepository.compositeIDs(fromPostURIs: [
            "pubky://\(author)/pub/social/v1/posts/0035B",
            "pubky://\(author)/pub/pubky.app/posts/0035A",
            "pubky://\(author)/pub/pubky.app/posts/0035B",
            "pubky://\(other)/pub/social/v1/posts/0035C/\(editID).json",
            "pubky://\(author)/pub/social/v1/files/\(hash).png",
            "https://pubky.app/post/\(author)/0035D",
        ])
        #expect(ids == ["\(author):0035B", "\(author):0035A", "\(other):0035C"], "one post in two spellings is one id")
    }
}
