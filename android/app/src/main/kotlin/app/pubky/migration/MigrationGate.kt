package app.pubky.migration

import app.pubky.account.SignInNotice
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.MigrationOutcome
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How the account reached the gate. A [SIGN_UP] made it just now, so it is only marked, unless old data turns up after all. */
enum class MigrationEntry { RESTORE, SIGN_IN, SIGN_UP }

sealed interface MigrationGateResult {
    /** The account is on social v1. */
    data object Passed : MigrationGateResult

    /** The session cannot be used: it has to be cleared and revoked. */
    data class Refused(val notice: SignInNotice) : MigrationGateResult

    /** A restore could not find out. The session may be fine. */
    data object NotChecked : MigrationGateResult
}

/**
 * The blocking social v1 migration, for one session that nothing else can use yet: iOS `SocialMigrationModel`, step by
 * step. Everything here runs on the main thread. To stop it, cancel the coroutine in [run]: the crate's run is then
 * stopped too, and nothing more is shown or recorded.
 *
 * It departs from iOS once: the user's agreement is recorded before the first run, not after it, so an app killed during
 * that run does not ask again. Web records it with the run's first progress.
 *
 * [onStage] is told what the screen shows, from the moment the screen is needed at all. It may answer from inside the call.
 */
class MigrationGate(
    private val session: GrantSession,
    private val entry: MigrationEntry,
    private val records: MigrationRecordStore,
    private val currentRevision: Long,
    private val retryDelays: List<Duration> = AUTO_RETRY_DELAYS,
    private val onStage: (MigrationStage) -> Unit,
) {
    private val pubky = session.pubky
    private var shown = false
    private var progress = MigrationProgress.INITIAL
    private var resumed = false

    /** What the user is being asked, and the answer the gate waits for. */
    private var question: Pair<MigrationStage, CompletableDeferred<Unit>>? = null

    fun startUpdate() = answer { it is MigrationStage.Confirm }
    fun retry() = answer { it is MigrationStage.Blocked }
    fun acknowledgeSummary() = answer { it is MigrationStage.Summary }

    suspend fun run(): MigrationGateResult {
        if (entry == MigrationEntry.SIGN_UP) {
            // The run reads the flag itself, and stops at old data. What cannot be read is its to retry, and no reason to ask.
            val record = records.read(pubky)
            resumed = record.isResumable
            return migrate(startsInline = true, startsAgreed = record.confirmedRun)
        }
        if (records.read(pubky).isTrusted(currentRevision)) return MigrationGateResult.Passed

        val flagWasRead = try {
            val revision = session.readMigrationFlag()
            if (revision != null && revision >= currentRevision) {
                records.update(pubky) { it.migrated(revision) }
                return MigrationGateResult.Passed
            }
            true
        } catch (_: GrantException.AuthRejected) {
            return MigrationGateResult.Refused(
                if (entry == MigrationEntry.RESTORE) SignInNotice.PermissionsUpgradeRequired else SignInNotice.InsufficientPermissions,
            )
        } catch (_: GrantException) {
            if (entry == MigrationEntry.RESTORE) return MigrationGateResult.NotChecked
            // The run looks at the flag again, and has retries.
            false
        }

        val record = records.read(pubky)
        resumed = record.isResumable
        // An account with nothing to copy is only marked, without a screen. In doubt, it is asked about.
        val inline = flagWasRead && !record.confirmedRun && !mayHaveLegacyData()
        if (!inline) {
            show(MigrationStage.Checking)
            if (!record.confirmedRun) confirm()
        }
        return migrate(startsInline = inline, startsAgreed = !inline)
    }

    private suspend fun mayHaveLegacyData(): Boolean = try {
        session.hasLegacySocialData()
    } catch (_: GrantException) {
        true
    }

    /** Inline is without a screen until one is needed. Only an agreed run copies old data. */
    private suspend fun migrate(startsInline: Boolean, startsAgreed: Boolean): MigrationGateResult {
        var inline = startsInline
        var agreed = startsAgreed
        var retries = 0
        while (true) {
            val report = runOnce(stopOnLegacyData = !agreed)
            if (report?.outcome == MigrationOutcome.LegacyDataFound) {
                // Another app wrote it after the look for it. Ask before copying anything.
                inline = false
                confirm()
                agreed = true
                retries = 0
                continue
            }
            if (report != null) records.update(pubky) { it.afterRun(report, confirmed = agreed) }
            when (val outcome = report?.outcome) {
                MigrationOutcome.Migrated -> return finish(report, inline)
                MigrationOutcome.SessionExpired -> return MigrationGateResult.Refused(SignInNotice.Expired)
                MigrationOutcome.CapabilitiesMissing ->
                    return MigrationGateResult.Refused(SignInNotice.InsufficientPermissions)
                MigrationOutcome.Incomplete, null -> {
                    if (retries < retryDelays.size) {
                        delay(retryDelays[retries])
                        retries += 1
                        continue
                    }
                    ask(MigrationStage.Blocked(MigrationBlock.Incomplete))
                }
                is MigrationOutcome.QuotaExceeded -> ask(MigrationStage.Blocked(MigrationBlock.Quota(outcome.needBytes)))
                MigrationOutcome.HomeserverUnsupported ->
                    ask(MigrationStage.Blocked(MigrationBlock.HomeserverUnsupported))
                MigrationOutcome.Unexpected, MigrationOutcome.LegacyDataFound ->
                    ask(MigrationStage.Blocked(MigrationBlock.Unexpected))
            }
            retries = 0
        }
    }

    /** Null when the run ended without a report. Progress that is still on its way when it ends is not shown. */
    private suspend fun runOnce(stopOnLegacyData: Boolean): MigrationReport? = coroutineScope {
        showRunning()
        // The crate calls from a thread of its own and must not be held up. Only the newest is worth showing.
        val updates = Channel<MigrationProgress>(Channel.CONFLATED)
        val showing = launch {
            for (update in updates) {
                progress = update
                showRunning()
            }
        }
        try {
            session.runSocialV1Migration(stopOnLegacyData) { updates.trySend(it) }
        } catch (_: GrantException) {
            null
        } finally {
            showing.cancel()
        }
    }

    private suspend fun finish(report: MigrationReport, inline: Boolean): MigrationGateResult {
        // Only the run that wrote the profile reports what it dropped, and that may have been an earlier one.
        val record = records.read(pubky)
        val summary = MigrationSummary(
            skippedCount = report.skippedCount,
            droppedProfileImage = maxOf(record.droppedProfileImage, report.droppedProfileImage),
            droppedProfileLinks = maxOf(record.droppedProfileLinks, report.droppedProfileLinks),
        )
        records.update(pubky) {
            it.migrated(report.revision, summary.droppedProfileImage, summary.droppedProfileLinks)
        }
        if (!inline && !summary.isEmpty) ask(MigrationStage.Summary(summary))
        return MigrationGateResult.Passed
    }

    private suspend fun confirm() {
        ask(MigrationStage.Confirm)
        showRunning()
        records.update(pubky) { it.copy(confirmedRun = true) }
    }

    /** Shows [stage] until the user has answered it. */
    private suspend fun ask(stage: MigrationStage) {
        val answer = CompletableDeferred<Unit>()
        // Before it is shown: the answer may come from inside that.
        question = stage to answer
        show(stage)
        answer.await()
        question = null
    }

    private fun answer(applies: (MigrationStage) -> Boolean) {
        question?.let { (stage, answer) -> if (applies(stage)) answer.complete(Unit) }
    }

    private fun show(stage: MigrationStage) {
        shown = true
        onStage(stage)
    }

    private suspend fun showRunning() {
        if (shown) show(MigrationStage.Running(progress, resumed))
        // The user may have signed out from inside that: the crate is not to be called.
        currentCoroutineContext().ensureActive()
    }

    companion object {
        /** iOS and web `SOCIAL_MIGRATION_AUTO_RETRY_DELAYS_MS`. */
        val AUTO_RETRY_DELAYS = listOf(2.seconds, 5.seconds, 15.seconds)
    }
}
