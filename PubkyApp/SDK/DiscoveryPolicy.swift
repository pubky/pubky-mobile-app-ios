import os
@preconcurrency import PubkyAppSpecsKit

/// How the iPhone app looks up homeservers: the PKARR relays only, for now. The crate's own default also asks the
/// Mainline DHT, and Android keeps that.
///
/// Why: measured on an iPhone on 23 December 2026, the DHT threads used a full core each once the app had been in the
/// background for about 15 minutes, until it was force-quit, and DHT lookups got no answer (docs/networking.md, "On an
/// iPhone"). The DHT library (mainline 8.0.1) does not appear to replace the UDP socket iOS closes.
///
/// What brings the DHT back: a DHT library that recovers its socket, retested on a phone after a background period.
/// Then this file goes, with `AppDependencies.setNetworkPolicy`.
enum DiscoveryPolicy {
    /// An empty list means pkarr's default relays.
    static let current = NetworkPolicy(discovery: .relaysOnly, relays: [])

    private static let logger = Logger(subsystem: "app.pubky.mobile", category: "network")

    /// Stores the policy in the crate, which builds its client with it on first use. Call it before anything that needs
    /// that client (`AppDependencies.start()`). A failure is logged and the app starts anyway, on the crate's default (the
    /// DHT and the relays): that costs battery after a background period, where not starting would cost the app.
    @MainActor
    static func apply(with setNetworkPolicy: @MainActor (NetworkPolicy) async throws -> Void) async {
        do {
            try await setNetworkPolicy(current)
        } catch {
            logger.fault("The discovery policy was not set; the crate's default stays")
        }
    }
}
