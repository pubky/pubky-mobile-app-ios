@preconcurrency import PubkyAppSpecsKit
import Testing
@testable import PubkyApp

/// The real bindings, with inputs the SDK refuses before any network hop, so they are offline and return at once. The only
/// automatic test that calls the crate's async functions; `PubkyAppLive` is run by hand.
struct LivePubkySDKClientTests {
    private let client = LivePubkySDKClient()
    private static let garbage = "garbage"

    @Test func eachReadRefusesAGarbageAddressOrKey() async {
        await #expect(throws: PublicReadError.invalid) { try await client.listPublic(url: Self.garbage) }
        await #expect(throws: PublicReadError.invalid) { try await client.getPublic(url: Self.garbage) }
    }
}

/// What decides the missing-profile, settings and mutes branches: fakes throw `PublicReadError` directly and bypass it.
struct PublicReadErrorTests {
    private struct SomethingElse: Error {}

    private static let cases: [(any Error, PublicReadError)] = [
        (AppError.NotFound, .notFound),
        (AppError.Server(status: 500), .status(500)),
        (AppError.Server(status: 410), .status(410)),
        (AppError.Unauthorized, .status(401)),
        (AppError.Forbidden, .status(403)),
        (AppError.RateLimited, .status(429)),
        (AppError.Validation(message: "Invalid input"), .invalid),
        (AppError.Network, .unreachable),
        (AppError.AuthRejected, .unreachable),
        (AppError.Cancelled, .unreachable),
        (AppError.RecordUnresolved, .recordUnresolved),
        (AppError.HomeserverUnreachable, .homeserverUnreachable),
        (SomethingElse(), .unreachable),
    ]

    @Test func everyCrateErrorHasAFixedCase() {
        for (error, expected) in Self.cases {
            #expect(PublicReadError(generated: error) == expected, "\(error)")
        }
    }

    @Test func onlyTheCratesNotFoundMeansMissing() {
        let missing = Self.cases.filter { PublicReadError(generated: $0.0) == .notFound }
        #expect(missing.count == 1)
        #expect(missing.first.map { $0.0 is AppError } == true)
    }
}

/// What an owned call, a restore or an approval failed with, in app types. Only `authRejected` ends a session.
struct SessionCallErrorTests {
    private struct SomethingElse: Error {}

    @Test func everyCrateErrorHasItsOwnCase() {
        let cases: [(any Error, SessionCallError)] = [
            (AppError.Network, .network),
            (AppError.RecordUnresolved, .recordUnresolved),
            (AppError.HomeserverUnreachable, .homeserverUnreachable),
            (AppError.Unauthorized, .unauthorized),
            (AppError.AuthRejected, .authRejected),
            (AppError.Forbidden, .forbidden),
            (AppError.NotFound, .notFound),
            (AppError.RateLimited, .rateLimited),
            (AppError.Server(status: 410), .server(status: 410)),
            (AppError.Validation(message: "Invalid input"), .validation("Invalid input")),
            (AppError.Cancelled, .cancelled),
            (SessionCallError.recordUnresolved, .recordUnresolved),
            (SomethingElse(), .network),
        ]
        for (error, expected) in cases {
            #expect(SessionCallError(generated: error) == expected, "\(error)")
        }
    }
}
