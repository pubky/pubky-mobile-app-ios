package app.pubky.auth

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri

/** [WalletPlatform] on the device. Sees only the packages the manifest's `<queries>` declares (Android 11 and later). */
class AndroidWalletPlatform(private val context: Context) : WalletPlatform {
    override fun isInstalled(packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    override fun handles(packageName: String, link: String): Boolean =
        // Default-only, as startActivity resolves an intent that names no activity.
        context.packageManager.queryIntentActivities(view(link, packageName), PackageManager.MATCH_DEFAULT_ONLY).isNotEmpty()

    // The exceptions are dropped, not logged or wrapped: their messages describe the intent, and with it the link.
    override fun open(link: String, packageName: String?): Boolean = try {
        // A task of its own, so that any context can start it and the wallet never sits on top of this app's task.
        context.startActivity(view(link, packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        // The matching activity is not exported to this app.
        false
    }

    private fun view(link: String, packageName: String?): Intent =
        Intent(Intent.ACTION_VIEW, link.toUri()).setPackage(packageName)
}
