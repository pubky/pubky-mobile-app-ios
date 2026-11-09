import Foundation
import os

/// A sign-in or sign-up the app can pick up after being killed while Ring has it (web pending grant, #2840): the SDK's saved
/// flow, and what is needed to rebuild the same attempt. Saved before Ring opens and deleted as soon as the flow returns.
///
/// `flowState`, `authorizationURL` and `inviteCodeHash` are secrets or derived from them: Keychain only, never logged.
struct PendingFlowRecord: Codable, Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    static let currentSchema = 1

    var schema = PendingFlowRecord.currentSchema
    let attemptID: UUID
    let isSignUp: Bool
    /// Wall-clock start of the attempt. A resumed attempt keeps its deadline, counted from here.
    let createdAt: Date
    let authorizationURL: String
    let flowState: String
    let clientID: String
    let homeserver: String
    let relay: String
    /// SHA-256 of the invite code, for a sign-up. Nil for a sign-in.
    let inviteCodeHash: String?

    var description: String { "PendingFlowRecord(<redacted>)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: ["record": "<redacted>"], displayStyle: .struct) }
}

/// Persistence for the one pending flow. `read` is nil when absent or unreadable: a flow is only ever worth resuming if it
/// can be read.
protocol PendingFlowStore: Sendable {
    func read() throws(SessionStoreError) -> PendingFlowRecord?
    func write(_ record: PendingFlowRecord) throws(SessionStoreError)
    func delete() throws(SessionStoreError)
}

enum PendingFlowCoding {
    static func encode(_ record: PendingFlowRecord) throws(SessionStoreError) -> Data {
        do {
            return try JSONEncoder().encode(record)
        } catch {
            throw SessionStoreError.encodingFailed
        }
    }

    /// Nil for a record this build cannot read.
    static func decode(_ data: Data) -> PendingFlowRecord? {
        guard let record = try? JSONDecoder().decode(PendingFlowRecord.self, from: data), record.schema == PendingFlowRecord.currentSchema else {
            return nil
        }
        return record
    }
}

struct KeychainPendingFlowStore: PendingFlowStore {
    private let item = KeychainItem(service: "app.pubky.mobile.pendingFlow", account: "current")

    func read() throws(SessionStoreError) -> PendingFlowRecord? {
        guard let data = try item.read() else { return nil }
        return PendingFlowCoding.decode(data)
    }

    func write(_ record: PendingFlowRecord) throws(SessionStoreError) {
        try item.write(try PendingFlowCoding.encode(record))
    }

    func delete() throws(SessionStoreError) {
        try item.delete()
    }
}

/// In-memory `PendingFlowStore` for tests, previews and debug fixtures.
final class InMemoryPendingFlowStore: PendingFlowStore {
    private struct State {
        var record: PendingFlowRecord?
        var nextWriteError: SessionStoreError?
        var deleteCount = 0
    }

    private let state: OSAllocatedUnfairLock<State>

    init(initial: PendingFlowRecord? = nil) {
        state = OSAllocatedUnfairLock(initialState: State(record: initial))
    }

    func read() throws(SessionStoreError) -> PendingFlowRecord? {
        state.withLock { $0.record }
    }

    func write(_ record: PendingFlowRecord) throws(SessionStoreError) {
        let error = state.withLock { state -> SessionStoreError? in
            defer { state.nextWriteError = nil }
            if let error = state.nextWriteError { return error }
            state.record = record
            return nil
        }
        if let error { throw error }
    }

    func delete() throws(SessionStoreError) {
        state.withLock { state in
            state.record = nil
            state.deleteCount += 1
        }
    }

    // MARK: Test controls

    var record: PendingFlowRecord? { state.withLock { $0.record } }
    var deleteCount: Int { state.withLock { $0.deleteCount } }
    func failNextWrite(with error: SessionStoreError) { state.withLock { $0.nextWriteError = error } }
}
