package app.pubky.signup

import app.pubky.account.AccountState
import app.pubky.auth.AttemptClock
import app.pubky.auth.AuthSigner
import app.pubky.session.SessionStoreException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

enum class SignupStep { SELECTION, PHONE, CODE, JOIN }

/** What a step says under its field. */
enum class SignupMessage { INVALID_PHONE, BLOCKED, RATE_LIMITED, SEND_FAILED, SEND_UNREACHABLE, INVALID_CODE, VERIFY_FAILED }

/**
 * What the sign-up's screens draw. It holds the phone number and the SMS code, so it prints as redacted and is never put in
 * saved state. The invite code is not in it.
 */
data class SignupState(
    val step: SignupStep,
    /** Null while it is being asked for. */
    val availability: SmsAvailability? = null,
    /** The number as typed. */
    val phoneInput: String = "",
    val isPhoneValid: Boolean = false,
    val isSending: Boolean = false,
    /** The E.164 number the code went to. */
    val phoneNumber: String = "",
    /** Up to [CODE_LENGTH] digits. */
    val code: String = "",
    val isVerifying: Boolean = false,
    /** Until another code can be asked for; 0 once it can. */
    val resendSeconds: Int = 0,
    val message: SignupMessage? = null,
) {
    /** A late answer to a send would otherwise land on whatever step is showing. */
    val canGoBack: Boolean get() = !isSending
    val isCodeComplete: Boolean get() = code.length == CODE_LENGTH
    val canResend: Boolean get() = resendSeconds == 0 && !isVerifying

    override fun toString(): String = "SignupState(<redacted>)"

    companion object {
        const val CODE_LENGTH = 6

        /** The first [CODE_LENGTH] digits of whatever was typed or pasted. */
        fun digitsOf(text: String): String = text.filter { it in '0'..'9' }.take(CODE_LENGTH)
    }
}

/** What the sign-up's screens can ask for. Each does nothing in a step it does not apply to. */
interface SignupActions {
    fun open()
    fun leave()
    fun receiveCode()
    fun typePhone(text: String)
    fun backToSelection()
    fun sendCode()
    fun typeCode(text: String)
    fun verifyCode()
    fun resend()
    fun continueWith(signer: AuthSigner)
    fun startOver()
}

/**
 * "New here?": iOS `FairAccessModel` and the part of `RootView` that keeps it. A phone number, the code texted to it, and the
 * invite code Homegate hands out for it, which [signUp] takes to a wallet.
 *
 * One per process beside the account engine, not one per screen: a rotation finds everything as it was, a request in flight
 * included. After a process death it starts closed, as iOS does, and only the invite code is left, in [invites].
 *
 * [state] is null while it is closed. Main thread only: every action changes the state before it suspends, so a second tap
 * finds the first one's.
 */
