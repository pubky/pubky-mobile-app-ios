import Foundation
import PubkyAppSpecsKit

/// A post, reply or repost built by `pubky-app-specs` and ready to PUT: everything needed to send it (again) and to
/// show it locally before Nexus has it. Plain fields, so it can be kept across retries and compared.
///
/// The id is a timestamp minted by specs, so the object is created once per attempt at publishing and the
/// same one is re-sent on retry. Editing the text or tags means preparing a new one.
struct PreparedPost: Equatable, Sendable {
    let id: String
    /// Version leaf (`id` on create, a new Crockford timestamp on edit).
    var editID: String
    /// `/pub/social/v1/posts/{id}/{editID}.json`.
    let path: String
    /// Versionless canonical reference `pubky://{author}/pub/social/v1/posts/{id}` (target of tags, parent, embed, bookmarks).
    let url: String
    /// Versioned PUT target `pubky://{author}/pub/social/v1/posts/{id}/{editID}.json`.
    var versionURL: String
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
    /// File URIs (`pubky://…/pub/social/v1/files/{hash}.{ext}`) in the order added; empty for a text-only post.
    var attachments: [String] = []
    /// `pubky://…/posts/{id}` of the post reposted (the embed); nil when this is not a repost.
    var repostedURI: String? = nil

