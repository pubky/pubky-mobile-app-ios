import Foundation
import Observation
import os

/// Local data recorded for the signed-in account that must not outlive it (the Nexus cache). Both calls
/// touch only local storage, so they never hold up restore or sign-out behind the network.
protocol AccountScopedStore: Sendable {
    /// An account is about to become the active one; anything kept for a different account goes.
    func activate(pubky: String) async
    /// The session ended; drop everything.
    func removeAll() async
}

extension NexusCache: AccountScopedStore {}

/// Owns the app's session state machine. All transitions happen on the main actor; IO is delegated
/// to `PubkyAuthService` and `ProfileService`.
@MainActor
@Observable
final class AppSessionModel {
    /// Web `AuthController.bootstrapProfile`'s copy: the `profile.json` read failed, or did not answer in time (the web's
    /// `bounded`). The session is kept in both; Retry runs the restore again.
    static let profileCheckFailedMessage = "Could not determine the account profile. Try again."
    static let profileCheckTimedOutMessage = "Your session is saved, but account data is still loading. Try again."
    /// How long the restoring screen waits for the `profile.json` read (web `bounded`: 12 s).
    static let profileCheckTimeout: Duration = .seconds(12)

    #if DEBUG
    private static let logger = Logger(subsystem: "app.pubky.mobile", category: "auth")
    #endif

    private(set) var state: AppSessionState = .launching

    private let auth: PubkyAuthService
    private let profile: ProfileService
    private let urlOpener: any URLOpener
    private let backgroundActivity: any BackgroundActivity
    private let clock: any DeadlineClock
    private let accountData: (any AccountScopedStore)?
    /// Where the account's recent searches, notification marks and preferences live (`AccountDefaults`). Cleared
    /// with `accountData` on an explicit sign-out. Tests pass a suite of their own, or nil.
    private let accountDefaults: UserDefaults?
    /// The composer's photos and the local copies of what was published: emptied on sign-out. Nil in tests.
    private let mediaScratch: MediaScratch?
    /// Whether a signed-in pubky is checked for a `profile.json` (`FeatureFlags.onboarding`): the check, the onboarding for
    /// a pubky without one, and the re-sent Nexus ingest. Off, every signed-in pubky lands on Home.
    private let checksProfile: Bool
    /// Whether the blocking social v1 migration gate runs before `SessionHolder.install(session)` (ADR-0026).
    private let runsMigrationGate: Bool
    private let migrationRecords: SocialMigrationRecordStore
    private let migrationRetryDelays: [Duration]
    @ObservationIgnored private var activeMigration: SocialMigrationModel?

    private var deadlineTask: Task<Void, Never>?
    /// The `profile.json` read in flight, shared by every Retry until its answer is used: a Retry waits for it rather than
    /// starting a second read, because a read that has started cannot be cancelled.
    @ObservationIgnored private var profileCheck: (pubky: String, task: Task<ProfilePresence, Never>)?
    /// The 12 s deadline of the wait on the restoring screen. Readable so a test can wait for it after moving the clock.
    @ObservationIgnored private(set) var profileCheckDeadline: Task<Void, Never>?
    /// Bumped by every wait, by its deadline and when the session ends: an answer for an older wait is dropped.
    @ObservationIgnored private var profileCheckGeneration = 0
    /// The request asking Nexus to index the account, started when it does not know it. Readable so a test can wait for it.
    @ObservationIgnored private(set) var ingestTask: Task<Void, Never>?
    /// The profile load in flight. Readable so a test can wait for one that signing out cancelled (it cannot be
    /// stopped inside the network call) and only then check it changed nothing.
    @ObservationIgnored private(set) var profileTask: Task<Void, Never>?
    private var backgroundToken: BackgroundActivityToken?
    /// Set when the Keychain was locked at restore time; retried on the next scene activation.
    private var restoreDeferred = false
    /// A callback that arrived before restore finished (a cold start from Ring): handled once restore has decided, so a
    /// resumed attempt is live by then.
    private var deferredCallback: URL?
    /// The flow's approval, which runs for as long as the attempt does. Readable so a test can wait for it.
    @ObservationIgnored private(set) var approvalTask: Task<Void, Never>?

