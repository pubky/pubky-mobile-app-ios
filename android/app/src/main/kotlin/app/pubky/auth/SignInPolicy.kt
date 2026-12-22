package app.pubky.auth

import android.os.SystemClock

/** What a sign-in asks for, where, and for how long: iOS `AuthPolicy` and the sign-in part of `AppConfiguration`. */
data class SignInPolicy(
    /** The 0.x public tree, the social v1 public and private trees, and the app's own private namespace, as on web. */
    val capabilities: String = "/pub/pubky.app/:rw,/pub/social/v1/:rw,/priv/social/v1/:rw,/priv/app.pubky/v1/:rw",
    /** The requesting app's name in Ring (`x-source`). */
    val sourceName: String = "Pubky App",
    /** Who the grant is issued to. */
    val clientId: String = "pubky.app",
    /** Where the wallet sends the approval. */
    val relay: String = "https://httprelay.pubky.app/inbox",
    /** The homeserver a new pubky would be signed up on. For a sign-in it only marks which environment a saved one is for. */
    val homeserver: String = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty",
    val attemptTimeoutMillis: Long = 5 * 60_000,
    /** How long after its start a sign-in can still be picked up once the app was killed. That is also its new deadline. */
    val resumeWindowMillis: Long = 3 * 60_000,
)

/** The two clocks of a sign-in attempt. */
interface AttemptClock {
    /** For deadlines: never set back, and counts the time the device was asleep. */
    fun elapsedMillis(): Long

    /** For the age of a record that has to survive a restart. */
    fun wallMillis(): Long
}

object SystemAttemptClock : AttemptClock {
    override fun elapsedMillis(): Long = SystemClock.elapsedRealtime()
    override fun wallMillis(): Long = System.currentTimeMillis()
}
