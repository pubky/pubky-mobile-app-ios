package app.pubky.session

import android.content.Context
import android.os.Build
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory

/**
 * The encrypted stores on the real Android Keystore (an emulator's, so in software), in the app's real directory. In the
 * debug source set because the app does not use the stores yet: R8 removes them from the minified build, where a test
 * that names them could not run.
 */
@RunWith(AndroidJUnit4::class)
class EncryptedStoresKeystoreTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory: File = recordDirectory(context)
    private val sessionFile = File(directory, "session")
    private val pendingFile = File(directory, "pending-flow")
    private val keystore: KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private val session = StoredSession(pubky = "synthetic-pubky", sessionSecret = "synthetic-secret")
    private val pendingFlow = PendingFlowRecord(
        attemptId = UUID.fromString("00000000-0000-4000-8000-000000000001"),
        isSignUp = false,
        createdAt = 1_790_000_000_000,
        authorizationUrl = "pubkyauth://synthetic?secret=synthetic",
        flowState = "synthetic-flow-state",
        clientId = "synthetic.client",
        homeserver = "synthetic-homeserver",
        relay = "https://relay.invalid/inbox",
        inviteCodeHash = null,
    )

    private fun sessions() = EncryptedSessionStore(context)
    private fun pending() = EncryptedPendingFlowStore(context)

    private fun aliases(): List<String> = keystore.aliases().toList().filter { it.startsWith("app.pubky.") }

    @Before
    @After
    fun removeRecordsAndKeys() {
        directory.deleteRecursively()
        aliases().forEach(keystore::deleteEntry)
    }

    @Test
    fun aSessionIsWrittenReplacedReadByANewStoreAndDeleted() = runBlocking {
        assertEquals(SessionRead.Absent, sessions().read())
        assertFalse("reading creates no file", directory.exists())
        assertEquals("reading creates no key", emptyList<String>(), aliases())

        sessions().write(StoredSession("first", "first"))
        sessions().write(session)
        assertEquals(SessionRead.Supported(session), sessions().read())
        assertEquals("the key is reused", 1, aliases().size)

        sessions().delete()
        assertEquals(SessionRead.Absent, sessions().read())
        assertEquals(emptyList<String>(), aliases())
        sessions().delete()
    }

    @Test
    fun aPendingSignInIsWrittenReadByANewStoreAndDeletedAlone() = runBlocking {
        sessions().write(session)
        pending().write(pendingFlow)
        assertEquals(PendingFlowRead.Found(pendingFlow), pending().read())
        pending().delete()
        assertEquals(PendingFlowRead.Absent, pending().read())
        assertEquals(SessionRead.Supported(session), sessions().read())
    }

    @Test
    fun theFilesAreInTheNoBackupDirectoryAndHoldNoPlainText() = runBlocking {
        sessions().write(session)
        pending().write(pendingFlow)
        assertEquals(context.noBackupFilesDir, directory.parentFile)
        for (file in listOf(sessionFile, pendingFile)) {
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("synthetic"))
        }
    }

    @Test
    fun aChangedByteATruncatedFileAndASwappedFileAreRefusedAndKept() = runBlocking {
        sessions().write(session)
        pending().write(pendingFlow)
        val good = sessionFile.readBytes()
        val changed = good.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        for (bytes in listOf(changed, good.copyOf(good.size - 1), good.copyOf(10), pendingFile.readBytes())) {
            sessionFile.writeBytes(bytes)
            assertEquals(SessionRead.Undecryptable(RecordLoss.DAMAGED), sessions().read())
            assertArrayEquals(bytes, sessionFile.readBytes())
        }
        sessionFile.writeBytes(good)
        assertEquals(SessionRead.Supported(session), sessions().read())
    }

    @Test
    fun aDeletedKeyIsItsOwnCaseWithTheFileKeptAndANewWriteRecovers() = runBlocking {
        sessions().write(session)
        val file = sessionFile.readBytes()
        aliases().forEach(keystore::deleteEntry)
        assertEquals(SessionRead.Undecryptable(RecordLoss.KEY_LOST), sessions().read())
        assertArrayEquals(file, sessionFile.readBytes())
        assertEquals("reading creates no key", emptyList<String>(), aliases())

        sessions().write(session)
        assertEquals(SessionRead.Supported(session), sessions().read())
    }

    /** The key disappears between loading it and using it: what `Cipher.init` throws then is "lost", not "try again". */
    @Test
    fun aKeyDeletedAfterItWasLoadedIsLost() {
        // Before Android 12 this error is not one the public API identifies: it stays "try again", and the next read,
        // which finds no key, says "lost".
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        val keys = AndroidKeystoreKeys()
        keys.create(KEY)
        val key = checkNotNull(keys.load(KEY))
        keys.delete(KEY)
        try {
            Cipher.getInstance("AES/GCM/NoPadding").init(Cipher.ENCRYPT_MODE, key)
            fail("a deleted key was usable")
        } catch (error: Exception) {
            assertEquals(RecordLoss.KEY_LOST, lossFrom(error, keys::describe))
        }
    }

    @Test
    fun aPermanentlyInvalidatedKeyIsLost() {
        assertEquals(RecordLoss.KEY_LOST, lossFrom(KeyPermanentlyInvalidatedException(), AndroidKeystoreKeys()::describe))
    }

    @Test
    fun aFailedWriteKeepsTheOldRecord() = runBlocking {
        sessions().write(session)
        // The temporary file's name is taken by a directory that is not empty.
        assertTrue(File(directory, "session.tmp/child").mkdirs())
        try {
            sessions().write(StoredSession("other", "other"))
            fail("the write succeeded")
        } catch (error: SessionStoreException) {
            assertEquals(StoreFailure.Source.FILE, error.failure.source)
        }
        assertEquals(SessionRead.Supported(session), sessions().read())
    }

    @Test
    fun theKeyCannotBeExportedAndNeedsNoUserAuthentication() {
        val key = AndroidKeystoreKeys().create(KEY)
        assertNull(key.encoded)
        val info = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java) as KeyInfo
        assertEquals(256, info.keySize)
        assertFalse(info.isUserAuthenticationRequired)
        assertNotNull(AndroidKeystoreKeys().load(KEY))
        assertNull(AndroidKeystoreKeys().load("$KEY-other"))
    }

    private companion object {
        const val KEY = "app.pubky.session.test"
    }
}
