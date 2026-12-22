package app.pubky.auth

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import java.io.FileNotFoundException
import java.util.UUID

/** The merged manifest, and [AndroidWalletPlatform] against the real package manager of an emulator without a wallet. */
@RunWith(AndroidJUnit4::class)
class WalletHandoffTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val platform = AndroidWalletPlatform(context)
    private val authorizationLink = "pubkyauth://signin_grant?caps=x&secret=not-a-secret"

    @Test
    fun theManifestDeclaresExactlyTheSignersPackages() {
        assertEquals(AuthSigner.entries.flatMap { it.packages }.sorted(), queriedPackages().sorted())
    }

    @Test
    fun everyCallbackLinkResolvesToTheOneSingleTaskActivity() {
        for (kind in AuthCallbackKind.entries) {
            val link = Uri.parse(AuthCallbackLinks.link(kind, UUID.randomUUID()))
            for (category in listOf(null, Intent.CATEGORY_BROWSABLE)) {
                val intent = Intent(Intent.ACTION_VIEW, link).apply { category?.let(::addCategory) }
                val activity = context.packageManager
                    .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    .single().activityInfo
                assertEquals(context.packageName, activity.packageName)
                assertEquals(MainActivity::class.java.name, activity.name)
                assertTrue(activity.exported)
                assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, activity.launchMode)
            }
        }
    }

    @Test
    fun withNoWalletInstalledBothSignersAreNotInstalled() {
        for (signer in AuthSigner.entries) {
            assumeFalse("$signer is installed here", signer.packages.any(platform::isInstalled))
            assertEquals(WalletOpenOutcome.NOT_INSTALLED, WalletOpener(platform).open(signer, authorizationLink))
        }
    }

    /** This app stands in for a wallet: installed, with a handler for its own callback scheme and none for `pubkyauth`. */
    @Test
    fun anInstalledAppWithoutAHandlerIsToldApartAndCannotBeStarted() {
        assertTrue(platform.isInstalled(context.packageName))
        assertTrue(platform.handles(context.packageName, AuthCallbackLinks.link(AuthCallbackKind.SUCCESS, UUID.randomUUID())))
        assertFalse(platform.handles(context.packageName, authorizationLink))
        // The real ActivityNotFoundException.
        assertFalse(platform.open(authorizationLink, context.packageName))
    }

    @Test
    fun theWalletIsStartedWithTheLinkUnchangedAndOnlyInItsPackage() {
        val link = "pubkyauth://signin_grant?caps=%2Fpub%2F%3Arw&secret=a%2Bb_c&label=a+b%20c&label=%2f"
        val started = mutableListOf<Intent>()
        val recording = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                started += intent
            }
        }
        assertTrue(AndroidWalletPlatform(recording).open(link, "to.bitkit"))
        val intent = started.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(link, intent.dataString)
        assertEquals("to.bitkit", intent.`package`)
    }

    @Test
    fun aRefusedStartAndADeviceWithNeitherPlayStoreNorBrowserDoNotCrash() {
        for (failure in listOf(ActivityNotFoundException(), SecurityException())) {
            val refusing = object : ContextWrapper(context) {
                override fun startActivity(intent: Intent): Unit = throw failure
            }
            assertFalse(WalletOpener(AndroidWalletPlatform(refusing)).openPlayPage(AuthSigner.RING))
        }
    }

    /** The `<package>` names under `<queries>` in the installed APK's manifest; no public API returns them. */
    private fun queriedPackages(): List<String> {
        val names = mutableListOf<String>()
        var found = false
        // One cookie per loaded APK: the framework's comes first, and a WebView's may be there too.
        for (cookie in 1..32) {
            val parser = try {
                context.assets.openXmlResourceParser(cookie, "AndroidManifest.xml")
            } catch (_: FileNotFoundException) {
                continue
            }
            parser.use {
                var ours = false
                var inQueries = false
                while (it.next() != XmlPullParser.END_DOCUMENT) {
                    when (it.eventType) {
                        XmlPullParser.START_TAG -> when (it.name) {
                            "manifest" -> ours = it.getAttributeValue(null, "package") == context.packageName
                            "queries" -> inQueries = true
                            "package" -> if (ours && inQueries) {
                                names += it.getAttributeValue("http://schemas.android.com/apk/res/android", "name")
                            }
                        }
                        XmlPullParser.END_TAG -> if (it.name == "queries") inQueries = false
                    }
                }
                found = found || ours
            }
        }
        assertTrue("this app's manifest was not among the loaded APKs", found)
        return names
    }
}
