import Foundation
import PubkyAppSpecsKit
import Testing

/// Contract gate for PubkyAppSpecsKit (pubky-app-specs 0.8.1 through UniFFI as a dynamic framework):
/// ids and paths must match the npm package.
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

    // MARK: Bookmarks, saved feeds and collections

    @Test func createBookmarkHashesTheURIAsSpecsDoes() throws {
        // The specs crate's own vector (`models/bookmark.rs`, `test_create_bookmark_id`).
        let uri = postUri(author: "user_id", postId: "post_id")
        let bookmark = try createBookmark(author: author, uri: uri)
        #expect(bookmark.id == "2GN0JCHX9NYXPECQDS8KSMSE7M")
        #expect(bookmark.path == "/pub/pubky.app/bookmarks/2GN0JCHX9NYXPECQDS8KSMSE7M")
        #expect(bookmark.url == "pubky://\(author)/pub/pubky.app/bookmarks/2GN0JCHX9NYXPECQDS8KSMSE7M")
        let json = try JSONSerialization.jsonObject(with: Data(bookmark.json.utf8)) as? [String: Any]
        #expect(json?["uri"] as? String == uri)
        #expect((json?["created_at"] as? NSNumber) != nil)
        #expect(throws: SpecsError.self) { try createBookmark(author: author, uri: "not a uri") }
    }

    @Test func createFeedKeepsItsIDAcrossNameAndIcon() throws {
        let config = SpecsFeedConfig(tags: ["bitcoin", "pubky"], domainTags: nil, reach: "all", layout: "cards", sort: "recent", content: nil)
        let feed = try createFeed(author: author, name: "Mining", icon: "activity", config: config)
        let renamed = try createFeed(author: author, name: " Mining news ", icon: "Pickaxe", config: config)
        #expect(feed.id == renamed.id, "the id hashes the config only")
        #expect(feed.path == "/pub/pubky.app/feeds/\(feed.id)")
        #expect(feed.url == feedUri(author: author, feedId: feed.id))
        let json = try JSONSerialization.jsonObject(with: Data(renamed.json.utf8)) as? [String: Any]
        #expect(json?["name"] as? String == "Mining news")
        #expect(json?["icon"] as? String == "pickaxe")
        let stored = json?["feed"] as? [String: Any]
        #expect(stored?["layout"] as? String == "cards")
        #expect(stored?["domain_tags"] == nil, "left out when there are none")
        #expect(throws: SpecsError.self) {
            try createFeed(author: author, name: "Mining", icon: "activity", config: SpecsFeedConfig(tags: ["a"], domainTags: nil, reach: "galaxy", layout: "columns", sort: "recent", content: nil))
        }
    }

    @Test func createCollectionPostWritesTheEnvelope() throws {
        let member = postUri(author: author, postId: "0035Q4D3H1SF0")
        let post = try createCollectionPost(author: author, name: "Reading list", description: "", items: [member], coverImage: nil, layout: "grid")
        #expect(post.id.count == 13)
        #expect(post.path == "/pub/pubky.app/posts/\(post.id)")
        let json = try JSONSerialization.jsonObject(with: Data(post.json.utf8)) as? [String: Any]
        #expect(json?["kind"] as? String == "collection")
        #expect(json?["content"] as? String == #"{"name":"Reading list","description":"","items":["\#(member)"],"layout":"grid"}"#)
        #expect(throws: SpecsError.self) { try createCollectionPost(author: author, name: "  ", description: "", items: [], coverImage: nil, layout: "grid") }
        #expect(throws: SpecsError.self) { try createCollectionPost(author: author, name: "A", description: "", items: ["https://pubky.app/"], coverImage: nil, layout: "grid") }
    }

    @Test func editCollectionPostKeepsTheLock() throws {
        let created = try createCollectionPost(author: author, name: "Reading list", description: "", items: [], coverImage: nil, layout: "grid")
        var stored = try #require(try JSONSerialization.jsonObject(with: Data(created.json.utf8)) as? [String: Any])
        let lock = "pubky://\(author)/pub/lock/1"
        stored["lock"] = lock
        let storedJSON = String(decoding: try JSONSerialization.data(withJSONObject: stored), as: UTF8.self)
        let member = postUri(author: author, postId: "0035Q4D3H1SF0")

        let edited = try editCollectionPost(author: author, postId: created.id, postJson: storedJSON, name: "Reading list", description: "", items: [member], coverImage: nil, layout: "grid")
        #expect(edited.id == created.id)
        #expect(edited.url == created.url)
        let json = try JSONSerialization.jsonObject(with: Data(edited.json.utf8)) as? [String: Any]
        #expect(json?["lock"] as? String == lock)
        #expect((json?["content"] as? String)?.contains(member) == true)
        #expect(throws: SpecsError.self) { try editCollectionPost(author: author, postId: "not-an-id", postJson: storedJSON, name: "A", description: "", items: [], coverImage: nil, layout: "grid") }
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

    // MARK: Social v1 reads (pubky-social-specs 1.0.0-rc.2), the CI-run copy of src/social_v1.rs's vectors

    @Test func v1MediaFilenameIsTheRawFilenameOfV1PublicMediaOnly() {
        let hash = "AKSZ57W2RFKHV1EHK007FQQ8TW"
        for ext in ["jpg", "png", "mp4"] {
            #expect(v1MediaFilename(uri: "pubky://\(author)/pub/social/v1/files/\(hash).\(ext)") == "\(hash).\(ext)")
        }
        let refused = [
            "pubky://\(author)/pub/pubky.app/files/0034A0X7NJ52G",
            "pubky://\(author)/priv/social/v1/files/\(hash).png",
            hash,
            "pubky://\(author)",
            "pubky://\(author)/pub/pubky.app/posts/0034A0X7NJ52G",
            "pubky://\(author)/pub/social/v1/files/\(hash)",
        ]
        for uri in refused {
            #expect(v1MediaFilename(uri: uri) == nil, "\(uri)")
        }
    }

    @Test func mediaTypeForFilenameReversesTheSpecsTableFirstWins() {
        let expected: [(String, String)] = [
            ("bin", "application/octet-stream"), ("css", "text/css"), ("csv", "text/csv"), ("gif", "image/gif"),
            ("html", "text/html"), ("jpg", "image/jpeg"), ("js", "application/javascript"), ("json", "application/json"),
            ("mp3", "audio/mpeg"), ("mp4", "video/mp4"), ("mpeg", "video/mpeg"), ("pdf", "application/pdf"),
            ("png", "image/png"), ("svg", "image/svg+xml"), ("txt", "text/plain"), ("wav", "audio/wav"),
            ("webp", "image/webp"), ("xml", "application/xml"), ("zip", "application/zip"),
        ]
        for (ext, type) in expected {
            #expect(mediaTypeForFilename(filename: "AKSZ57W2RFKHV1EHK007FQQ8TW.\(ext)") == type, "\(ext)")
        }
        #expect(mediaTypeForFilename(filename: "AKSZ57W2RFKHV1EHK007FQQ8TW.heic") == "application/octet-stream")
    }
}
