import CryptoKit
import Foundation
import PubkyAppSpecsKit

enum AuthServiceError: Error, Equatable, Sendable {
    /// Another attempt is live.
    case attemptInProgress
    /// The grant flow could not be started.
    case flowFailed
    /// The pending flow could not be saved, so Ring was not opened.
    case pendingFlowNotSaved
}

/// Result of waiting on the flow for an attempt.
enum ApprovalOutcome: Sendable {
    case session(any AuthenticatedSession)
    case failure(SessionCallError)
    /// The attempt was invalidated before the flow returned; any session it produced was revoked.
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
    case restored(pubky: String)
    /// The grant was refused, or the record belonged to a different pubky. Cleared.
    case invalidated
    /// The stored grant lacks capabilities this build requires (e.g. a pre-social-v1 grant). Cleared and revoked
    /// best-effort; the user signs in again to approve the updated permissions.
    case insufficientCapabilities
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

/// Orchestrates Ring sign-in through the grant flow, session restore and the legacy-cookie migration.
///
/// A flow's `approve` runs from the start of the attempt: a callback from Ring means the approval is on its way, not that
/// it has arrived, and `cancel` stops the flow at any point.
@MainActor
final class PubkyAuthService {
    private let sdk: any PubkySDKClient
    private let client: any GrantAuthClient
    private let store: any SessionStore
    private let pendingFlows: any PendingFlowStore
    private let holder: SessionHolder
    private let clock: any DeadlineClock
    private let now: @Sendable () -> Date
    private let configuration: AppConfiguration
    /// The invite the app is holding for a sign-up, to check a resumed flow against.
    private let currentInviteCode: @Sendable () -> String?
    let policy: AuthPolicy

    private(set) var liveAttempt: AuthAttempt?
    private var liveFlow: (any GrantFlowHandle)?

    init(
        sdk: any PubkySDKClient,
        client: any GrantAuthClient,
        store: any SessionStore,
        pendingFlows: any PendingFlowStore,
        holder: SessionHolder,
        clock: any DeadlineClock,
        policy: AuthPolicy,
        configuration: AppConfiguration = .production,
        now: @escaping @Sendable () -> Date = { Date() },
        currentInviteCode: @escaping @Sendable () -> String? = { nil }
    ) {
        self.sdk = sdk
        self.client = client
        self.store = store
        self.pendingFlows = pendingFlows
        self.holder = holder
        self.clock = clock
        self.policy = policy
        self.configuration = configuration
        self.now = now
        self.currentInviteCode = currentInviteCode
    }

    /// `handler` runs when a grant is refused for the current login, after the session is dropped.
    func onSessionRejected(_ handler: @escaping @Sendable (SessionLogin) async -> Void) {
        holder.setRejectionHandler(handler)
    }

    // MARK: Attempt lifecycle

    /// Starts the flow, saves it and returns the attempt. With `invite`, Ring is asked to create and sign up a pubky first
    /// (a sign-up link). The saved record is written before anything is returned: if that fails nothing is opened.
    /// `signer` only goes on the attempt: the saved record is the same for every signer.
    func beginAttempt(signup invite: SignupInvite? = nil, signer: AuthSigner = .ring) async throws(AuthServiceError) -> AuthAttempt {
        guard liveAttempt == nil else { throw .attemptInProgress }

        let id = UUID()
        let flow: any GrantFlowHandle
        let url: URL
        let flowState: String
        do {
            flow = try await client.startFlow(
                capabilities: policy.capabilities,
                kind: invite.map { GrantFlowKind.signUp($0) } ?? .signIn,
                clientID: configuration.authClientID,
                relay: configuration.authRelay,
                callbacks: XCallbackURLBuilder.callbacks(policy: policy, attempt: id)
            )
            url = try await flow.authorizationURL()
            flowState = try await flow.save()
        } catch {
            throw .flowFailed
        }

        // A duplicate start may have slipped in while suspended; re-check before publishing.
        guard liveAttempt == nil else {
            await flow.cancel()
            throw .attemptInProgress
        }

        let record = PendingFlowRecord(
            attemptID: id,
            isSignUp: invite != nil,
            createdAt: now(),
            authorizationURL: url.absoluteString,
            flowState: flowState,
            clientID: configuration.authClientID,
            homeserver: configuration.homeserver,
            relay: configuration.authRelay,
            inviteCodeHash: invite.map { Self.hash(ofInviteCode: $0.code) }
        )
        do {
            try pendingFlows.write(record)
        } catch {
            await flow.cancel()
            throw .pendingFlowNotSaved
        }

        let attempt = AuthAttempt(
            id: id,
            authorizationURL: url,
            deadline: clock.now.advanced(by: policy.attemptTimeout),
            isSignUp: invite != nil,
            signer: signer
        )
        liveAttempt = attempt
        liveFlow = flow
        return attempt
    }

