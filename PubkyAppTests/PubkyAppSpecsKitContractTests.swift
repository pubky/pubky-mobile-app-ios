import Foundation
import PubkyAppSpecsKit
import PubkyCoreKit
import Testing

/// Contract gate for PubkyAppSpecsKit (pubky-app-specs 0.8 through UniFFI as a dynamic framework):
/// ids and paths must match the npm package, and the framework must coexist with PubkyCore's static
/// library in one process.
struct PubkyAppSpecsKitContractTests {
    let author = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy"
    let followee = "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy"

    @Test func createFollowProducesPathURLAndJSON() throws {
        let follow = try createFollow(author: author, followee: followee)
        #expect(follow.id == followee)
        #expect(follow.path == "/pub/pubky.app/follows/\(followee)")
        #expect(follow.url == "pubky://\(author)/pub/pubky.app/follows/\(followee)")
        let json = try JSONSerialization.jsonObject(with: Data(follow.json.utf8)) as? [String: Any]
        #expect((json?["created_at"] as? NSNumber) != nil)
    }

    @Test func createTagHashesLikeTheWebApp() throws {
        // Vector from the JS package: new PubkySpecsBuilder(author).createTag(uri, "Pubky ").meta.id
        let uri = "pubky://\(followee)/pub/pubky.app/posts/0035Q4D3H1SF0"
        let tag = try createTag(author: author, uri: uri, label: "Pubky ")
        #expect(tag.path.hasPrefix("/pub/pubky.app/tags/"))
        #expect(tag.json.contains("\"label\":\"pubky\""), "label is sanitized (lowercased, trimmed)")
        #expect(tag.id == "8Q3MK6KBDZDWXGH4HD1MY10EC8", "identical to the npm package for the same uri + label")
    }

    @Test func createPostMintsTimestampIdAndRejectsBadKind() throws {
        let post = try createPost(author: author, content: "  hello world  ", kind: "short", parent: nil, attachments: nil)
        #expect(post.id.count == 13)
        #expect(post.path == "/pub/pubky.app/posts/\(post.id)")
        #expect(post.json.contains("\"content\":\"hello world\""))
        #expect(throws: SpecsError.self) { try createPost(author: author, content: "x", kind: "nope", parent: nil, attachments: nil) }
    }

    @Test func validationErrorsSurfaceAsSwiftErrors() {
        #expect(throws: SpecsError.self) { try createFollow(author: author, followee: "not-a-pubky") }
    }

    @Test func parseURIAndLimits() throws {
        let parsed = try parseUri(uri: "pubky://\(author)/pub/pubky.app/posts/0035Q4D3H1SF0")
        #expect(parsed.userId == author)
        #expect(parsed.resourceId == "0035Q4D3H1SF0")
        let limits = try JSONSerialization.jsonObject(with: Data(validationLimitsJson().utf8)) as? [String: Any]
        #expect(limits?.isEmpty == false)
    }

    @Test func bothRustLibrariesWorkInTheSameProcess() throws {
        _ = try createFollow(author: author, followee: followee)
        let deepLink = parseDeepLink(url: "pubkyauth://signin?caps=/pub/pubky.app/:rw&secret=kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8&relay=https://httprelay.pubky.app/inbox")
        #expect(deepLink[0] == "false")
    }
}
