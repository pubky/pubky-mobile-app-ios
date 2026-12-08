#if DEBUG
import Foundation
import UIKit

/// `-uiModerationFixtures`: a post and a profile the moderation account flagged, and a repost of that post, at the top of
/// the fake feed (`ModerationBlurUITests`). Debug builds only.
enum ModerationFixtures {
    static let argument = "-uiModerationFixtures"
    /// `-uiModerationCollection` with it: a collection the moderation account flagged is the first card of the feed.
    static let collectionArgument = "-uiModerationCollection"

    static let postID = "0035QM0D00001"
    static let repostID = "0035QM0D00002"
    static let collectionID = "0035QM0D0C0L1"
    static let text = "A post the moderator flagged"
    /// 52 z32 characters, used nowhere else.
    static let flaggedAuthor = "modfixtureauthoroz6fcu4bexs7rm13y8qihdkta9gpw5njoz6f"

    /// The moderation account's `nudity` tag, as Nexus lists it.
    static var moderatorTags: [[String: Any]] {
        [["label": "nudity", "taggers": [AppConfiguration.production.moderationID], "taggers_count": 1, "relationship": false]]
    }

    /// Flagged: `postJSON` always names `SDKFixtures.pubky` as the tagger, so the tags are replaced.
    static var moderatedPost: [String: Any] {
        var post = NexusFixtures.postJSON(id: postID, author: flaggedAuthor, content: text, indexedAt: 1_789_620_000_000)
        post["tags"] = moderatorTags
        return post
    }

    /// A collection ("Lightning Leaders") by the flagged author that the moderation account flagged.
    static var flaggedCollection: [String: Any] {
        var post = NexusFixtures.postJSON(id: collectionID, author: flaggedAuthor, content: NexusFixtures.collectionContent, indexedAt: 1_789_621_000_000, kind: "collection")
        post["tags"] = moderatorTags
        return post
    }

    /// A plain repost of the flagged post, by the fixture author.
    static var repost: [String: Any] {
        NexusFixtures.postJSON(id: repostID, content: "", indexedAt: 1_789_619_000_000, reposted: "pubky://\(flaggedAuthor)/pub/pubky.app/posts/\(postID)")
    }

    /// The flagged post's author, flagged too, with a picture (so the card draws an avatar from the CDN).
    static var flaggedUser: [String: Any] {
        var user = NexusFixtures.userJSON(id: flaggedAuthor, name: "Flagged Author", image: "pubky://\(flaggedAuthor)/pub/pubky.app/files/0035QM0D0000A")
        user["tags"] = moderatorTags
        return user
    }

    /// `base`, with the flagged post and its repost first in the feed (and the flagged collection before them, with
    /// `includingCollection`), the flagged author wherever users are read, and the flagged post wherever posts are read
    /// by id.
    static func responder(wrapping base: @escaping @Sendable (URLRequest) -> FakeHTTPClient.Response, includingCollection: Bool = false) -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
        { request in
            guard let url = request.url else { return base(request) }
            let path = url.path
            let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
            func param(_ name: String) -> String? { query.first { $0.name == name }?.value }
            let body = request.httpBody.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
            let flaggedPostKey = "\(flaggedAuthor):\(postID)"
            let repostKey = "\(NexusFixtures.author):\(repostID)"

            if path.hasSuffix("/v1/stream/posts") {
                // The feed itself, as the base routes it: not replies, bookmarks, a later page or one kind.
                let source = param("source")
                if source != "post_replies", source != "bookmarks", param("start") == nil, param("skip") == nil, param("kind") == nil {
                    return adding((includingCollection ? [flaggedCollection] : []) + [moderatedPost, repost], to: base(request), first: true)
                }
            }
            if path.hasSuffix("/v1/stream/posts/by_ids") {
                let ids = Set(body?["post_ids"] as? [String] ?? [])
                var extra: [[String: Any]] = []
                if ids.contains(flaggedPostKey) { extra.append(moderatedPost) }
                if ids.contains(repostKey) { extra.append(repost) }
                return adding(extra, to: base(request), first: false)
            }
            if path.contains("/v1/post/") {
                if path.hasSuffix("/\(postID)") { return .http(status: 200, body: NexusFixtures.data(moderatedPost)) }
                if path.hasSuffix("/\(repostID)") { return .http(status: 200, body: NexusFixtures.data(repost)) }
            }
            if path.hasSuffix("/v1/stream/users/by_ids") {
                let ids = Set(body?["user_ids"] as? [String] ?? [])
                return adding(ids.contains(flaggedAuthor) ? [flaggedUser] : [], to: base(request), first: false)
            }
            if path.hasSuffix("/v1/user/\(flaggedAuthor)") {
                return .http(status: 200, body: NexusFixtures.data(flaggedUser))
            }
            return base(request)
        }
    }

    /// `response`'s array with `extra` before or after it; `response` as it is when it is not a 200 array.
    private static func adding(_ extra: [[String: Any]], to response: FakeHTTPClient.Response, first: Bool) -> FakeHTTPClient.Response {
        guard !extra.isEmpty, case .http(let status, let body) = response, status == 200,
              let array = (try? JSONSerialization.jsonObject(with: body)) as? [[String: Any]]
        else { return response }
        return .http(status: 200, body: NexusFixtures.data(first ? extra + array : array + extra))
    }

    /// Serves a small opaque picture for any avatar, so a flagged avatar reaches the picture and its blur offline (the
    /// default loader would ask the real CDN).
    static func imageLoader() -> ImageLoader {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let picture = UIGraphicsImageRenderer(size: CGSize(width: 4, height: 4), format: format).pngData { context in
            UIColor.systemTeal.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 4, height: 4))
        }
        let loader = ImageLoader(http: FakeHTTPClient { request in
            request.url?.path.contains("/avatar/") == true ? .http(status: 200, body: picture) : .http(status: 404, body: Data())
        })
        // The flagged author's picture is in memory before the feed is drawn, so it is blurred in its first frame: a UI
        // test taps it without waiting for a load it cannot see. A 40-point avatar at 2x or 3x is decoded in the 128-pixel step.
        let avatar = NexusEndpoints(configuration: .production).avatarURL(pubky: flaggedAuthor, indexedAt: 1_757_000_000_000)
        Task { _ = await loader.image(for: ImageRequest(url: avatar, maxPixelSize: 128)) }
        return loader
    }
}
#endif
