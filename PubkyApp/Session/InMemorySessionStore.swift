import Foundation
import os

/// In-memory `SessionStore` for tests, previews and debug fixtures.
///
/// `nextReadError` / `nextWriteError` / `nextDeleteError` fire once on the next matching call so
/// tests can model a locked or unavailable Keychain.
final class InMemorySessionStore: SessionStore {
    private struct State {
        var data: Data?
        var nextReadError: SessionStoreError?
        var nextWriteError: SessionStoreError?
        var nextDeleteError: SessionStoreError?
        var writeCount = 0
        var deleteCount = 0
    }

    private let state: OSAllocatedUnfairLock<State>

    init(initial: StoredSession? = nil) {
        var data: Data?
        if let initial {
            data = try? SessionRecordCoding.encode(initial)
        }
        state = OSAllocatedUnfairLock(initialState: State(data: data))
    }

    /// Stores arbitrary bytes, e.g. a record from a newer schema.
    init(rawRecord: Data) {
        state = OSAllocatedUnfairLock(initialState: State(data: rawRecord))
    }

    func read() throws(SessionStoreError) -> SessionRecord? {
        let (error, data) = state.withLock { state -> (SessionStoreError?, Data?) in
            defer { state.nextReadError = nil }
            return (state.nextReadError, state.data)
        }
        if let error { throw error }
        guard let data else { return nil }
        return SessionRecordCoding.decode(data)
    }

    func write(_ session: StoredSession) throws(SessionStoreError) {
        let data = try SessionRecordCoding.encode(session)
        let error = state.withLock { state -> SessionStoreError? in
            defer { state.nextWriteError = nil }
            if let error = state.nextWriteError { return error }
            state.data = data
            state.writeCount += 1
            return nil
        }
        if let error { throw error }
    }

    func delete() throws(SessionStoreError) {
        let error = state.withLock { state -> SessionStoreError? in
            defer { state.nextDeleteError = nil }
            if let error = state.nextDeleteError { return error }
            state.data = nil
            state.deleteCount += 1
            return nil
        }
        if let error { throw error }
    }

    // MARK: Test controls

    var storedSession: StoredSession? {
        guard let data = state.withLock({ $0.data }),
              case .supported(let session) = SessionRecordCoding.decode(data) else { return nil }
        return session
    }

    var hasRecord: Bool { state.withLock { $0.data != nil } }
    var writeCount: Int { state.withLock { $0.writeCount } }
    var deleteCount: Int { state.withLock { $0.deleteCount } }

    func failNextRead(with error: SessionStoreError) { state.withLock { $0.nextReadError = error } }
    func failNextWrite(with error: SessionStoreError) { state.withLock { $0.nextWriteError = error } }
    func failNextDelete(with error: SessionStoreError) { state.withLock { $0.nextDeleteError = error } }
}
