import Foundation
import PubkyAppSpecsKit

enum SocialWriteError: Error, Equatable, Sendable {
    /// No live session for this account, or the login it was pinned to has ended: the user must sign in again.
    case notSignedIn
    /// `pubky-app-specs` rejected the object (bad pubky, label, …).
    case invalid(String)
    /// The homeserver or transport failed; fixed text, with the status after `FFIHTTPStatus.marker` when there is one.
    case homeserver(String)

    /// The HTTP status the homeserver answered, when the message carries one (`FFIHTTPStatus`).
    var httpStatus: Int? {
        guard case .homeserver(let message) = self else { return nil }
        return FFIHTTPStatus.parse(message)
    }

    /// What a call through `SessionHolder` failed with. A retryable 401 has no status, so the copy says "try again" and a
    /// retry re-sends; a refused grant is a lost session.
    init(sessionFailure error: any Error) {
        switch error as? SessionCallError {
        case .notSignedIn?, .authRejected?: self = .notSignedIn
        case .network?, .recordUnresolved?, .homeserverUnreachable?: self = .homeserver("Could not reach the homeserver")
        case .unauthorized?: self = .homeserver("The homeserver asked for a newer session. Try again.")
        case .forbidden?: self = .homeserver("\(FFIHTTPStatus.marker)403")
        case .notFound?: self = .homeserver("\(FFIHTTPStatus.marker)404")
        case .rateLimited?: self = .homeserver("\(FFIHTTPStatus.marker)429")
        case .server(let status)?: self = .homeserver("\(FFIHTTPStatus.marker)\(status)")
        case .validation(let message)?: self = .invalid(message)
        case .cancelled?: self = .homeserver("Cancelled")
        case nil: self = .homeserver(String(describing: error))
        }
    }

    /// What a public read failed with. Not `init(sessionFailure:)`: a read's 401 keeps its status, and an address the SDK
    /// refused is not a rejected tag.
    init(publicRead error: PublicReadError) {
        switch error {
        case .notFound: self = .homeserver("\(FFIHTTPStatus.marker)404")
        case .status(let status): self = .homeserver("\(FFIHTTPStatus.marker)\(status)")
        case .unreachable, .recordUnresolved, .homeserverUnreachable: self = .homeserver("Could not reach the homeserver")
        case .invalid: self = .homeserver("malformed response")
        }
    }
}

/// One stored version of a v1 post on the homeserver (`/pub/social/v1/posts/{id}/{editId}.json`).
struct PublishedPostVersion: Equatable, Sendable {
    let headEditID: String
    let url: String
    let json: String
}

/// What the `HEAD` before a media file's first PUT found (`SocialWriteService.mediaFilePresence`). A rollback may delete
/// only a file that was `.absent`: the path is content-addressed, so a file already there may be another post's.
enum MediaFilePresence: Equatable, Sendable {
    /// The SDK's answer for a 404 or a 410: nothing at the path.
    case absent
    /// A success status: a file with these bytes is already there.
    case present
    /// Any other outcome: an error status, no answer, a cancellation, a sign-out or another account. Treated as there.
    case unknown
}

/// Writes social v1 objects to the signed-in user's homeserver: the object is built and validated by
/// `pubky-social-specs` (`PubkyAppSpecsKit`), then PUT/DELETEd through the held session (`SessionHolder`).
struct SocialWriteService: Sendable {
    let sdk: any PubkySDKClient
    let holder: SessionHolder
    let pubky: String
    /// Set by `pinned()`: every call must run in this login.
    var pinnedEpoch: UInt64?

    /// `PUT /pub/social/v1/follows/{target}.json`.
    func follow(_ target: String) async throws(SocialWriteError) -> Void {
        let object: SpecsObject
        do {
            object = try v1CreateFollow(author: pubky, followee: target)
        } catch {
            throw .invalid(String(describing: error))
        }
        try await put(url: object.url, json: object.json)
    }

    /// Cross-epoch `DELETE` of a follow: legacy `/pub/pubky.app/follows/{target}` first (404 ignored), then
    /// `/pub/social/v1/follows/{target}.json` (`v1DeletionPaths`).
    func unfollow(_ target: String) async throws(SocialWriteError) -> Void {
        let paths: [String]
        do {
            paths = try v1DeletionPaths(kind: "follow", id: target, listings: [])
        } catch {
            throw .invalid(String(describing: error))
        }
        try await deletePaths(paths)
    }