    init(
        auth: PubkyAuthService,
        profile: ProfileService,
        urlOpener: any URLOpener,
        backgroundActivity: any BackgroundActivity,
        clock: any DeadlineClock,
        accountData: (any AccountScopedStore)? = nil,
        accountDefaults: UserDefaults? = .standard,
        mediaScratch: MediaScratch? = nil,
        checksProfile: Bool = FeatureFlags.onboarding,
        runsMigrationGate: Bool = FeatureFlags.socialV1Migration,
        migrationRecords: SocialMigrationRecordStore? = nil,
        migrationRetryDelays: [Duration] = SocialMigrationConstants.autoRetryDelays
    ) {
        self.auth = auth
        self.profile = profile
        self.urlOpener = urlOpener
        self.backgroundActivity = backgroundActivity
        self.clock = clock
        self.accountData = accountData
        self.accountDefaults = accountDefaults
        self.mediaScratch = mediaScratch
        self.checksProfile = checksProfile
        self.runsMigrationGate = runsMigrationGate
        self.migrationRecords = migrationRecords ?? SocialMigrationRecordStore(defaults: accountDefaults)
        self.migrationRetryDelays = migrationRetryDelays
        auth.onSessionRejected { [weak self] _ in await self?.sessionRejected() }
    }

    var policy: AuthPolicy { auth.policy }

    // MARK: Launch and restore

    func start() async {
        guard case .launching = state else { return }
        state = .restoring
        await runRestore()
    }

    func retryRestore() async {
        guard case .restoreFailed = state else { return }
        state = .restoring
        await runRestore()
    }

    private func runRestore() async {
        if runsMigrationGate {
            switch await auth.restoreForGate() {
            case .outcome(let outcome):
                await applyRestoreOutcome(outcome)
            case .readyForGate(let session, let storedSecret):
                let passed = await runMigrationGate(session: session, entry: .restore)
                if passed {
                    await auth.finishGatedRestore(session, storedSecret: storedSecret)
                    await becomeAuthenticated(pubky: session.pubky)
                }
            }
        } else {
            await applyRestoreOutcome(await auth.restore())
        }
        await handleDeferredCallback()
    }

    private func applyRestoreOutcome(_ outcome: RestoreOutcome) async {
        switch outcome {
        case .noSession, .invalidated:
            endProfileCheck()
            await resumeAttemptOrSignOut()
        case .insufficientCapabilities:
            endProfileCheck()
            state = .signedOut(notice: .permissionsUpgradeRequired)
        case .restored(let pubky):
            await becomeAuthenticated(pubky: pubky)
        case .failed(let message):
            state = .restoreFailed(message: message)
        case .keychainLocked:
            restoreDeferred = true
            state = .restoring
        case .keychainUnavailable:
            state = .restoreFailed(message: "Couldn't read the saved session from the Keychain.")
        case .unsupportedRecord:
            state = .unsupportedSession
        }
    }

    /// No session: a sign-in the app was killed during carries on, otherwise the sign-in screen.
    private func resumeAttemptOrSignOut() async {
        guard let attempt = await auth.resumePendingAttempt() else {
            state = .signedOut(notice: nil)
            return
        }
        state = .waitingForRing(attempt, awaiting: true)
        beginBackgroundActivity()
        scheduleDeadline(for: attempt)
        startApproval(attempt)
    }

    private func handleDeferredCallback() async {
        guard let url = deferredCallback else { return }
        deferredCallback = nil
        await handle(url: url)
    }

    // MARK: Sign-in

    func signIn(with signer: AuthSigner = .ring) async { await startAttempt(signup: nil, signer: signer) }

    /// Install's "Continue with Pubky Ring" after Fair Access (web Scan's sign-up link): the same attempt as `signIn()`, with
    /// Ring asked to create and sign up a pubky with `invite` first. Every outcome is the sign-in's: Ring missing is
    /// `.ringUnavailable`, Ring's `SIGNUP_FAILED` / `SIGNUP_ERROR` / `OFFLINE` are `.ringDeclined(.unknown(code))`.
    func signUp(with invite: SignupInvite) async { await startAttempt(signup: invite, signer: .ring) }

