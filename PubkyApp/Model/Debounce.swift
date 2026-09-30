import Foundation

/// The wait a debounced task starts with. Models take it as a parameter so a test can end the wait by hand
/// instead of sleeping through it: it must throw when the task is cancelled, like `Task.sleep`.
typealias DebounceSleep = @Sendable (Duration) async throws -> Void

/// The real wait.
@Sendable func systemSleep(_ duration: Duration) async throws {
    try await Task.sleep(for: duration)
}