    /// `PUT /pub/social/v1/tags/{hash(uri + label)}.json`. Returns the sanitized label specs will index.
    @discardableResult
    func tag(uri: String, label: String) async throws(SocialWriteError) -> String {
        let object = try Self.tagObject(author: pubky, uri: Self.canonicalTargetURI(uri), label: label)
        try await put(url: object.url, json: object.json)
        return Self.label(in: object.json) ?? label
    }

    /// Cross-epoch `DELETE` of a tag: removes any legacy 0.x copy first (ignoring 404), then `/pub/social/v1/tags/{id}.json`.
    func untag(uri: String, label: String) async throws(SocialWriteError) {
        let canonical = Self.canonicalTargetURI(uri)
        let v1 = try Self.tagObject(author: pubky, uri: canonical, label: label)
        var paths: [String] = []
        for legacyURI in Self.legacyTargetSpellings(uri) {
            if let legacy = try? createTag(author: pubky, uri: legacyURI, label: label), !paths.contains(legacy.path) {
                paths.append(legacy.path)
            }
        }
        paths.append(v1.path)
        try await deletePaths(paths)
    }

    /// A v1 post, reply or repost object from `pubky-social-specs`: trims content, mints a timestamp id and validates.
    /// Nothing is written; `put(url: object.versionUrl, json: object.json)` sends it.
    func postObject(
        content: String,
        kind: String,
        parent: String?,
        embed: String? = nil,
        attachments: [V1Attachment]? = nil
    ) throws(SocialWriteError) -> V1PostObject {
        do {
            return try v1CreatePost(
                author: pubky,
                content: content,
                kind: kind,
                parent: parent,
                embed: embed,
                attachments: attachments ?? [],
                lock: nil
            )
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// A v1 article object from `pubky-social-specs` with `{title, body, cover_image?}` envelope.
    func articleObject(
        title: String,
        body: String,
        coverImage: String?,
        attachments: [V1Attachment]? = nil
    ) throws(SocialWriteError) -> V1PostObject {
        do {
            return try v1CreateArticle(
                author: pubky,
                title: title,
                body: body,
                coverImage: coverImage?.isEmpty == true ? nil : coverImage,
                attachments: attachments ?? [],
                lock: nil
            )
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// `/pub/social/v1/profile.json` from `pubky-social-specs`. When `existingJSON` is passed, unknown `$unknown`
    /// (`extra`) members survive the rewrite (ADR-0027).
    func profileObject(
        name: String,
        bio: String,
        image: String?,
        links: [SpecsUserLink]?,
        status: String?,
        existingJSON: String? = nil
    ) throws(SocialWriteError) -> SpecsObject {
        do {
            return try v1CreateUser(
                author: pubky,
                name: name,
                bio: bio,
                image: image?.isEmpty == true ? nil : image,
                links: links,
                status: status?.isEmpty == true ? nil : status,
                existingJson: existingJSON
            )
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// The user's `/pub/social/v1/profile.json` as their homeserver has it now (public read, no session).
    /// A missing file is a `.homeserver` error whose `httpStatus` is 404.
    func publishedProfile() async throws(SocialWriteError) -> String {
        do throws(PublicReadError) {
            return try await sdk.getPublic(url: Self.profileURI(pubky))
        } catch {
            throw SocialWriteError(publicRead: error)
        }
    }

    // MARK: Articles and edits

    /// Legacy envelope helper kept for local previews; article writes go through `articleObject` / `editedArticleObject`.
    static func articleJSON(title: String, body: String) -> String { articleContent(title: title, body: body) }

    /// A versioned v1 edit of `id`, preserving `kind`, `parent`, `embed`, `attachments`, `lock` and `$unknown` members.
    func editedPostObject(
        id: String,
        headEditID: String,
        existingJSON: String,
        content: String
    ) throws(SocialWriteError) -> V1PostObject {
        do {
            return try v1EditPost(
                author: pubky,
                postId: id,
                headEditId: headEditID,
                existingJson: existingJSON,
                content: content
            )
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// A versioned v1 edit of an article, preserving post-level and envelope-level unknown members.
    func editedArticleObject(
        id: String,
        headEditID: String,
        existingJSON: String,
        title: String,
        body: String,
        coverImage: String?
    ) throws(SocialWriteError) -> V1PostObject {
        do {
            return try v1EditArticle(
                author: pubky,
                postId: id,
                headEditId: headEditID,
                existingJson: existingJSON,
                title: title,
                body: body,
                coverImage: coverImage?.isEmpty == true ? nil : coverImage
            )
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// Lists `/pub/social/v1/posts/{id}/` and reads the latest version leaf (`headEditID`, `url`, `json`).
    /// Throws `.homeserver` with `httpStatus == 404` when no version exists.
    func publishedPostVersion(id: String) async throws(SocialWriteError) -> PublishedPostVersion {
        let dir = "/pub/social/v1/posts/\(id)/"
        let entries: [String]
        do {
            entries = try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                try await session.listAll(path: dir)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
        let versions: [(editID: String, url: String)] = entries.compactMap { url in
            guard let parsed = try? v1ParseUri(uri: url),
                  parsed.resource == "posts",
                  parsed.resourceId == id,
                  let editID = parsed.editId,
                  !editID.isEmpty
            else { return nil }
            return (editID, url)
        }
        guard let latest = versions.max(by: { $0.editID < $1.editID }) else {
            throw .homeserver("\(FFIHTTPStatus.marker)404")
        }
        let json: String?
        do {
            json = try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                try await session.getText(path: latest.url)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
        guard let json else { throw .homeserver("\(FFIHTTPStatus.marker)404") }
        return PublishedPostVersion(headEditID: latest.editID, url: latest.url, json: json)
    }

    // MARK: Media

    /// A copy of this service tied to the current login: every later write of one publish (media files, the post, its
    /// tags, rollback DELETEs) stops with `.notSignedIn` once that login ends, even if the same pubky signs in again.
    /// Credential recovery is not a new login, and a locked phone does not matter: the session is in memory.
    /// `.notSignedIn` when there is no session for `pubky`.
    func pinned() async throws(SocialWriteError) -> SocialWriteService {
        guard let login = await holder.login(owner: pubky) else { throw .notSignedIn }
        var pinned = self
        pinned.pinnedEpoch = login.epoch
        return pinned
    }

    /// `PUT` of a v1 media file's bytes, streamed from `fileURL`, to `/pub/social/v1/files/{hash}.{ext}` (`url`) through the
    /// held session: one `put_file` call, with the crate's recovery, watchdog and redirect check inside it.
    func putMediaFile(url: String, fileURL: URL) async throws(BlobTransportError) -> PutOutcome {
        do {
            try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                try await session.putFile(path: url, fileURL: fileURL)
            }
            return .accepted(status: 200)
        } catch {
            throw BlobTransportError(sessionFailure: error)
        }
    }

    /// Authenticated `HEAD` of a v1 media file before its first PUT, through the held session and the same login as the
    /// PUT (the SDK's `stats`, which sends it to the homeserver that issued the session). Never throws: only the SDK's
    /// "absent" (a 404 or a 410) is `.absent`; any error, a cancellation or a login that ended is `.unknown`.
    func mediaFilePresence(url: String) async -> MediaFilePresence {
        do {
            let exists = try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                try await session.exists(path: url)
            }
            return exists ? .present : .absent
        } catch {
            return .unknown
        }
    }

    /// A v1 content-addressed media file descriptor (`/pub/social/v1/files/{hash}.{ext}`).
    func v1FileObject(data: Data, contentType: String) throws(SocialWriteError) -> V1MediaFile {
        do {
            return try v1CreateFile(author: pubky, data: data, contentType: contentType)
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// `DELETE`s one of the signed-in user's own `pubky://` URLs or `/pub/…` / `/priv/…` paths.
    func delete(url: String) async throws(SocialWriteError) {
        do {
            try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                try await session.delete(path: url)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
    }

    /// Deletes each path in order, treating 404 as already gone (cross-epoch deletion helper).
    func deletePaths(_ paths: [String]) async throws(SocialWriteError) {
        for raw in paths {
            let url = raw.hasPrefix("pubky://") ? raw : "pubky://\(pubky)\(raw.hasPrefix("/") ? raw : "/\(raw)")"
            do {
                try await delete(url: url)
            } catch {
                if error.httpStatus == 404 { continue }
                throw error
            }
        }
    }

    /// `PUT`s an object built earlier at its own URL. The object carries its id, so sending the same one
    /// again after a lost response overwrites it instead of creating a second.
    func put(url: String, json: String) async throws(SocialWriteError) {
        do {
            try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                try await session.putText(path: url, text: json)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
    }

    /// Cross-epoch delete of one of the signed-in user's posts: lists v1 public and private version dirs, plans
    /// ordered deletions (`v1PlanPostDelete`: legacy first, then versions oldest-first, pub before priv), and deletes each.
    func deletePost(id: String) async throws(SocialWriteError) {
        let pubPrefix = "/pub/social/v1/posts/\(id)/"
        let privPrefix = "/priv/social/v1/posts/\(id)/"
        let (pubEntries, privEntries): ([String], [String])
        do {
            (pubEntries, privEntries) = try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                let pub = try await session.listAll(path: pubPrefix)
                let priv = try await session.listAll(path: privPrefix)
                return (pub, priv)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
        }
        let stripHost: (String) -> String = { url in
            SocialURI.parse(url)?.path ?? url
        }
        let pubPaths = pubEntries.map(stripHost)
        let privPaths = privEntries.map(stripHost)
        let plan: V1PostDeletePlan
        do {
            plan = try v1PlanPostDelete(
                owner: pubky,
                postId: id,
                legacyPaths: ["/pub/pubky.app/posts/\(id)"],
                v1PublicPaths: pubPaths,
                v1PrivatePaths: privPaths,
                versionJsons: []
            )
        } catch {
            throw .invalid(String(describing: error))
        }
        try await deletePaths(plan.deletes)
    }

    /// The canonical v1 profile URI (`pubky://{pubky}/pub/social/v1/profile.json`).
    static func profileURI(_ pubky: String) -> String { v1UserUri(userId: pubky) }

    /// The canonical versionless v1 post URI (`pubky://{author}/pub/social/v1/posts/{id}`).
    static func postURI(author: String, id: String) -> String { v1PostUri(author: author, postId: id) }

    /// Canonicalizes any 0.x or versioned v1 social post/profile URI to its canonical v1 reference spelling.
    /// Foreign namespaces (e.g. `/pub/eventky.app/posts/…`) and non-pubky URLs are left unchanged.
    static func canonicalTargetURI(_ uri: String) -> String {
        guard let parts = SocialURI.parse(uri) else { return uri }
        if isSocialPostPath(parts.path), let post = SocialURI.post(uri) {
            return v1PostUri(author: post.author, postId: post.id)
        }
        if SocialURI.isProfilePath(parts.path) {
            return v1UserUri(userId: parts.authority)
        }
        return uri
    }

    /// Legacy 0.x target spellings corresponding to `uri` (used by `untag` to delete migrated tags too).
    static func legacyTargetSpellings(_ uri: String) -> [String] {
        guard let parts = SocialURI.parse(uri) else { return [uri] }
        if isSocialPostPath(parts.path), let post = SocialURI.post(uri) {
            return [postUri(author: post.author, postId: post.id), v1PostUri(author: post.author, postId: post.id)]
        }
        if SocialURI.isProfilePath(parts.path) {
            return [userUri(userId: parts.authority), v1UserUri(userId: parts.authority)]
        }
        return [uri]
    }

    private static func isSocialPostPath(_ path: String) -> Bool {
        path.hasPrefix("/pub/pubky.app/posts/")
            || path.hasPrefix("/pub/social/v1/posts/")
            || path.hasPrefix("/priv/social/v1/posts/")
    }

    /// What `pubky-social-specs` stores for `label` (frozen-trim + ASCII lowercase), or nil when invalid.
    static func sanitizedLabel(_ label: String) -> String? {
        try? v1ValidateTagLabel(label: label)
    }

    private static func tagObject(author: String, uri: String, label: String) throws(SocialWriteError) -> SpecsObject {
        do {
            return try v1CreateTag(author: author, uri: uri, label: label)
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    private static func label(in json: String) -> String? {
        guard let data = json.data(using: .utf8), let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return object["label"] as? String
    }
}
