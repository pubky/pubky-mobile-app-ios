import Foundation

/// A cookie-backed homeserver session as returned by the pubky-core-ffi bindings.
///
/// Decoded from the SDK's JSON payload `{ "pubky", "capabilities", "session_secret" }` by
/// `SDKResponseDecoder`; raw SDK arrays and JSON never travel further than that decoder.
struct Session: Equatable, Sendable {
    /// z-base32 public key of the signed-in user (no `pubky` prefix).
    let pubky: String
    /// Capability strings in SDK form, e.g. `/pub/pubky.app/:rw`.
    let capabilities: [String]
    /// Opaque secret that `revalidateSession` and `signOut` accept. Never log it.
    let sessionSecret: String
}
