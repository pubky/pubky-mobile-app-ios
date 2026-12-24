package app.pubky.account

import app.pubky.R
import app.pubky.auth.AuthSigner
import app.pubky.auth.RingErrorCode
import app.pubky.auth.WalletOpenOutcome
import app.pubky.migration.MigrationStage
import app.pubky.preferences.ViewerPreferencesState
import app.pubky.preferences.ViewerPreferencesState.NotKnown
import app.pubky.session.SessionLogin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

/** Which text every notice, failure and state shows. The texts themselves are in `strings_account.xml`. */
class AccountCopyTest {
    @Test
    fun everyNoticeHasItsCopy() {
        val expected = mapOf(
            SignInNotice.Cancelled to SignInNoticeCopy(R.string.notice_cancelled_title, R.string.notice_cancelled_detail),
            SignInNotice.Expired to SignInNoticeCopy(R.string.notice_expired_title, R.string.notice_expired_detail),
            SignInNotice.StaleCallback to SignInNoticeCopy(R.string.notice_expired_title, R.string.notice_expired_detail),
            SignInNotice.Failed to SignInNoticeCopy(R.string.notice_failed_title, R.string.notice_failed_detail),
            SignInNotice.SessionNotSaved to
                SignInNoticeCopy(R.string.notice_not_saved_title, R.string.notice_not_saved_detail),
            SignInNotice.PermissionsUpgradeRequired to
                SignInNoticeCopy(R.string.notice_permissions_upgrade_title, R.string.notice_permissions_upgrade_detail),
            SignInNotice.InsufficientPermissions to
                SignInNoticeCopy(R.string.notice_permissions_missing_title, R.string.notice_permissions_missing_detail),
        )
        for ((notice, copy) in expected) assertEquals("$notice", copy, copyOf(notice))
    }

    @Test
    fun aDeclineSaysNoMoreThanItsKnownReason() {
        val expected = mapOf(
            RingErrorCode.AUTH_FAILED to R.string.notice_declined_failed_detail,
            RingErrorCode.AUTH_ERROR to R.string.notice_declined_error_detail,
            RingErrorCode.UNKNOWN to R.string.notice_declined_error_detail,
        )
        assertEquals(RingErrorCode.entries.toSet(), expected.keys)
        for ((code, detail) in expected) {
            assertEquals(SignInNoticeCopy(R.string.notice_declined_title, detail), copyOf(SignInNotice.WalletDeclined(code)))
        }
    }

    /** Only a wallet that is missing is one to install. */
    @Test
    fun aWalletThatDidNotOpenSaysWhy() {
        val ring = R.string.notice_ring_unavailable_title
        val bitkit = R.string.notice_bitkit_unavailable_title
        val expected = mapOf(
            (AuthSigner.RING to WalletOpenOutcome.NOT_INSTALLED) to
                SignInNoticeCopy(ring, R.string.notice_ring_missing_detail, AuthSigner.RING),
            (AuthSigner.RING to WalletOpenOutcome.NOT_AVAILABLE) to
                SignInNoticeCopy(ring, R.string.notice_ring_not_opened_detail),
            (AuthSigner.BITKIT to WalletOpenOutcome.NOT_INSTALLED) to
                SignInNoticeCopy(bitkit, R.string.notice_bitkit_missing_detail, AuthSigner.BITKIT),
            (AuthSigner.BITKIT to WalletOpenOutcome.CANNOT_SIGN_IN) to
                SignInNoticeCopy(bitkit, R.string.notice_bitkit_cannot_sign_in_detail),
            (AuthSigner.BITKIT to WalletOpenOutcome.NOT_AVAILABLE) to
                SignInNoticeCopy(bitkit, R.string.notice_bitkit_not_opened_detail),
        )
        for ((case, copy) in expected) {
            assertEquals("$case", copy, copyOf(SignInNotice.WalletNotOpened(case.first, case.second)))
        }
    }

    /** Only where a sign-in's would be wrong does a sign-up have a text of its own. */
    @Test
    fun aSignUpDiffersOnlyForBitkit() {
        val cannot = SignInNotice.WalletNotOpened(AuthSigner.BITKIT, WalletOpenOutcome.CANNOT_SIGN_IN)
        assertEquals(R.string.notice_bitkit_cannot_sign_up_detail, copyOf(cannot, isSignUp = true).detail)
        val missing = SignInNotice.WalletNotOpened(AuthSigner.BITKIT, WalletOpenOutcome.NOT_INSTALLED)
        for (notice in listOf(missing, SignInNotice.Expired, SignInNotice.Failed)) assertEquals(copyOf(notice), copyOf(notice, isSignUp = true))

        fun waiting(signer: AuthSigner, isSignUp: Boolean) =
            copyOf(AccountState.WaitingForWallet(UUID.randomUUID(), signer, finishing = false, isSignUp)).body
        assertEquals(R.string.waiting_body_sign_up_bitkit, waiting(AuthSigner.BITKIT, isSignUp = true))
        for ((signer, isSignUp) in listOf(AuthSigner.BITKIT to false, AuthSigner.RING to true, AuthSigner.RING to false)) {
            assertEquals(R.string.waiting_body, waiting(signer, isSignUp))
        }
    }

