import Foundation
@preconcurrency import PubkyAppSpecsKit

extension SessionCallError {
    /// The crate's error, or `.network` for anything else that comes out of the bindings.
    init(generated error: any Error) {
        if let already = error as? SessionCallError {
            self = already
            return
        }
        switch error as? AppError {
        case .Network?: self = .network
        case .RecordUnresolved?: self = .recordUnresolved
        case .HomeserverUnreachable?: self = .homeserverUnreachable
        case .Unauthorized?: self = .unauthorized
        case .AuthRejected?: self = .authRejected
        case .Forbidden?: self = .forbidden
        case .NotFound?: self = .notFound
        case .RateLimited?: self = .rateLimited
        case .Server(let status)?: self = .server(status: Int(status))
        case .Validation(let message)?: self = .validation(message)
        case .Cancelled?: self = .cancelled
        case nil: self = .network
        }
    }
}

/// Runs a crate call with a token cancelled when the calling task is. UniFFI 0.25.3 never cancels the Rust future itself.
private func withCancelToken<T>(_ call: (CancelToken) async throws -> T) async throws -> T {
    let token = CancelToken()
    do {
        return try await withTaskCancellationHandler {
            try await call(token)
        } onCancel: {
            token.cancel()
        }
    } catch {
        throw SessionCallError(generated: error)
    }
}

/// Production `GrantAuthClient`, over the crate's objects. The generated classes are not `Sendable`, but they are
/// `Arc`s on the Rust side and every call is safe from any thread.
struct LiveGrantAuthClient: GrantAuthClient {
    func startFlow(capabilities: String, kind: GrantFlowKind, clientID: String, relay: String, callbacks: XCallbackURLBuilder.Callbacks) async throws -> any GrantFlowHandle {
        let flowKind: FlowKind
        switch kind {
        case .signIn: flowKind = .signin
        case .signUp(let invite): flowKind = .signup(homeserver: invite.homeserver, invite: invite.code)
        }
        let xCallback = XCallback(
            source: callbacks.source,
            success: callbacks.success.absoluteString,
            error: callbacks.error.absoluteString,
            cancel: callbacks.cancel.absoluteString
        )
        do {
            let flow = try await startGrantFlow(capabilities: capabilities, kind: flowKind, clientId: clientID, relay: relay, xCallback: xCallback)
            return LiveGrantFlow(flow)
        } catch {
            throw SessionCallError(generated: error)
        }
    }

    func restoreFlow(state: String) async throws -> any GrantFlowHandle {
        do {
            return LiveGrantFlow(try await restoreGrantFlow(state: state))
        } catch {
            throw SessionCallError(generated: error)
        }
    }

    func restoreSession(secret: String) async throws -> any AuthenticatedSession {
        let session = try await withCancelToken { token in
            try await PubkyAppSpecsKit.restoreSession(secret: secret, cancel: token)
        }
        return LiveAuthenticatedSession(session)
    }

    func revokeLegacyCookie(secret: String) async throws {
        do {
            try await PubkyAppSpecsKit.revokeLegacyCookie(secret: secret)
        } catch {
            throw SessionCallError(generated: error)
        }
    }
}

private final class LiveGrantFlow: GrantFlowHandle, @unchecked Sendable {
    private let flow: GrantAuthFlow

    init(_ flow: GrantAuthFlow) {
        self.flow = flow
    }

    func authorizationURL() async throws -> URL {
        do {
            guard let url = URL(string: try await flow.authorizationUrl()) else {
                throw SessionCallError.validation("Invalid authorization URL")
            }
            return url
        } catch {
            throw SessionCallError(generated: error)
        }
    }

    func save() async throws -> String {
        do {
            return try await flow.save()
        } catch {
            throw SessionCallError(generated: error)
        }
    }

    func approve() async throws -> any AuthenticatedSession {
        let session = try await withCancelToken { token in
            try await flow.approve(cancel: token)
        }
        return LiveAuthenticatedSession(session)
    }

    func cancel() async {
        try? await flow.cancel()
    }
}

private final class LiveAuthenticatedSession: AuthenticatedSession, @unchecked Sendable {
    private let session: AppSession
    let pubky: String
    let capabilities: [String]

    init(_ session: AppSession) {
        self.session = session
        pubky = session.pubky()
        capabilities = session.capabilities()
    }

    /// Read on demand, so a session that is never asked (every Release build) makes no extra call.
    var homeserver: String? { session.homeserver() }

    func exportSecret() async throws -> String {
        do {
            return try await session.exportSecret()
        } catch {
            throw SessionCallError(generated: error)
        }
    }

    func putText(path: String, text: String) async throws {
        try await withCancelToken { token in
            try await session.putText(path: path, text: text, cancel: token)
        }
    }

    func getText(path: String) async throws -> String? {
        try await withCancelToken { token in
            try await session.getText(path: path, cancel: token)
        }
    }

    func list(path: String, cursor: String?, limit: UInt16?, reverse: Bool, shallow: Bool) async throws -> [String] {
        do {
            return try await withCancelToken { token in
                try await session.list(
                    path: path,
                    options: StorageListOptions(reverse: reverse, shallow: shallow, limit: limit, cursor: cursor),
                    cancel: token
                )
            }
        } catch SessionCallError.notFound {
            return []
        }
    }

    func exists(path: String) async throws -> Bool {
        try await withCancelToken { token in
            try await session.stats(path: path, cancel: token) != nil
        }
    }

    func putFile(path: String, fileURL: URL) async throws {
        try await withCancelToken { token in
            try await session.putFile(path: path, filePath: fileURL.path(percentEncoded: false), cancel: token)
        }
    }

    func delete(path: String) async throws {
        try await withCancelToken { token in
            try await session.delete(path: path, cancel: token)
        }
    }

    func signOut() async throws {
        try await withCancelToken { token in
            try await session.signOut(cancel: token)
        }
    }

    func readMigrationFlag() async throws -> UInt32? {
        try await withCancelToken { token in
            try await session.readMigrationFlag(cancel: token)
        }
    }

    func hasLegacySocialData() async throws -> Bool {
        try await withCancelToken { token in
            try await session.hasLegacySocialData(cancel: token)
        }
    }

    func runSocialV1Migration(
        stopOnLegacyData: Bool,
        onProgress: @escaping @Sendable (SocialMigrationProgress) -> Void
    ) async throws -> SocialMigrationReport {
        let adapter = MigrationProgressAdapter(onProgress: onProgress)
        let report = try await withCancelToken { token in
            try await session.runSocialV1Migration(
                stopOnLegacyData: stopOnLegacyData,
                callback: adapter,
                cancel: token
            )
        }
        return SocialMigrationReport(
            status: report.status,
            transformRev: report.transformRev,
            done: report.done,
            total: report.total,
            skippedCount: report.skippedCount,
            droppedProfileImage: report.droppedProfileImage,
            droppedProfileLinks: report.droppedProfileLinks,
            errorCode: report.errorCode,
            errorMessage: report.errorMessage,
            needBytes: report.needBytes,
            legacyDataFound: report.legacyDataFound
        )
    }
}

private final class MigrationProgressAdapter: V1MigrationProgressCallback, @unchecked Sendable {
    private let onProgress: @Sendable (SocialMigrationProgress) -> Void

    init(onProgress: @escaping @Sendable (SocialMigrationProgress) -> Void) {
        self.onProgress = onProgress
    }

    func onProgress(progress: V1MigrationProgress) {
        onProgress(SocialMigrationProgress(
            phase: progress.phase,
            pass: progress.pass,
            done: progress.done,
            total: progress.total
        ))
    }
}
