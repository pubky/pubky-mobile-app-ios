package app.pubky.account

import androidx.annotation.StringRes
import app.pubky.R
import app.pubky.auth.AuthSigner
import app.pubky.auth.RingErrorCode
import app.pubky.auth.WalletOpenOutcome

/** What the sign-in screen's notice says. [missingWallet]: the wallet whose Google Play page it links to. */
data class SignInNoticeCopy(@StringRes val title: Int, @StringRes val detail: Int, val missingWallet: AuthSigner? = null)

/** iOS `SignInView.NoticeView`'s copy. Fixed text for every case: nothing a wallet sent is ever shown. [isSignUp]: of a sign-up's. */
fun copyOf(notice: SignInNotice, isSignUp: Boolean = false): SignInNoticeCopy = when (notice) {
    SignInNotice.Cancelled -> SignInNoticeCopy(R.string.notice_cancelled_title, R.string.notice_cancelled_detail)
    SignInNotice.Expired, SignInNotice.StaleCallback ->
        SignInNoticeCopy(R.string.notice_expired_title, R.string.notice_expired_detail)
    is SignInNotice.WalletDeclined -> SignInNoticeCopy(
        R.string.notice_declined_title,
        when (notice.code) {
            RingErrorCode.AUTH_FAILED -> R.string.notice_declined_failed_detail
            RingErrorCode.AUTH_ERROR, RingErrorCode.UNKNOWN -> R.string.notice_declined_error_detail
        },
    )
    is SignInNotice.WalletNotOpened -> notOpened(notice.signer, notice.outcome, isSignUp)
    SignInNotice.Failed -> SignInNoticeCopy(R.string.notice_failed_title, R.string.notice_failed_detail)
    SignInNotice.SessionNotSaved -> SignInNoticeCopy(R.string.notice_not_saved_title, R.string.notice_not_saved_detail)
    SignInNotice.PermissionsUpgradeRequired ->
        SignInNoticeCopy(R.string.notice_permissions_upgrade_title, R.string.notice_permissions_upgrade_detail)
    SignInNotice.InsufficientPermissions ->
        SignInNoticeCopy(R.string.notice_permissions_missing_title, R.string.notice_permissions_missing_detail)
}

private fun notOpened(signer: AuthSigner, outcome: WalletOpenOutcome, isSignUp: Boolean): SignInNoticeCopy {
    val title = when (signer) {
        AuthSigner.RING -> R.string.notice_ring_unavailable_title
        AuthSigner.BITKIT -> R.string.notice_bitkit_unavailable_title
    }
    return when (outcome) {
        WalletOpenOutcome.NOT_INSTALLED -> SignInNoticeCopy(
            title,
            when (signer) {
                AuthSigner.RING -> R.string.notice_ring_missing_detail
                AuthSigner.BITKIT -> R.string.notice_bitkit_missing_detail
            },
            missingWallet = signer,
        )
        // OPENED is never a notice, and Ring is never CANNOT_SIGN_IN: both say no more than that it did not work.
        WalletOpenOutcome.CANNOT_SIGN_IN, WalletOpenOutcome.NOT_AVAILABLE, WalletOpenOutcome.OPENED -> SignInNoticeCopy(
            title,
            when (signer) {
                AuthSigner.RING -> R.string.notice_ring_not_opened_detail
                AuthSigner.BITKIT ->
                    if (outcome == WalletOpenOutcome.CANNOT_SIGN_IN) {
                        if (isSignUp) R.string.notice_bitkit_cannot_sign_up_detail else R.string.notice_bitkit_cannot_sign_in_detail
                    } else {
                        R.string.notice_bitkit_not_opened_detail
                    }
            },
        )
    }
}