    /// Fair Access is a flow of its own. The sign-in screen's last notice is not Fair Access's, and one sign-up attempt's notice
    /// is not the sign-in screen's or the next code's. So "New here?", Back out of Fair Access and Install's Back clear it
    /// (`RootView`). Signed out only.
    func dismissNotice() {
        guard case .signedOut(let notice) = state, notice != nil else { return }
        state = .signedOut(notice: nil)
    }

    private func startAttempt(signup invite: SignupInvite?, signer: AuthSigner) async {
        guard case .signedOut = state else { return }

        state = .starting
        let attempt: AuthAttempt
        do {
            attempt = try await auth.beginAttempt(signup: invite, signer: signer)
        } catch {
            state = .signedOut(notice: .sdkFailed)
            return
        }

        state = .waitingForRing(attempt, awaiting: false)
        beginBackgroundActivity()
        scheduleDeadline(for: attempt)
        startApproval(attempt)

        let opened = await urlOpener.open(attempt.signer.handoffURL(for: attempt.authorizationURL))
        guard opened else {
            guard isLive(attempt) else { return }
            auth.invalidateLiveAttempt()
            endAttemptBookkeeping()
            state = .signedOut(notice: attempt.signer == .bitkit ? .bitkitUnavailable : .ringUnavailable)
            return
        }
    }

    func cancelSignIn() {
        guard case .waitingForRing = state else { return }
        auth.invalidateLiveAttempt()
        endAttemptBookkeeping()
        state = .signedOut(notice: .cancelled)
    }

    /// Entry point for `onOpenURL`.
    func handle(url: URL) async {
        switch state {
        case .launching, .restoring:
            // Handled when restore has decided, so a flow resumed from a cold start is live.
            deferredCallback = url
            return
        default:
            break
        }

        switch auth.disposition(of: url) {
        case .live(.success):
            // The approval is on its way (`approvalTask`): nothing more to do than say so.
            guard case .waitingForRing(let attempt, false) = state else { return }
            state = .waitingForRing(attempt, awaiting: true)

        case .live(.cancel):
            cancelSignIn()

        case .live(.error(_, let code)):
            guard case .waitingForRing = state else { return }
            auth.invalidateLiveAttempt()
            endAttemptBookkeeping()
            state = .signedOut(notice: .ringDeclined(code))

        case .stale:
            guard case .signedOut = state else { return }
            state = .signedOut(notice: .staleCallback)

        case .invalid:
            return
        }
    }

    /// Entry point for `scenePhase == .active`. A manual return from Ring is treated as evidence of approval. A return from
    /// Bitkit is not: every return from it is by hand, approved or not, so the screen waits for the session, Cancel, the deadline
    /// or a failed wait.
    func sceneDidBecomeActive() async {
        if restoreDeferred {
            restoreDeferred = false
            await runRestore()
            return
        }

        guard case .waitingForRing(let attempt, let awaiting) = state else { return }
        if auth.expireLiveAttemptIfNeeded() {
            endAttemptBookkeeping()
            state = .signedOut(notice: .expired)
            return
        }
        if !awaiting, attempt.signer == .ring {
            state = .waitingForRing(attempt, awaiting: true)
        }
    }

    /// Starts waiting on the flow. It runs for as long as the attempt does: a cancel stops it.
    private func startApproval(_ attempt: AuthAttempt) {
        approvalTask = Task { [weak self] in await self?.approve(attempt) }
    }

