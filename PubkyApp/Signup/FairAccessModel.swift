import Foundation
import Observation
import os

/// Web Fair Access (`templates/Onboarding/Human/Human.tsx`), its SMS path, then Install: a phone number, the code texted to it,
/// and the invite code Homegate hands out for it. Owned by `RootView` while "New here?" shows. The invite code stays here
/// and in `PendingInviteStore` until a session starts (web: the persisted onboarding store), so a sign-up attempt that
/// ends without one, or an app the system ended meanwhile, comes back to Install with it.
@MainActor
@Observable
final class FairAccessModel {
    enum Step: Equatable, Sendable {
        case selection
        case phoneInput
        case phoneCode
        case install
    }

    /// Seconds (web `resendTimer`).
    static let resendDelay = 60
    /// The waits before the info check's retries (web: 3 retries, min(1 s × 2^n, 30 s)).
    static let availabilityRetryDelays: [Duration] = [.seconds(1), .seconds(2), .seconds(4)]
    static let invalidPhoneMessage = "Enter a valid mobile number including country code."
    static let blockedMessage = "This phone number cannot be used for verification."
    /// Every 429, as pubky.app shows it: it cannot read `Retry-After` across origins.
    static let rateLimitedMessage = "Too many verification attempts"
    static let sendFailedMessage = "Could not send verification code. Try again later."
    static let sendUnreachableMessage = "Phone verification failed. Try again."
    static let invalidCodeMessage = "Verification Code Invalid. Try again."
    static let verifyFailedMessage = "Could not verify code. Try again later."

    #if DEBUG
    private static let logger = Logger(subsystem: "app.pubky.mobile", category: "signup")
    #endif

    private(set) var step: Step = .selection
    /// Nil while the check runs (web skeleton).
    private(set) var availability: SmsAvailability?
    /// The field as typed (web `phoneNumberInput`).
    private(set) var phoneInput = ""
    private(set) var hasAttemptedSend = false
    private(set) var isSending = false
    /// The E.164 number the code went to (web `phoneNumber`).
    private(set) var phoneNumber = ""
    /// Up to six digits.
    private(set) var code = ""
    private(set) var isVerifying = false
    /// The web's toast on these steps, shown under the field.
    private(set) var message: String?
    /// Set by a valid code; what Install's Continue sends Ring.
    private(set) var invite: SignupInvite?

    @ObservationIgnored private let homegate: HomegateService
    @ObservationIgnored private let homeserver: String
    @ObservationIgnored private let clock: any DeadlineClock
    @ObservationIgnored private let invites: any PendingInviteStore
    /// Wall time for the saved invite's age (`ContinuousClock` instants do not survive a relaunch).
    @ObservationIgnored private let now: @Sendable () -> Date
    /// The waits between info retries; tests end them by hand (`ManualSleeper`).
    @ObservationIgnored private let sleep: DebounceSleep
    @ObservationIgnored private var codeSentAt: ContinuousClock.Instant?
    @ObservationIgnored private var isLoadingAvailability = false

    /// Opens on `.install` with the saved invite when `invites` holds a usable one, else on `.selection`.
    init(
        homegate: HomegateService,
        homeserver: String = AppConfiguration.production.homeserver,
        clock: any DeadlineClock,
        invites: any PendingInviteStore,
        now: @escaping @Sendable () -> Date = { Date() },
        sleep: @escaping DebounceSleep = systemSleep
    ) {
        self.homegate = homegate
        self.homeserver = homeserver
        self.clock = clock
        self.invites = invites
        self.now = now
        self.sleep = sleep

        // Nothing else is restored: `phoneNumber` stays empty, as the web's Install keeps only the code.
        if let saved = invites.read() {
            if saved.isUsable(homeserver: homeserver, now: now()), let restored = SignupInvite(homeserver: homeserver, code: saved.code) {
                invite = restored
                step = .install
            } else {
                invites.remove()
            }
        }
    }

    // MARK: Selection

    /// Selection calls it each time it appears (`.task`), as the web's hook fetches on every mount. An answer, a 403
    /// included, is kept for the model, as the web caches it; a check that found nothing is asked again. After
    /// `.unavailable` it is retried as the web's query client does: 3 more tries after 1 s, 2 s and 4 s. A cancelled check
    /// is no answer: it leaves `availability` nil.
    func loadAvailability() async {
        guard !isLoadingAvailability, availability != .available, availability != .geoblocked else { return }
        availability = nil
        isLoadingAvailability = true
        defer { isLoadingAvailability = false }

        let retries = Self.availabilityRetryDelays
        for attempt in 0...retries.count {
            let answer = await homegate.smsAvailability()
            // A held request whose task was cancelled ends with `URLError.cancelled`, which the service reads as
            // `.unavailable`: not an answer.
            if Task.isCancelled { return }
            if answer != .unavailable || attempt == retries.count {
                availability = answer
                return
            }
            do {
                try await self.sleep(retries[attempt])
            } catch {
                return
            }
        }
    }

    /// "Receive Code".
    func receiveCode() {
        guard step == .selection, availability == .available else { return }
        phoneInput = phoneNumber
        hasAttemptedSend = false
        message = nil
        step = .phoneInput
    }

