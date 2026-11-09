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
        case .network?: self = .homeserver("Could not reach the homeserver")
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
        case .unreachable: self = .homeserver("Could not reach the homeserver")
        case .invalid: self = .homeserver("malformed response")
        }
    }
}

/// Writes social objects to the signed-in user's homeserver: the object is built and validated by
/// `pubky-app-specs` (`PubkyAppSpecsKit`), then PUT/DELETEd through the held session (`SessionHolder`). `sdk` is for the
/// public reads.
struct SocialWriteService: Sendable {
    let sdk: any PubkySDKClient
    let holder: SessionHolder
    let pubky: String
    /// Set by `pinned()`: every call must run in this login.
    var pinnedEpoch: UInt64?

    /// `PUT /pub/pubky.app/follows/{target}`.
    func follow(_ target: String) async throws(SocialWriteError) -> Void {
        let object: SpecsObject
        do {
            object = try createFollow(author: pubky, followee: target)
        } catch {
            throw .invalid(String(describing: error))
        }
        try await put(url: object.url, json: object.json)
    }

    /// `DELETE /pub/pubky.app/follows/{target}`.
    func unfollow(_ target: String) async throws(SocialWriteError) -> Void {
        let object: SpecsObject
        do {
            object = try createFollow(author: pubky, followee: target)
        } catch {
            throw .invalid(String(describing: error))
        }
        try await delete(url: object.url)
    }

    /// `PUT /pub/pubky.app/tags/{hash(uri + label)}`. Returns the sanitized label specs will index.
    @discardableResult
    func tag(uri: String, label: String) async throws(SocialWriteError) -> String {
        let object = try Self.tagObject(author: pubky, uri: uri, label: label)
        try await put(url: object.url, json: object.json)
        return Self.label(in: object.json) ?? label
    }

    /// `DELETE` of the same object: the id is a hash of `uri + label`, so it can be rebuilt.
    func untag(uri: String, label: String) async throws(SocialWriteError) {
        let object = try Self.tagObject(author: pubky, uri: uri, label: label)
        try await delete(url: object.url)
    }

