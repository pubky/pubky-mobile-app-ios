package app.pubky.session

/**
 * An in-memory [SessionStore] for tests, holding the encoded record as the real one does. [nextRead] answers one read in
 * place of the record; [nextWriteFailure] and [nextDeleteFailure] fail one call each.
 */
class InMemorySessionStore(initial: StoredSession? = null) : SessionStore {
    private var bytes: ByteArray? = initial?.let(SessionRecordCoding::encode)

    var nextRead: SessionRead? = null
    var nextWriteFailure: StoreFailure? = null
    var nextDeleteFailure: StoreFailure? = null

    override suspend fun read(): SessionRead = synchronized(this) {
        nextRead?.let {
            nextRead = null
            return it
        }
        bytes?.let(SessionRecordCoding::decode) ?: SessionRead.Absent
    }

    override suspend fun write(session: StoredSession) = synchronized(this) {
        nextWriteFailure?.let {
            nextWriteFailure = null
            throw SessionStoreException(it)
        }
        bytes = SessionRecordCoding.encode(session)
    }

    override suspend fun delete() = synchronized(this) {
        nextDeleteFailure?.let {
            nextDeleteFailure = null
            throw SessionStoreException(it)
        }
        bytes = null
    }
}

/** An in-memory [PendingFlowStore] for tests, with the same controls. */
class InMemoryPendingFlowStore(private var record: PendingFlowRecord? = null) : PendingFlowStore {
    var nextRead: PendingFlowRead? = null
    var nextWriteFailure: StoreFailure? = null
    var nextDeleteFailure: StoreFailure? = null

    override suspend fun read(): PendingFlowRead = synchronized(this) {
        nextRead?.let {
            nextRead = null
            return it
        }
        record?.let(PendingFlowRead::Found) ?: PendingFlowRead.Absent
    }

    override suspend fun write(record: PendingFlowRecord) = synchronized(this) {
        nextWriteFailure?.let {
            nextWriteFailure = null
            throw SessionStoreException(it)
        }
        this.record = record
    }

    override suspend fun delete() = synchronized(this) {
        nextDeleteFailure?.let {
            nextDeleteFailure = null
            throw SessionStoreException(it)
        }
        record = null
    }
}