    @Test
    fun everyFailedRestoreSaysWhyAndOffersARetryAndAWayOut() {
        val bodies = mapOf(
            RestoreFailure.SESSION_STORE_UNAVAILABLE to R.string.restore_failed_store,
            RestoreFailure.HOMESERVER_UNREACHABLE to R.string.restore_failed_unreachable,
            RestoreFailure.SESSION_NOT_CHECKED to R.string.restore_failed_not_checked,
            RestoreFailure.MIGRATION_NOT_CHECKED to R.string.restore_failed_migration,
            RestoreFailure.PROFILE_NOT_CHECKED to R.string.restore_failed_profile,
            RestoreFailure.PROFILE_CHECK_TIMED_OUT to R.string.restore_failed_profile_timeout,
            RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE to R.string.pending_failed_body,
        )
        assertEquals(RestoreFailure.entries.toSet(), bodies.keys)
        for ((failure, body) in bodies) {
            val copy = copyOf(failure)
            assertEquals("$failure", body, copy.body)
            assertEquals("$failure", listOf(StatusAction.RETRY, StatusAction.SIGN_OUT), copy.buttons.map { it.action })
            // Without a session, no text may speak of one, nor of signing out.
            val hasSession = failure != RestoreFailure.PENDING_SIGN_IN_UNAVAILABLE
            assertEquals(if (hasSession) R.string.restore_failed_title else R.string.pending_failed_title, copy.title)
            assertEquals(if (hasSession) R.string.restore_failed_note else R.string.pending_failed_note, copy.note)
            assertEquals(
                if (hasSession) R.string.account_sign_out else R.string.pending_failed_start_over,
                copy.buttons.last().label,
            )
        }
    }

    @Test
    fun anUnusableSessionOffersNothingButSigningOut() {
        val bodies = mapOf(
            UnusableReason.UNSUPPORTED to R.string.unusable_unsupported,
            UnusableReason.KEY_LOST to R.string.unusable_unreadable,
            UnusableReason.DAMAGED to R.string.unusable_unreadable,
        )
        assertEquals(UnusableReason.entries.toSet(), bodies.keys)
        for ((reason, body) in bodies) {
            assertEquals(body, copyOf(reason).body)
            assertEquals(listOf(StatusAction.SIGN_OUT), copyOf(reason).buttons.map { it.action })
        }
    }

    /** A sign-in picked up after the app was killed does not know its wallet, so it never names one. */
    @Test
    fun waitingNamesItsWalletUntilTheSignInIsFinishing() {
        fun waiting(signer: AuthSigner?, finishing: Boolean) =
            copyOf(AccountState.WaitingForWallet(UUID.randomUUID(), signer, finishing))
        assertEquals(R.string.wallet_ring, waiting(AuthSigner.RING, false).wallet)
        assertEquals(R.string.wallet_bitkit, waiting(AuthSigner.BITKIT, false).wallet)
        for (copy in listOf(waiting(AuthSigner.RING, true), waiting(AuthSigner.BITKIT, true), waiting(null, true), waiting(null, false))) {
            assertEquals(R.string.finishing_title, copy.title)
            assertNull(copy.wallet)
        }
        assertEquals(listOf(StatusAction.CANCEL_SIGN_IN), waiting(AuthSigner.RING, false).buttons.map { it.action })
    }

    @Test
    fun onlyStatesWithoutAScreenOfTheirOwnHaveAStatus() {
        assertEquals(restoringCopy, statusOf(AccountState.Launching, NotKnown))
        assertEquals(restoringCopy, statusOf(AccountState.Restoring, NotKnown))
        assertEquals(copyOf(RestoreFailure.PROFILE_NOT_CHECKED), statusOf(AccountState.RestoreFailed(RestoreFailure.PROFILE_NOT_CHECKED), NotKnown))
        assertEquals(copyOf(UnusableReason.DAMAGED), statusOf(AccountState.UnusableSession(UnusableReason.DAMAGED), NotKnown))
        assertEquals(profileMissingCopy, statusOf(AccountState.ProfileMissing(SessionLogin("pubky", 1)), NotKnown))
        assertEquals(listOf(StatusAction.RETRY, StatusAction.SIGN_OUT), profileMissingCopy.buttons.map { it.action })
        val own = listOf(
            AccountState.SignedOut(),
            AccountState.Starting,
            AccountState.Migrating("pubky", MigrationStage.Checking),
        )
        for (state in own) assertNull("$state", statusOf(state, NotKnown))
    }

    @Test
    fun theShellWaitsUntilTheAccountsOwnPreferencesAreKnown() {
        fun known(pubky: String, isFresh: Boolean) = ViewerPreferencesState.Known(pubky, true, emptySet(), isFresh)
        val signedIn = AccountState.SignedIn(SessionLogin("pubky", 1))
        assertEquals(restoringCopy, statusOf(signedIn, NotKnown))
        assertEquals("another account's", restoringCopy, statusOf(signedIn, known("another", isFresh = true)))
        assertEquals(preferencesUnavailableCopy, statusOf(signedIn, ViewerPreferencesState.Unavailable))
        assertEquals(listOf(StatusAction.RETRY, StatusAction.SIGN_OUT), preferencesUnavailableCopy.buttons.map { it.action })
        assertNull(statusOf(signedIn, known("pubky", isFresh = true)))
        assertNull("from this device's copy", statusOf(signedIn, known("pubky", isFresh = false)))
    }
}
