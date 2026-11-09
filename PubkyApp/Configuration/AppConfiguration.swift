import Foundation

/// Network endpoints.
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
    /// Who the grant is issued to (web `getAuthClientId`). `staging.pubky.app` belongs to a staging configuration, if one
    /// is ever added.
    let authClientID: String
    /// Where Ring sends the approval (the SDK's `DEFAULT_HTTP_RELAY_INBOX`).
    let authRelay: String

    static let production = AppConfiguration(
        nexusURL: URL(string: "https://nexus.pubky.app")!,
        cdnURL: URL(string: "https://nexus.pubky.app/static")!,
        webURL: URL(string: "https://pubky.app")!,
        appHosts: ["pubky.app", "www.pubky.app"],
        moderationID: "euarj183st16psbzusb44usk8i1k5foubnw7zt3n3j8h9zxg6hro",
        moderatedTags: ["nudity"],
        homegateURL: URL(string: "https://homegate.pubky.app")!,
        homeserver: "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty",
        authClientID: "pubky.app",
        authRelay: "https://httprelay.pubky.app/inbox"
    )
}
