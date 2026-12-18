import Foundation
import PubkyAppSpecsKit
import Testing

/// Contract gate for PubkyAppSpecsKit (pubky-social-specs through UniFFI as a dynamic framework; the 0.x builders use
/// its `legacy_v0` module, the frozen pubky-app-specs 0.8.1 model): ids and paths must match the npm package.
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

    // MARK: Social v1 builders, editors, deletion planners and migrator transforms

    @Test func v1URIBuildersParserAndLimits() throws {
        let postId = "0035Q4D3H1SF0"
        let editId = "0035Q4D3H1SF2"
        #expect(v1UserUri(userId: author) == "pubky://\(author)/pub/social/v1/profile.json")
        #expect(v1PostUri(author: author, postId: postId) == "pubky://\(author)/pub/social/v1/posts/\(postId)")
        #expect(v1FollowUri(author: author, followee: followee) == "pubky://\(author)/pub/social/v1/follows/\(followee).json")
        #expect(v1MuteUri(author: author, mutee: followee) == "pubky://\(author)/priv/social/v1/mutes/\(followee).json")
        #expect(v1TagUri(author: author, tagId: "8Q3MK6KBDZDWXGH4HD1MY10EC8") == "pubky://\(author)/pub/social/v1/tags/8Q3MK6KBDZDWXGH4HD1MY10EC8.json")
        #expect(v1FileUri(author: author, filename: "PZBQ010FF079VVZPQG1RNFN6DR.png") == "pubky://\(author)/pub/social/v1/files/PZBQ010FF079VVZPQG1RNFN6DR.png")
        #expect(v1FeedUri(author: author, feedId: "8Q3MK6KBDZDWXGH4HD1MY10EC8") == "pubky://\(author)/priv/social/v1/feeds/8Q3MK6KBDZDWXGH4HD1MY10EC8.json")
        #expect(v1ListPrefix(userId: author) == "pubky://\(author)/pub/social/v1/")
        #expect(v1PrivateListPrefix(userId: author) == "pubky://\(author)/priv/social/v1/")
        #expect(v1SanitizeTagLabel(label: "  Pubky  ") == "pubky")

        let parsed = try v1ParseUri(uri: "pubky://\(author)/pub/social/v1/posts/\(postId)/\(editId).json")
        #expect(parsed.userId == author)
        #expect(parsed.visibility == "pub")
        #expect(parsed.resource == "posts")
        #expect(parsed.resourceId == postId)
        #expect(parsed.editId == editId)

        let limits = try JSONSerialization.jsonObject(with: Data(v1ValidationLimitsJson().utf8)) as? [String: Any]
        #expect(limits?.isEmpty == false)
    }

    @Test func v1SimpleObjectsFollowMuteTagBookmarkFileAndUser() throws {
        let follow = try v1CreateFollow(author: author, followee: followee)
        #expect(follow.id == followee)
        #expect(follow.path == "/pub/social/v1/follows/\(followee).json")
        #expect(follow.url == v1FollowUri(author: author, followee: followee))
        #expect(v1ReadsObject(url: follow.url, bytes: Data(follow.json.utf8)))

        let mute = try v1CreateMute(author: author, mutee: followee)
        #expect(mute.id == followee)
        #expect(mute.path == "/priv/social/v1/mutes/\(followee).json")
        #expect(mute.url == v1MuteUri(author: author, mutee: followee))
        #expect(v1ReadsObject(url: mute.url, bytes: Data(mute.json.utf8)))

        let postTarget = v1PostUri(author: followee, postId: "0035Q4D3H1SF0")
        let tag = try v1CreateTag(author: author, uri: postTarget, label: "  Pubky ")
        #expect(tag.path == "/pub/social/v1/tags/\(tag.id).json")
        #expect(tag.json.contains("\"label\":\"pubky\""))
        #expect(v1ReadsObject(url: tag.url, bytes: Data(tag.json.utf8)))

        let bookmark = try v1CreateBookmark(author: author, target: postTarget)
        let expectedFilename = try v1BookmarkFilename(target: postTarget)
        #expect(bookmark.id == expectedFilename)
        #expect(bookmark.path == "/priv/social/v1/bookmarks/\(expectedFilename).json")
        #expect(bookmark.url == v1BookmarkUri(author: author, filename: expectedFilename))
        #expect(try v1BookmarkTarget(filename: expectedFilename, json: bookmark.json) == postTarget)

        let media = try v1CreateFile(author: author, data: Data([1, 2]), contentType: "image/png")
        #expect(media.id == "PZBQ010FF079VVZPQG1RNFN6DR", "matches pubky-social-specs BLAKE3 KAT")
        #expect(media.filename == "PZBQ010FF079VVZPQG1RNFN6DR.png")
        #expect(media.path == "/pub/social/v1/files/PZBQ010FF079VVZPQG1RNFN6DR.png")
        #expect(media.url == v1FileUri(author: author, filename: media.filename))
        #expect(media.size == 2)
        #expect(media.contentHash == "t9dwBA94Dp3v9rwDir6mbhCLiNCY0W0kzXSG62cQYLI=")
        #expect(v1HashBytes(bytes: Data([1, 2])) == media.id)
        #expect(throws: SpecsError.self) { try v1CreateFile(author: author, data: Data(), contentType: "image/png") }

        let existingProfile = #"{"name":"Old","future_field":{"nested":true}}"#
        let user = try v1CreateUser(
            author: author, name: "Alice", bio: "hello", image: media.url,
            links: [SpecsUserLink(title: "web", url: "https://pubky.app/")], status: "online",
            existingJson: existingProfile
        )
        #expect(user.path == "/pub/social/v1/profile.json")
        #expect(user.url == v1UserUri(userId: author))
        let userJSON = try #require(try JSONSerialization.jsonObject(with: Data(user.json.utf8)) as? [String: Any])
        #expect(userJSON["name"] as? String == "Alice")
        #expect(userJSON["image"] as? String == media.url)
        #expect((userJSON["future_field"] as? [String: Any])?["nested"] as? Bool == true, "unknown fields survive edits")
    }

    @Test func v1VersionedPostsArticlesCollectionsAndFeedsPreserveUnknownFields() throws {
        let media = try v1CreateFile(author: author, data: Data([1, 2]), contentType: "image/png")
        let created = try v1CreatePost(
            author: author, content: "  hello v1  ", kind: "image", parent: nil, embed: nil,
            attachments: [V1Attachment(uri: media.url, alt: "preview", name: "a.png")], lock: nil
        )
        #expect(created.id == created.editId)
        #expect(created.path == "/pub/social/v1/posts/\(created.id)/\(created.editId).json")
        #expect(created.url == v1PostUri(author: author, postId: created.id))
        #expect(created.versionUrl == "pubky://\(author)\(created.path)")
        #expect(v1ReadsObject(url: created.versionUrl, bytes: Data(created.json.utf8)))

        var storedPost = try #require(try JSONSerialization.jsonObject(with: Data(created.json.utf8)) as? [String: Any])
        storedPost["client_ext"] = "keep-me"
        let storedPostJSON = String(decoding: try JSONSerialization.data(withJSONObject: storedPost), as: UTF8.self)
        let editedPost = try v1EditPost(
            author: author, postId: created.id, headEditId: created.editId,
            existingJson: storedPostJSON, content: "edited v1"
        )
        #expect(editedPost.id == created.id)
        #expect(editedPost.editId > created.editId)
        let editedPostJSON = try #require(try JSONSerialization.jsonObject(with: Data(editedPost.json.utf8)) as? [String: Any])
        #expect(editedPostJSON["content"] as? String == "edited v1")
        #expect(editedPostJSON["client_ext"] as? String == "keep-me")

        let article = try v1CreateArticle(
            author: author, title: "Title", body: "Body", coverImage: media.url,
            attachments: [V1Attachment(uri: media.url, alt: nil, name: nil)], lock: nil
        )
        let editedArticle = try v1EditArticle(
            author: author, postId: article.id, headEditId: article.editId,
            existingJson: article.json, title: "New Title", body: "New Body", coverImage: nil
        )
        #expect(editedArticle.id == article.id)
        #expect(editedArticle.editId > article.editId)
        let editedArticleOuter = try #require(try JSONSerialization.jsonObject(with: Data(editedArticle.json.utf8)) as? [String: Any])
        let editedArticleContentStr = try #require(editedArticleOuter["content"] as? String)
        let editedArticleContent = try #require(try JSONSerialization.jsonObject(with: Data(editedArticleContentStr.utf8)) as? [String: Any])
        #expect(editedArticleContent["title"] as? String == "New Title")
        #expect(editedArticleContent["body"] as? String == "New Body")
        #expect(editedArticleContent["cover_image"] == nil)

        let collection = try v1CreateCollection(
            author: author, name: "Saved", description: "desc",
            items: [V1CollectionItem(uri: created.url, note: "great")],
            coverImage: media.url, layout: "grid"
        )
        let editedCollection = try v1EditCollection(
            author: author, postId: collection.id, headEditId: collection.editId,
            existingJson: collection.json, name: "Saved 2", description: nil,
            items: [V1CollectionItem(uri: created.url, note: "updated")],
            coverImage: nil, layout: "list"
        )
        #expect(editedCollection.id == collection.id)
        #expect(editedCollection.editId > collection.editId)
        let editedCollectionOuter = try #require(try JSONSerialization.jsonObject(with: Data(editedCollection.json.utf8)) as? [String: Any])
        let editedCollectionContentStr = try #require(editedCollectionOuter["content"] as? String)
        let editedCollectionContent = try #require(try JSONSerialization.jsonObject(with: Data(editedCollectionContentStr.utf8)) as? [String: Any])
        let editedItems = try #require(editedCollectionContent["items"] as? [[String: Any]])
        #expect(editedItems.first?["note"] as? String == "updated")

        let feed = try v1CreateFeed(
            author: author, name: "Mining", icon: "activity",
            config: V1FeedConfig(tags: ["bitcoin"], domainTags: nil, reach: "all", layout: "cards", sort: "recent", content: nil)
        )
        #expect(feed.path == "/priv/social/v1/feeds/\(feed.id).json")
        #expect(feed.url == v1FeedUri(author: author, feedId: feed.id))
        #expect(v1ReadsObject(url: feed.url, bytes: Data(feed.json.utf8)))
    }

    @Test func v1DeletionPlannersOrderLegacyBeforeV1AndSurfaceMediaGCCandidates() throws {
        let followPaths = try v1DeletionPaths(kind: "follow", id: followee, listings: [])
        #expect(followPaths == ["/pub/pubky.app/follows/\(followee)", "/pub/social/v1/follows/\(followee).json"])

        let media = try v1CreateFile(author: author, data: Data([1, 2]), contentType: "image/png")
        let post = try v1CreatePost(
            author: author, content: "with media", kind: "image", parent: nil, embed: nil,
            attachments: [V1Attachment(uri: media.url, alt: nil, name: nil)], lock: nil
        )
        let legacyPost = "/pub/pubky.app/posts/\(post.id)"
        let plan = try v1PlanPostDelete(
            owner: author, postId: post.id,
            legacyPaths: [legacyPost], v1PublicPaths: [post.path], v1PrivatePaths: [],
            versionJsons: [post.json]
        )
        #expect(plan.deletes == [legacyPost, post.path])
        #expect(plan.mediaGcCandidates == [media.path])

        let v0FilePath = "/pub/pubky.app/files/0035Q4D3H1SF0"
        let v0BlobSrc = "pubky://\(author)/pub/pubky.app/blobs/\(media.id)"
        let filePaths = try v1DeletionPaths(kind: "file", id: media.id, listings: [
            .v0File(path: v0FilePath, src: v0BlobSrc),
            .path(path: media.path),
        ])
        #expect(filePaths == [
            v0FilePath,
            "/pub/pubky.app/blobs/\(media.id)",
            media.path,
            "/priv/social/v1/files/\(media.filename)",
        ])
    }

    @Test func v1MigrationTransformsV0ObjectsAndBlobsEndToEnd() throws {
        #expect(v1TransformRev() == 4)

        let migration = try v1CreateMigration(owner: author)
        let bytes = Data([1, 2])
        let hash = v1HashBytes(bytes: bytes)
        let v0Blob = "pubky://\(author)/pub/pubky.app/blobs/\(hash)"
        let v0FilePath = "/pub/pubky.app/files/0035Q4D3H1SF0"
        let v0FileJSON = #"{"name":"pic.png","src":"\#(v0Blob)","content_type":"image/png","size":2,"created_at":1700000000000}"#

        let fileOutcome = migration.migrateObject(v0Path: v0FilePath, bytes: Data(v0FileJSON.utf8))
        #expect(fileOutcome == .migrated(writes: [], dropped: []))

        let blobOutcome = migration.migrateBlobDestination(
            v0Path: "/pub/pubky.app/blobs/\(hash)", size: UInt64(bytes.count), hash: hash
        )
        let expectedMediaPath = "/pub/social/v1/files/\(hash).png"
        #expect(blobOutcome == .migrated(
            writes: [V1MigrationWrite(path: expectedMediaPath, url: "pubky://\(author)\(expectedMediaPath)", bytes: Data())],
            dropped: []
        ))

        let v0PostJSON = #"{"content":"hello","kind":"image","attachments":["pubky://\#(author)\#(v0FilePath)"]}"#
        let postOutcome = migration.migrateObject(v0Path: "/pub/pubky.app/posts/0035Q4D3H1SF0", bytes: Data(v0PostJSON.utf8))
        if case .migrated(let writes, let dropped) = postOutcome {
            #expect(writes.count == 1)
            #expect(dropped.isEmpty)
            #expect(writes[0].path == "/pub/social/v1/posts/0035Q4D3H1SF0/0035Q4D3H1SF0.json")
            #expect(v1ReadsObject(url: writes[0].url, bytes: writes[0].bytes))
        } else {
            Issue.record("Expected migrated post outcome, got \(postOutcome)")
        }

        let malformed = migration.migrateObject(v0Path: "/pub/pubky.app/follows/\(followee)", bytes: Data("{".utf8))
        if case .skipped(let category, _) = malformed {
            #expect(!category.isEmpty)
        } else {
            Issue.record("Expected skipped outcome for malformed JSON, got \(malformed)")
        }

        #expect(v1StableKey(ownerRelativePath: "/pub/pubky.app/posts/0035Q4D3H1SF0") == .key(key: "posts/0035Q4D3H1SF0"))
        #expect(v1StableKey(ownerRelativePath: v0FilePath) == .needsDeref(tsid: "0035Q4D3H1SF0"))
        #expect(v1LegacyMediaKey(v0FileSrc: v0Blob) == "files/\(hash)")
    }

    @Test func hasCapabilitiesMatchesPubkyCommonAndWebVectors() {
        let socialV1 = "/pub/pubky.app/:rw,/pub/social/v1/:rw,/priv/social/v1/:rw,/priv/app.pubky/v1/:rw"
        #expect(hasCapabilities(granted: ["/:rw"], required: socialV1))
        #expect(hasCapabilities(granted: ["/:rwe"], required: socialV1))
        #expect(hasCapabilities(
            granted: ["/pub/pubky.app/:rw", "/pub/social/v1/:rw", "/priv/social/v1/:rw", "/priv/app.pubky/v1/:rw"],
            required: socialV1
        ))
        #expect(!hasCapabilities(granted: ["/pub/pubky.app/:rw"], required: socialV1))
        #expect(!hasCapabilities(granted: ["/:e"], required: "/pub/pubky.app/:rw"))
        #expect(hasCapabilities(granted: ["/priv/:r", "/priv/social/:w"], required: "/priv/social/:rw"))
        #expect(!hasCapabilities(granted: ["/priv/social:r"], required: "/priv/social/item:r"))
        #expect(!hasCapabilities(granted: ["/priv/social/:x"], required: "/priv/social/:r"))
        #expect(!hasCapabilities(granted: ["/:rw"], required: "/priv/social/../:rw"))
    }
}
