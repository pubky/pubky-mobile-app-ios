package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.V1MigrationProgress
import app.pubky.rustadapter.ffi.V1MigrationReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SocialMigrationTest {
    private fun report(status: String, code: String? = null, needBytes: ULong? = null, legacy: Boolean = false) =
        V1MigrationReport(
            status = status,
            transformRev = 4u,
            done = 1u,
            total = 3u,
            skippedCount = 2u,
            droppedProfileImage = 1u,
            droppedProfileLinks = 5u,
            errorCode = code,
            errorMessage = "Reading /pub/pubky.app/SECRET: failed",
            needBytes = needBytes,
            legacyDataFound = legacy,
        )

    @Test
    fun everyReportHasItsOutcome() {
        val cases = mapOf(
            report("done") to MigrationOutcome.Migrated,
            report("already_migrated") to MigrationOutcome.Migrated,
            report("incomplete") to MigrationOutcome.Incomplete,
            report("aborted", "IO_ERROR") to MigrationOutcome.Incomplete,
            report("paused", "QUOTA", 1_500_000u) to MigrationOutcome.QuotaExceeded(1_500_000),
            report("paused", "QUOTA") to MigrationOutcome.QuotaExceeded(null),
            report("aborted", "PRIV_UNSUPPORTED") to MigrationOutcome.HomeserverUnsupported,
            report("aborted", "SESSION_EXPIRED") to MigrationOutcome.SessionExpired,
            report("aborted", "CAPS_MISSING") to MigrationOutcome.CapabilitiesMissing,
            report("aborted", legacy = true) to MigrationOutcome.LegacyDataFound,
            report("aborted", "ABORTED") to MigrationOutcome.Unexpected,
            report("aborted", "SOMETHING_NEW") to MigrationOutcome.Unexpected,
            report("something new") to MigrationOutcome.Unexpected,
        )
        for ((report, outcome) in cases) {
            val mapped = migrationReport(report)
            assertEquals(MigrationReport(outcome, 4, 1, 3, 2, 1, 5), mapped)
            assertFalse("no path crosses", "SECRET" in mapped.toString())
        }
    }

    @Test
    fun everyPhaseAndPassHasItsStep() {
        fun step(phase: String, pass: String? = null) = migrationProgress(V1MigrationProgress(phase, pass, 0u, 0u)).step
        assertEquals(MigrationStep.CHECKING, step("probe"))
        assertEquals(MigrationStep.LISTING, step("listing"))
        assertEquals(MigrationStep.FINISHING, step("flag"))
        assertEquals(MigrationStep.PREPARING, step("something new"))
        assertEquals(MigrationStep.PREPARING, step("migrating"))
        assertEquals(MigrationStep.COPYING, step("migrating", "something new"))
        // The crate's passes, in its order (`BUCKETS` in social_v1_engine.rs).
        val passes = listOf("files", "blobs", "posts", "tags", "follows", "feeds", "bookmarks", "mutes", "profile")
        assertEquals(
            listOf(
                MigrationStep.MEDIA_DETAILS, MigrationStep.MEDIA, MigrationStep.POSTS, MigrationStep.TAGS,
                MigrationStep.FOLLOWS, MigrationStep.FEEDS, MigrationStep.BOOKMARKS, MigrationStep.MUTED_USERS,
                MigrationStep.PROFILE,
            ),
            passes.map { step("migrating", it) },
        )
    }

    @Test
    fun aCountTooLargeForALongStaysTheLargest() {
        val progress = migrationProgress(V1MigrationProgress("listing", null, 1u, ULong.MAX_VALUE))
        assertEquals(MigrationProgress(MigrationStep.LISTING, 1, Long.MAX_VALUE), progress)
    }

    @Test
    fun whatTheProgressCallbackThrowsNeverReachesTheBindings() {
        val seen = mutableListOf<MigrationProgress>()
        for (thrown in listOf(IllegalStateException(), kotlinx.coroutines.CancellationException(), StackOverflowError())) {
            val relay = MigrationProgressRelay {
                seen += it
                throw thrown
            }
            relay.onProgress(V1MigrationProgress("flag", null, 3u, 3u))
        }
        assertEquals(List(3) { MigrationProgress(MigrationStep.FINISHING, 3, 3) }, seen)
    }
}
