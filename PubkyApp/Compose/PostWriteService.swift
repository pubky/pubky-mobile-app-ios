import Foundation
import PubkyAppSpecsKit

/// A post, reply or repost built by `pubky-app-specs` and ready to PUT: everything needed to send it (again) and to
/// show it locally before Nexus has it. Plain fields, so it can be kept across retries and compared.
///
/// The id is a timestamp minted by specs, so the object is created once per attempt at publishing and the
/// same one is re-sent on retry. Editing the text or tags means preparing a new one.
struct PreparedPost: Equatable, Sendable {
    let id: String
    /// `/pub/pubky.app/posts/{id}`.
    let path: String
    /// `pubky://{author}/pub/pubky.app/posts/{id}`: where it is PUT, and the target of its tags.
    let url: String
    let json: String
    /// The content as specs stored it (trimmed), read back from `json`.
    let content: String
    let kind: PostKind
    /// `pubky://…/posts/{id}` of the post replied to; nil for a root post.
    let parentURI: String?
    /// `author:id` of the post replied to.
    let parentCompositeID: String?
    /// Sanitized labels to write once the post is accepted: explicit first, then hashtags, at most `maxTags`.
    let tagLabels: [String]
    let authorPubky: String
    /// File URIs (`pubky://…/files/{id}`) in the order added; empty for a text-only post.
    var attachments: [String] = []
    /// `pubky://…/posts/{id}` of the post reposted (the embed); nil when this is not a repost.
    var repostedURI: String? = nil

    /// `author:id`, the id Nexus and the caches use.
    var compositeID: String { "\(authorPubky):\(id)" }

    /// A repost with no text and no attachments of its own (web `isSimpleRepost`): its tags go on the reposted post.
    var isPlainRepost: Bool { repostedURI != nil && content.isEmpty && attachments.isEmpty }

    /// Where the tags are written (web `resolveTagTargetCompositeIdForPostCreate`): the reposted post for a plain
    /// repost, else this post.
    var tagTargetURI: String {
        if isPlainRepost, let repostedURI { return repostedURI }
        return SocialWriteService.postURI(author: authorPubky, id: id)
    }
}

/// The post a repost points at: who wrote it, its id and its kind (specs stores the kind in the embed).
struct RepostTarget: Equatable, Sendable {
    let author: String
    let id: String
    let kind: String
}

/// A file record a post points at: its URI, and the MIME type it describes (for the post's kind).
struct PostAttachment: Equatable, Sendable {
    /// `pubky://{author}/pub/pubky.app/files/{id}`.
    let uri: String
    let contentType: String
}

/// Which tags of a post landed. A failed one never fails the post.
struct TagWriteOutcome: Equatable, Sendable {
    var written: [String] = []
    var failed: [String] = []
}

/// Writes posts, replies and reposts (web `PostController.commitCreate` → `PostApplication.commitCreate`): build with
/// specs, PUT, then one tag per label. Built on `SocialWriteService`, which stays the only type that
/// touches the SDK and the session.
struct PostWriteService: Sendable {
    let service: SocialWriteService

    /// Builds the object; nothing is written. `.invalid` when the trimmed text is empty (and there are no
    /// attachments and it is not a repost) or over `ComposeRules.postMaxLength`, when an explicit tag is not a valid
    /// label (or there are more than `maxTags`), or when specs rejects the object (more than 10 attachments, say).
    /// `attachments` go into the post in the order given, and decide its kind when the text has no link (web
    /// `inferContentKind`). `original` makes it a repost (web `commitCreate` with `originalPostId`), which may have no
    /// text at all.
    func prepare(content: String, replyingTo parent: (author: String, id: String)?, reposting original: RepostTarget? = nil, explicitTags: [String], attachments: [PostAttachment] = []) throws(SocialWriteError) -> PreparedPost {
        let count = ComposeRules.characterCount(content)
        guard count > 0 || !attachments.isEmpty || original != nil else { throw .invalid("empty content") }
        guard count <= ComposeRules.postMaxLength else { throw .invalid("content over \(ComposeRules.postMaxLength) characters") }

        let explicit = try Self.sanitizedExplicitTags(explicitTags)

        let kind = ComposeRules.inferKind(content, attachmentContentTypes: attachments.map(\.contentType))
        let parentURI = parent.map { SocialWriteService.postURI(author: $0.author, id: $0.id) }
        let embed = original.map { SpecsPostEmbed(uri: SocialWriteService.postURI(author: $0.author, id: $0.id), kind: $0.kind) }
        let repostedURI = embed?.uri
        let object = try service.postObject(content: content, kind: kind.rawValue, parent: parentURI, embed: embed, attachments: attachments.map(\.uri))
        let stored = Self.stringField("content", in: object.json) ?? content.trimmingCharacters(in: .whitespacesAndNewlines)

        return PreparedPost(
            id: object.id,
            path: object.path,
            url: object.url,
            json: object.json,
            content: stored,
            kind: kind,
            parentURI: parentURI,
            parentCompositeID: parent.map { "\($0.author):\($0.id)" },
            tagLabels: ComposeRules.mergeTagLabels(explicit: explicit, extracted: ComposeRules.hashtagLabels(in: stored), max: ComposeRules.maxTags),
            authorPubky: service.pubky,
            attachments: attachments.map(\.uri),
            repostedURI: repostedURI
        )
    }

