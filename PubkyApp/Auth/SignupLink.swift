import Foundation

/// What Ring needs to make a pubky and sign it up (web `AuthFlowKind.signup(homeserver, inviteCode)`, `grant-flow.ts`):
/// the homeserver's key and an invite code. The code is single-use and makes an account: never log it, nor a URL with it.
struct SignupInvite: Equatable, Sendable {
    let homeserver: String
    let code: String

    /// Nil unless `homeserver` is a raw z-base32 key (`Z32PublicKey`: 52 characters, no `pubky` prefix) and `code` is 1 to
    /// 64 ASCII letters, digits and hyphens (a homeserver's codes are `XXXX-XXXX-XXXX`). Then neither needs encoding in the
    /// link, and both survive Ring decoding the whole link up to three times.
    init?(homeserver: String, code: String) {
        guard Z32PublicKey.isValid(homeserver) else { return nil }
        guard code.wholeMatch(of: #/[A-Za-z0-9\-]{1,64}/#.matchingSemantics(.unicodeScalar)) != nil else { return nil }
        self.homeserver = homeserver
        self.code = code
    }
}

/// The pinned SDK only starts sign-in links (`start_cookie_auth_flow` → `AuthFlowKind::signin()`). pubky 0.10's sign-up link is
/// the same link with the host `signup` and `hs`, `st` after the sign-in parameters (`append_signup_params`), and Ring
/// approves it on the same relay channel, so the flow the SDK stored still gets the session. This makes one from the other,
/// and refuses any other shape (a later SDK that changes it must be looked at, not guessed).
enum SignupLink {
    static let signinPrefix = "pubkyauth://signin?"
    static let signupPrefix = "pubkyauth://signup?"

    private static let signinKeys: Set<String> = ["caps", "relay", "secret"]

    /// `signinURL` with `signin` → `signup` and `&hs=<homeserver>&st=<code>` appended; caps, relay and secret byte for byte.
    /// Nil unless `signinURL.absoluteString` starts with `signinPrefix`, has no `#`, and its query is exactly the three keys
    /// `caps`, `relay`, `secret`, once each, every one with a non-empty value (any order, encoded or not: the fakes are
    /// neither, `Fakes.swift`).
    static func rewriting(_ signinURL: URL, for invite: SignupInvite) -> URL? {
        let text = signinURL.absoluteString
        guard text.hasPrefix(signinPrefix), !text.contains("#") else { return nil }
        let query = String(text.dropFirst(signinPrefix.count))

        let pairs = query.split(separator: "&", omittingEmptySubsequences: false)
        guard pairs.count == signinKeys.count else { return nil }
        var seen: Set<String> = []
        for pair in pairs {
            guard let equals = pair.firstIndex(of: "=") else { return nil }
            let key = String(pair[..<equals])
            let value = pair[pair.index(after: equals)...]
            guard signinKeys.contains(key), !value.isEmpty, seen.insert(key).inserted else { return nil }
        }

        return URL(string: signupPrefix + query + "&hs=" + invite.homeserver + "&st=" + XCallbackURLBuilder.encode(invite.code))
    }
}
