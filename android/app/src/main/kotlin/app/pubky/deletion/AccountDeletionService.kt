package app.pubky.deletion

import app.pubky.attachments.deleteRepeatedly
import app.pubky.rustadapter.GrantException
import app.pubky.session.NotSignedInException
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

/** Why a deletion stopped. Its message names no file and no account. */
class AccountDeletionException(val reason: Reason) : Exception(reason.name) {
    enum class Reason {
        /** The login ended, by a sign-out or a refused grant. */
        NOT_SIGNED_IN,

        /** Another write did not end in time. Nothing was listed or deleted. */
        BUSY,

        /** A directory could not be listed whole. Nothing was deleted. */
        LISTING,

        /** A listing named something outside the directory asked for. Nothing was deleted. */
        FOREIGN_ADDRESS,

        /** A file could not be deleted. What went before it is gone. */
        DELETE,
    }
}

/**
 * Deletes what the app keeps on the homeserver of [login]'s account: iOS `AccountDeletionService`. The account there, its key and the
 * session stay; the caller signs out after.
 *
 * All four directories are listed and every address in them checked before the first DELETE. Nothing is rolled back: a deletion that
 * stops leaves what is left, and the next one lists that. Every call is pinned to [login]: once that has ended no DELETE is sent and no
 * listing begun, and nothing ever goes out as the next login. A listing of several pages that is already running can still ask for the rest
 * through its own, ended session, as on iOS; nothing is deleted after it.
 */
class AccountDeletionService(private val holder: SessionHolder, private val login: SessionLogin) {
    private val root = "pubky://${login.owner}"

    /** Everything the app may write to, 0.x and v1, public and private. */
    private val trees = listOf("$root/pub/pubky.app/", "$root/pub/social/v1/", "$root/priv/social/v1/", "$root/priv/app.pubky/v1/")
    private val legacyProfile = "${trees[0]}profile.json"
    private val profile = "${trees[1]}profile.json"

    /**
     * Deletes every file, the profile last: until then the account still opens, so that a deletion that stopped can be repeated. [progress] is
     * told the percentage after each file. Throws [AccountDeletionException].
     */
    suspend fun deleteAll(progress: (Int) -> Unit) {
        val listed = listAll()
        val profiles = listOf(legacyProfile, profile)
        // The profile is deleted whether or not it was listed, as on iOS and web.
        val order = deletionOrder(listed - profiles.toSet()) + profiles.filter { it in listed || it == profile }
        order.forEachIndexed { index, url ->
            if (!holder.deleteRepeatedly(login, url)) {
                throw AccountDeletionException(if (holder.isCurrent(login)) AccountDeletionException.Reason.DELETE else AccountDeletionException.Reason.NOT_SIGNED_IN)
            }
            progress(percent(index + 1, order.size))
        }
    }

    /**
     * Runs [block] while it holds all [turns], which the app's other writes take: one under way ends first, and those asked for meanwhile wait.
     *
     * A homeserver can take a request and never answer it, and nothing ends such a write. So the wait for all of them together ends after
     * [WAIT_LIMIT], with [AccountDeletionException] and none of them held. Once [block] runs no time counts any more.
     */
    suspend fun withoutOtherWrites(turns: List<Mutex>, block: suspend () -> Unit) {
        // Noted as each is taken, outside the timeout: that can run out just as the last one is granted.
        val held = mutableListOf<Mutex>()
        try {
            val hasAll = withTimeoutOrNull(WAIT_LIMIT) {
                for (turn in turns) {
                    turn.lock()
                    held += turn
                }
                true
            }
            if (hasAll == null) {
                throw AccountDeletionException(if (holder.isCurrent(login)) AccountDeletionException.Reason.BUSY else AccountDeletionException.Reason.NOT_SIGNED_IN)
            }
            block()
        } finally {
            held.asReversed().forEach { it.unlock() }
        }
    }

    private suspend fun listAll(): Set<String> = trees.flatMapTo(mutableSetOf()) { tree ->
        val entries = try {
            holder.perform(login) { it.listAll(tree) }
        } catch (_: NotSignedInException) {
            throw AccountDeletionException(AccountDeletionException.Reason.NOT_SIGNED_IN)
        } catch (_: GrantException.AuthRejected) {
            throw AccountDeletionException(AccountDeletionException.Reason.NOT_SIGNED_IN)
        } catch (_: GrantException) {
            throw AccountDeletionException(AccountDeletionException.Reason.LISTING)
        }
        if (!entries.all { isInside(it, tree) }) throw AccountDeletionException(AccountDeletionException.Reason.FOREIGN_ADDRESS)
        entries
    }

    companion object {
        /**
         * More than the 12 seconds the app gives its reads, as one write can be several requests, and not long before a sheet that cannot be closed.
         * A cover that takes longer to upload is a failure too, and the next try finds it stored.
         */
        val WAIT_LIMIT = 30.seconds

        /**
         * Web's `sort()` and `reverse()`, by UTF-16 units: a tag goes before its post and a reply before its parent, so that Nexus keeps none
         * of them as a placeholder.
         */
        internal fun deletionOrder(files: Collection<String>): List<String> = files.sortedDescending()

        /** Web `Math.round((done / total) * 100)`. */
        internal fun percent(done: Int, total: Int): Int = (done.toDouble() / total * 100).roundToInt()

        /** Whether [url] names something under [tree]. Beyond iOS's prefix, nothing in it may lead out again once it is resolved. */
        internal fun isInside(url: String, tree: String): Boolean {
            if (!url.startsWith(tree) || url.length == tree.length || url.any { it.isISOControl() }) return false
            return url.removePrefix(tree).split('/', '\\').none { segment -> segment.replace(ENCODED_DOT, ".").let { it == "." || it == ".." } }
        }

        private val ENCODED_DOT = Regex("%2e", RegexOption.IGNORE_CASE)
    }
}
