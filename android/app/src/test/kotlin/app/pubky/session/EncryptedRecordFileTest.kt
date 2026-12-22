package app.pubky.session

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.InvalidKeyException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.IllegalBlockSizeException
import javax.crypto.spec.SecretKeySpec

/** The two encrypted stores over real files, with keys and failures from [FakeKeys]. */
class EncryptedRecordFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val keys = FakeKeys()
    private lateinit var directory: File
    private lateinit var sessions: SessionStore
    private lateinit var pending: PendingFlowStore

    private val sessionFile get() = File(directory, "session")
    private val pendingFile get() = File(directory, "pending-flow")

    @Before
    fun setUp() {
        directory = File(folder.root, "session")
        sessions = sessionStore()
        pending = EncryptedPendingFlowStore(EncryptedRecordFile(directory, RecordPurpose.PENDING_FLOW, keys))
    }

    private fun sessionStore() = EncryptedSessionStore(EncryptedRecordFile(directory, RecordPurpose.SESSION, keys))

    private fun writeFailure(block: suspend () -> Unit): StoreFailure = runBlocking {
        try {
            block()
        } catch (error: SessionStoreException) {
            assertNull("the original error may quote what it was given", error.cause)
            return@runBlocking error.failure
        }
        throw AssertionError("nothing was thrown")
    }

    private fun fixture(name: String): ByteArray =
        checkNotNull(javaClass.getResource("/session/$name")).readText().filterNot(Char::isWhitespace)
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun aRecordIsWrittenReplacedReadByANewStoreAndDeleted() = runBlocking {
        assertEquals(SessionRead.Absent, sessions.read())
        assertFalse("reading creates nothing", directory.exists())

        sessions.write(StoredSession("first", "first"))
        sessions.write(testSession)
        assertEquals(SessionRead.Supported(testSession), sessionStore().read())
        assertEquals("the key is reused", 1, keys.keys.size)
        assertEquals("nothing is left beside the record", listOf("session"), directory.list()?.toList())

        sessions.delete()
        assertEquals(SessionRead.Absent, sessions.read())
        assertEquals("the key goes with the record", emptySet<String>(), keys.keys.keys)
        sessions.delete()
    }

    @Test
    fun theTwoStoresAreIndependent() = runBlocking {
        sessions.write(testSession)
        pending.write(testPendingFlow)
        assertEquals("each has its own key", 2, keys.keys.size)

        pending.delete()
        assertEquals(PendingFlowRead.Absent, pending.read())
        assertEquals(SessionRead.Supported(testSession), sessions.read())
    }

    /** Files made outside this code: a format change that would lose users' records fails here. */
    @Test
    fun theCheckedInFilesAreStillRead() = runBlocking {
        val keyId = (0xa0..0xaf).joinToString("") { it.toString(16) }
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        keys.keys["app.pubky.session.$keyId"] = key
        keys.keys["app.pubky.pending-flow.$keyId"] = key
        directory.mkdirs()
        sessionFile.writeBytes(fixture("session-v1.hex"))
        pendingFile.writeBytes(fixture("pending-flow-v1.hex"))

        assertEquals(SessionRead.Supported(testSession), sessions.read())
        assertEquals(PendingFlowRead.Found(testPendingFlow), pending.read())

        // What this build writes has the same layout: everything up to the random IV, and the length.
        val old = sessionFile.readBytes()
        sessions.write(testSession)
        val new = sessionFile.readBytes()
        assertArrayEquals(old.copyOf(4 + 1 + 16), new.copyOf(4 + 1 + 16))
        assertEquals(old.size, new.size)
    }

    @Test
    fun aRecordThisBuildCannotInterpretIsUnsupportedForASessionAndAbsentForAPendingSignIn() = runBlocking {
        val later = """{"schema":9,"strategy":"grant"}""".encodeToByteArray()
        EncryptedRecordFile(directory, RecordPurpose.SESSION, keys).write(later)
        EncryptedRecordFile(directory, RecordPurpose.PENDING_FLOW, keys).write(later)

        assertEquals(SessionRead.Unsupported(9, "grant"), sessions.read())
        assertEquals(PendingFlowRead.Absent, pending.read())
        assertTrue("reading deletes nothing", sessionFile.exists() && pendingFile.exists())
    }

    /** Complete records but for one byte that is not UTF-8: refused, not read with the byte replaced. */
    @Test
    fun aDecryptedRecordThatIsNotUtf8CannotBeInterpreted() = runBlocking {
        fun invalid(record: ByteArray, value: String) = record.also {
            it[it.toString(Charsets.ISO_8859_1).indexOf(value)] = 0xff.toByte()
        }
        EncryptedRecordFile(directory, RecordPurpose.SESSION, keys)
            .write(invalid(SessionRecordCoding.encode(testSession), "synthetic-secret"))
        EncryptedRecordFile(directory, RecordPurpose.PENDING_FLOW, keys)
            .write(invalid(PendingFlowCoding.encode(testPendingFlow), "synthetic-flow-state"))

        assertEquals(PendingFlowRead.Absent, pending.read())
        assertEquals(SessionRead.Unsupported(null, null), sessions.read())
    }

    @Test
    fun anyChangedOrMissingByteIsDamageAndTheFileStays() = runBlocking {
        sessions.write(testSession)
        val good = sessionFile.readBytes()
        val keyIdBytes = 5 until 21
        for (index in good.indices) {
            val bytes = good.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            sessionFile.writeBytes(bytes)
            // A changed key ID names a key that does not exist.
            val loss = if (index in keyIdBytes) RecordLoss.KEY_LOST else RecordLoss.DAMAGED
            assertEquals("byte $index", SessionRead.Undecryptable(loss), sessions.read())
            assertArrayEquals(bytes, sessionFile.readBytes())
        }
        for (length in good.indices) {
            sessionFile.writeBytes(good.copyOf(length))
            assertEquals("length $length", SessionRead.Undecryptable(RecordLoss.DAMAGED), sessions.read())
        }
        sessionFile.writeBytes(good)
        assertEquals(SessionRead.Supported(testSession), sessions.read())
    }

    @Test
    fun aFileSwappedForTheOtherIsRefusedEvenWithItsPurposeRewrittenAndTheSameKey() = runBlocking {
        sessions.write(testSession)
        pending.write(testPendingFlow)
        val swapped = pendingFile.readBytes()
        sessionFile.writeBytes(swapped)
        assertEquals(SessionRead.Undecryptable(RecordLoss.DAMAGED), sessions.read())

        swapped[4] = RecordPurpose.SESSION.id
        sessionFile.writeBytes(swapped)
        val name = keys.keys.keys.single { it.startsWith(RecordPurpose.PENDING_FLOW.keyPrefix) }
        keys.keys[name.replace(RecordPurpose.PENDING_FLOW.keyPrefix, RecordPurpose.SESSION.keyPrefix)] = keys.keys.getValue(name)
        assertEquals(SessionRead.Undecryptable(RecordLoss.DAMAGED), sessions.read())
    }

    /** Every error the Keystore is known to give, loading the key or using it, and the case it becomes. */
    @Test
    fun keystoreErrorsMapToLostOrTryAgain() = runBlocking {
        sessions.write(testSession)
        val file = sessionFile.readBytes()
        val lost = listOf(
            FakeInvalidatedException(),
            FakeKeystoreException(6), // ERROR_KEY_DOES_NOT_EXIST
            FakeKeystoreException(7), // ERROR_KEY_CORRUPTED
            UnrecoverableKeyException().initCause(FakeKeystoreException(7)) as Exception,
            IllegalBlockSizeException().initCause(FakeInvalidatedException()) as Exception,
        )
        val temporary = (1..18).minus(listOf(6, 7)).map(::FakeKeystoreException) + listOf(
            UnrecoverableKeyException("no cause"),
            InvalidKeyException("locked"),
            ProviderException("no answer"),
            IllegalBlockSizeException(),
            NullPointerException(),
            IllegalStateException("cyclic").also { it.initCause(Exception(it)) },
        )
        for (error in lost) {
            assertLoadAndUse(error) { assertEquals("$error", SessionRead.Undecryptable(RecordLoss.KEY_LOST), it) }
        }
        for (error in temporary) {
            assertLoadAndUse(error) {
                val failure = (it as? SessionRead.Unavailable ?: throw AssertionError("$error became $it")).failure
                assertEquals(StoreFailure.Source.KEYSTORE, failure.source)
                assertEquals((error as? FakeKeystoreException)?.code, failure.keystoreCode)
            }
        }
        assertEquals(RecordLoss.DAMAGED, lossFrom(ProviderException(AEADBadTagException()), keys::describe))

        assertArrayEquals("no failed read touched the file", file, sessionFile.readBytes())
        assertEquals(SessionRead.Supported(testSession), sessions.read())
    }

    private suspend fun assertLoadAndUse(error: Exception, check: (SessionRead) -> Unit) {
        keys.loadError = error
        check(sessions.read())
        keys.loadError = null
        keys.useError = error
        check(sessions.read())
        keys.useError = null
    }

    @Test
    fun aMissingKeyIsItsOwnCaseForBothStoresAndANewRecordCanReplaceIt() = runBlocking {
        sessions.write(testSession)
        pending.write(testPendingFlow)
        keys.keys.clear()
        assertEquals(SessionRead.Undecryptable(RecordLoss.KEY_LOST), sessions.read())
        assertEquals(PendingFlowRead.Undecryptable(RecordLoss.KEY_LOST), pending.read())
        assertTrue(sessionFile.exists() && pendingFile.exists())

        sessions.write(testSession)
        assertEquals(SessionRead.Supported(testSession), sessions.read())
    }

    @Test
    fun aFileThatCannotBeReadIsTryAgain() = runBlocking {
        sessionFile.mkdirs()
        val read = sessions.read()
        assertEquals(StoreFailure.Source.FILE, (read as SessionRead.Unavailable).failure.source)
        assertTrue(pending.read() is PendingFlowRead.Absent)
    }

    @Test
    fun aTemporaryKeystoreFailureFailsTheWriteAndKeepsTheRecordAndItsKey() = runBlocking {
        sessions.write(testSession)
        val before = keys.keys.toMap()
        keys.useError = FakeKeystoreException(4)
        assertEquals(4, writeFailure { sessions.write(StoredSession("other", "other")) }.keystoreCode)
        keys.useError = null
        assertEquals(before, keys.keys)
        assertEquals(SessionRead.Supported(testSession), sessions.read())
    }

    @Test
    fun aKeyThatCannotBeLoadedRightNowIsTryAgainAndFailsTheWriteWithoutTouchingTheRecord() = runBlocking {
        sessions.write(testSession)
        val file = sessionFile.readBytes()
        val before = keys.keys.toMap()
        keys.loadError = ProviderException("no answer")
        assertTrue(sessions.read() is SessionRead.Unavailable)
        val failure = writeFailure { sessions.write(StoredSession("other", "other")) }
        assertEquals(StoreFailure.Source.KEYSTORE, failure.source)
        assertArrayEquals(file, sessionFile.readBytes())
        assertEquals(before, keys.keys)

        keys.loadError = null
        assertEquals(SessionRead.Supported(testSession), sessions.read())
    }

    /** The key looks gone, the write takes a new one and fails: the old record must survive if the old key comes back. */
    @Test
    fun aWriteWithANewKeyThatFailsKeepsTheOldRecordAndDropsTheNewKey() = runBlocking {
        sessions.write(testSession)
        val before = keys.keys.toMap()
        keys.useError = FakeInvalidatedException()

        keys.createError = ProviderException("no answer")
        assertEquals(StoreFailure.Source.KEYSTORE, writeFailure { sessions.write(StoredSession("other", "other")) }.source)

        keys.createError = null
        blockTemporaryFile()
        assertEquals(StoreFailure.Source.FILE, writeFailure { sessions.write(StoredSession("other", "other")) }.source)

        keys.useError = null
        assertEquals(before, keys.keys)
        assertEquals(SessionRead.Supported(testSession), sessions.read())
    }

    @Test
    fun aFailedFileWriteKeepsTheOldRecord() = runBlocking {
        sessions.write(testSession)
        blockTemporaryFile()
        assertEquals(StoreFailure.Source.FILE, writeFailure { sessions.write(StoredSession("other", "other")) }.source)
        assertEquals(SessionRead.Supported(testSession), sessions.read())
    }

    /** What a process killed before the rename leaves behind is never read, and the next write replaces it. */
    @Test
    fun aLeftoverTemporaryFileIsIgnoredThenReplaced() = runBlocking {
        sessions.write(testSession)
        File(directory, "session.tmp").writeText("half a record")
        assertEquals(SessionRead.Supported(testSession), sessions.read())
        sessions.write(testSession)
        assertEquals(listOf("session"), directory.list()?.toList())
    }

    @Test
    fun aDeleteWhoseKeyCleanupFailsSucceedsAndTheNextOneRemovesTheLeftoverKeys() = runBlocking {
        sessions.write(testSession)
        keys.deleteError = IOException("no answer")
        sessions.delete()
        assertEquals(SessionRead.Absent, sessions.read())
        assertEquals("the key is left over", 1, keys.keys.size)

        keys.deleteError = null
        sessions.delete()
        assertEquals(emptySet<String>(), keys.keys.keys)
    }

    @Test
    fun aDeleteFailsWhileTheFileIsStillThere() = runBlocking {
        File(sessionFile, "child").mkdirs()
        assertEquals(StoreFailure.Source.FILE, writeFailure { sessions.delete() }.source)
    }

    @Test
    fun theFilesHoldNoPlainText() = runBlocking {
        sessions.write(testSession)
        pending.write(testPendingFlow)
        for (file in listOf(sessionFile, pendingFile)) {
            val text = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(text.contains("synthetic"))
        }
    }

    /** Makes every file write fail: the temporary file's name is taken by a directory that is not empty. */
    private fun blockTemporaryFile() {
        assertTrue(File(directory, "session.tmp/child").mkdirs())
    }
}