    init(
        id: String,
        editID: String? = nil,
        path: String,
        url: String,
        versionURL: String? = nil,
        json: String,
        content: String,
        kind: PostKind,
        parentURI: String?,
        parentCompositeID: String?,
        tagLabels: [String],
        authorPubky: String,
        attachments: [String] = [],
        repostedURI: String? = nil
    ) {
        self.id = id
        self.editID = editID ?? id
        self.path = path
        self.url = url
        self.versionURL = versionURL ?? url
        self.json = json
        self.content = content
        self.kind = kind
        self.parentURI = parentURI
        self.parentCompositeID = parentCompositeID
        self.tagLabels = tagLabels
        self.authorPubky = authorPubky
        self.attachments = attachments
        self.repostedURI = repostedURI
    }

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

/// The post a repost points at: who wrote it, its id and its kind.
struct RepostTarget: Equatable, Sendable {
    let author: String
    let id: String
    let kind: String
}

/// A v1 media file a post points at: its URI, MIME type (for kind inference), and optional display filename/alt.
struct PostAttachment: Equatable, Sendable {
    /// `pubky://{author}/pub/social/v1/files/{hash}.{ext}`.
    let uri: String
    let contentType: String
    var name: String? = nil
    var alt: String? = nil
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
    /// attachments and it is not a repost) or over `ComposeRules.postMaxLength` as specs counts
    /// (`specsCharacterCount`: the composer's own count is never lower, so text it allows passes), when an explicit tag is not a valid
    /// label (or there are more than `maxTags`), or when specs rejects the object (more than 10 attachments, say).
    /// `attachments` go into the post in the order given, and decide its kind when the text has no link (web
    /// `inferContentKind`). `original` makes it a repost (web `commitCreate` with `originalPostId`), which may have no
    /// text at all.
    func prepare(content: String, replyingTo parent: (author: String, id: String)?, reposting original: RepostTarget? = nil, explicitTags: [String], attachments: [PostAttachment] = []) throws(SocialWriteError) -> PreparedPost {
        let count = ComposeRules.specsCharacterCount(content)
        guard count > 0 || !attachments.isEmpty || original != nil else { throw .invalid("empty content") }
        guard count <= ComposeRules.postMaxLength else { throw .invalid("content over \(ComposeRules.postMaxLength) characters") }

        let explicit = try Self.sanitizedExplicitTags(explicitTags)

        let kind = ComposeRules.inferKind(content, attachmentContentTypes: attachments.map(\.contentType))
        let parentURI = parent.map { SocialWriteService.postURI(author: $0.author, id: $0.id) }
        let repostedURI = original.map { SocialWriteService.postURI(author: $0.author, id: $0.id) }
        let v1Attachments = attachments.map { V1Attachment(uri: $0.uri, alt: $0.alt, name: $0.name) }
        let object = try service.postObject(content: content, kind: kind.rawValue, parent: parentURI, embed: repostedURI, attachments: v1Attachments)
        let stored = Self.stringField("content", in: object.json) ?? content.trimmingCharacters(in: .whitespacesAndNewlines)

        return PreparedPost(
            id: object.id,
            editID: object.editId,
            path: object.path,
            url: object.url,
            versionURL: object.versionUrl,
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

    /// A v1 article (`v1CreateArticle`): kind `article`, `content` the `{title, body, cover_image?}` JSON envelope,
    /// cover stored in `cover_image` (not `attachments`), tags the explicit ones then the hashtags of the body.
    func prepareArticle(title: String, body: String, explicitTags: [String], attachments: [PostAttachment] = []) throws(SocialWriteError) -> PreparedPost {
        guard ArticleRules.canPublish(title: title, body: body) else { throw .invalid("an article needs a title and a body within their limits") }
        let explicit = try Self.sanitizedExplicitTags(explicitTags)

        let coverURI = attachments.first?.uri
        let inlineAttachments = attachments.dropFirst().map { V1Attachment(uri: $0.uri, alt: $0.alt, name: $0.name) }
        let object = try service.articleObject(title: title, body: body, coverImage: coverURI, attachments: inlineAttachments.isEmpty ? nil : inlineAttachments)
        let stored = Self.stringField("content", in: object.json) ?? SocialWriteService.articleJSON(title: title, body: body)
        let hashtags = ArticleContent.parse(stored).map { ArticleRules.hashtagLabels(inBody: $0.body) } ?? []

        return PreparedPost(
            id: object.id,
            editID: object.editId,
            path: object.path,
            url: object.url,
            versionURL: object.versionUrl,
            json: object.json,
            content: stored,
            kind: .article,
            parentURI: nil,
            parentCompositeID: nil,
            tagLabels: ComposeRules.mergeTagLabels(explicit: explicit, extracted: hashtags, max: ComposeRules.maxTags),
            authorPubky: service.pubky,
            attachments: inlineAttachments.map(\.uri),
            repostedURI: nil
        )
    }

    /// Versioned v1 content edit of the viewer's own post: fetches the latest stored version from
    /// `/pub/social/v1/posts/{id}/`, then calls `v1EditPost` so `kind`, `parent`, `embed`, `attachments`, `lock`, and
    /// `$unknown` members survive verbatim under a new `editId` version leaf.
    func prepareEdit(of original: TimelinePost, content: String) async throws(SocialWriteError) -> PreparedPost {
        guard original.details.author == service.pubky else { throw .invalid("only the author can edit a post") }
        guard let kind = PostKind(wireValue: original.details.kind), kind != .collection else { throw .invalid("unsupported post kind: \(original.details.kind)") }
        let attachments = (original.details.attachments ?? []).isEmpty ? nil : original.details.attachments
        let count = ComposeRules.specsCharacterCount(content)
        guard count > 0 || attachments != nil else { throw .invalid("empty content") }
        if kind != .article {
            guard count <= ComposeRules.postMaxLength else { throw .invalid("content over \(ComposeRules.postMaxLength) characters") }
        }
        if original.post.relationships.reposted != nil, original.original == nil {
            throw .invalid("the reposted post is not loaded")
        }

        let head = try await service.publishedPostVersion(id: original.details.id)
        let object = try service.editedPostObject(
            id: original.details.id,
            headEditID: head.headEditID,
            existingJSON: head.json,
            content: content
        )
        let replied = original.post.relationships.replied.map(SocialWriteService.canonicalTargetURI)
        let reposted = original.post.relationships.reposted.map(SocialWriteService.canonicalTargetURI)
        return PreparedPost(
            id: object.id,
            editID: object.editId,
            path: object.path,
            url: object.url,
            versionURL: object.versionUrl,
            json: object.json,
            content: Self.stringField("content", in: object.json) ?? content.trimmingCharacters(in: .whitespacesAndNewlines),
            kind: kind,
            parentURI: replied,
            parentCompositeID: replied.flatMap { SocialURI.compositeID($0, domain: .posts) },
            tagLabels: [],
            authorPubky: service.pubky,
            attachments: attachments ?? [],
            repostedURI: reposted
        )
    }

    /// Canonical v1 post URI for any 0.x or v1 post address.
    static func canonicalPostURI(_ uri: String) -> String {
        SocialWriteService.canonicalTargetURI(uri)
    }

    /// Versioned v1 edit of an article: fetches the latest stored version from `/pub/social/v1/posts/{id}/` and
    /// preserves its existing `cover_image` (unless a new cover is passed) and any `$unknown` envelope/post members.
    func prepareArticleEdit(of original: TimelinePost, title: String, body: String, coverImage: String? = nil) async throws(SocialWriteError) -> PreparedPost {
        guard PostKind(wireValue: original.details.kind) == .article else { throw .invalid("not an article") }
        guard ArticleRules.canPublish(title: title, body: body) else { throw .invalid("an article needs a title and a body within their limits") }
        guard original.details.author == service.pubky else { throw .invalid("only the author can edit a post") }

        let head = try await service.publishedPostVersion(id: original.details.id)
        let existingCover = Self.stringField("content", in: head.json)
            .flatMap(ArticleContent.parse)
            .flatMap(\.coverImage)
        let resolvedCover = coverImage ?? existingCover
        let object = try service.editedArticleObject(
            id: original.details.id,
            headEditID: head.headEditID,
            existingJSON: head.json,
            title: title,
            body: body,
            coverImage: resolvedCover
        )
        return PreparedPost(
            id: object.id,
            editID: object.editId,
            path: object.path,
            url: object.url,
            versionURL: object.versionUrl,
            json: object.json,
            content: Self.stringField("content", in: object.json) ?? SocialWriteService.articleJSON(title: title, body: body),
            kind: .article,
            parentURI: nil,
            parentCompositeID: nil,
            tagLabels: [],
            authorPubky: service.pubky,
            attachments: original.details.attachments ?? [],
            repostedURI: nil
        )
    }

    /// `PUT`s the post version at `post.versionURL`. Safe to call again with the same `PreparedPost` after a failure.
    func publish(_ post: PreparedPost) async throws(SocialWriteError) {
        try await service.put(url: post.versionURL, json: post.json)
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