    private func approve(_ attempt: AuthAttempt) async {
        let outcome = await auth.awaitApproval(for: attempt)

        switch outcome {
        case .discarded:
            // The attempt was cancelled, expired or superseded while the flow was waiting.
            return

        case .failure(let failure):
            guard isAwaitingState(attempt) else { return }
            noteFailure(failure, of: attempt)
            endAttemptBookkeeping()
            state = .signedOut(notice: .sdkFailed)

        case .session(let session):
            guard isAwaitingState(attempt) else {
                await auth.discard(session)
                return
            }
            guard auth.hasRequiredCapabilities(session.capabilities) else {
                await auth.discard(session)
                guard isAwaitingState(attempt) else { return }
                deferredCallback = nil
                endAttemptBookkeeping()
                state = .signedOut(notice: .insufficientPermissions)
                return
            }
            if runsMigrationGate {
                let persisted: Bool
                do {
                    persisted = try await auth.persistRecord(session, isCurrent: { isAwaitingState(attempt) })
                } catch {
                    guard isAwaitingState(attempt) else { return }
                    endAttemptBookkeeping()
                    state = .signedOut(notice: .persistenceFailed)
                    return
                }
                guard persisted else { return }
                guard isAwaitingState(attempt) else {
                    _ = await auth.clearLocalSession()
                    try? await session.signOut()
                    return
                }
                deferredCallback = nil
                endAttemptBookkeeping()
                state = .restoring
                let passed = await runMigrationGate(session: session, entry: attempt.isSignUp ? .signUp : .signIn)
                if passed {
                    await auth.install(session)
                    await becomeAuthenticated(pubky: session.pubky)
                }
                return
            }
            let login: SessionLogin?
            do {
                login = try await auth.persist(session, isCurrent: { isAwaitingState(attempt) })
            } catch {
                // The session is revoked. If the attempt was cancelled meanwhile, the cancel did the bookkeeping, and the state
                // may be a newer attempt's: this failure is not its to report.
                guard isAwaitingState(attempt) else { return }
                endAttemptBookkeeping()
                state = .signedOut(notice: .persistenceFailed)
                return
            }
            // Nil: the attempt ended during the save, which revoked the session and left the Keychain and the holder alone.
            guard let login else { return }
            guard isAwaitingState(attempt) else {
                await auth.discard(session, installed: login)
                return
            }
            deferredCallback = nil
            endAttemptBookkeeping()
            // Off the waiting screen before anything suspends: the login is committed, and Cancel must not undo it.
            state = .restoring
            await becomeAuthenticated(pubky: session.pubky)
        }
    }

    /// The evidence a device check needs to tell a PKARR miss from anything else, for a sign-up or a Bitkit sign-in. The SDK's
    /// message stays `.private`: nobody has checked that it never carries a URL or key material, so it is readable only in
    /// Xcode's console with the debugger attached.
    private func noteFailure(_ failure: SessionCallError, of attempt: AuthAttempt) {
        #if DEBUG
        if attempt.isSignUp {
            Self.logger.error("Sign-up session failed: \(String(describing: failure), privacy: .private)")
        } else if attempt.signer == .bitkit {
            Self.logger.error("Bitkit sign-in session failed: \(String(describing: failure), privacy: .private)")
        }
        #endif
    }

    /// Runs the blocking social v1 migration gate before `session` enters `SessionHolder` (ADR-0026).
    /// Returns `true` only when the account is ready to become authenticated.
    private func runMigrationGate(session: any AuthenticatedSession, entry: SocialMigrationEntry) async -> Bool {
        activeMigration?.cancel()
        let gate = SocialMigrationModel(
            pubky: session.pubky,
            records: migrationRecords,
            retryDelays: migrationRetryDelays,
            onShowGate: { [weak self] model in
                self?.state = .migrating(model)
            },
            onUserSignOut: { [weak self] in
                Task { @MainActor [weak self] in
                    await self?.signOutFromMigration(session: session)
                }
            }
        )
        activeMigration = gate
        let outcome = await gate.run(session: session, entry: entry)
        if activeMigration === gate { activeMigration = nil }

        switch outcome {
        case .passed:
            return true
        case .reauthRequired(let notice):
            endProfileCheck()
            state = .signedOut(notice: notice)
            _ = await auth.clearLocalSession()
            try? await session.signOut()
            return false
        case .temporaryError(let message):
            state = .restoreFailed(message: message)
            return false
        case .cancelled:
            return false
        }
    }

    private func signOutFromMigration(session: any AuthenticatedSession) async {
        activeMigration = nil
        await endSession(notice: nil)
        try? await session.signOut()
    }

    // MARK: Authenticated

