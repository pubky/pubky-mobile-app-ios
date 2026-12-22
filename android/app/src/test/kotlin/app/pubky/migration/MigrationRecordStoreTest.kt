package app.pubky.migration

import app.pubky.session.PUBKY
import app.pubky.session.REVISION
import app.pubky.session.report
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class MigrationRecordStoreTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val directory get() = disk.root.resolve("migration")

    private fun TestScope.store() = MigrationRecordStore(directory, UnconfinedTestDispatcher(testScheduler))

    @Test
    fun aRecordSurvivesInItsOwnFilePerAccount() = runTest {
        val full = MigrationRecord(REVISION, true, 1, 3, 1, 2, true)
        store().update(PUBKY) { full }
        store().update("someone-else") { it.copy(confirmedRun = true) }
        assertEquals(full, store().read(PUBKY))
        assertEquals(MigrationRecord(confirmedRun = true), store().read("someone-else"))
        assertEquals(MigrationRecord(), store().read("nobody"))
        assertEquals(setOf("$PUBKY.json", "someone-else.json"), directory.list()?.toSet())
    }

    @Test
    fun removingTakesEveryAccountsRecord() = runTest {
        store().removeAll()
        store().update(PUBKY) { it.migrated(REVISION) }
        store().update("someone-else") { it.migrated(REVISION) }
        directory.resolve("$PUBKY.tmp").writeText("left by a killed process")
        store().removeAll()
        assertEquals(MigrationRecord(), store().read(PUBKY))
        assertEquals(0, directory.list()?.size)
    }

    @Test
    fun aRecordThatIsDamagedOrCannotBeReadIsEmptyAndCanBeReplaced() = runTest {
        val good = """"confirmedRun":true,"droppedProfileImage":0,"droppedProfileLinks":0,"pendingProfileNotice":false"""
        val damaged = listOf(
            "", "{", "[]", "{}",
            "{$good,\"migratedRev\":\"4\"}",
            "{$good,\"lastDone\":-1}",
            "{$good,\"migratedRev\":-1}",
            "{$good,\"migratedRev\":4294967296}",
            "{${good.replace("true", "1")}}",
            "{${good.replace("\"droppedProfileLinks\":0,", "")}}",
        )
        directory.mkdirs()
        val file = directory.resolve("$PUBKY.json")
        for (text in damaged) {
            file.writeText(text)
            assertEquals(text, MigrationRecord(), store().read(PUBKY))
        }
        file.writeText("{$good,\"lastDone\":null,\"addedLater\":1}")
        assertEquals(MigrationRecord(confirmedRun = true), store().read(PUBKY))

        // The largest iOS reads: a UInt32 for the revision, more for a count.
        file.writeText("{$good,\"migratedRev\":4294967295,\"lastDone\":4294967296}")
        assertEquals(MigrationRecord(4294967295, confirmedRun = true, lastDone = 4294967296), store().read(PUBKY))

        file.delete()
        file.mkdir()
        assertEquals("unreadable", MigrationRecord(), store().read(PUBKY))
        file.delete()
        store().update(PUBKY) { it.migrated(REVISION) }
        assertTrue(store().read(PUBKY).isTrusted(REVISION))
    }

    @Test
    fun aWriteThatFailsIsDropped() = runTest {
        directory.writeText("a file where the directory should be")
        store().update(PUBKY) { it.migrated(REVISION) }
        assertEquals(MigrationRecord(), store().read(PUBKY))
        store().removeAll()
    }

    @Test
    fun runsAddUpAndNeverTakeBackTheAgreement() {
        val first = MigrationRecord().afterRun(report(done = 2, image = 1, links = 1), confirmed = true)
        assertEquals(MigrationRecord(null, true, 2, 3, 1, 1, false), first)
        assertTrue(first.isResumable)
        // The later run finds the profile there and reports no drops.
        assertEquals(MigrationRecord(null, true, 3, 3, 1, 1, false), first.afterRun(report(done = 3), confirmed = false))
        assertFalse(MigrationRecord().afterRun(report(done = 0), confirmed = false).isResumable)
    }

    @Test
    fun migratedClearsTheRunKeepsTheHighestRevisionAndLeavesANoticeOnlyForDrops() {
        val running = MigrationRecord(confirmedRun = true, lastDone = 1, lastTotal = 3)
        assertEquals(MigrationRecord(migratedRev = REVISION), running.migrated(REVISION))
        assertEquals(
            MigrationRecord(REVISION, droppedProfileImage = 1, droppedProfileLinks = 2, pendingProfileNotice = true),
            running.copy(droppedProfileImage = 1).migrated(REVISION, droppedLinks = 2),
        )
        assertEquals(9L, MigrationRecord(migratedRev = 9).migrated(REVISION).migratedRev)
    }

    @Test
    fun onlyThisRevisionOrALaterOneIsTrusted() {
        assertFalse(MigrationRecord().isTrusted(REVISION))
        assertFalse(MigrationRecord(migratedRev = REVISION - 1).isTrusted(REVISION))
        assertTrue(MigrationRecord(migratedRev = REVISION).isTrusted(REVISION))
        assertTrue(MigrationRecord(migratedRev = REVISION + 1).isTrusted(REVISION))
    }
}