class Signup(
    private val scope: CoroutineScope,
    private val homegate: HomegateService,
    private val invites: PendingInviteStore,
    /** The one a new pubky is signed up on, and the only one whose saved code is used. */
    private val homeserver: String,
    private val clock: AttemptClock,
    private val account: StateFlow<AccountState>,
    /** Takes an earlier attempt's notice off the signed-out screen. */
    private val dismissNotice: () -> Unit,
    /** The record is the code's while it may not be saved: it has to be before the wallet opens. */
    private val signUp: (AuthSigner, SignupInvite, unsaved: PendingInvite?) -> Unit,
) : SignupActions {
    private val _state = MutableStateFlow<SignupState?>(null)
    val state: StateFlow<SignupState?> = _state.asStateFlow()

    /** What runs for as long as it is open. */
    private var visit: CoroutineScope? = null
    private var opening = false
    private var availabilityCheck: Job? = null
    private var countdown: Job? = null
    private var codeSentAt = 0L
    private var invite: SignupInvite? = null

    /** What could not be saved when [invite] was earned, with the time it was earned: every "Continue" writes it. */
    private var unsaved: PendingInvite? = null

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { account.collect(::follow) }
    }

    private fun follow(state: AccountState) {
        when (state) {
            // The engine has removed the saved code.
            is AccountState.SignedIn, is AccountState.ProfileMissing -> close()
            // Picked up after a process death: should it end without a session, the code is offered again.
            is AccountState.WaitingForWallet -> if (state.isSignUp) open(onlyWithInvite = true)
            else -> Unit
        }
    }

    /** Opens at the last step when a code from before is still there, else at the first. */
    override fun open() {
        if (_state.value != null || account.value !is AccountState.SignedOut) return
        dismissNotice()
        open(onlyWithInvite = false)
    }

    private fun open(onlyWithInvite: Boolean) {
        if (_state.value != null || opening) return
        opening = true
        scope.launch {
            val saved = try {
                savedInvite()
            } finally {
                opening = false
            }
            val isFree = when (account.value) {
                is AccountState.SignedOut -> true
                is AccountState.WaitingForWallet -> onlyWithInvite
                else -> false
            }
            if (!isFree || saved == null && onlyWithInvite) return@launch
            visit = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
            invite = saved
            _state.value = SignupState(if (saved == null) SignupStep.SELECTION else SignupStep.JOIN)
            if (saved == null) checkAvailability()
        }
    }

    /** One that will never be used is removed; one that cannot be read right now is left for the next time. */
    private suspend fun savedInvite(): SignupInvite? {
        val saved = (invites.read() as? PendingInviteRead.Found)?.invite ?: return null
        if (saved.isUsable(homeserver, clock.wallMillis())) SignupInvite.of(homeserver, saved.code)?.let { return it }
        forgetSavedInvite()
        return null
    }

    /** Back from the first step. */
    override fun leave() {
        if (_state.value?.step == SignupStep.SELECTION) close()
    }

    private fun close() {
        visit?.cancel()
        visit = null
        availabilityCheck = null
        countdown = null
        invite = null
        unsaved = null
        _state.value = null
    }

    // Selection

    /**
     * Whenever the first step appears. An answer, a refusal included, is kept while this is open. No answer is asked for
     * again after 1, 2 and 4 seconds: the one request that is ever repeated.
     */
    private fun checkAvailability() {
        val known = _state.value?.availability
        if (known == SmsAvailability.AVAILABLE || known == SmsAvailability.GEOBLOCKED) return
        if (availabilityCheck?.isActive == true) return
        update { copy(availability = null) }
        availabilityCheck = visit?.launch {
            var answer = homegate.smsAvailability()
            for (wait in AVAILABILITY_RETRIES) {
                if (answer != SmsAvailability.UNAVAILABLE) break
                delay(wait)
                answer = homegate.smsAvailability()
            }
            update { copy(availability = answer) }
        }
    }

    /** "Receive Code". */
    override fun receiveCode() {
        val now = _state.value ?: return
        if (now.step != SignupStep.SELECTION || now.availability != SmsAvailability.AVAILABLE) return
        showPhoneStep()
    }

    private fun showPhoneStep() = update {
        copy(
            step = SignupStep.PHONE,
            phoneInput = phoneNumber,
            isPhoneValid = PhoneNumberRules.e164(phoneNumber) != null,
            code = "",
            message = null,
        )
    }

    // Phone

    override fun typePhone(text: String) = update {
        if (step != SignupStep.PHONE || text == phoneInput) {
            this
        } else {
            copy(phoneInput = text, isPhoneValid = PhoneNumberRules.e164(text) != null, message = null)
        }
    }

    override fun backToSelection() {
        val now = _state.value ?: return
        if (now.step != SignupStep.PHONE || !now.canGoBack) return
        update { copy(step = SignupStep.SELECTION, message = null) }
        checkAvailability()
    }

    /** "Send Code". One request, whatever comes of it. */
    override fun sendCode() {
        val now = _state.value ?: return
        if (now.step != SignupStep.PHONE || now.isSending) return
        val number = PhoneNumberRules.e164(now.phoneInput)
        if (number == null) {
            update { copy(message = SignupMessage.INVALID_PHONE) }
            return
        }
        update { copy(isSending = true, message = null) }
        visit?.launch {
            val refusal = when (homegate.sendCode(number)) {
                SendCodeOutcome.SENT -> null
                SendCodeOutcome.BLOCKED -> SignupMessage.BLOCKED
                SendCodeOutcome.RATE_LIMITED -> SignupMessage.RATE_LIMITED
                SendCodeOutcome.FAILED -> SignupMessage.SEND_FAILED
                SendCodeOutcome.UNREACHABLE -> SignupMessage.SEND_UNREACHABLE
            }
            if (refusal != null) {
                update { copy(isSending = false, message = refusal) }
            } else {
                codeSentAt = clock.elapsedMillis()
                update {
                    copy(step = SignupStep.CODE, isSending = false, phoneNumber = number, code = "", resendSeconds = secondsUntilResend())
                }
                countDown()
            }
        }
    }

    // Code

    override fun typeCode(text: String) = update {
        val digits = SignupState.digitsOf(text)
        if (step != SignupStep.CODE || digits == code) this else copy(code = digits, message = null)
    }

    /** "Verify Code". One request, whatever comes of it. */
    override fun verifyCode() {
        val now = _state.value ?: return
        if (now.step != SignupStep.CODE || !now.isCodeComplete || now.isVerifying) return
        update { copy(isVerifying = true, message = null) }
        visit?.launch {
            val refusal = when (val outcome = homegate.validateCode(now.code, now.phoneNumber)) {
                is ValidateCodeOutcome.Valid -> {
                    val earned = SignupInvite.of(homeserver, outcome.signupCode)
                    if (earned != null) return@launch keep(earned)
                    SignupMessage.VERIFY_FAILED
                }
                ValidateCodeOutcome.Invalid -> SignupMessage.INVALID_CODE
                ValidateCodeOutcome.Failed -> SignupMessage.VERIFY_FAILED
            }
            update { copy(isVerifying = false, message = refusal) }
        }
    }

    /** Saved before it is offered: opening a wallet may cost the app its process. */
    private suspend fun keep(earned: SignupInvite) {
        invite = earned
        val record = PendingInvite(homeserver, earned.code, clock.wallMillis())
        unsaved = try {
            invites.write(record)
            null
        } catch (_: SessionStoreException) {
            // Offered all the same, but no wallet opens until it is saved.
            record
        }
        update { copy(step = SignupStep.JOIN, code = "", isVerifying = false) }
    }

    /** "Resend Code": back to the number. It sends nothing, that takes another "Send Code". */
    override fun resend() {
        val now = _state.value ?: return
        if (now.step != SignupStep.CODE || now.isVerifying || secondsUntilResend() > 0) return
        countdown?.cancel()
        showPhoneStep()
    }

    private fun secondsUntilResend(): Int =
        (RESEND_DELAY_SECONDS - (clock.elapsedMillis() - codeSentAt) / 1000).coerceAtLeast(0).toInt()

    private fun countDown() {
        countdown?.cancel()
        countdown = visit?.launch {
            // The clock decides: delay() may stand still while the device sleeps.
            while (secondsUntilResend() > 0) {
                delay(1.seconds)
                update { copy(resendSeconds = secondsUntilResend()) }
            }
        }
    }

    // Join

    /** Has [signer] make a pubky with the code. Whatever comes of it, the code stays until a session starts. */
    override fun continueWith(signer: AuthSigner) {
        if (_state.value?.step != SignupStep.JOIN) return
        invite?.let { signUp(signer, it, unsaved) }
    }

    /** Back from the last step, the user's own way to another code: this one is forgotten. */
    override fun startOver() {
        val now = _state.value ?: return
        if (now.step != SignupStep.JOIN || account.value !is AccountState.SignedOut) return
        dismissNotice()
        invite = null
        unsaved = null
        _state.value = SignupState(SignupStep.SELECTION, availability = now.availability)
        scope.launch { forgetSavedInvite() }
        checkAvailability()
    }

    private suspend fun forgetSavedInvite() {
        try {
            invites.remove()
        } catch (_: SessionStoreException) {
            // It is offered once more.
        }
    }

    private fun update(change: SignupState.() -> SignupState) {
        _state.value = _state.value?.change()
    }

    companion object {
        const val RESEND_DELAY_SECONDS = 60L
        val AVAILABILITY_RETRIES = listOf(1.seconds, 2.seconds, 4.seconds)
    }
}