    private func becomeAuthenticated(pubky: String) async {
        // Before the screens exist: they read the cache the moment they appear.
        await accountData?.activate(pubky: pubky)
        if checksProfile, accountDefaults?.bool(forKey: AccountDefaults.profileExistsKey(pubky)) != true {
            // Nil: the deadline fired, or the session moved on (sign-out, a Retry), while the read ran.
            guard let presence = await checkProfile(pubky: pubky) else { return }
            switch presence {
            case .exists:
                accountDefaults?.set(true, forKey: AccountDefaults.profileExistsKey(pubky))
            case .missing:
                state = .onboarding(pubky: pubky)
                return
            case .unknown:
                // The session is saved: Retry runs the restore, which checks again.
                state = .restoreFailed(message: Self.profileCheckFailedMessage)
                return
            }
        }
        state = .authenticated(pubky: pubky, profile: .loading)
        loadProfile(pubky: pubky)
    }

    /// Web "Verifying account": waits on the restoring screen for the shared `profile.json` read, at most
    /// `profileCheckTimeout`; then `.restoreFailed(profileCheckTimedOutMessage)` (Retry, Sign Out), and the read goes on
    /// for the next Retry. Nil when the answer is not for this wait any more.
    private func checkProfile(pubky: String) async -> ProfilePresence? {
        state = .restoring
        profileCheckGeneration += 1
        let generation = profileCheckGeneration
        let task: Task<ProfilePresence, Never>
        if let shared = profileCheck, shared.pubky == pubky {
            task = shared.task
        } else {
            task = Task { [auth] in await auth.profilePresence(pubky: pubky) }
            profileCheck = (pubky, task)
        }
        // The instant is fixed here, not inside the task: a task that starts late must not move the deadline.
        let deadline = clock.now.advanced(by: Self.profileCheckTimeout)
        profileCheckDeadline?.cancel()
        profileCheckDeadline = Task { [weak self, clock] in
            try? await clock.sleep(until: deadline)
            guard !Task.isCancelled, let self, self.profileCheckGeneration == generation, case .restoring = self.state else { return }
            self.profileCheckGeneration += 1
            self.state = .restoreFailed(message: Self.profileCheckTimedOutMessage)
        }
        let presence = await task.value
        // A read that failed is not kept for a later Retry, whoever was waiting for it: that Retry reads again.
        if presence == .unknown, profileCheck?.task == task { profileCheck = nil }
        guard profileCheckGeneration == generation, case .restoring = state else { return nil }
        profileCheckDeadline?.cancel()
        profileCheck = nil
        return presence
    }

    /// The onboarding's Finish: the profile exists now. Only from `.onboarding` for the same pubky.
    func finishOnboarding(pubky: String) {
        guard case .onboarding(let current) = state, current == pubky else { return }
        accountDefaults?.set(true, forKey: AccountDefaults.profileExistsKey(pubky))
        state = .authenticated(pubky: pubky, profile: .loading)
        loadProfile(pubky: pubky)
    }

    func retryProfile() {
        guard case .authenticated(let pubky, _) = state else { return }
        state = .authenticated(pubky: pubky, profile: .loading)
        loadProfile(pubky: pubky)
    }

    private func loadProfile(pubky: String) {
        profileTask?.cancel()
        profileTask = Task { [weak self, profile] in
            let outcome = await profile.fetchProfile(pubky: pubky)
            guard let self, !Task.isCancelled else { return }
            guard case .authenticated(let current, _) = self.state, current == pubky else { return }
            switch outcome {
            case .found(let userProfile): self.state = .authenticated(pubky: pubky, profile: .loaded(userProfile))
            case .notFound:
                self.state = .authenticated(pubky: pubky, profile: .notFound)
                // Nexus does not know the account yet: ask it to index the profile, as the web does at every session
                // start. With the check on, the account has a `profile.json`, so a failed first ingest is repaired here.
                if self.checksProfile { self.ingestTask = Task { [profile] in await profile.ingest(pubky: pubky) } }
            case .failure: self.state = .authenticated(pubky: pubky, profile: .failed)
            }
        }
    }

    /// Available from `authenticated`, `restoreFailed` and `unsupportedSession`.
    func signOut() async {
        switch state {
        case .authenticated, .restoreFailed, .unsupportedSession:
            break
        default:
            return
        }
        await endSession(notice: nil)
    }

    /// Whether `pubky` has moved to the social v1 layout on pubky.app (`SocialEpochProbe`): nil when it could not be told.
    func isMigrated(pubky: String) async -> Bool? {
        await auth.socialEpochProbe.isMigrated(pubky: pubky)
    }

