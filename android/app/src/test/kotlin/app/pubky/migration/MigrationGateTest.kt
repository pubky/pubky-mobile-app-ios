package app.pubky.migration

import app.pubky.account.MainLikeDispatcher
import app.pubky.account.SignInNotice
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.MigrationOutcome
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationReport
import app.pubky.rustadapter.MigrationStep
import app.pubky.session.FakeSession
import app.pubky.session.PUBKY
import app.pubky.session.REVISION
import app.pubky.session.report
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** The gate alone, ported from iOS's `SocialMigrationModelTests`. Every test runs with resumptions queued and in place. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class MigrationGateTest(private val dispatching: String) {
    @get:Rule
    val disk = TemporaryFolder()

    /** One gate, run from the moment this is made. */
    private inner class Run(test: TestScope, val session: FakeSession, entry: MigrationEntry = MigrationEntry.SIGN_IN) {
        private val io = StandardTestDispatcher(test.testScheduler)
        private val main: CoroutineDispatcher = if (dispatching == QUEUED) io else MainLikeDispatcher(io)
        private val scope = CoroutineScope(main)
        val records = MigrationRecordStore(disk.root, io)
        val stages = mutableListOf<MigrationStage>()
        var onStage: (MigrationStage) -> Unit = {}
        val gate = MigrationGate(session, entry, records, REVISION) {
            stages += it
            onStage(it)
        }
        val result = scope.async { gate.run() }
        val stage get() = stages.last()

        fun cancel() = scope.cancel()
    }

    private fun TestScope.run(session: FakeSession, entry: MigrationEntry = MigrationEntry.SIGN_IN): Run =
        Run(this, session, entry).also { runCurrent() }

    private fun TestScope.assertEnded(expected: MigrationGateResult, run: Run) {
        runCurrent()
        assertTrue("still running at ${run.stages.lastOrNull()}", run.result.isCompleted)
        assertEquals(expected, run.result.getCompleted())
    }

    private fun TestScope.act(action: () -> Unit) {
        action()
        runCurrent()
    }

    private fun unmigrated(vararg runs: MigrationOutcome) = unmigrated(runs.map { report(it, done = 1) })

    /** An account with old data, whose runs end as [reports] say, one after the other, and then cleanly. */
    private fun unmigrated(reports: List<MigrationReport>) = FakeSession().apply {
        val left = ArrayDeque(reports)
        flag = { null }
        legacyData = { true }
        migrate = { left.removeFirstOrNull() ?: report() }
    }

    /** The ways in of an account that was there before, which the gate looks at before any run. */
    private val existingAccounts = listOf(MigrationEntry.RESTORE, MigrationEntry.SIGN_IN)

    private fun blocked(reason: MigrationBlock) = MigrationStage.Blocked(reason)

    // Before any run

    @Test
    fun aTrustedRecordPassesWithoutARequest() = runTest {
        run(FakeSession()).records.update(PUBKY) { it.migrated(REVISION) }
        for (entry in existingAccounts) {
            val run = run(unmigrated(), entry)
            assertEnded(MigrationGateResult.Passed, run)
            assertTrue(run.session.migrationCalls.isEmpty())
            assertTrue(run.stages.isEmpty())
        }
    }

    @Test
    fun aCurrentFlagPassesAndIsRemembered() = runTest {
        for (entry in existingAccounts) {
            disk.root.listFiles()?.forEach { it.delete() }
            val run = run(FakeSession(), entry)
            assertEnded(MigrationGateResult.Passed, run)
            assertEquals(listOf("flag"), run.session.migrationCalls)
            assertTrue(run.stages.isEmpty())
            assertTrue(run.records.read(PUBKY).isTrusted(REVISION))
        }
    }

    @Test
    fun aFlagThatCannotBeReadOnARestoreIsNotCheckedAndNothingElseIsAsked() = runTest {
        val failures = listOf(
            GrantException.Network(), GrantException.RecordUnresolved(), GrantException.HomeserverUnreachable(),
            GrantException.Unauthorized(), GrantException.Server(500),
        )
        for (error in failures) {
            val run = run(FakeSession().apply { flag = { throw error } }, MigrationEntry.RESTORE)
            assertEnded(MigrationGateResult.NotChecked, run)
            assertEquals(listOf("flag"), run.session.migrationCalls)
            assertEquals(MigrationRecord(), run.records.read(PUBKY))
        }
    }

    @Test
    fun aFlagThatCannotBeReadOnASignInAsksWithoutLookingForOldData() = runTest {
        val run = run(FakeSession().apply { flag = { throw GrantException.Unauthorized() } })
        assertEquals(MigrationStage.Confirm, run.stage)
        act(run.gate::startUpdate)
        assertEnded(MigrationGateResult.Passed, run)
        assertEquals(listOf("flag", "run"), run.session.migrationCalls)
    }

    @Test
    fun aRefusedGrantOnTheFlagSaysWhatIsMissing() = runTest {
        val expected = mapOf(
            MigrationEntry.RESTORE to SignInNotice.PermissionsUpgradeRequired,
            MigrationEntry.SIGN_IN to SignInNotice.InsufficientPermissions,
        )
        for ((entry, notice) in expected) {
            val run = run(FakeSession().apply { flag = { throw GrantException.AuthRejected() } }, entry)
            assertEnded(MigrationGateResult.Refused(notice), run)
        }
    }

    @Test
    fun aLookForOldDataThatFailsAsksBeforeAnythingIsCopied() = runTest {
        for (entry in existingAccounts) {
            disk.root.listFiles()?.forEach { it.delete() }
            val run = run(unmigrated().apply { legacyData = { throw GrantException.Unauthorized() } }, entry)
            assertEquals(MigrationStage.Confirm, run.stage)
            assertEquals(listOf("flag", "legacy"), run.session.migrationCalls)
            act(run.gate::startUpdate)
            assertEnded(MigrationGateResult.Passed, run)
        }
    }

    // An account with nothing to copy

    @Test
    fun anEmptyAccountIsMarkedWithoutAScreen() = runTest {
        // What an inline run leaves out is not shown either, as on iOS.
        val session = unmigrated(listOf(report(skipped = 1))).apply { legacyData = { false } }
        val run = run(session)
        assertEnded(MigrationGateResult.Passed, run)
        assertEquals(listOf("flag", "legacy", "run if empty"), session.migrationCalls)
        assertTrue(run.stages.isEmpty())
        assertEquals(MigrationRecord(migratedRev = REVISION), run.records.read(PUBKY))
    }

    @Test
    fun oldDataThatAppearsDuringAnInlineRunIsAskedAbout() = runTest {
        val session = unmigrated(MigrationOutcome.LegacyDataFound).apply { legacyData = { false } }
        val run = run(session)
        assertEquals(listOf<MigrationStage>(MigrationStage.Confirm), run.stages)
        assertFalse(run.records.read(PUBKY).confirmedRun)
        act(run.gate::startUpdate)
        assertEnded(MigrationGateResult.Passed, run)
        assertEquals(listOf("flag", "legacy", "run if empty", "run"), session.migrationCalls)
    }

    @Test
    fun anInlineRunShowsTheScreenOnlyOnceItIsStuck() = runTest {
        val session = unmigrated(List(4) { report(MigrationOutcome.Incomplete) }).apply { legacyData = { false } }
        val run = run(session)
        advanceTimeBy(21_000)
        assertTrue(run.stages.isEmpty())
        advanceTimeBy(1_001)
        assertEquals(listOf<MigrationStage>(blocked(MigrationBlock.Incomplete)), run.stages)
        act(run.gate::retry)
        assertEnded(MigrationGateResult.Passed, run)
        assertEquals("still only for an empty account", List(5) { "run if empty" }, session.migrationCalls.drop(2))
        assertTrue(run.stage is MigrationStage.Running)
    }

    // A sign-up

    /** Where neither the flag nor the look for old data can be read, and whose runs end as [outcomes] say and then cleanly. */
    private fun signedUp(vararg outcomes: MigrationOutcome) = unmigrated(*outcomes).apply {
        flag = { throw GrantException.Network() }
        legacyData = { throw GrantException.Network() }
    }

    @Test
    fun aSignUpIsOnlyMarkedByARunThatStopsAtOldData() = runTest {
        // A trusted record is no shortcut for it, as on iOS.
        for (record in listOf(MigrationRecord(), MigrationRecord(migratedRev = REVISION))) {
            val session = signedUp().apply { migrate = { report(skipped = 1) } }
            val run = Run(this, session, MigrationEntry.SIGN_UP)
            run.records.update(PUBKY) { record }
            assertEnded(MigrationGateResult.Passed, run)
            assertEquals(listOf("run if empty"), session.migrationCalls)
            assertTrue(run.stages.isEmpty())
            assertEquals(MigrationRecord(migratedRev = REVISION), run.records.read(PUBKY))
        }
    }

    @Test
    fun aSignUpWhoseRunFindsOldDataIsAskedAsAnyAccount() = runTest {
        val run = run(signedUp(MigrationOutcome.LegacyDataFound), MigrationEntry.SIGN_UP)
        assertEquals(listOf<MigrationStage>(MigrationStage.Confirm), run.stages)
        assertFalse(run.records.read(PUBKY).confirmedRun)
        act(run.gate::startUpdate)
        assertEnded(MigrationGateResult.Passed, run)
        assertEquals(listOf("run if empty", "run"), run.session.migrationCalls)
    }

    @Test
    fun aSignUpWhoseRunIsStuckIsRetriedAndThenBlockedButNeverAsked() = runTest {
        val run = run(signedUp(*Array(4) { MigrationOutcome.Incomplete }), MigrationEntry.SIGN_UP)
        advanceTimeBy(21_000)
        assertTrue(run.stages.isEmpty())
        advanceTimeBy(1_001)
        assertEquals(listOf<MigrationStage>(blocked(MigrationBlock.Incomplete)), run.stages)
        act(run.gate::retry)
        assertEnded(MigrationGateResult.Passed, run)
        assertEquals(List(5) { "run if empty" }, run.session.migrationCalls)
    }

    @Test
    fun aSignUpWhoseGrantIsRefusedInItsRunEndsTheGate() = runTest {
        val cases = mapOf(
            MigrationOutcome.SessionExpired to SignInNotice.Expired,
            MigrationOutcome.CapabilitiesMissing to SignInNotice.InsufficientPermissions,
        )
        for ((outcome, notice) in cases) {
            val run = run(signedUp(outcome), MigrationEntry.SIGN_UP)
            assertEnded(MigrationGateResult.Refused(notice), run)
            assertEquals(listOf("run if empty"), run.session.migrationCalls)
            assertTrue(run.stages.isEmpty())
        }
    }

    @Test
    fun aSignUpWithAnUpdateAgreedToEarlierGoesOnWithItWithoutAScreen() = runTest {
        val run = Run(this, signedUp(), MigrationEntry.SIGN_UP)
        run.records.update(PUBKY) { it.copy(confirmedRun = true) }
        assertEnded(MigrationGateResult.Passed, run)
        assertEquals(listOf("run"), run.session.migrationCalls)
        assertTrue(run.stages.isEmpty())
    }

    // An account with old data

    @Test
    fun nothingIsWrittenBeforeTheUserAgrees() = runTest {
        for (entry in existingAccounts) {
            disk.root.listFiles()?.forEach { it.delete() }
            val run = run(unmigrated(), entry)
            assertEquals(listOf(MigrationStage.Checking, MigrationStage.Confirm), run.stages)
            act(run.gate::retry)
            act(run.gate::acknowledgeSummary)
            assertEquals("only Start update starts it", listOf("flag", "legacy"), run.session.migrationCalls)
            act(run.gate::startUpdate)
            assertEnded(MigrationGateResult.Passed, run)
            assertEquals(listOf("flag", "legacy", "run"), run.session.migrationCalls)
        }
    }

    @Test
    fun aScreenMayAnswerFromInsideTheStageItIsShown() = runTest {
        val run = Run(this, unmigrated(listOf(report(MigrationOutcome.Unexpected), report(skipped = 1))))
        run.onStage = {
            run.gate.startUpdate()
            run.gate.retry()
            run.gate.acknowledgeSummary()
        }
        assertEnded(MigrationGateResult.Passed, run)
    }

    @Test
    fun anIncompleteRunIsRetriedAfter2And5And15SecondsAndThenAsks() = runTest {
        val run = run(unmigrated(List(8) { report(MigrationOutcome.Incomplete, done = 1) }))
        act(run.gate::startUpdate)
        fun runs() = run.session.migrationCalls.count { it == "run" }
        repeat(2) { round ->
            val before = round * 4
            for ((index, seconds) in listOf(2, 5, 15).withIndex()) {
                assertEquals(before + index + 1, runs())
                assertTrue("shown as running meanwhile", run.stage is MigrationStage.Running)
                advanceTimeBy(seconds * 1_000L)
                assertEquals("not a moment early", before + index + 1, runs())
                runCurrent()
            }
            assertEquals(before + 4, runs())
            assertEquals(blocked(MigrationBlock.Incomplete), run.stage)
            act(run.gate::retry)
        }
        assertEnded(MigrationGateResult.Passed, run)
    }

    @Test
    fun aRunThatEndsWithoutAReportIsRetriedToo() = runTest {
        val session = unmigrated()
        val failures = ArrayDeque(listOf(GrantException.Network(), GrantException.Cancelled(), GrantException.AuthRejected()))
        session.migrate = { failures.removeFirstOrNull()?.let { throw it } ?: report() }
        val run = run(session)
        act(run.gate::startUpdate)
        advanceTimeBy(22_001)
        assertEnded(MigrationGateResult.Passed, run)
    }

    @Test
    fun aRunThatCannotReachTheHomeserverIsRetried() = runTest {
        val session = unmigrated()
        val failures = ArrayDeque(listOf(GrantException.RecordUnresolved(), GrantException.HomeserverUnreachable()))
        session.migrate = { failures.removeFirstOrNull()?.let { throw it } ?: report() }
        val run = run(session)
        act(run.gate::startUpdate)
        advanceTimeBy(22_001)
        assertEnded(MigrationGateResult.Passed, run)
    }

    @Test
    fun everyOtherStopAsksAtOnceAndARetryGoesOn() = runTest {
        val cases = mapOf(
            MigrationOutcome.QuotaExceeded(1_500_000) to MigrationBlock.Quota(1_500_000),
            MigrationOutcome.HomeserverUnsupported to MigrationBlock.HomeserverUnsupported,
            MigrationOutcome.Unexpected to MigrationBlock.Unexpected,
        )
        val run = run(unmigrated(*cases.keys.toTypedArray()))
        act(run.gate::startUpdate)
        for (reason in cases.values) {
            assertEquals(blocked(reason), run.stage)
            act(run.gate::startUpdate)
            assertEquals(blocked(reason), run.stage)
            act(run.gate::retry)
        }
        assertEnded(MigrationGateResult.Passed, run)
    }

    @Test
    fun aSessionRefusedDuringTheRunEndsTheGate() = runTest {
        val cases = mapOf(
            MigrationOutcome.SessionExpired to SignInNotice.Expired,
            MigrationOutcome.CapabilitiesMissing to SignInNotice.InsufficientPermissions,
        )
        for ((outcome, notice) in cases) {
            disk.root.listFiles()?.forEach { it.delete() }
            val run = run(unmigrated(outcome))
            act(run.gate::startUpdate)
            assertEnded(MigrationGateResult.Refused(notice), run)
        }
    }

    @Test
    fun whatWasLeftOutIsShownOnceAndDropsAddUpOverRuns() = runTest {
        val first = report(MigrationOutcome.Incomplete, done = 2, skipped = 5, image = 1)
        val run = run(unmigrated(listOf(first, report(skipped = 2, links = 1))))
        act(run.gate::startUpdate)
        advanceTimeBy(2_001)
        assertEquals(MigrationStage.Summary(MigrationSummary(2, 1, 1)), run.stage)
        assertTrue("migrated whatever the user does now", run.records.read(PUBKY).isTrusted(REVISION))
        assertFalse(run.result.isCompleted)
        act(run.gate::acknowledgeSummary)
        assertEnded(MigrationGateResult.Passed, run)
        assertTrue(run.records.read(PUBKY).pendingProfileNotice)
    }

    // Progress

    @Test
    fun progressIsShownInOrderAndNoneAfterItsRun() = runTest {
        var late: (MigrationProgress) -> Unit = {}
        val step = CompletableDeferred<Unit>()
        val session = unmigrated().apply {
            migrate = { onProgress ->
                late = onProgress
                onProgress(MigrationProgress(MigrationStep.LISTING, 0, 0))
                step.await()
                onProgress(MigrationProgress(MigrationStep.POSTS, 1, 3))
                onProgress(MigrationProgress(MigrationStep.POSTS, 2, 3))
                // Still on its way when the run ends.
                report(MigrationOutcome.Unexpected)
            }
        }
        val run = run(session)
        act(run.gate::startUpdate)
        assertEquals(MigrationStage.Running(MigrationProgress(MigrationStep.LISTING, 0, 0), resumed = false), run.stage)
        step.complete(Unit)
        runCurrent()
        assertEquals(blocked(MigrationBlock.Unexpected), run.stage)
        val counts = run.stages.filterIsInstance<MigrationStage.Running>().map { it.progress.done }
        assertEquals(counts.sorted(), counts)

        late(MigrationProgress(MigrationStep.FINISHING, 3, 3))
        runCurrent()
        assertEquals(blocked(MigrationBlock.Unexpected), run.stage)
        run.cancel()
    }

    // Interrupted

    @Test
    fun anAgreedRunThatWasInterruptedGoesOnWithoutAsking() = runTest {
        val never = CompletableDeferred<MigrationReport>()
        val first = run(unmigrated().apply { migrate = { never.await() } })
        act(first.gate::startUpdate)
        first.cancel()
        runCurrent()
        assertEquals("before any report", MigrationRecord(confirmedRun = true), first.records.read(PUBKY))

        val second = run(unmigrated(List(1) { report(MigrationOutcome.Incomplete, done = 2) }), MigrationEntry.RESTORE)
        assertEquals("it is not looked for again", listOf("flag", "run"), second.session.migrationCalls)
        assertFalse(MigrationStage.Confirm in second.stages)
        assertFalse((second.stage as MigrationStage.Running).resumed)
        second.cancel()
        runCurrent()

        val third = run(unmigrated().apply { migrate = { never.await() } }, MigrationEntry.RESTORE)
        assertTrue("an earlier run got somewhere", (third.stage as MigrationStage.Running).resumed)
        third.cancel()
    }

    @Test
    fun aCancelledGateRecordsAndShowsNothingMoreEvenWhenTheCrateIsSlowToStop() = runTest {
        val answer = CompletableDeferred<MigrationReport>()
        val run = run(unmigrated().apply { migrate = { withContext(NonCancellable) { answer.await() } } })
        act(run.gate::startUpdate)
        val stages = run.stages.toList()
        run.cancel()
        runCurrent()
        assertFalse("it waits for the crate", run.result.isCompleted)
        answer.complete(report(skipped = 1))
        runCurrent()
        assertTrue(run.result.isCancelled)
        assertEquals(stages, run.stages)
        assertNull(run.records.read(PUBKY).migratedRev)
    }

    companion object {
        private const val QUEUED = "queued"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun dispatching() = listOf(QUEUED, "immediate")
    }
}