    /// An article (web `usePost.post` with `isArticle` → `PostController.commitCreate`): kind `long`, `content` the
    /// `SocialWriteService.articleJSON` envelope, `attachments` its cover (none or one), tags the explicit ones then
    /// the hashtags of the body (`ArticleRules.hashtagLabels`, never the title), at most `ComposeRules.maxTags`.
    /// Nothing is written. `.invalid` unless `ArticleRules.canPublish(title:body:)`, when an explicit tag is not a
    /// valid label (or there are more than `maxTags`), or when specs rejects the object.
    func prepareArticle(title: String, body: String, explicitTags: [String], attachments: [PostAttachment] = []) throws(SocialWriteError) -> PreparedPost {
        guard ArticleRules.canPublish(title: title, body: body) else { throw .invalid("an article needs a title and a body within their limits") }
        let explicit = try Self.sanitizedExplicitTags(explicitTags)

        let envelope = SocialWriteService.articleJSON(title: title, body: body)
        let object = try service.postObject(content: envelope, kind: PostKind.long.rawValue, parent: nil, attachments: attachments.map(\.uri))
        let stored = Self.stringField("content", in: object.json) ?? envelope
        let hashtags = ArticleContent.parse(stored).map { ArticleRules.hashtagLabels(inBody: $0.body) } ?? []

        return PreparedPost(
            id: object.id,
            path: object.path,
            url: object.url,
            json: object.json,
            content: stored,
            kind: .long,
            parentURI: nil,
            parentCompositeID: nil,
            tagLabels: ComposeRules.mergeTagLabels(explicit: explicit, extracted: hashtags, max: ComposeRules.maxTags),
            authorPubky: service.pubky,
            attachments: attachments.map(\.uri),
            repostedURI: nil
        )
    }

    /// A content-only edit of the viewer's own post (web `PostController.commitEdit` without attachment changes): the
    /// same id, path and URL, with the stored kind, parent, attachments and lock, and the repost's embed with its
    /// original's kind. Nothing is written, and no tag labels: an edit writes none. `.invalid` for another author's
    /// post, a kind the composer does not write (a collection, or one `PostKind` does not know), a repost whose
    /// original is not loaded (`original == nil`: the web would drop the embed), no text when the post has no
    /// attachments, or text past `ComposeRules.postMaxLength` for a kind other than `long`.
    func prepareEdit(of original: TimelinePost, content: String) throws(SocialWriteError) -> PreparedPost {
        guard original.details.author == service.pubky else { throw .invalid("only the author can edit a post") }
        guard let kind = PostKind(rawValue: original.details.kind), kind != .collection else { throw .invalid("unsupported post kind: \(original.details.kind)") }
        let attachments = (original.details.attachments ?? []).isEmpty ? nil : original.details.attachments
        let count = ComposeRules.characterCount(content)
        guard count > 0 || attachments != nil else { throw .invalid("empty content") }
        if kind != .long {
            guard count <= ComposeRules.postMaxLength else { throw .invalid("content over \(ComposeRules.postMaxLength) characters") }
        }
        var embed: SpecsPostEmbed?
        if let reposted = original.post.relationships.reposted {
            guard let embedded = original.original else { throw .invalid("the reposted post is not loaded") }
            embed = SpecsPostEmbed(uri: Self.zeroXPostURI(reposted), kind: embedded.post.details.kind)
        }

        let replied = original.post.relationships.replied.map(Self.zeroXPostURI)
        let object = try service.editedPostObject(id: original.details.id, content: content, kind: kind.rawValue, parent: replied, embed: embed, attachments: attachments, lock: original.details.lock)
        return PreparedPost(
            id: object.id,
            path: object.path,
            url: object.url,
            json: object.json,
            content: Self.stringField("content", in: object.json) ?? content.trimmingCharacters(in: .whitespacesAndNewlines),
            kind: kind,
            parentURI: replied,
            parentCompositeID: replied.flatMap { SocialURI.compositeID($0, domain: .posts) },
            tagLabels: [],
            authorPubky: service.pubky,
            attachments: attachments ?? [],
            repostedURI: embed?.uri
        )
    }

