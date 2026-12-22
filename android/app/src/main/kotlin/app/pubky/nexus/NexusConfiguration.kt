package app.pubky.nexus

import app.pubky.moderation.ModerationRules

/**
 * Where Nexus and its CDN live and whom moderation follows: the iPhone app's `AppConfiguration.nexusURL`, `cdnURL` and moderation values
 * (`PubkyApp/Configuration/AppConfiguration.swift`). Both addresses are absolute `https` URLs without a query.
 */
data class NexusConfiguration(
    val nexusUrl: String,
    val cdnUrl: String,
    /** The moderation account and the labels it flags with. */
    val moderation: ModerationRules = ModerationRules.PRODUCTION,
) {
    companion object {
        /** The iPhone app's `AppConfiguration.production`. */
        val PRODUCTION = NexusConfiguration(
            nexusUrl = "https://nexus.pubky.app",
            cdnUrl = "https://nexus.pubky.app/static",
        )
    }
}