    /// A saved flow younger than the window, for this environment, as a live attempt with the same id and its original
    /// deadline. Anything else is deleted. Only with no session: a launch with one deletes the record (`restore`).
    func resumePendingAttempt() async -> AuthAttempt? {
        guard liveAttempt == nil, let record = try? pendingFlows.read() else { return nil }
        let age = now().timeIntervalSince(record.createdAt)
        guard age >= 0, age < policy.pendingFlowWindow, matchesEnvironment(record), let url = URL(string: record.authorizationURL) else {
            try? pendingFlows.delete()
            return nil
        }
        let flow: any GrantFlowHandle
        do {
            flow = try await client.restoreFlow(state: record.flowState)
        } catch {
            try? pendingFlows.delete()
            return nil
        }
        let attempt = AuthAttempt(
            id: record.attemptID,
            authorizationURL: url,
            deadline: clock.now.advanced(by: .seconds(policy.pendingFlowWindow - age)),
            isSignUp: record.isSignUp
        )
        liveAttempt = attempt
        liveFlow = flow
        return attempt
    }

    private func matchesEnvironment(_ record: PendingFlowRecord) -> Bool {
        guard record.clientID == configuration.authClientID, record.homeserver == configuration.homeserver, record.relay == configuration.authRelay else {
            return false
        }
        guard record.isSignUp else { return true }
        return record.inviteCodeHash == currentInviteCode().map(Self.hash(ofInviteCode:))
    }

