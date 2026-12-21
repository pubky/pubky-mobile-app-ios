package app.pubky.nexus

/**
 * Where Nexus and its CDN live: the iPhone app's `AppConfiguration.nexusURL` and `cdnURL`
 * (`PubkyApp/Configuration/AppConfiguration.swift`). Both are absolute `https` URLs without a query.
 */
data class NexusConfiguration(
    val nexusUrl: String,
    val cdnUrl: String,
) {
    companion object {
        /** The iPhone app's `AppConfiguration.production`. */
        val PRODUCTION = NexusConfiguration(
            nexusUrl = "https://nexus.pubky.app",
            cdnUrl = "https://nexus.pubky.app/static",
        )
    }
}
