import Foundation
import UIKit

struct BackgroundActivityToken: Equatable, Sendable {
    let rawValue: Int
}

/// Wraps `beginBackgroundTask` so the Ring handoff gets a little extra execution time when the
/// user switches apps. This is an aid only; correctness never depends on it.
@MainActor
protocol BackgroundActivity {
    func begin(name: String, expiration: @escaping @MainActor () -> Void) -> BackgroundActivityToken?
    func end(_ token: BackgroundActivityToken)
}

struct UIApplicationBackgroundActivity: BackgroundActivity {
    func begin(name: String, expiration: @escaping @MainActor () -> Void) -> BackgroundActivityToken? {
        let identifier = UIApplication.shared.beginBackgroundTask(withName: name) {
            MainActor.assumeIsolated { expiration() }
        }
        guard identifier != .invalid else { return nil }
        return BackgroundActivityToken(rawValue: identifier.rawValue)
    }

    func end(_ token: BackgroundActivityToken) {
        UIApplication.shared.endBackgroundTask(UIBackgroundTaskIdentifier(rawValue: token.rawValue))
    }
}

struct NoopBackgroundActivity: BackgroundActivity {
    func begin(name: String, expiration: @escaping @MainActor () -> Void) -> BackgroundActivityToken? { nil }
    func end(_ token: BackgroundActivityToken) {}
}
