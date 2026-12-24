package app.pubky.signup

import app.pubky.session.EncryptedRecordFile
import app.pubky.session.EncryptedSessionStore
import app.pubky.session.FakeKeys
import app.pubky.session.RecordPurpose
import app.pubky.session.testSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `PendingInviteStoreTests`, over a real file with [FakeKeys]. */
class PendingInviteStoreTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val keys = FakeKeys()
    private val savedAt = 1_790_000_000_000
    private val invite = PendingInvite(HOMESERVER, SIGNUP_CODE, savedAt)
    private val file get() = disk.root.resolve("pending-invite")

    /** Made anew each time, as the next launch makes one. */
    private val store get() = EncryptedPendingInviteStore(EncryptedRecordFile(disk.root, RecordPurpose.PENDING_INVITE, keys))

    @Test
    fun aSavedInviteReadsBackUntilItIsRemoved() = runBlocking {
        assertEquals(PendingInviteRead.Absent, store.read())
        store.write(invite)
        assertEquals(PendingInviteRead.Found(invite), store.read())
        store.remove()
        assertEquals(PendingInviteRead.Absent, store.read())
        assertFalse(file.exists())
    }

    @Test
    fun theFileHoldsNeitherTheCodeNorTheHomeserver() = runBlocking {
        store.write(invite)
        val written = file.readBytes().toString(Charsets.ISO_8859_1)
        for (text in listOf(SIGNUP_CODE, HOMESERVER)) assertFalse(text in written)
    }

    @Test
    fun deletingTheSessionLeavesIt() = runBlocking {
        val sessions = EncryptedSessionStore(EncryptedRecordFile(disk.root, RecordPurpose.SESSION, keys))
        sessions.write(testSession)
        store.write(invite)
        sessions.delete()
        assertEquals(PendingInviteRead.Found(invite), store.read())
    }

    @Test
    fun aFileThatCannotEverBeReadCountsAsNone() = runBlocking {
        store.write(invite)
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(PendingInviteRead.Absent, store.read())
    }

    @Test
    fun aFieldAddedByALaterBuildIsIgnored() {
        val written = PendingInviteCoding.encode(invite).decodeToString()
        assertEquals(invite, PendingInviteCoding.decode(written.replaceFirst("{", "{\"later\":[1],").encodeToByteArray()))
    }

    @Test
    fun aRecordOfAnotherFormIsNone() {
        val written = PendingInviteCoding.encode(invite).decodeToString()
        assertEquals(invite, PendingInviteCoding.decode(written.encodeToByteArray()))
        for (changed in listOf(written.replace("\"schema\":1", "\"schema\":2"), written.replace("code", "kode"), "[]")) {
            assertNull(changed, PendingInviteCoding.decode(changed.encodeToByteArray()))
        }
    }

    @Test
    fun itIsUsableForSevenDaysAndForItsHomeserver() {
        assertTrue(invite.isUsable(HOMESERVER, savedAt + PendingInvite.MAX_AGE_MILLIS - 1))
        assertFalse(invite.isUsable(HOMESERVER, savedAt + PendingInvite.MAX_AGE_MILLIS))
        assertFalse(invite.isUsable(OTHER_HOMESERVER, savedAt))
    }

    @Test
    fun onlyWhatALinkCanCarryBecomesAnInvite() {
        assertEquals(SIGNUP_CODE, SignupInvite.of(HOMESERVER, SIGNUP_CODE)?.code)
        for (code in listOf("", "AB CD", "A&B", "A".repeat(65), "é")) assertNull(code, SignupInvite.of(HOMESERVER, code))
        for (key in listOf("", "pubky$HOMESERVER", HOMESERVER.dropLast(1), HOMESERVER.uppercase())) assertNull(key, SignupInvite.of(key, SIGNUP_CODE))
    }
}
