import Foundation

/// Network endpoints. The SDK's relay default (`https://httprelay.pubky.app/inbox`) is baked into
/// the vendored bindings and is not configured here.
struct AppConfiguration: Sendable {
    let nexusURL: URL
    let cdnURL: URL

    static let production = AppConfiguration(
        nexusURL: URL(string: "https://nexus.pubky.app")!,
        cdnURL: URL(string: "https://nexus.pubky.app/static")!
    )
}
