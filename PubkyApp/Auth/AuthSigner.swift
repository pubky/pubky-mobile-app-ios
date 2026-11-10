import Foundation

/// The app asked to approve a sign-in. Held in memory on the attempt and used only where the signer is opened: the link
/// the attempt keeps and saves stays the SDK's `pubkyauth://`.
enum AuthSigner: Equatable, Sendable {
    case ring
    /// Sign-in only: Bitkit has no sign-up route (web `Scan`).
    case bitkit

    var displayName: String {
        switch self {
        case .ring: return "Pubky Ring"
        case .bitkit: return "Bitkit"
        }
    }

    /// The link that opens this signer. Ring takes `url` as it is. Bitkit owns its own scheme (web `toBitkitIosAuthUrl`): a
    /// sign-in grant's query goes over byte for byte, and anything else comes back unchanged. Never log the result: a
    /// `bitkit://` link carries the same secret as the `pubkyauth://` one.
    func handoffURL(for url: URL) -> URL {
        guard self == .bitkit else { return url }
        let prefix = "pubkyauth://signin_grant?"
        let link = url.absoluteString
        guard link.hasPrefix(prefix) else { return url }
        let query = link.dropFirst(prefix.count)
        guard !query.isEmpty, let handoff = URL(string: "bitkit://pubky-auth/signin?\(query)") else { return url }
        return handoff
    }
}
