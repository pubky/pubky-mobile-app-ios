package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.V1MigrationProgress
import app.pubky.rustadapter.ffi.V1MigrationProgressCallback
import app.pubky.rustadapter.ffi.V1MigrationReport

/** Where a running migration is: the crate's `V1MigrationProgress`. */
data class MigrationProgress(val step: MigrationStep, val done: Long, val total: Long) {
    companion object {
        val INITIAL = MigrationProgress(MigrationStep.CHECKING, 0, 0)
    }
}

/** The crate's phases, with one step per pass while it copies. */
enum class MigrationStep {
    /** `probe`: whether the account is migrated already. */
    CHECKING,
    LISTING,

    /** `files`: the descriptions of media, before the media itself (`blobs`). */
    MEDIA_DETAILS,
    MEDIA,
    POSTS,
    TAGS,
    FOLLOWS,
    FEEDS,
    BOOKMARKS,
    MUTED_USERS,
    PROFILE,

    /** Copying, in a pass this build does not know. */
    COPYING,

    /** `flag`: the account is being marked as migrated, last. */
    FINISHING,

    /** A phase this build does not know, or copying without a pass. */
    PREPARING,
}

/** How one run ended: the crate's `V1MigrationReport`, without its message, which can hold a path. */
data class MigrationReport(
    val outcome: MigrationOutcome,
    /** The transform revision the run migrates to. */
    val revision: Long,
    val done: Long,
    val total: Long,
    val skippedCount: Long = 0,
    val droppedProfileImage: Long = 0,
    val droppedProfileLinks: Long = 0,
)

sealed interface MigrationOutcome {
    /** Every item was copied or skipped and the flag is written, by this run or an earlier one. */
    data object Migrated : MigrationOutcome

    /** Old data was found by a run told to stop on it. Nothing was written. */
    data object LegacyDataFound : MigrationOutcome

    /** Something could not be reached. Another run goes on from here. */
    data object Incomplete : MigrationOutcome

    /** The homeserver is full. [needBytes] is the crate's estimate of what is missing. */
    data class QuotaExceeded(val needBytes: Long?) : MigrationOutcome

    /** The homeserver has no private storage. */
    data object HomeserverUnsupported : MigrationOutcome

    /** The grant was refused. */
    data object SessionExpired : MigrationOutcome
    data object CapabilitiesMissing : MigrationOutcome

    /** Stopped by the crate's token without the caller being cancelled, or a code this build does not know. */
    data object Unexpected : MigrationOutcome
}

/** In the order iOS's `SocialMigrationModel` looks at a report's fields. */
internal fun migrationReport(report: V1MigrationReport) = MigrationReport(
    outcome = when {
        report.legacyDataFound -> MigrationOutcome.LegacyDataFound
        report.status == "done" || report.status == "already_migrated" -> MigrationOutcome.Migrated
        report.status == "incomplete" || report.errorCode == "IO_ERROR" -> MigrationOutcome.Incomplete
        else -> when (report.errorCode) {
            "QUOTA" -> MigrationOutcome.QuotaExceeded(report.needBytes?.toCount())
            "PRIV_UNSUPPORTED" -> MigrationOutcome.HomeserverUnsupported
            "SESSION_EXPIRED" -> MigrationOutcome.SessionExpired
            "CAPS_MISSING" -> MigrationOutcome.CapabilitiesMissing
            else -> MigrationOutcome.Unexpected
        }
    },
    revision = report.transformRev.toLong(),
    done = report.done.toCount(),
    total = report.total.toCount(),
    skippedCount = report.skippedCount.toCount(),
    droppedProfileImage = report.droppedProfileImage.toCount(),
    droppedProfileLinks = report.droppedProfileLinks.toCount(),
)

internal fun migrationProgress(progress: V1MigrationProgress) = MigrationProgress(
    step = when (progress.phase) {
        "probe" -> MigrationStep.CHECKING
        "listing" -> MigrationStep.LISTING
        "migrating" -> when (progress.pass) {
            "files" -> MigrationStep.MEDIA_DETAILS
            "blobs" -> MigrationStep.MEDIA
            "posts" -> MigrationStep.POSTS
            "tags" -> MigrationStep.TAGS
            "follows" -> MigrationStep.FOLLOWS
            "feeds" -> MigrationStep.FEEDS
            "bookmarks" -> MigrationStep.BOOKMARKS
            "mutes" -> MigrationStep.MUTED_USERS
            "profile" -> MigrationStep.PROFILE
            null -> MigrationStep.PREPARING
            else -> MigrationStep.COPYING
        }
        "flag" -> MigrationStep.FINISHING
        else -> MigrationStep.PREPARING
    },
    done = progress.done.toCount(),
    total = progress.total.toCount(),
)

/** A count past [Long.MAX_VALUE] can only come from a homeserver's made-up file size; it must not turn negative. */
private fun ULong.toCount(): Long = coerceAtMost(Long.MAX_VALUE.toULong()).toLong()

/**
 * What the crate calls, on a thread of its own, while it migrates. It swallows whatever [onProgress] throws: an exception
 * that reached the bindings would abort the process (`MigrationProgressCallbackTest`), and progress is only for show.
 */
internal class MigrationProgressRelay(private val onProgress: (MigrationProgress) -> Unit) : V1MigrationProgressCallback {
    override fun onProgress(progress: V1MigrationProgress) {
        try {
            onProgress(migrationProgress(progress))
        } catch (_: Throwable) {
            // The run goes on.
        }
    }
}
