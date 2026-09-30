import Foundation
import PubkyAppSpecsKit

enum SocialWriteError: Error, Equatable, Sendable {
    /// No session secret in the Keychain: the user must sign in again.
    case notSignedIn
    /// `pubky-app-specs` rejected the object (bad pubky, label, …).
    case invalid(String)
    /// The homeserver or transport failed; the SDK's message.
    case homeserver(String)
}

/// Writes social objects to the signed-in user's homeserver: the object is built and validated by
/// `pubky-app-specs` (`PubkyAppSpecsKit`), then PUT/DELETEd through `pubky-core-ffi` with the
/// session from the Keychain. This is the one place that touches both Rust libraries for writes.
struct SocialWriteService: Sendable {
    let sdk: any PubkySDKClient
    let store: any SessionStore
    let pubky: String

    /// `PUT /pub/pubky.app/follows/{target}`.
    func follow(_ target: String) async throws(SocialWriteError) -> Void {
        let object: SpecsObject
        do {
            object = try createFollow(author: pubky, followee: target)
        } catch {
            throw .invalid(String(describing: error))
        }
        let secret = try sessionSecret()
        try Self.check(await sdk.putWithSession(url: object.url, content: object.json, sessionSecret: secret))
    }

    /// `DELETE /pub/pubky.app/follows/{target}`.
    func unfollow(_ target: String) async throws(SocialWriteError) -> Void {
        let object: SpecsObject
        do {
            object = try createFollow(author: pubky, followee: target)
        } catch {
            throw .invalid(String(describing: error))
        }
        let secret = try sessionSecret()
        try Self.check(await sdk.deleteWithSession(url: object.url, sessionSecret: secret))
    }

    /// `PUT /pub/pubky.app/tags/{hash(uri + label)}`. Returns the sanitized label specs will index.
    @discardableResult
    func tag(uri: String, label: String) async throws(SocialWriteError) -> String {
        let object = try Self.tagObject(author: pubky, uri: uri, label: label)
        let secret = try sessionSecret()
        try Self.check(await sdk.putWithSession(url: object.url, content: object.json, sessionSecret: secret))
        return Self.label(in: object.json) ?? label
    }

    /// `DELETE` of the same object: the id is a hash of `uri + label`, so it can be rebuilt.
    func untag(uri: String, label: String) async throws(SocialWriteError) {
        let object = try Self.tagObject(author: pubky, uri: uri, label: label)
        let secret = try sessionSecret()
        try Self.check(await sdk.deleteWithSession(url: object.url, sessionSecret: secret))
    }

    /// A post or reply object from `pubky-app-specs`: trims the content, mints a new timestamp id and
    /// validates. Nothing is written; `put(url:json:)` sends it, and may send it again.
    func postObject(content: String, kind: String, parent: String?) throws(SocialWriteError) -> SpecsObject {
        do {
            return try createPost(author: pubky, content: content, kind: kind, parent: parent, attachments: nil)
        } catch {
            throw .invalid(String(describing: error))
        }
    }

    /// `PUT`s an object built earlier at its own URL. The object carries its id, so sending the same one
    /// again after a lost response overwrites it instead of creating a second.
    func put(url: String, json: String) async throws(SocialWriteError) {
        let secret = try sessionSecret()
        try Self.check(await sdk.putWithSession(url: url, content: json, sessionSecret: secret))
    }

    /// `DELETE /pub/pubky.app/posts/{id}` of one of the signed-in user's own posts (web `commitDelete`). Always
    /// sent: Nexus decides whether the post disappears or stays as a `[DELETED]` tombstone because replies,
    /// reposts or tags still point at it. The post's files and tags are left alone (see `DeletedPostsModel`).
    func deletePost(id: String) async throws(SocialWriteError) {
        let secret = try sessionSecret()
        try Self.check(await sdk.deleteWithSession(url: Self.postURI(author: pubky, id: id), sessionSecret: secret))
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

    private func sessionSecret() throws(SocialWriteError) -> String {
        guard case .supported(let stored)? = try? store.read(), stored.pubky == pubky else { throw .notSignedIn }
        return stored.sessionSecret
    }

    private static func check(_ raw: [String]) throws(SocialWriteError) {
        switch SDKResponseDecoder.acknowledgement(from: raw) {
        case .success: return
        case .failure(.sdk(let message)): throw .homeserver(message)
        case .failure(.malformedResponse), .failure(.malformedPayload): throw .homeserver("malformed response")
        }
    }
}
