import Foundation

enum AuthServiceError: Error, Equatable, Sendable {
    /// Another attempt is live.
    case attemptInProgress
    /// `AuthPolicy.maxBlockedAwaits` abandoned workers are still blocked in Rust.
    case tooManyBlockedAwaits
    case sdk(SDKFailure)
}

/// Result of waiting on the SDK for an attempt.
enum ApprovalOutcome: Equatable, Sendable {
    case session(Session)
    case failure(SDKFailure)
    /// The attempt was invalidated before the SDK returned; any session it produced was revoked.
    case discarded
}

/// What a sign-in with a key Pubky Ring shares through the keychain came to. Nothing in it carries the key.
enum RingKeySignInOutcome: Equatable, Sendable {
    case session(Session)
    /// Ring's record could not be used: missing, malformed, locked away, or its secret derives another pubky.
    case keyUnreadable
    /// The pubky's `_pubky` record names no homeserver: Ring made the key but never signed it up.
    case notSignedUp
    case failure(SDKFailure)
    /// The attempt was invalidated (cancelled, expired) before the sign-in finished; any session it produced was revoked.
    case discarded
}

/// How a callback URL relates to the current attempt.
enum CallbackDisposition: Equatable, Sendable {
    case live(AuthCallback)
    /// Well-formed, but for an attempt that is no longer live (cold start, cancelled, expired).
    case stale(AuthCallback)
    case invalid
}

enum RestoreOutcome: Equatable, Sendable {
    case noSession
    case restored(Session)
    /// Homeserver rejected the session, or the record belonged to a different pubky. Cleared.
    case invalidated
    /// Credentials kept; the user may retry or sign out.
    case failed(message: String)
    /// Keychain locked. Retry when the scene becomes active; do not show the signed-out screen.
    case keychainLocked
    case keychainUnavailable(status: Int32)
    case unsupportedRecord(schema: Int?, strategy: String?)
}

/// Whether a pubky has published a `profile.json` (web `AuthApplication.userIsSignedUp`).
enum ProfilePresence: Equatable, Sendable {
    case exists
    /// The homeserver answered 404: no profile yet, a new account.
    case missing
    /// Neither: it could not be read, or the answer was not understood.
    case unknown
}

/// Orchestrates Ring sign-in against the pinned pubky-core-ffi cookie flow.
///
/// Lazy await: `beginAttempt` starts the flow and returns the URL but does **not** call
/// `awaitCookieAuthApproval`. The caller invokes `awaitApproval(for:)` only once there is evidence
/// of approval (a valid `x-success`, or the user returning to the app). Cancel paths therefore
/// leave nothing blocked: the next `startCookieAuthFlow` replaces the SDK's stored flow and its
/// poller is dropped. Workers that were blocked when their attempt was invalidated are counted;
/// once `maxBlockedAwaits` are outstanding, `canStartAttempt` is false until one returns.
///
/// `signIn(withRingKeyOf:)` is the other way in: the app approves its own flow with a key Ring shares through the
/// keychain, so nothing is handed to Ring and the await follows the approval at once.
@MainActor
final class PubkyAuthService {
    private let sdk: any PubkySDKClient
    private let store: any SessionStore
    private let sharedKeys: any SharedPubkyKeys
    private let clock: any DeadlineClock
    let policy: AuthPolicy

    private(set) var liveAttempt: AuthAttempt?
    /// A Ring-key sign-in that has not stored its attempt yet (it is resolving the homeserver or starting the flow). It
    /// counts as the live attempt, and invalidating ends it too.
    private var startingRingKeySignIn: UUID?
    /// Attempt ids with an outstanding `awaitCookieAuthApproval` call.
    private var awaitingAttemptIDs: Set<UUID> = []

    init(sdk: any PubkySDKClient, store: any SessionStore, sharedKeys: any SharedPubkyKeys, clock: any DeadlineClock, policy: AuthPolicy) {
        self.sdk = sdk
        self.store = store
        self.sharedKeys = sharedKeys
        self.clock = clock
        self.policy = policy
    }

    // MARK: Attempt lifecycle

    /// Blocked workers whose attempt is no longer live.
    var blockedAbandonedAwaits: Int {
        awaitingAttemptIDs.subtracting(liveAttempt.map { [$0.id] } ?? []).count
    }

    var isLockedOut: Bool { blockedAbandonedAwaits >= policy.maxBlockedAwaits }

    var canStartAttempt: Bool { liveAttempt == nil && startingRingKeySignIn == nil && !isLockedOut }

    func isAwaiting(_ attempt: AuthAttempt) -> Bool { awaitingAttemptIDs.contains(attempt.id) }

