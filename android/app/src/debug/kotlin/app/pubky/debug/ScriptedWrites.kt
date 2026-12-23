package app.pubky.debug

import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.Composers
import app.pubky.compose.PostWriteService
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationReport
import app.pubky.rustadapter.RustSocialObjects
import app.pubky.session.SessionHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import java.util.Collections

/**
 * Where the composer over the synthetic feed publishes to: the app's own [PostWriteService], and in place of a homeserver a map in this
 * process, which does as [script] says. Nothing is sent. The debug build's alone, as every build that has it can write.
 */
class ScriptedWrites(
    /** How long an answer takes when nothing is to be seen of it. */
    private val latencyMillis: Long = 600,
    @Volatile var script: Script = Script.SUCCESS,
) {
    /** What [EXTRA] can ask for. */
    enum class Script(val value: String) {
        SUCCESS("success"),
        SLOW("slow"),

        /** The next post is not taken, and the one after it is. */
        FAIL_ONCE("failOnce"),

        /** The post is taken and none of its tags. */
        FAIL_TAGS("failTags"),
    }

    private val session = Session()
    private val holder = SessionHolder()

    /** The made-up viewer's login, which the feed has to have too. */
    val login = holder.install(session)

    /** Each file asked to be stored, in order, whatever came of it: address and text. */
    val sent: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

    /** For a feed of [login]: what is published in another is not shown. */
    fun composers(drafts: ComposerDraftStore, scope: CoroutineScope) = Composers.Factory { reader, ownPosts, _ ->
        Composers(PostWriteService(holder, login, RustSocialObjects), reader, ownPosts, drafts, scope)
    }

    private suspend fun answer(url: String) {
        val isTag = "/tags/" in url
        val asked = script
        delay(if (asked == Script.SLOW && !isTag) SLOW_MILLIS else latencyMillis)
        when {
            asked == Script.FAIL_ONCE && !isTag -> {
                script = Script.SUCCESS
                throw GrantException.Network()
            }
            asked == Script.FAIL_TAGS && isTag -> throw GrantException.Network()
        }
    }

    private inner class Session : GrantSession {
        private val stored = Collections.synchronizedMap(mutableMapOf<String, String>())

        override val pubky = SyntheticNexus.VIEWER.id
        override val capabilities = emptyList<String>()

        override suspend fun getText(url: String): String? = stored[url]

        override suspend fun exists(url: String): Boolean = url in stored

        override suspend fun listAll(url: String): List<String> = synchronized(stored) { stored.keys.filter { it.startsWith(url) } }

        override suspend fun putText(url: String, text: String) {
            sent += url to text
            answer(url)
            stored[url] = text
        }

        /** The composer picks no file yet. */
        override suspend fun putFile(url: String, filePath: String): Unit = throw GrantException.Closed()

        override suspend fun delete(url: String) {
            if (stored.remove(url) == null) throw GrantException.NotFound()
        }

        override suspend fun exportSecret(): String = throw GrantException.Closed()

        override suspend fun signOut() = Unit

        override suspend fun readMigrationFlag(): Long? = null

        override suspend fun hasLegacySocialData(): Boolean = false

        override suspend fun runSocialV1Migration(stopOnLegacyData: Boolean, onProgress: (MigrationProgress) -> Unit): MigrationReport =
            throw GrantException.Closed()

        override fun close() = Unit
    }

    companion object {
        /** `--es pubky.synthetic.write <script>`. */
        const val EXTRA = "pubky.synthetic.write"

        /** Apart from the real accounts' drafts. */
        const val DRAFTS_DIRECTORY_NAME = "composer-drafts-synthetic"

        /** Long enough to look at a publish that runs. */
        const val SLOW_MILLIS = 5_000L
    }
}
