package app.pubky.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletOpenerTest {
    private val link = "pubkyauth://signin_grant?caps=%2Fpub%2Fpubky.app%2F%3Arw&secret=a%2Bb_c&label=a+b%20c&label=%2f"

    /** Opens what [opens] accepts, and records every request made of it. */
    private class FakePlatform(
        private val installed: Set<String> = emptySet(),
        private val handlers: Set<String> = installed,
        private val opens: (String?) -> Boolean = { true },
    ) : WalletPlatform {
        val requests = mutableListOf<Pair<String?, String>>()

        override fun isInstalled(packageName: String) = packageName in installed
        override fun handles(packageName: String, link: String) = packageName in handlers
        override fun open(link: String, packageName: String?): Boolean {
            requests += packageName to link
            return opens(packageName)
        }
    }

    private fun assertOpens(expectedPackage: String, signer: AuthSigner, installed: Set<String>) {
        val platform = FakePlatform(installed)
        assertEquals(WalletOpenOutcome.OPENED, WalletOpener(platform).open(signer, link))
        assertEquals(listOf<Pair<String?, String>>(expectedPackage to link), platform.requests)
    }

    @Test
    fun eachSignerOpensOnlyItsOwnAppWithTheLinkUnchanged() {
        val both = setOf("to.pubky.ring", "to.bitkit")
        assertOpens("to.pubky.ring", AuthSigner.RING, both)
        assertOpens("to.bitkit", AuthSigner.BITKIT, both)
    }

    @Test
    fun ringsReplacementIsPreferredWhenInstalled() {
        assertOpens("app.pubkyring", AuthSigner.RING, setOf("to.pubky.ring", "app.pubkyring"))
        assertOpens("app.pubkyring", AuthSigner.RING, setOf("app.pubkyring"))
    }

    @Test
    fun aMissingWalletIsNotInstalledEvenWhenTheOtherIsThere() {
        val onlyBitkit = FakePlatform(setOf("to.bitkit"))
        assertEquals(WalletOpenOutcome.NOT_INSTALLED, WalletOpener(onlyBitkit).open(AuthSigner.RING, link))
        // Regtest and testnet Bitkit are not the Bitkit this app opens.
        val otherWallets = FakePlatform(setOf("to.pubky.ring", "app.pubkyring", "to.bitkit.dev", "to.bitkit.tnet"))
        assertEquals(WalletOpenOutcome.NOT_INSTALLED, WalletOpener(otherWallets).open(AuthSigner.BITKIT, link))
        assertTrue(onlyBitkit.requests.isEmpty() && otherWallets.requests.isEmpty())
    }

    @Test
    fun aWalletWithoutAHandlerIsNotStarted() {
        val platform = FakePlatform(installed = setOf("to.pubky.ring", "to.bitkit"), handlers = emptySet())
        assertEquals(WalletOpenOutcome.CANNOT_SIGN_IN, WalletOpener(platform).open(AuthSigner.BITKIT, link))
        assertEquals(WalletOpenOutcome.NOT_AVAILABLE, WalletOpener(platform).open(AuthSigner.RING, link))
        assertTrue(platform.requests.isEmpty())
    }

    @Test
    fun aStartThatFailsAfterTheChecksIsNotAvailable() {
        val platform = FakePlatform(installed = setOf("to.pubky.ring", "to.bitkit"), opens = { false })
        for (signer in AuthSigner.entries) {
            assertEquals(WalletOpenOutcome.NOT_AVAILABLE, WalletOpener(platform).open(signer, link))
        }
    }

    @Test
    fun theMissingWalletsPlayPageOpensInThePlayStore() {
        val platform = FakePlatform()
        assertTrue(WalletOpener(platform).openPlayPage(AuthSigner.RING))
        assertTrue(WalletOpener(platform).openPlayPage(AuthSigner.BITKIT))
        assertEquals(
            listOf<Pair<String?, String>>(
                "com.android.vending" to "https://play.google.com/store/apps/details?id=to.pubky.ring",
                "com.android.vending" to "https://play.google.com/store/apps/details?id=to.bitkit",
            ),
            platform.requests,
        )
    }

    @Test
    fun withoutAPlayStoreThePageOpensInTheBrowserOrNotAtAll() {
        val browserOnly = FakePlatform(opens = { it == null })
        assertTrue(WalletOpener(browserOnly).openPlayPage(AuthSigner.BITKIT))
        assertEquals(listOf("com.android.vending", null), browserOnly.requests.map { it.first })

        assertFalse(WalletOpener(FakePlatform(opens = { false })).openPlayPage(AuthSigner.BITKIT))
    }
}
