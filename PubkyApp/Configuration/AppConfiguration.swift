import Foundation

/// Network endpoints. The SDK's relay default (`https://httprelay.pubky.app/inbox`) is baked into
/// the vendored bindings and is not configured here.
struct AppConfiguration: Sendable {
    let nexusURL: URL
    let cdnURL: URL
    /// The web app's origin. Besides being the app the links point at, it hosts the first-party
    /// `/api/og-metadata` proxy that link previews go through, so the device never fetches a linked page.
    let webURL: URL
    /// Hosts of the web app; links to them open in-app screens instead of the browser.
    let appHosts: Set<String>
    /// The moderation account: its tags with a moderated label blur content (web runtime config `moderationId`;
    /// production's value, read from pubky.app's `window.__PUBKY_CONFIG__`). `WebAppLiveContractTests` checks it still
    /// matches.
    let moderationID: String
    /// Labels that count when the moderation account adds them (web `moderatedTags`).
    let moderatedTags: Set<String>
    /// Homegate, the web's Fair Access service (web runtime config `homegateUrl`; production's value, read from pubky.app's
    /// `window.__PUBKY_CONFIG__`). `WebAppLiveContractTests` checks it still matches.
    let homegateURL: URL
    /// The homeserver a new pubky is signed up on, raw z-base32 (web runtime config `homeserver`, the `hs` of its sign-up
    /// link; Ring's `PRODUCTION_HOMESERVER`). `WebAppLiveContractTests` checks it still matches.
    let homeserver: String

    static let production = AppConfiguration(
        nexusURL: URL(string: "https://nexus.pubky.app")!,
        cdnURL: URL(string: "https://nexus.pubky.app/static")!,
        webURL: URL(string: "https://pubky.app")!,
        appHosts: ["pubky.app", "www.pubky.app"],
        moderationID: "euarj183st16psbzusb44usk8i1k5foubnw7zt3n3j8h9zxg6hro",
        moderatedTags: ["nudity"],
        homegateURL: URL(string: "https://homegate.pubky.app")!,
        homeserver: "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
    )
}

#if DEBUG
extension AppConfiguration {
    /// `-stagingNexus`, without `-uiFixture`: a Debug build's live wiring reads staging Nexus, for end-to-end runs with a
    /// pubky on the staging homeserver. Only Nexus and its CDN move (`stagingNexus`).
    static let stagingNexusArgument = "-stagingNexus"

    /// Production with staging Nexus and its CDN. The web app, Homegate, the sign-up homeserver and moderation stay
    /// production, so in this mode use only the sign-in, not "New here?".
    static let stagingNexus = AppConfiguration(
        nexusURL: URL(string: "https://nexus.staging.pubky.app")!,
        cdnURL: URL(string: "https://nexus.staging.pubky.app/static")!,
        webURL: production.webURL,
        appHosts: production.appHosts,
        moderationID: production.moderationID,
        moderatedTags: production.moderatedTags,
        homegateURL: production.homegateURL,
        homeserver: production.homeserver
    )

    /// Whether the live wiring uses `stagingNexus`. Never with `-uiFixture`, whose fixtures fake Nexus, even when its
    /// name is one no fixture has.
    static func usesStagingNexus(launchArguments arguments: [String]) -> Bool {
        arguments.contains(stagingNexusArgument) && !arguments.contains(DebugFixture.launchArgument)
    }
}
#endif
