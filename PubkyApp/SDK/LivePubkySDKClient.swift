import Foundation
@preconcurrency import PubkyAppSpecsKit

extension PublicReadError {
    /// The crate's error, or `.unreachable` for anything else that comes out of the bindings. Only `NotFound` is
    /// `.notFound`: that case decides whether a user goes to onboarding and whether settings and mutes are replaced.
    init(generated error: any Error) {
        switch error as? AppError {
        case .NotFound?: self = .notFound
        case .Server(let status)?: self = .status(Int(status))
        case .Unauthorized?: self = .status(401)
        case .Forbidden?: self = .status(403)
        case .RateLimited?: self = .status(429)
        case .Validation?: self = .invalid
        case .RecordUnresolved?: self = .recordUnresolved
        case .HomeserverUnreachable?: self = .homeserverUnreachable
        case .Network?, .AuthRejected?, .Cancelled?, nil: self = .unreachable
        }
    }
}

/// Production `PubkySDKClient`, over the crate's public reads (`rust/pubky-app-specs-ffi/src/public_read.rs`).
///
/// Reads run concurrently on the crate's runtime, on the one client the held session uses. They take no cancel token: a read
/// runs to its end, and callers check `Task.isCancelled` after it returns. Rust panics abort the process: that is a crash by
/// design.
struct LivePubkySDKClient: PubkySDKClient {
    func listPublic(url: String) async throws(PublicReadError) -> [String] {
        do {
            return try await publicList(url: url)
        } catch {
            throw PublicReadError(generated: error)
        }
    }

    func getPublic(url: String) async throws(PublicReadError) -> String {
        do {
            return try await publicGet(url: url)
        } catch {
            throw PublicReadError(generated: error)
        }
    }
}