    /// The account moved to the social v1 layout on pubky.app, which this build cannot write (Nexus ignores its 0.x writes):
    /// the normal sign-out, with `.migratedOnWeb` on the sign-in screen (web precedent: ADR-0026, `SocialMigration.tsx`).
    /// Only while `pubky` is the signed-in account: a late answer for another account, or after the state moved on, does
    /// nothing.
    func signOutMigrated(pubky: String) async {
        guard case .authenticated(let current, _) = state, current == pubky else { return }
        await endSession(notice: .migratedOnWeb)
    }

    /// Probes whether `pubky` moved to social v1 (`SocialEpochProbe`) and signs it out with `.migratedOnWeb` when it has.
    /// Returns `true` when the probe answered migrated, `false` when it answered not migrated or had no answer.
    @discardableResult
    func signOutIfMigrated(pubky: String) async -> Bool {
        guard await isMigrated(pubky: pubky) == true else { return false }
        await signOutMigrated(pubky: pubky)
        return true
    }

    private func endSession(notice: SignInNotice?) async {
        activeMigration?.cancel()
        activeMigration = nil
        profileTask?.cancel()
        profileTask = nil
        endProfileCheck()
        state = .signedOut(notice: notice)
        // Local first: the screen is already signed out. The login ends before the cache empties, so a later step of an old
        // publish stops and a sign-in during the cleanup is left alone; the remote revocation comes last.
        removeAccountDefaultsAndMedia()
        let revokeRemotely = await auth.clearLocalSession()
        await accountData?.removeAll()
        await revokeRemotely()
    }

    /// A write found the grant refused (expired or revoked): the normal sign-in, keeping the account's drafts, preferences
    /// and searches (web parity). The holder has already dropped the session.
    private func sessionRejected() async {
        switch state {
        case .authenticated, .onboarding, .restoring, .restoreFailed:
            break
        default:
            return
        }
        profileTask?.cancel()
        profileTask = nil
        endProfileCheck()
        auth.forgetRejectedSession()
        state = .signedOut(notice: nil)
    }

    /// The session ended (a sign-out, or a restore with no session or a rejected one): a late answer for the profile check
    /// then changes nothing and writes no mark, and the next sign-in reads `profile.json` again.
    private func endProfileCheck() {
        profileCheckGeneration += 1
        profileCheck = nil
        profileCheckDeadline?.cancel()
    }

    /// The defaults and the media files go first and at once, with no suspension before them: this removes every account's,
    /// so running any later could take what a new sign-in has recorded.
    private func removeAccountDefaultsAndMedia() {
        if let accountDefaults { AccountDefaults.removeAll(from: accountDefaults) }
        mediaScratch?.purge()
    }

    // MARK: Helpers

    private func isLive(_ attempt: AuthAttempt) -> Bool {
        auth.liveAttempt?.id == attempt.id
    }

    private func isAwaitingState(_ attempt: AuthAttempt) -> Bool {
        if case .waitingForRing(let live, _) = state { return live.id == attempt.id }
        return false
    }

    private func scheduleDeadline(for attempt: AuthAttempt) {
        deadlineTask?.cancel()
        deadlineTask = Task { [weak self, clock] in
            try? await clock.sleep(until: attempt.deadline)
            guard !Task.isCancelled, let self else { return }
            self.expire(attempt)
        }
    }

    private func expire(_ attempt: AuthAttempt) {
        guard case .waitingForRing(let live, _) = state, live.id == attempt.id else { return }
        guard auth.expireLiveAttemptIfNeeded() else { return }
        endAttemptBookkeeping()
        state = .signedOut(notice: .expired)
    }

    private func beginBackgroundActivity() {
        endBackgroundActivity()
        backgroundToken = backgroundActivity.begin(name: "app.pubky.mobile.ring-handoff") { [weak self] in
            self?.endBackgroundActivity()
        }
    }

    private func endBackgroundActivity() {
        if let token = backgroundToken {
            backgroundToken = nil
            backgroundActivity.end(token)
        }
    }

    private func endAttemptBookkeeping() {
        approvalTask = nil
        deadlineTask?.cancel()
        deadlineTask = nil
        endBackgroundActivity()
    }
}