    /// Starts the SDK flow and returns the Ring URL. Does not await approval. With `invite`, the URL asks Ring to create and
    /// sign up a pubky first (`SignupLink`); the flow the SDK stored is the same sign-in flow, which Ring answers on the same
    /// relay channel.
    func beginAttempt(signup invite: SignupInvite? = nil) async throws(AuthServiceError) -> AuthAttempt {
        guard liveAttempt == nil else { throw .attemptInProgress }
        guard !isLockedOut else { throw .tooManyBlockedAwaits }

        let raw = await sdk.startCookieAuthFlow(capabilities: policy.capabilities)
        // A duplicate start may have slipped in while suspended; re-check before publishing.
        guard liveAttempt == nil else { throw .attemptInProgress }

        let baseURL: URL
        switch SDKResponseDecoder.authorizationURL(from: raw) {
        case .success(let url): baseURL = url
        case .failure(let failure): throw .sdk(failure)
        }

        var linkURL = baseURL
        if let invite {
            // Fail closed: an unexpected link is never sent to Ring.
            guard let signup = SignupLink.rewriting(baseURL, for: invite) else { throw .sdk(.malformedPayload("signup link")) }
            linkURL = signup
        }

        let id = UUID()
        let url = XCallbackURLBuilder.appendingCallbacks(
            XCallbackURLBuilder.callbacks(policy: policy, attempt: id),
            to: linkURL
        )
        let attempt = AuthAttempt(
            id: id,
            authorizationURL: url,
            deadline: clock.now.advanced(by: policy.attemptTimeout),
            isSignUp: invite != nil,
            isLocalApproval: false
        )
        liveAttempt = attempt
        return attempt
    }

    func disposition(of url: URL) -> CallbackDisposition {
        guard let callback = AuthCallback(url: url, policy: policy) else { return .invalid }
        if let live = liveAttempt, live.id == callback.attemptID { return .live(callback) }
        return .stale(callback)
    }

    /// Ends the live attempt without touching the SDK. If a worker is blocked on it, that worker
    /// becomes an abandoned one and its eventual result is discarded.
    func invalidateLiveAttempt() {
        liveAttempt = nil
        startingRingKeySignIn = nil
    }

    /// Invalidates the live attempt when its deadline has passed. Returns whether it did.
    func expireLiveAttemptIfNeeded() -> Bool {
        guard let live = liveAttempt, clock.now >= live.deadline else { return false }
        liveAttempt = nil
        return true
    }

    /// Calls `awaitCookieAuthApproval` for the live attempt. Returns `.discarded` if the attempt
    /// is not live, is already being awaited, or was invalidated before the SDK returned.
    func awaitApproval(for attempt: AuthAttempt) async -> ApprovalOutcome {
        guard liveAttempt?.id == attempt.id, !awaitingAttemptIDs.contains(attempt.id) else {
            return .discarded
        }
        awaitingAttemptIDs.insert(attempt.id)
        let raw = await sdk.awaitCookieAuthApproval()
        awaitingAttemptIDs.remove(attempt.id)

        let decoded = SDKResponseDecoder.session(from: raw)

        guard liveAttempt?.id == attempt.id else {
            if case .success(let session) = decoded {
                let sdk = self.sdk
                Task.detached { _ = await sdk.signOut(sessionSecret: session.sessionSecret) }
            }
            return .discarded
        }

        liveAttempt = nil
        switch decoded {
        case .success(let session): return .session(session)
        case .failure(let failure): return .failure(failure)
        }
    }

    /// Signs in `pubky` with the secret key Pubky Ring shares for it through the keychain, without opening Ring: start the
    /// flow, approve its URL locally, then await, which returns at once because the relay inbox already holds the token
    /// (the poller `startCookieAuthFlow` spawned delivers it into a one-slot channel, so start, approve, await cannot race).
    ///
    /// Throws only when an attempt is live or the blocked-worker cap is reached, as `beginAttempt` does. The secret is read
    /// just in time, checked to derive `pubky`, and handed to the SDK once; it is a local of this function only, never
    /// stored, logged, captured by a closure, or put in an outcome or error. Nothing from this path is logged.
    func signIn(withRingKeyOf pubky: String) async throws(AuthServiceError) -> RingKeySignInOutcome {
        guard liveAttempt == nil, startingRingKeySignIn == nil else { throw .attemptInProgress }
        guard !isLockedOut else { throw .tooManyBlockedAwaits }
        guard Z32PublicKey.isValid(pubky) else { return .keyUnreadable }

        let id = UUID()
        startingRingKeySignIn = id

        // A key with no homeserver has no account to sign in to: say so before any secret is read. Any other failure (an
        // unreachable DHT, say) is left to the homeserver exchange to report.
        let homeserver = SDKResponseDecoder.homeserver(from: await sdk.getHomeserver(pubky: pubky))
        guard startingRingKeySignIn == id else { return .discarded }
        if case .failure(let failure) = homeserver, HomeserverStorageResolver.homeserverFailure(failure) == .homeserverNotFound {
            startingRingKeySignIn = nil
            return .notSignedUp
        }

        let raw = await sdk.startCookieAuthFlow(capabilities: policy.capabilities)
        guard startingRingKeySignIn == id else { return .discarded }
        startingRingKeySignIn = nil
        let url: URL
        switch SDKResponseDecoder.authorizationURL(from: raw) {
        case .success(let value): url = value
        case .failure(let failure): return .failure(failure)
        }
        // Fail closed: this signs whatever capabilities and relay the URL names, so only this app's own sign-in link.
        guard Self.isOwnSignInLink(url, capabilities: policy.capabilities) else { return .failure(.malformedPayload("authorization URL")) }

        let attempt = AuthAttempt(
            id: id,
            authorizationURL: url,
            deadline: clock.now.advanced(by: policy.attemptTimeout),
            isSignUp: false,
            isLocalApproval: true
        )
        liveAttempt = attempt

        do {
            guard case .found(let secret) = sharedKeys.secretKey(for: pubky) else {
                invalidateLiveAttempt()
                return .keyUnreadable
            }
            // Every app on Ring's team can write the shared group: the key must be the pubky's own.
            let derived = SDKResponseDecoder.publicKey(from: await sdk.publicKey(secretKey: secret.hex))
            guard liveAttempt?.id == id else { return .discarded }
            guard case .success(let derivedPubky) = derived, derivedPubky == pubky else {
                invalidateLiveAttempt()
                return .keyUnreadable
            }
            let approval = SDKResponseDecoder.acknowledgement(
                from: await sdk.approveAuthorization(url: attempt.authorizationURL.absoluteString, secretKey: secret.hex)
            )
            guard liveAttempt?.id == id else { return .discarded }
            // Never await after a failed approval: the await has no timeout and no cancel, and nothing would answer it.
            if case .failure(let failure) = approval {
                invalidateLiveAttempt()
                return .failure(failure)
            }
        }

        switch await awaitApproval(for: attempt) {
        case .discarded:
            return .discarded
        case .failure(let failure):
            return .failure(failure)
        case .session(let session):
            guard session.pubky == pubky else {
                _ = await sdk.signOut(sessionSecret: session.sessionSecret)
                return .failure(.malformedPayload("session pubky"))
            }
            return .session(session)
        }
    }

