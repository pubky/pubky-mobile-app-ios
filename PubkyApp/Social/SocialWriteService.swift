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
