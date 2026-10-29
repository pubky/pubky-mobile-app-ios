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
    /// with `accountData` whenever the session ends. Tests pass a suite of their own, or nil.
    private let accountDefaults: UserDefaults?
    /// The composer's photos and the local copies of what was published: emptied on sign-out. Nil in tests.
    private let mediaScratch: MediaScratch?
    /// Whether a signed-in pubky is checked for a `profile.json` (`FeatureFlags.onboarding`): the check, the onboarding for
    /// a pubky without one, and the re-sent Nexus ingest. Off, every signed-in pubky lands on Home.
    private let checksProfile: Bool

    private var deadlineTask: Task<Void, Never>?
    /// The `profile.json` read in flight, shared by every Retry until its answer is used: a Retry waits for it rather than
    /// queueing a second read on the homeserver lane, where a queued job cannot be cancelled.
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
    /// A stale callback arrived before restore finished (cold start from a Ring callback).
    private var pendingStaleNotice = false

    init(
        auth: PubkyAuthService,
        profile: ProfileService,
        urlOpener: any URLOpener,
        backgroundActivity: any BackgroundActivity,
        clock: any DeadlineClock,
        accountData: (any AccountScopedStore)? = nil,
        accountDefaults: UserDefaults? = .standard,
        mediaScratch: MediaScratch? = nil,
        checksProfile: Bool = FeatureFlags.onboarding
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
        let staleNotice: SignInNotice? = pendingStaleNotice ? .staleCallback : nil
        pendingStaleNotice = false

        switch await auth.restore() {
        case .noSession:
            // Nobody is signed in, so nothing recorded for an account may remain (e.g. a sign-out cut short).
            endProfileCheck()
            await removeAccountData()
            state = .signedOut(notice: staleNotice)
        case .restored(let session):
            await becomeAuthenticated(pubky: session.pubky)
        case .invalidated:
            endProfileCheck()
            await removeAccountData()
            state = .signedOut(notice: staleNotice)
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

    // MARK: Sign-in

    func signIn() async { await startAttempt(signup: nil) }

    /// Install's "Continue with Pubky Ring" after Fair Access (web Scan's sign-up link): the same attempt as `signIn()`, with
    /// Ring asked to create and sign up a pubky with `invite` first. Every outcome is the sign-in's: Ring missing is
    /// `.ringUnavailable`, Ring's `SIGNUP_FAILED` / `SIGNUP_ERROR` / `OFFLINE` are `.ringDeclined(.unknown(code))`.
    func signUp(with invite: SignupInvite) async { await startAttempt(signup: invite) }

    /// Fair Access is a flow of its own. The sign-in screen's last notice is not Fair Access's, and one sign-up attempt's notice
    /// is not the sign-in screen's or the next code's. So "New here?", Back out of Fair Access and Install's Back clear it
    /// (`RootView`). Signed out only.
    func dismissNotice() {
        guard case .signedOut(let notice) = state, notice != nil else { return }
        state = .signedOut(notice: nil)
    }

    private func startAttempt(signup invite: SignupInvite?) async {
        guard case .signedOut = state else { return }
        guard auth.canStartAttempt else {
            state = .finishingPrevious
            return
        }

        state = .starting
        let attempt: AuthAttempt
        do {
            attempt = try await auth.beginAttempt(signup: invite)
        } catch {
            switch error {
            case .tooManyBlockedAwaits, .attemptInProgress:
                state = .finishingPrevious
            case .sdk:
                state = .signedOut(notice: .sdkFailed)
            }
            return
        }

        state = .waitingForRing(attempt, awaiting: false)
        beginBackgroundActivity()
        scheduleDeadline(for: attempt)

        let opened = await urlOpener.open(attempt.authorizationURL)
        guard opened else {
            guard isLive(attempt) else { return }
            auth.invalidateLiveAttempt()
            endAttemptBookkeeping()
            state = .signedOut(notice: .ringUnavailable)
            return
        }
    }

    /// Signs in with the key Pubky Ring shares for `pubky` through the keychain, without leaving the app. Signed out only;
    /// with the blocked-worker cap reached it is `.finishingPrevious`, as `signIn()` is. The deadline covers it too.
    func signIn(ringPubky pubky: String) async {
        guard case .signedOut = state else { return }
        guard auth.canStartAttempt else {
            state = .finishingPrevious
            return
        }

        state = .signingInWithRing(pubky: pubky)
        scheduleRingKeyDeadline(for: pubky)
        let outcome: RingKeySignInOutcome
        do {
            outcome = try await auth.signIn(withRingKeyOf: pubky)
        } catch {
            endAttemptBookkeeping()
            switch error {
            case .tooManyBlockedAwaits, .attemptInProgress: state = .finishingPrevious
            case .sdk: state = .signedOut(notice: .sdkFailed)
            }
            return
        }
        defer { releaseLockoutIfPossible() }

        switch outcome {
        case .discarded:
            // Cancelled or expired meanwhile: that already moved the state on.
            return
        case .keyUnreadable:
            endAttemptBookkeeping()
            state = .signedOut(notice: .ringKeyUnreadable)
        case .notSignedUp:
            endAttemptBookkeeping()
            state = .signedOut(notice: .ringKeyNotSignedUp)
        case .failure:
            endAttemptBookkeeping()
            state = .signedOut(notice: .sdkFailed)
        case .session(let session):
            await finishSignIn(with: session)
        }
    }

    func cancelRingSignIn() {
        guard case .signingInWithRing = state else { return }
        auth.invalidateLiveAttempt()
        endAttemptBookkeeping()
        state = .signedOut(notice: .cancelled)
    }

    func cancelSignIn() {
        guard case .waitingForRing = state else { return }
        auth.invalidateLiveAttempt()
        endAttemptBookkeeping()
        state = .signedOut(notice: .cancelled)
    }

    /// Entry point for `onOpenURL`.
    func handle(url: URL) async {
        switch auth.disposition(of: url) {
        case .live(.success):
            guard case .waitingForRing(let attempt, _) = state else { return }
            await approve(attempt)

        case .live(.cancel):
            cancelSignIn()

        case .live(.error(_, let code)):
            guard case .waitingForRing = state else { return }
            auth.invalidateLiveAttempt()
            endAttemptBookkeeping()
            state = .signedOut(notice: .ringDeclined(code))

        case .stale:
            switch state {
            case .signedOut:
                state = .signedOut(notice: .staleCallback)
            case .launching, .restoring:
                // Cold start via a callback from a previous process: show the notice once
                // restore decides there is no session.
                pendingStaleNotice = true
            default:
                return
            }

        case .invalid:
            return
        }
    }

    /// Entry point for `scenePhase == .active`. A manual return from Ring is treated as evidence
    /// of approval, so the (lazy) await starts here if a callback has not started it already.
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
        if !awaiting {
            await approve(attempt)
        }
    }

    private func approve(_ attempt: AuthAttempt) async {
        guard case .waitingForRing(let live, false) = state, live.id == attempt.id else { return }
        state = .waitingForRing(attempt, awaiting: true)

        let outcome = await auth.awaitApproval(for: attempt)
        defer { releaseLockoutIfPossible() }

        switch outcome {
        case .discarded:
            // The attempt was cancelled, expired or superseded while the SDK was blocked.
            return

        case .failure(let failure):
            guard isLive(attempt) || isAwaitingState(attempt) else { return }
            noteSignUpFailure(failure, of: attempt)
            endAttemptBookkeeping()
            state = .signedOut(notice: .sdkFailed)

        case .session(let session):
            await finishSignIn(with: session)
        }
    }

    /// Persist before publish: a session that cannot be stored was revoked by `persist` and never signs the user in.
    private func finishSignIn(with session: Session) async {
        do {
            try await auth.persist(session)
        } catch {
            endAttemptBookkeeping()
            state = .signedOut(notice: .persistenceFailed)
            return
        }
        endAttemptBookkeeping()
        await becomeAuthenticated(pubky: session.pubky)
    }

    /// The evidence a device check needs to tell a PKARR miss from anything else. The SDK's message stays `.private`: nobody has
    /// checked that it never carries a URL or key material, so it is readable only in Xcode's console with the debugger attached.
    private func noteSignUpFailure(_ failure: SDKFailure, of attempt: AuthAttempt) {
        #if DEBUG
        if attempt.isSignUp { Self.logger.error("Sign-up session failed: \(String(describing: failure), privacy: .private)") }
        #endif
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
        profileTask?.cancel()
        profileTask = nil
        endProfileCheck()
        state = .signedOut(notice: nil)
        // Local first: the screen is already signed out; drop the account's cached data, then revoke remotely.
        await removeAccountData()
        await auth.signOutStoredSession()
    }

    /// The session ended (a sign-out, or a restore with no session or a rejected one): a late answer for the profile check
    /// then changes nothing and writes no mark, and the next sign-in reads `profile.json` again.
    private func endProfileCheck() {
        profileCheckGeneration += 1
        profileCheck = nil
        profileCheckDeadline?.cancel()
    }

    /// The defaults and the media files go first and at once (no suspension before them), then the cache.
    private func removeAccountData() async {
        if let accountDefaults { AccountDefaults.removeAll(from: accountDefaults) }
        mediaScratch?.purge()
        await accountData?.removeAll()
    }

    // MARK: Helpers

    private func isLive(_ attempt: AuthAttempt) -> Bool {
        auth.liveAttempt?.id == attempt.id
    }

    private func isAwaitingState(_ attempt: AuthAttempt) -> Bool {
        if case .waitingForRing(let live, _) = state { return live.id == attempt.id }
        return false
    }

    private func releaseLockoutIfPossible() {
        if case .finishingPrevious = state, !auth.isLockedOut {
            state = .signedOut(notice: nil)
        }
    }

    private func scheduleDeadline(for attempt: AuthAttempt) {
        deadlineTask?.cancel()
        deadlineTask = Task { [weak self, clock] in
            try? await clock.sleep(until: attempt.deadline)
            guard !Task.isCancelled, let self else { return }
            self.expire(attempt)
        }
    }

    /// The attempt deadline for a Ring-key sign-in, from the moment it starts: its attempt does not exist yet.
    private func scheduleRingKeyDeadline(for pubky: String) {
        let deadline = clock.now.advanced(by: policy.attemptTimeout)
        deadlineTask?.cancel()
        deadlineTask = Task { [weak self, clock] in
            try? await clock.sleep(until: deadline)
            guard !Task.isCancelled, let self, case .signingInWithRing(let current) = self.state, current == pubky else { return }
            self.auth.invalidateLiveAttempt()
            self.endAttemptBookkeeping()
            self.state = .signedOut(notice: .expired)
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
        deadlineTask?.cancel()
        deadlineTask = nil
        endBackgroundActivity()
    }
}
