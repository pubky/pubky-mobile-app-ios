package app.pubky.auth

/** What came of asking a wallet to approve a sign-in. It says nothing about the approval, only whether the wallet opened. */
enum class WalletOpenOutcome {
    OPENED,

    /** None of the signer's packages is installed: offer its Google Play page ([WalletOpener.openPlayPage]). */
    NOT_INSTALLED,

    /**
     * Bitkit is installed but takes no such link now. It enables its handler only while it holds a pubky's key and has
     * Paykit on. Never returned for Ring.
     */
    CANNOT_SIGN_IN,

    /**
     * The wallet is installed and could not be opened for another reason: it went away or changed after the checks, it
     * refused the start, or it is a Ring with no handler. Ring always declares one, so without it Ring is disabled or
     * broken, and [CANNOT_SIGN_IN], whose advice is to use Ring, would be wrong.
     */
    NOT_AVAILABLE,
}

/** The questions and requests [WalletOpener] puts to Android ([AndroidWalletPlatform]). */
interface WalletPlatform {
    fun isInstalled(packageName: String): Boolean

    /** Whether an enabled activity of [packageName] takes [link]. */
    fun handles(packageName: String, link: String): Boolean

    /** Opens [link], in [packageName] only when one is given. False when nothing could be started; never throws for that. */
    fun open(link: String, packageName: String?): Boolean
}

/**
 * Hands a sign-in to a wallet app. An authorization link holds the flow's secret: it goes to the wallet unchanged and is
 * never stored, logged or put into an outcome or an exception here.
 */
class WalletOpener(private val platform: WalletPlatform) {
    /**
     * Opens [authorizationLink], the SDK's `pubkyauth://` link, in [signer]'s app and no other. Bitkit gets the same link
     * as Ring: iOS's `bitkit://` rewrite does not exist on Android.
     */
    fun open(signer: AuthSigner, authorizationLink: String): WalletOpenOutcome {
        val packageName = signer.packages.firstOrNull(platform::isInstalled) ?: return WalletOpenOutcome.NOT_INSTALLED
        if (!platform.handles(packageName, authorizationLink)) {
            return when (signer) {
                AuthSigner.RING -> WalletOpenOutcome.NOT_AVAILABLE
                AuthSigner.BITKIT -> WalletOpenOutcome.CANNOT_SIGN_IN
            }
        }
        return if (platform.open(authorizationLink, packageName)) WalletOpenOutcome.OPENED else WalletOpenOutcome.NOT_AVAILABLE
    }

    /**
     * Opens [signer]'s Google Play page: in the Play Store, or without one in whatever opens web pages. False when the
     * device has neither.
     */
    fun openPlayPage(signer: AuthSigner): Boolean {
        val page = playPageUrl(signer)
        return platform.open(page, PLAY_STORE_PACKAGE) || platform.open(page, packageName = null)
    }

    companion object {
        const val PLAY_STORE_PACKAGE = "com.android.vending"

        fun playPageUrl(signer: AuthSigner): String =
            "https://play.google.com/store/apps/details?id=${signer.playPackage}"
    }
}
