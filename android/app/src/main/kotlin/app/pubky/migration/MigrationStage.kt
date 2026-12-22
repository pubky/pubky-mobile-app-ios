package app.pubky.migration

import app.pubky.rustadapter.MigrationProgress

/** What the migration screen shows: iOS `SocialMigrationStage`, with what each stage draws. */
sealed interface MigrationStage {
    /** What the gate shows before its first decision: for an instant only, as on iOS. */
    data object Checking : MigrationStage

    /** Nothing has been written. [app.pubky.account.AccountEngine.startMigration] starts the update. */
    data object Confirm : MigrationStage

    /** The update runs, or waits to retry by itself. [resumed]: an earlier run got part of the way. */
    data class Running(val progress: MigrationProgress, val resumed: Boolean) : MigrationStage

    /** Stopped until [app.pubky.account.AccountEngine.retryMigration]. */
    data class Blocked(val reason: MigrationBlock) : MigrationStage

    /** Done, with something left out, until [app.pubky.account.AccountEngine.acknowledgeMigrationSummary]. */
    data class Summary(val summary: MigrationSummary) : MigrationStage
}

/** iOS `SocialMigrationBlockedReason`. */
sealed interface MigrationBlock {
    /** The homeserver could not be reached for some of the data, retries included. */
    data object Incomplete : MigrationBlock
    data class Quota(val needBytes: Long?) : MigrationBlock
    data object HomeserverUnsupported : MigrationBlock
    data object Unexpected : MigrationBlock
}

/** What a finished migration left out: iOS `SocialMigrationSummary`. */
data class MigrationSummary(val skippedCount: Long, val droppedProfileImage: Long, val droppedProfileLinks: Long) {
    val isEmpty: Boolean get() = skippedCount == 0L && droppedProfileImage == 0L && droppedProfileLinks == 0L
}
