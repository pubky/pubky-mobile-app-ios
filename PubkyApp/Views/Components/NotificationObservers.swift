import Foundation

/// `NotificationCenter` observers that are removed when this goes away, for owners that are main-actor
/// isolated and so cannot touch their own tokens from `deinit`. The tokens never change after `init` and
/// `removeObserver` is thread-safe, which is what makes sharing it safe.
final class NotificationObservers: @unchecked Sendable {
    /// A notification to watch and what to do when it arrives.
    struct Subscription {
        let name: Notification.Name
        /// Only notifications posted by this object; any sender when `nil`.
        var object: AnyObject?
        var handler: @MainActor () -> Void

        init(_ name: Notification.Name, object: AnyObject? = nil, handler: @escaping @MainActor () -> Void) {
            self.name = name
            self.object = object
            self.handler = handler
        }
    }

    private let center: NotificationCenter
    private let tokens: [any NSObjectProtocol]

    /// Handlers run on the main queue, so they never need a hop.
    init(center: NotificationCenter = .default, _ subscriptions: [Subscription]) {
        self.center = center
        tokens = subscriptions.map { subscription in
            let handler = subscription.handler
            return center.addObserver(forName: subscription.name, object: subscription.object, queue: .main) { _ in
                MainActor.assumeIsolated { handler() }
            }
        }
    }

    deinit {
        for token in tokens { center.removeObserver(token) }
    }
}