    /// `pubkyauth://signin` with exactly one `caps`, equal to `capabilities`.
    private static func isOwnSignInLink(_ url: URL, capabilities: String) -> Bool {
        guard url.scheme == "pubkyauth", url.host == "signin",
              let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems else { return false }
        let caps = items.filter { $0.name == "caps" }
        return caps.count == 1 && caps[0].value == capabilities
    }

    /// Persist-before-publish. On failure the fresh session is revoked best-effort and the error
    /// is rethrown so the caller never shows authenticated content without a stored record.
    func persist(_ session: Session) async throws(SessionStoreError) {
        do {
            try store.write(StoredSession(session: session))
        } catch {
            _ = await sdk.signOut(sessionSecret: session.sessionSecret)
            throw error
        }
    }

    // MARK: Restore and sign-out

    func restore() async -> RestoreOutcome {
        let record: SessionRecord?
        do {
            record = try store.read()
        } catch {
            switch error {
            case .interactionNotAllowed: return .keychainLocked
            case .unavailable(let status): return .keychainUnavailable(status: status)
            case .encodingFailed: return .keychainUnavailable(status: -1)
            }
        }

        guard let record else { return .noSession }
        let stored: StoredSession
        switch record {
        case .supported(let value): stored = value
        case .unsupported(let schema, let strategy): return .unsupportedRecord(schema: schema, strategy: strategy)
        }

        let raw = await sdk.revalidateSession(sessionSecret: stored.sessionSecret)
        switch SDKResponseDecoder.session(from: raw) {
        case .success(let session):
            guard session.pubky == stored.pubky else {
                try? store.delete()
                return .invalidated
            }
            if session.sessionSecret != stored.sessionSecret {
                try? store.write(StoredSession(session: session))
            }
            return .restored(session)

        case .failure(.sdk(let message)):
            let classification = RevalidationFailure.classify(message)
            if classification.keepsCredentials {
                return .failed(message: Self.restoreFailureCopy(for: classification))
            }
            try? store.delete()
            return .invalidated

        case .failure(.malformedResponse), .failure(.malformedPayload):
            return .failed(message: "The saved session couldn't be checked. Try again.")
        }
    }

    /// A public read of `profile.json` on the homeserver lane. A 404 (`FFIHTTPStatus`) is `.missing`; any other failure,
    /// a malformed response included, is `.unknown`. The body is not decoded: a file that is there is a profile.
    func profilePresence(pubky: String) async -> ProfilePresence {
        switch SDKResponseDecoder.payload(from: await sdk.getPublic(url: SocialWriteService.profileURI(pubky))) {
        case .success: return .exists
        case .failure(.sdk(let message)) where FFIHTTPStatus.parse(message) == 404: return .missing
        case .failure: return .unknown
        }
    }

    /// Clears local credentials first (never blocked by the network), then revokes remotely.
    func signOutStoredSession() async {
        var secret: String?
        if case .supported(let stored)? = try? store.read() {
            secret = stored.sessionSecret
        }
        try? store.delete()
        if let secret {
            _ = await sdk.signOut(sessionSecret: secret)
        }
    }

    private static func restoreFailureCopy(for failure: RevalidationFailure) -> String {
        switch failure {
        case .invalidated:
            return "Your session has expired."
        case .transient:
            return "Couldn't reach your homeserver to check the saved session."
        case .unknown:
            return "The saved session couldn't be checked."
        }
    }
}
