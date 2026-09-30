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

    static let production = AppConfiguration(
        nexusURL: URL(string: "https://nexus.pubky.app")!,
        cdnURL: URL(string: "https://nexus.pubky.app/static")!,
        webURL: URL(string: "https://pubky.app")!,
        appHosts: ["pubky.app", "www.pubky.app"]
    )
}
