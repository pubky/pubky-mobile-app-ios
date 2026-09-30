import SwiftUI

/// What a transient banner does while it is on screen: VoiceOver is told what it says, and it goes away after
/// its lifetime unless it was replaced or removed first. Run it in `.task(id:)` keyed by what the banner shows, so
/// a new error or notice cancels the old one's wait and starts its own.
@MainActor
enum BannerLifecycle {
    static func run(
        announcing message: String,
        lifetime: Duration,
        announce: @MainActor (String) -> Void = { AccessibilityNotification.Announcement($0).post() },
        sleep: (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
        dismiss: @MainActor () -> Void
    ) async {
        announce(message)
        // A cancelled wait is not an expired one: the banner it belonged to is gone or replaced, and dismissing now
        // would clear whatever is showing instead.
        do { try await sleep(lifetime) } catch { return }
        guard !Task.isCancelled else { return }
        dismiss()
    }
}
