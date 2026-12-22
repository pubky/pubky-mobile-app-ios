import Foundation
import os

/// Who a call runs as: the account, and which sign-in of it.
struct SessionLogin: Equatable, Sendable {
    let owner: String
    /// Increases only when a session is installed or dropped. Credential recovery leaves it alone, so a publish spanning a
    /// refresh goes on, and a sign-out followed by a sign-in to the same pubky does not look like the same login.
    let epoch: UInt64
}

/// Owns the one live session of the signed-in account (architecture.md, "Grant sessions"). Services never get the session
/// object: they run each authenticated call through `perform`, which is also where a refused grant ends the login.
///
/// Recovery from a stale bearer happens inside the session's own calls, in the crate. It never reads the Keychain, so a
/// locked phone does not stop a call.
actor SessionHolder {
    private var session: (any AuthenticatedSession)?
    private var activeLogin: SessionLogin?
    private var epoch: UInt64

    private let rejectionHandler = OSAllocatedUnfairLock<(@Sendable (SessionLogin) async -> Void)?>(initialState: nil)

    /// Empty, or already holding `installed` (the wiring of tests and fixtures).
    init(installed: (any AuthenticatedSession)? = nil) {
        session = installed
        if let installed {
            epoch = 1
            activeLogin = SessionLogin(owner: installed.pubky, epoch: 1)
        } else {
            epoch = 0
        }
    }

    /// `handler` runs when a grant is refused for the login that is still current, with that login already dropped.
    nonisolated func setRejectionHandler(_ handler: @escaping @Sendable (SessionLogin) async -> Void) {
        rejectionHandler.withLock { $0 = handler }
    }

    /// Makes `session` the signed-in user's, for launch restore and sign-in.
    @discardableResult
    func install(_ session: any AuthenticatedSession) -> SessionLogin {
        epoch += 1
        let installed = SessionLogin(owner: session.pubky, epoch: epoch)
        self.session = session
        activeLogin = installed
        return installed
    }

    /// Ends the login, and hands the session back so it can be revoked. Nil when there is none.
    @discardableResult
    func drop() -> (any AuthenticatedSession)? {
        defer { session = nil; activeLogin = nil }
        guard session != nil else { return nil }
        epoch += 1
        return session
    }

    /// Ends the login only while it is still `login`: a later one stays. The session back as `drop` does, nil otherwise.
    @discardableResult
    func drop(ifCurrent login: SessionLogin) -> (any AuthenticatedSession)? {
        activeLogin == login ? drop() : nil
    }

    /// The current login, when it is `owner`'s.
    func login(owner: String) -> SessionLogin? {
        activeLogin?.owner == owner ? activeLogin : nil
    }

    /// Runs one authenticated call on the session. `owner` must be the current user; a non-nil `epoch` must be the current
    /// login, or the call stops with `.notSignedIn`.
    ///
    /// `.authRejected` is terminal and drops the session, but only if the login it was reported for is still current: a
    /// late failure from an earlier login is ignored. Every other failure leaves the session alone.
    func perform<T: Sendable>(owner: String, epoch expected: UInt64? = nil, _ call: @Sendable (any AuthenticatedSession) async throws -> T) async throws -> T {
        guard let session, let current = activeLogin, current.owner == owner, expected == nil || expected == current.epoch else {
            throw SessionCallError.notSignedIn
        }
        do {
            return try await call(session)
        } catch SessionCallError.authRejected {
            await reject(current)
            throw SessionCallError.authRejected
        }
    }

    private func reject(_ failed: SessionLogin) async {
        guard activeLogin == failed else { return }
        drop()
        let handler = rejectionHandler.withLock { $0 }
        await handler?(failed)
    }
}

#if DEBUG
extension SessionHolder {
    /// The signed-in session's homeserver key, for the network diagnostics screen. Nil when signed out, or when the
    /// session does not say (a fake's).
    func boundHomeserver() -> String? {
        session?.homeserver
    }
}
#endif
