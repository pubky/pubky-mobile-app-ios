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
        let post = try createPost(author: author, content: "  hello world  ", kind: "short", parent: nil, embed: nil, attachments: nil)
        #expect(post.id.count == 13)
        #expect(post.path == "/pub/pubky.app/posts/\(post.id)")
        #expect(post.json.contains("\"content\":\"hello world\""))
        #expect(throws: SpecsError.self) { try createPost(author: author, content: "x", kind: "nope", parent: nil, embed: nil, attachments: nil) }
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

    // MARK: Media (blob, file record, profile)

    @Test func createBlobMatchesTheHomeserverETagAndTheSpecsID() throws {
        // A 12-byte JPEG header, stored on a local homeserver: its ETag was the quoted content hash.
        let blob = try createBlob(author: author, data: Data([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01]))
        #expect(blob.id == "F9YN1FRPBR0WHXM88VKZAQ49ER")
        #expect(blob.contentHash == "en1QvxZeAcj2iEbn9VyJdl+DBW6rpwZ7xctPG3hDwqA=")
        #expect(blob.size == 12)
        #expect(blob.path == "/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER")
        #expect(blob.url == "pubky://\(author)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER")
        #expect(blobUri(author: author, blobId: blob.id) == blob.url)

        let specsVector = try createBlob(author: author, data: Data([1, 2]))
        #expect(specsVector.id == "PZBQ010FF079VVZPQG1RNFN6DR", "the specs crate's own test vector")
        #expect(specsVector.contentHash == "t9dwBA94Dp3v9rwDir6mbhCLiNCY0W0kzXSG62cQYLI=")
    }

    @Test func createBlobRejectsEmptyDataAndABadAuthor() {
        #expect(throws: SpecsError.self) { try createBlob(author: author, data: Data()) }
        #expect(throws: SpecsError.self) { try createBlob(author: "not-a-pubky", data: Data([1, 2])) }
    }

    @Test func createFileBuildsTheRecordTheWebWrites() throws {
        let src = blobUri(author: author, blobId: "F9YN1FRPBR0WHXM88VKZAQ49ER")
        let file = try createFile(author: author, name: "photo.jpg", src: src, contentType: "image/jpeg", size: 12)
        #expect(file.id.count == 13)
        #expect(file.path == "/pub/pubky.app/files/\(file.id)")
        #expect(file.url == fileUri(author: author, fileId: file.id))
        let json = try JSONSerialization.jsonObject(with: Data(file.json.utf8)) as? [String: Any]
        #expect(json?["name"] as? String == "photo.jpg")
        #expect(json?["src"] as? String == src)
        #expect(json?["content_type"] as? String == "image/jpeg")
        #expect((json?["size"] as? NSNumber)?.intValue == 12)

        #expect(throws: SpecsError.self) { try createFile(author: author, name: "a.heic", src: src, contentType: "image/heic", size: 12) }
        #expect(throws: SpecsError.self) { try createFile(author: author, name: "a.jpg", src: src, contentType: "image/jpeg", size: 0) }
    }

    @Test func createUserWritesProfileJSONWithTheImage() throws {
        let image = fileUri(author: author, fileId: "0035Q4D3H1SF0")
        let user = try createUser(author: author, name: "Alice", bio: "bio", image: image, links: [SpecsUserLink(title: "web", url: "https://pubky.app/")], status: nil)
        #expect(user.id.isEmpty)
        #expect(user.path == "/pub/pubky.app/profile.json")
        #expect(user.url == "pubky://\(author)/pub/pubky.app/profile.json")
        let json = try JSONSerialization.jsonObject(with: Data(user.json.utf8)) as? [String: Any]
        #expect(json?["name"] as? String == "Alice")
        #expect(json?["image"] as? String == image)
    }

    @Test func bothRustLibrariesWorkInTheSameProcess() throws {
        _ = try createFollow(author: author, followee: followee)
        let deepLink = parseDeepLink(url: "pubkyauth://signin?caps=/pub/pubky.app/:rw&secret=kqnceEMgrNQM_xi06oQXjA3cJHX_RQmw1BY6JE1bse8&relay=https://httprelay.pubky.app/inbox")
        #expect(deepLink[0] == "false")
    }

    // MARK: Articles and edits

    @Test func editPostKeepsTheIDAndOnlyTheContentChanges() throws {
        let created = try createPost(author: author, content: "old", kind: "short", parent: nil, embed: nil, attachments: nil)
        let edited = try editPost(author: author, postId: created.id, content: "  new  ", kind: "short", parent: nil, embed: nil, attachments: nil, lock: nil)
        #expect(edited.id == created.id)
        #expect(edited.path == created.path)
        #expect(edited.url == created.url)
        #expect(edited.json.contains("\"content\":\"new\""))
        #expect(!edited.json.contains("lock"), "an unlocked post is written without a lock field")

        let original = postUri(author: author, postId: "0034A0X7NJ52G")
        let file = fileUri(author: author, fileId: "0035Q4D3H1SF0")
        let lock = "pubky://\(author)/pub/locks/abc"
        let kept = try editPost(
            author: author, postId: created.id, content: "new", kind: "image", parent: original,
            embed: SpecsPostEmbed(uri: original, kind: "short"), attachments: [file], lock: lock
        )
        let json = try JSONSerialization.jsonObject(with: Data(kept.json.utf8)) as? [String: Any]
        #expect(json?["kind"] as? String == "image")
        #expect(json?["parent"] as? String == original)
        #expect((json?["embed"] as? [String: Any])?["uri"] as? String == original)
        #expect(json?["attachments"] as? [String] == [file])
        #expect(json?["lock"] as? String == lock)

        #expect(throws: SpecsError.self) { try editPost(author: author, postId: created.id, content: "", kind: "short", parent: nil, embed: nil, attachments: nil, lock: nil) }
        #expect(throws: SpecsError.self) { try editPost(author: author, postId: "0000000000000", content: "new", kind: "short", parent: nil, embed: nil, attachments: nil, lock: nil) }
    }

    @Test func articleContentIsWhatJSONStringifyWrites() {
        // JSON.stringify({ title: title.trim(), body: body.trim() }) in the web's order, trimmed as JavaScript trims.
        #expect(articleContent(title: " A \"T\" ", body: "\n x\\y\n") == #"{"title":"A \"T\"","body":"x\\y"}"#)
        #expect(articleContent(title: "t", body: "a\u{1}b") == #"{"title":"t","body":"a\u0001b"}"#)
        #expect(articleContent(title: "\u{FEFF}T\u{3000}", body: "\u{85}b") == "{\"title\":\"T\",\"body\":\"\u{85}b\"}", "U+FEFF is trimmed, U+0085 is kept")
    }
}
