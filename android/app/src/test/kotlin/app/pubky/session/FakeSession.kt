package app.pubky.session

import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.MigrationOutcome
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationReport
import kotlinx.coroutines.CompletableDeferred

/** Marks every secret the fakes hand out, so a test can look for it where none may be. */
internal const val SECRET = "TOP-SECRET"
internal const val PUBKY = "synthetic-pubky"

/** The fake crate's transform revision. */
internal const val REVISION = 4L

/** How a run of the fake crate ended: a clean migration of three items, unless told otherwise. */
internal fun report(
    outcome: MigrationOutcome = MigrationOutcome.Migrated,
    done: Long = 3,
    skipped: Long = 0,
    image: Long = 0,
    links: Long = 0,
) = MigrationReport(outcome, REVISION, done, 3, skipped, image, links)

/** A write as the homeserver would get it: a PUT of [text], which for a file is its path, or a DELETE when that is null. */
internal data class SentWrite(val url: String, val text: String?)

/** A session whose calls succeed at once, unless told otherwise. */
internal class FakeSession(
    override val pubky: String = PUBKY,
    var secret: String = "$SECRET-session",
    override val capabilities: List<String> =
        listOf("/pub/pubky.app/:rw", "/pub/social/v1/:rw", "/priv/social/v1/:rw", "/priv/app.pubky/v1/:rw"),
) : GrantSession {
    var exportFailure: GrantException? = null

    /** While set, [exportSecret] waits for it. */
    var exportGate: CompletableDeferred<Unit>? = null

    /** While set, [signOut] waits for it, as on a dead network. */
    var signOutGate: CompletableDeferred<Unit>? = null
    var signOutFailure: GrantException? = null

    /** The account's migration, up to date unless told otherwise. */
    var flag: suspend () -> Long? = { REVISION }
    var legacyData: suspend () -> Boolean = { false }
    var migrate: suspend (onProgress: (MigrationProgress) -> Unit) -> MigrationReport = { report() }

    /** What [getText] and [listAll] answer, by URL: nothing stored unless told otherwise. */
    var text: suspend (url: String) -> String? = { null }
    var listing: suspend (url: String) -> List<String> = { emptyList() }

    /** What [exists] answers, by URL: whether it is [stored] unless told otherwise. */
    var presence: suspend (url: String) -> Boolean = { it in stored }

    /** The URLs [exists] was asked about, in order. */
    val probes = mutableListOf<String>()

    /** What [putText] and [putFile] stored and [delete] has not deleted, by URL. */
    val stored = mutableMapOf<String, String>()

    /** Every write that got here, in order, whatever came of it. */
    val writes = mutableListOf<SentWrite>()

    /** Run before a write is applied: throw here and nothing was stored. */
    var beforeWrite: suspend (SentWrite) -> Unit = {}

    /** Run once it is applied: throw here and it was stored, but its answer is lost. */
    var afterWrite: suspend (SentWrite) -> Unit = {}

    /** The URLs read, in order. */
    val reads = mutableListOf<String>()

    /** The migration calls in order: `flag`, `legacy`, `run`, and `run if empty` for one told to stop on old data. */
    val migrationCalls = mutableListOf<String>()
    var signOuts = 0
        private set
    var closed = false
        private set

    override suspend fun exportSecret(): String {
        exportGate?.await()
        exportFailure?.let { throw it }
        return secret
    }

    override suspend fun signOut() {
        if (closed) throw GrantException.Closed()
        signOuts += 1
        signOutGate?.await()
        signOutFailure?.let { throw it }
    }

    override suspend fun getText(url: String): String? {
        reads += url
        return text(url)
    }

    override suspend fun listAll(url: String): List<String> {
        reads += url
        return listing(url)
    }

    override suspend fun putText(url: String, text: String) = write(SentWrite(url, text)) { stored[url] = text }

    override suspend fun exists(url: String): Boolean {
        if (closed) throw GrantException.Closed()
        probes += url
        return presence(url)
    }

    override suspend fun putFile(url: String, filePath: String) = write(SentWrite(url, filePath)) { stored[url] = filePath }

    override suspend fun delete(url: String) = write(SentWrite(url, null)) {
        if (stored.remove(url) == null) throw GrantException.NotFound()
    }

    private suspend fun write(write: SentWrite, apply: () -> Unit) {
        if (closed) throw GrantException.Closed()
        writes += write
        beforeWrite(write)
        apply()
        afterWrite(write)
    }

    override suspend fun readMigrationFlag(): Long? {
        migrationCalls += "flag"
        return flag()
    }

    override suspend fun hasLegacySocialData(): Boolean {
        migrationCalls += "legacy"
        return legacyData()
    }

    override suspend fun runSocialV1Migration(
        stopOnLegacyData: Boolean,
        onProgress: (MigrationProgress) -> Unit,
    ): MigrationReport {
        migrationCalls += if (stopOnLegacyData) "run if empty" else "run"
        return migrate(onProgress)
    }

    override fun close() {
        closed = true
    }
}