    // MARK: Phone

    /// What the field holds. The web's toast goes away by itself, so a message does not outlive an edit.
    func updatePhoneInput(_ text: String) {
        guard text != phoneInput else { return }
        phoneInput = text
        hasAttemptedSend = false
        message = nil
    }

    /// The field's check icon: the number is a valid mobile number.
    var isPhoneValid: Bool { PhoneNumberRules.e164(from: phoneInput) != nil }

    /// The inline error under the field, shown after a send was tried with an invalid number.
    var showsInvalidPhone: Bool { hasAttemptedSend && !isPhoneValid }

    /// Back waits while a send is out: a late answer would land on whatever step is showing.
    var canGoBack: Bool { !isSending }

    func backToSelection() {
        guard step == .phoneInput, canGoBack else { return }
        step = .selection
        message = nil
    }

    /// "Send Code" (web `HumanPhoneInput.handleSendCode`).
    func sendCode() async {
        guard step == .phoneInput, !isSending else { return }
        guard let number = PhoneNumberRules.e164(from: phoneInput) else {
            hasAttemptedSend = true
            return
        }
        hasAttemptedSend = false
        message = nil
        isSending = true
        defer { isSending = false }

        switch await homegate.sendCode(to: number) {
        case .sent:
            phoneNumber = number
            code = ""
            codeSentAt = clock.now
            step = .phoneCode
        case .blocked:
            message = Self.blockedMessage
        case .rateLimited:
            message = Self.rateLimitedMessage
        case .failed:
            message = Self.sendFailedMessage
        case .unreachable:
            message = Self.sendUnreachableMessage
        }
    }

    // MARK: Code

    /// What the field holds: its digits, the first six (web paste, `HumanPhoneCodeInput`). A change clears the message, as an
    /// edit of the number does.
    func updateCode(_ text: String) {
        let digits = String(text.filter(\.isASCII).filter(\.isNumber).prefix(6))
        guard digits != code else { return }
        code = digits
        message = nil
    }

    var isCodeComplete: Bool { code.count == 6 }

    /// "Verify Code" (web `HumanPhoneCode.handleVerify`).
    func verifyCode() async {
        guard step == .phoneCode, isCodeComplete, !isVerifying else { return }
        message = nil
        isVerifying = true
        defer { isVerifying = false }

        switch await homegate.validateCode(code, for: phoneNumber) {
        case .valid(let signupCode, let homeserverPubky):
            // The configured homeserver goes into `hs`, as the web does; Homegate's own is only compared in Debug.
            noteHomeserver(homeserverPubky)
            guard let invite = SignupInvite(homeserver: homeserver, code: signupCode) else {
                message = Self.verifyFailedMessage
                return
            }
            self.invite = invite
            invites.write(PendingInvite(homeserver: homeserver, code: signupCode, savedAt: now()))
            step = .install
        case .invalid:
            message = Self.invalidCodeMessage
        case .failed:
            message = Self.verifyFailedMessage
        }
    }

    /// A mismatch means Ring's sign-up will fail ("Invite Code Invalid"), which on its own looks like any other
    /// `SIGNUP_FAILED`. Only the two public keys are logged, never the code. Both are raw z32, so `.public` makes the line
    /// readable in Console.app without the debugger.
    private func noteHomeserver(_ served: String?) {
        #if DEBUG
        if let served, served != homeserver {
            Self.logger.notice("Homegate's homeserver \(served, privacy: .public) is not the configured \(self.homeserver, privacy: .public)")
        }
        #endif
    }

    /// Whole seconds until Resend is allowed again; 0 once it is (web `Resend Code (${n}s)`).
    var resendSecondsLeft: Int {
        guard let sentAt = codeSentAt else { return 0 }
        return max(0, Self.resendDelay - Int((clock.now - sentAt).components.seconds))
    }

    var canResend: Bool { resendSecondsLeft == 0 && !isVerifying }

    /// "Resend Code" (web `Human.tsx` `onBack`): back to the phone step with the number prefilled. It sends nothing; the
    /// user taps Send Code again.
    func resend() {
        guard step == .phoneCode, canResend else { return }
        phoneInput = phoneNumber
        code = ""
        message = nil
        hasAttemptedSend = false
        step = .phoneInput
    }

    // MARK: Install

    /// Install's Back (the web's Fair Access resetting when it mounts): the invite is forgotten, here and on disk.
    /// `availability` is kept, as the web's cache is; after a restore it is nil and Selection's `.task` loads it. The
    /// session's notice is not the model's; the view clears it next to this.
    func startOver() {
        invite = nil
        invites.remove()
        phoneNumber = ""
        phoneInput = ""
        code = ""
        message = nil
        codeSentAt = nil
        step = .selection
    }
}

extension FairAccessModel {
    /// The root states that hold a session, in which a saved invite is spent. Not "restoring": that state is entered
    /// before the Keychain is read, by a launch and by Retry (`AppSessionModel.retryRestore()`).
    nonisolated static func sessionStarted(stateKey: String) -> Bool {
        stateKey == "onboarding" || stateKey == "authenticated"
    }
}
