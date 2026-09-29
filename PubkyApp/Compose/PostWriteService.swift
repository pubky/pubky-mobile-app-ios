import Foundation

/// A post or reply built by `pubky-app-specs` and ready to PUT: everything needed to send it (again) and to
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

    /// `author:id`, the id Nexus and the caches use.
    var compositeID: String { "\(authorPubky):\(id)" }
}

/// Which tags of a post landed. A failed one never fails the post.
struct TagWriteOutcome: Equatable, Sendable {
    var written: [String] = []
    var failed: [String] = []
}

/// Writes posts and replies (web `PostController.commitCreate` → `PostApplication.commitCreate`): build with
/// specs, PUT, then one tag per label. Built on `SocialWriteService`, which stays the only type that
/// touches the SDK and the session.
struct PostWriteService: Sendable {
    let service: SocialWriteService

    /// Builds the object; nothing is written. `.invalid` when the trimmed text is empty or over
    /// `ComposeRules.postMaxLength`, when an explicit tag is not a valid label (or there are more than
    /// `maxTags`), or when specs rejects the object.
    func prepare(content: String, replyingTo parent: (author: String, id: String)?, explicitTags: [String]) throws(SocialWriteError) -> PreparedPost {
        let count = ComposeRules.characterCount(content)
        guard count > 0 else { throw .invalid("empty content") }
        guard count <= ComposeRules.postMaxLength else { throw .invalid("content over \(ComposeRules.postMaxLength) characters") }

        var explicit: [String] = []
        for tag in explicitTags {
            guard let label = SocialWriteService.sanitizedLabel(tag) else { throw .invalid("invalid tag: \(tag)") }
            explicit.append(label)
        }
        explicit = ComposeRules.mergeTagLabels(explicit: explicit, extracted: [], max: ComposeRules.maxTags)
        guard explicit.count <= ComposeRules.maxTags else { throw .invalid("more than \(ComposeRules.maxTags) tags") }

        let kind = ComposeRules.inferKind(content)
        let parentURI = parent.map { SocialWriteService.postURI(author: $0.author, id: $0.id) }
        let object = try service.postObject(content: content, kind: kind.rawValue, parent: parentURI)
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
            authorPubky: service.pubky
        )
    }

    /// `PUT`s the post. Safe to call again with the same `PreparedPost` after a failure: it re-sends the
    /// same id and JSON (a PUT that landed but whose response was lost is overwritten, not duplicated).
    func publish(_ post: PreparedPost) async throws(SocialWriteError) {
        try await service.put(url: post.url, json: post.json)
    }

    /// One tag per label on the post, in order, one PUT each. Failures are collected, never thrown; call
    /// after `publish` succeeded (a tag on a post that does not exist is an orphan).
    func writeTags(for post: PreparedPost) async -> TagWriteOutcome {
        let target = SocialWriteService.postURI(author: post.authorPubky, id: post.id)
        var outcome = TagWriteOutcome()
        for label in post.tagLabels {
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

    private static func stringField(_ name: String, in json: String) -> String? {
        guard let data = json.data(using: .utf8), let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return object[name] as? String
    }
}
