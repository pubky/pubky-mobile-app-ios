import Foundation

/// What Ring needs to make a pubky and sign it up (web `AuthFlowKind.signup(homeserver, inviteCode)`, `grant-flow.ts`):
/// the homeserver's key and an invite code. The code is single-use and makes an account: never log it, nor a URL with it.
struct SignupInvite: Equatable, Sendable {
    let homeserver: String
    let code: String

    /// Nil unless `homeserver` is a raw z-base32 key (`Z32PublicKey`: 52 characters, no `pubky` prefix) and `code` is 1 to
    /// 64 ASCII letters, digits and hyphens (a homeserver's codes are `XXXX-XXXX-XXXX`).
    init?(homeserver: String, code: String) {
        guard Z32PublicKey.isValid(homeserver) else { return nil }
        guard code.wholeMatch(of: #/[A-Za-z0-9\-]{1,64}/#.matchingSemantics(.unicodeScalar)) != nil else { return nil }
        self.homeserver = homeserver
        self.code = code
    }
}