    /// A post reference as this app writes it, `pubky://{author}/pub/pubky.app/posts/{id}`, when `uri` addresses a post in
    /// the 0.x (`/pub/pubky.app/posts/…`) or social v1 (`/pub/social/v1/posts/…`) namespace: Nexus serves a migrated user's
    /// posts with their v1 spelling (`…/pub/social/v1/posts/{id}`, or a version `…/posts/{id}/{editId}.json`), and specs
    /// 0.8.1 would write that spelling unchecked into a 0.x post. Nexus links both spellings to one node. Foreign
    /// namespaces and anything else are passed on as they are, as before.
    static func zeroXPostURI(_ uri: String) -> String {
        guard let parts = SocialURI.parse(uri),
              parts.path.hasPrefix("/pub/pubky.app/posts/") || parts.path.hasPrefix("/pub/social/v1/posts/"),
              let post = SocialURI.post(uri)
        else { return uri }
        return SocialWriteService.postURI(author: post.author, id: post.id)
    }

    /// `prepareEdit` for an article: the content is `SocialWriteService.articleJSON(title:body:)`. `.invalid` unless the
    /// post is an article and `ArticleRules.canPublish(title:body:)`.
    func prepareArticleEdit(of original: TimelinePost, title: String, body: String) throws(SocialWriteError) -> PreparedPost {
        guard original.details.kind == PostKind.long.rawValue else { throw .invalid("not an article") }
        guard ArticleRules.canPublish(title: title, body: body) else { throw .invalid("an article needs a title and a body within their limits") }
        return try prepareEdit(of: original, content: SocialWriteService.articleJSON(title: title, body: body))
    }

    /// `PUT`s the post. Safe to call again with the same `PreparedPost` after a failure: it re-sends the
    /// same id and JSON (a PUT that landed but whose response was lost is overwritten, not duplicated).
    func publish(_ post: PreparedPost) async throws(SocialWriteError) {
        try await service.put(url: post.url, json: post.json)
    }

    /// One tag per label on the post (on the reposted post for a plain repost), in order, one PUT each. Failures are
    /// collected, never thrown; call after `publish` succeeded (a tag on a post that does not exist is an orphan). Once
    /// the task is cancelled no further tag is sent; those labels count as failed.
    func writeTags(for post: PreparedPost) async -> TagWriteOutcome {
        let target = post.tagTargetURI
        var outcome = TagWriteOutcome()
        for label in post.tagLabels {
            guard !Task.isCancelled else {
                outcome.failed.append(label)
                continue
            }
            do {
                outcome.written.append(try await service.tag(uri: target, label: label))
            } catch {
                outcome.failed.append(label)
            }
        }
        return outcome
    }

    /// `publish`, then the tags only if it succeeded. Throws what `publish` throws, with no tag written.
    func publishAndTag(_ post: PreparedPost) async throws(SocialWriteError) -> TagWriteOutcome {
        try await publish(post)
        return await writeTags(for: post)
    }

    /// The explicit tags as specs will store them. `.invalid` for a label specs rejects or more than `maxTags`.
    private static func sanitizedExplicitTags(_ tags: [String]) throws(SocialWriteError) -> [String] {
        var explicit: [String] = []
        for tag in tags {
            guard let label = SocialWriteService.sanitizedLabel(tag) else { throw .invalid("invalid tag: \(tag)") }
            explicit.append(label)
        }
        explicit = ComposeRules.mergeTagLabels(explicit: explicit, extracted: [], max: ComposeRules.maxTags)
        guard explicit.count <= ComposeRules.maxTags else { throw .invalid("more than \(ComposeRules.maxTags) tags") }
        return explicit
    }

    private static func stringField(_ name: String, in json: String) -> String? {
        guard let data = json.data(using: .utf8), let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return object[name] as? String
    }
}