    /// A post, reply or repost object from `pubky-app-specs`: trims the content, mints a new timestamp id and
    /// validates. Nothing is written; `put(url:json:)` sends it, and may send it again. `attachments` are file
    /// URIs (`pubky://…/files/{id}`) in the order added; `nil` or empty writes none.
    func postObject(content: String, kind: String, parent: String?, embed: SpecsPostEmbed? = nil, attachments: [String]? = nil) throws(SocialWriteError) -> SpecsObject {
        do {
            return try createPost(author: pubky, content: content, kind: kind, parent: parent, embed: embed, attachments: attachments?.isEmpty == true ? nil : attachments)
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// `profile.json` from `pubky-app-specs` (web `createUser` over `user.normalizer.ts`): specs trims the name, bio
    /// and link titles and normalises the URLs. Pass what the web passes: `bio` always (`""` writes `"bio":""`),
    /// `links` as an array (`[]` writes `"links":[]`; nil would leave the key out). An empty `status` is left out, as
    /// the web's `status || undefined`. An empty `image` is left out too; the web passes it to specs, which refuses
    /// an empty URI, so its save fails. Nothing is written: `put(url:json:)` sends it to `Self.profileURI(pubky)`.
    func profileObject(name: String, bio: String, image: String?, links: [SpecsUserLink]?, status: String?) throws(SocialWriteError) -> SpecsObject {
        do {
            return try createUser(
                author: pubky,
                name: name,
                bio: bio,
                image: image?.isEmpty == true ? nil : image,
                links: links,
                status: status?.isEmpty == true ? nil : status
            )
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// The user's `profile.json` as their homeserver has it now (web `HomeserverService.getFreshJson`): a public read,
    /// no session. A missing file is a `.homeserver` error whose `httpStatus` is 404.
    func publishedProfile() async throws(SocialWriteError) -> String {
        do throws(PublicReadError) {
            return try await sdk.getPublic(url: Self.profileURI(pubky))
        } catch {
            throw SocialWriteError(publicRead: error)
        }
    }

    // MARK: Articles and edits

    /// An article's `content` (web `buildArticleContent`): `{"title":…,"body":…}`, each trimmed as JavaScript trims,
    /// serialized as `JSON.stringify` does. Built by the specs kit, so the bytes match. Named `articleJSON` because a
    /// static `articleContent` would shadow the kit's function of that name and call itself.
    static func articleJSON(title: String, body: String) -> String { articleContent(title: title, body: body) }

    /// The post `id` rebuilt with `content` under its own id and URL (web `PostNormalizer.toEdit` → specs `editPost`):
    /// the other fields are the stored post's, sanitized and validated again. Nothing is written; `put(url:json:)` sends
    /// it.
    func editedPostObject(id: String, content: String, kind: String, parent: String?, embed: SpecsPostEmbed?, attachments: [String]?, lock: String?) throws(SocialWriteError) -> SpecsObject {
        do {
            return try editPost(author: pubky, postId: id, content: content, kind: kind, parent: parent, embed: embed, attachments: attachments?.isEmpty == true ? nil : attachments, lock: lock)
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    // MARK: Media

    /// A copy of this service tied to the current login: every later write of one publish (file records, the post, its
    /// tags, rollback DELETEs) stops with `.notSignedIn` once that login ends, even if the same pubky signs in again.
    /// Credential recovery is not a new login, and a locked phone does not matter: the session is in memory.
    /// `.notSignedIn` when there is no session for `pubky`.
    func pinned() async throws(SocialWriteError) -> SocialWriteService {
        guard let login = await holder.login(owner: pubky) else { throw .notSignedIn }
        var pinned = self
        pinned.pinnedEpoch = login.epoch
        return pinned
    }

    /// The blob's bytes, streamed from `upload.fileURL` through the held session: the crate has the watchdog and the retries.
    /// `.accepted`: the session reports success without the status.
    func putBlob(_ upload: BlobUpload) async throws(BlobTransportError) -> PutOutcome {
        let path = blobUri(author: upload.owner, blobId: upload.blobID)
        do {
            try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                try await session.putFile(path: path, fileURL: upload.fileURL)
            }
            return .accepted(status: 200)
        } catch {
            throw BlobTransportError(sessionFailure: error)
        }
    }

    /// A blob from `pubky-app-specs` (web `createBlob`): its content-hash id, path, `pubky://` URL and the ETag the
    /// homeserver will report. Nothing is written; the bytes go out through the blob transport.
    func blobObject(data: Data) throws(SocialWriteError) -> SpecsBlob {
        do {
            return try createBlob(author: pubky, data: data)
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// A file record from `pubky-app-specs` (web `createFile(name, src, content_type, size)`): `src` is the blob URL,
    /// `size` the bytes uploaded. Mints a new timestamp id; nothing is written.
    func fileObject(name: String, src: String, contentType: String, size: Int) throws(SocialWriteError) -> SpecsObject {
        do {
            return try createFile(author: pubky, name: name, src: src, contentType: contentType, size: UInt64(max(size, 0)))
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// `DELETE`s one of the signed-in user's own `pubky://…/pub/…` URLs (a blob or a file record).
    func delete(url: String) async throws(SocialWriteError) {
        do {
            try await holder.perform(owner: pubky, epoch: pinnedEpoch) { session in
                try await session.delete(path: url)
            }
        } catch {
            throw SocialWriteError(sessionFailure: error)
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

    /// `DELETE /pub/pubky.app/posts/{id}` of one of the signed-in user's own posts (web `commitDelete`). Always
    /// sent: Nexus decides whether the post disappears or stays as a `[DELETED]` tombstone because replies,
    /// reposts or tags still point at it. This request leaves the post's tags and files alone: `DeletedPostsModel`
    /// deletes the files afterwards when nothing points at the post (`FeatureFlags.deletePostFiles`).
    func deletePost(id: String) async throws(SocialWriteError) {
        try await delete(url: Self.postURI(author: pubky, id: id))
    }

    /// The URI a tag on a profile points at (`pubky://…/pub/pubky.app/profile.json`).
    static func profileURI(_ pubky: String) -> String { userUri(userId: pubky) }

    /// The URI a tag on a post points at.
    static func postURI(author: String, id: String) -> String { postUri(author: author, postId: id) }

    /// What `pubky-app-specs` will store for `label` (trimmed, lower-cased), or nil when invalid.
    static func sanitizedLabel(_ label: String) -> String? {
        guard let object = try? createTag(author: "8pinxxgqs41n4aididenw5apqp1urfmzdztr8jt4abrkdn435ewo", uri: "pubky://x", label: label) else { return nil }
        return Self.label(in: object.json)
    }

    private static func tagObject(author: String, uri: String, label: String) throws(SocialWriteError) -> SpecsObject {
        do {
            return try createTag(author: author, uri: uri, label: label)
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    private static func label(in json: String) -> String? {
        guard let data = json.data(using: .utf8), let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return object["label"] as? String
    }
}