    private nonisolated static func hash(ofInviteCode code: String) -> String {
        SHA256.hash(data: Data(code.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    func disposition(of url: URL) -> CallbackDisposition {
        guard let callback = AuthCallback(url: url, policy: policy) else { return .invalid }
        if let live = liveAttempt, live.id == callback.attemptID { return .live(callback) }
        return .stale(callback)
    }

    /// Ends the live attempt: its flow is cancelled and the saved record deleted, and whatever it still produces is discarded.
    func invalidateLiveAttempt() {
        endLiveAttempt()
    }

    /// Invalidates the live attempt when its deadline has passed. Returns whether it did.
    func expireLiveAttemptIfNeeded() -> Bool {
        guard let live = liveAttempt, clock.now >= live.deadline else { return false }
        endLiveAttempt()
        return true
    }

    private func endLiveAttempt() {
        if let flow = liveFlow { Task { await flow.cancel() } }
        try? pendingFlows.delete()
        liveAttempt = nil
        liveFlow = nil
    }

    /// Waits for the live attempt's flow. `.discarded` if the attempt is not live, or was invalidated before the flow
    /// returned; a session that arrives for an invalidated attempt is revoked. The saved record goes as soon as the flow
    /// returns: past that point it cannot be resumed.
    func awaitApproval(for attempt: AuthAttempt) async -> ApprovalOutcome {
        guard liveAttempt?.id == attempt.id, let flow = liveFlow else { return .discarded }
        do {
            let session = try await flow.approve()
            guard liveAttempt?.id == attempt.id else {
                Task.detached { try? await session.signOut() }
                return .discarded
            }
            finishFlow()
            return .session(session)
        } catch {
            guard liveAttempt?.id == attempt.id else { return .discarded }
            finishFlow()
            return .failure(error as? SessionCallError ?? .network)
        }
    }

    private func finishFlow() {
        try? pendingFlows.delete()
        liveAttempt = nil
        liveFlow = nil
    }

    /// Result of restoring a session when the caller runs a blocking gate (such as social v1 migration) BEFORE
    /// installing the session into `SessionHolder`.
    enum GatedRestoreOutcome: Sendable {
        case outcome(RestoreOutcome)
        /// Validated session with required capabilities, NOT yet installed in `SessionHolder`.
        case readyForGate(session: any AuthenticatedSession, storedSecret: String)
    }

    /// Writes the session record to Keychain without installing it in `SessionHolder` (used when the migration gate
    /// runs before the session becomes active). Returns `false` if `isCurrent()` became false (revoking the session).
    func persistRecord(_ session: any AuthenticatedSession, isCurrent: () -> Bool) async throws(SessionStoreError) -> Bool {
        let secret: String
        do {
            secret = try await session.exportSecret()
        } catch {
            try? await session.signOut()
            throw .encodingFailed
        }
        guard isCurrent() else {
            try? await session.signOut()
            return false
        }
        do {
            try store.write(StoredSession(pubky: session.pubky, sessionSecret: secret))
        } catch {
            try? await session.signOut()
            throw error
        }
        return true
    }

    /// Installs an already-persisted session into `SessionHolder` once any blocking gate has passed.
    @discardableResult
    func install(_ session: any AuthenticatedSession) async -> SessionLogin {
        await holder.install(session)
    }

    /// Completes a gated restore after the migration gate passed: installs the session and re-persists if its secret rotated.
    func finishGatedRestore(_ session: any AuthenticatedSession, storedSecret: String) async {
        await holder.install(session)
        if let secret = try? await session.exportSecret(), secret != storedSecret {
            try? store.write(StoredSession(pubky: session.pubky, sessionSecret: secret))
        }
    }

    /// Persist-before-publish. On failure the fresh grant is revoked best-effort and the error is rethrown so the caller
    /// never shows authenticated content without a stored record. Then the session becomes the signed-in user's, and the
    /// login it became is returned. `isCurrent` says whether its attempt is still the one being signed in: once that has
    /// ended a newer login may be in place, so nothing is written or installed, the session is revoked and the result is nil.
    func persist(_ session: any AuthenticatedSession, isCurrent: () -> Bool) async throws(SessionStoreError) -> SessionLogin? {
        guard try await persistRecord(session, isCurrent: isCurrent) else { return nil }
        return await holder.install(session)
    }

    /// The approved session could not be used after all (the attempt ended while it was being saved): it is revoked. If it
    /// was installed as `login`, that login and its stored record go too, unless a later sign-in has replaced them.
    func discard(_ session: any AuthenticatedSession, installed login: SessionLogin? = nil) async {
        if let login, await holder.drop(ifCurrent: login) != nil { try? store.delete() }
        try? await session.signOut()
    }

    /// Whether `granted` capabilities cover every scope and action in `policy.capabilities` (web `hasRequiredCapabilities`).
    func hasRequiredCapabilities(_ granted: [String]) -> Bool {
        hasCapabilities(granted: granted, required: policy.capabilities)
    }

    // MARK: Restore and sign-out

    func restore() async -> RestoreOutcome {
        switch await restoreForGate() {
        case .outcome(let outcome):
            return outcome
        case .readyForGate(let session, let storedSecret):
            await finishGatedRestore(session, storedSecret: storedSecret)
            return .restored(pubky: session.pubky)
        }
    }

    /// Restores and validates the stored grant without installing it in `SessionHolder` so a blocking migration gate
    /// can run before any service sees an active login (ADR-0026).
    func restoreForGate() async -> GatedRestoreOutcome {
        let record: SessionRecord?
        do {
            record = try store.read()
        } catch {
            switch error {
            case .interactionNotAllowed: return .outcome(.keychainLocked)
            case .unavailable(let status): return .outcome(.keychainUnavailable(status: status))
            case .encodingFailed: return .outcome(.keychainUnavailable(status: -1))
            }
        }

        guard let record else { return .outcome(.noSession) }
        let stored: StoredSession
        switch record {
        case .supported(let value): stored = value
        case .legacyCookie(let cookie):
            await migrateLegacyCookie(cookie)
            return .outcome(.noSession)
        case .unsupported(let schema, let strategy): return .outcome(.unsupportedRecord(schema: schema, strategy: strategy))
        }

        try? pendingFlows.delete()
        // Already held: a Retry after the profile check, not a new launch.
        if await holder.login(owner: stored.pubky) != nil { return .outcome(.restored(pubky: stored.pubky)) }

        do {
            let session = try await client.restoreSession(secret: stored.sessionSecret)
            guard session.pubky == stored.pubky else {
                try? store.delete()
                return .outcome(.invalidated)
            }
            guard hasRequiredCapabilities(session.capabilities) else {
                try? store.delete()
                try? await session.signOut()
                return .outcome(.insufficientCapabilities)
            }
            return .readyForGate(session: session, storedSecret: stored.sessionSecret)
        } catch SessionCallError.authRejected {
            try? store.delete()
            return .outcome(.invalidated)
        } catch SessionCallError.network {
            return .outcome(.failed(message: "Couldn't reach your homeserver to check the saved session."))
        } catch {
            return .outcome(.failed(message: "The saved session couldn't be checked."))
        }
    }

    /// A record from a build before grant sessions (web parity: cookie users sign in again). The record goes whatever the
    /// revocation does; there is no retry, the cookie has a server-side expiry.
    private func migrateLegacyCookie(_ cookie: StoredSession) async {
        try? store.delete()
        try? await client.revokeLegacyCookie(secret: cookie.sessionSecret)
    }

    /// A public read of `profile.json`. A file is `.exists` (one read). A 404 asks `SocialEpochProbe`: a migrated account
    /// is `.exists`, an unmigrated one `.missing`, no answer `.unknown`. Any other failure is `.unknown`. The body is not
    /// decoded: a file that is there is a profile.
    func profilePresence(pubky: String) async -> ProfilePresence {
        do throws(PublicReadError) {
            _ = try await sdk.getPublic(url: SocialWriteService.profileURI(pubky))
            return .exists
        } catch .notFound {
            // No 0.x profile: a new account, or one made on the web since 2026-12-01, which has only the v1 tree. A
            // migrated account exists (MainView then signs it out); onboarding it would write a second, 0.x profile.
            switch await socialEpochProbe.isMigrated(pubky: pubky) {
            case true?: return .exists
            case false?: return .missing
            case nil: return .unknown
            }
        } catch {
            return .unknown
        }
    }

    /// Whether an account has moved to the social v1 layout (`SocialEpochProbe`).
    var socialEpochProbe: SocialEpochProbe { SocialEpochProbe(sdk: sdk) }

    /// The grant was refused: the session is already gone, the stored record goes with it. Account data stays.
    func forgetRejectedSession() {
        try? store.delete()
    }

    /// Clears the local credentials, never blocked by the network: the stored record goes before the first suspension, then
    /// the held session. Returns the best-effort remote revocation of what was cleared; it touches neither, so a sign-in
    /// that completes before it runs keeps its login.
    func clearLocalSession() async -> @Sendable () async -> Void {
        var secret: String?
        if case .supported(let stored)? = try? store.read() {
            secret = stored.sessionSecret
        }
        try? store.delete()
        let session = await holder.drop()
        let client = client
        return { [secret] in
            if let session {
                try? await session.signOut()
            } else if let secret, let restored = try? await client.restoreSession(secret: secret) {
                try? await restored.signOut()
            }
        }
    }
}
