package app.pubky.debug

import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.compose.ComposeRules
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.Composers
import app.pubky.compose.PostKind
import app.pubky.compose.PostWriteService
import app.pubky.compose.PostWrites
import app.pubky.compose.PreparedPost
import app.pubky.compose.WriteException
import app.pubky.nexus.SocialUri.PostRef
import app.pubky.profile.DeviceAvatarTools
import app.pubky.profile.ProfileWriteService
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationReport
import app.pubky.rustadapter.PostVersion
import app.pubky.rustadapter.RustMediaFiles
import app.pubky.rustadapter.RustSocialObjects
import app.pubky.session.SessionHolder
import app.pubky.social.SocialWriteService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.io.File
import java.util.Collections

/**
 * What is written over the synthetic feed goes here: through the app's own [PostWriteService] and [SocialWriteService], and in place of a homeserver a map in this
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

        /** The next post, deletion, or change of a follow or the profile is not taken, and the one after it is. */
        FAIL_ONCE("failOnce"),

        /** The next one is taken, but its answer is lost, and the one after it is answered. */
        LOSE_ONCE("loseOnce"),

        /** The post is taken and none of its tags. */
        FAIL_TAGS("failTags"),

        /** The next file, of a post or an avatar, is refused. */
        FAIL_UPLOAD("failUpload"),

        /** The next post is refused for certain, after its files were taken. */
        REFUSE_POST("refusePost"),

        /** The next post is stored, and its answer lost. */
        LOSE_ANSWER("loseAnswer"),
    }

    private val session = Session()
    private val holder = SessionHolder()

    /** The made-up viewer's login, which the feed has to have too. */
    val login = holder.install(session)

    /** Each file asked to be stored, in order, whatever came of it: address and text, which a file has none of. */
    val sent: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

    /** The address of each file asked to be deleted, in order, whatever came of it. */
    val deleted: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** For tests: sees each file as it is uploaded. */
    @Volatile var onUpload: (url: String, file: File) -> Unit = { _, _ -> }

    /** For a feed of [login]: what is published in another is not shown. Without [scratch] nothing can be attached, nor an avatar picked. */
    fun composers(drafts: ComposerDraftStore, scope: CoroutineScope, scratch: AttachmentScratch? = null) = Composers.Factory { reader, ownPosts, _ ->
        val posts = SyntheticPosts(PostWriteService(holder, login, RustSocialObjects))
        val tools = scratch?.let { AttachmentTools.of(holder, login, posts, RustMediaFiles, it) }
        Composers(
            posts, reader, ownPosts, drafts, scope,
            SocialWriteService(holder, login, RustSocialObjects), ProfileWriteService(holder, login, RustSocialObjects), tools,
            scratch?.let { DeviceAvatarTools.of(holder, login, RustMediaFiles, it) },
        )
    }

    /** The viewer's `profile.json`. For tests: another client changes it, or deletes it with null, without a word to this one. */
    var profileJson: String?
        get() = session.stored[session.profileUrl]
        set(json) {
            if (json == null) session.stored -= session.profileUrl else session.stored[session.profileUrl] = json
        }

    /** For tests: while it is there and not completed, nothing is answered. */
    @Volatile var held: Job? = null

    /** Waits as long as an answer takes, then stores with [apply], unless [script] refuses. */
    private suspend fun answer(url: String, apply: () -> Unit = {}) {
        val isTag = "/tags/" in url
        val isFile = "/files/" in url
        val isPost = "/posts/" in url
        val asked = script
        held?.join()
        delay(if (asked == Script.SLOW && !isTag) SLOW_MILLIS else latencyMillis)
        when {
            asked == Script.FAIL_ONCE && !isTag -> {
                script = Script.SUCCESS
                throw GrantException.Network()
            }
            asked == Script.LOSE_ONCE && !isTag -> {
                script = Script.SUCCESS
                apply()
                throw GrantException.Network()
            }
            asked == Script.FAIL_TAGS && isTag -> throw GrantException.Network()
            asked == Script.FAIL_UPLOAD && isFile || asked == Script.REFUSE_POST && isPost -> {
                script = Script.SUCCESS
                throw GrantException.Server(400)
            }
        }
        apply()
    }

    /**
     * The feed's own posts have ids no homeserver would give a post, which the specs refuse to edit or delete. Those of the viewer are written here,
     * past the specs, with the same answers; everything else is [service]'s.
     */
    private inner class SyntheticPosts(private val service: PostWriteService) : PostWrites by service {
        private fun isSynthetic(id: String) = id.startsWith(SyntheticNexus.ID_PREFIX)

        private fun urlOf(id: String) = "pubky://${login.owner}/pub/pubky.app/posts/$id"

        override suspend fun prepareEdit(post: PostRef, content: String): PreparedPost {
            if (!isSynthetic(post.id)) return service.prepareEdit(post, content)
            val url = urlOf(post.id)
            // The feed has its text alone to go by, so a reply is taken for a post: only which cached pages are dropped depends on that.
            return PreparedPost(
                login = login,
                version = PostVersion(post.id, post.id, url, url, "{}"),
                content = ComposeRules.trimmed(content),
                kind = PostKind.NOTE,
                parentUrl = null,
                repostedUrl = null,
                attachments = emptyList(),
                tagLabels = emptyList(),
            )
        }

        override suspend fun delete(id: String) {
            if (!isSynthetic(id)) return service.delete(id)
            deleted += urlOf(id)
            try {
                answer(urlOf(id))
            } catch (_: GrantException.Network) {
                throw WriteException.TryAgain()
            }
        }
    }

    private inner class Session : GrantSession {
        override val pubky = SyntheticNexus.VIEWER.id
        val profileUrl = "pubky://$pubky/pub/social/v1/profile.json"

        /** The viewer has a profile, as Nexus has it. */
        val stored: MutableMap<String, String> = Collections.synchronizedMap(mutableMapOf(profileUrl to PROFILE_JSON))

        override val capabilities = emptyList<String>()

        override suspend fun getText(url: String): String? = stored[url]

        override suspend fun exists(url: String): Boolean = url in stored

        override suspend fun listAll(url: String): List<String> = synchronized(stored) { stored.keys.filter { it.startsWith(url) } }

        override suspend fun putText(url: String, text: String) {
            sent += url to text
            val losesAnswer = script == Script.LOSE_ANSWER && "/posts/" in url
            answer(url) { stored[url] = text }
            if (losesAnswer) {
                script = Script.SUCCESS
                throw GrantException.Network()
            }
        }

        /** Its bytes are not kept: a file can have a hundred megabytes, and the device's copy is what is shown. */
        override suspend fun putFile(url: String, filePath: String) {
            sent += url to ""
            onUpload(url, File(filePath))
            answer(url) { stored[url] = "" }
        }

        override suspend fun delete(url: String) {
            deleted += url
            var wasThere = false
            answer(url) { wasThere = stored.remove(url) != null }
            if (!wasThere) throw GrantException.NotFound()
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

        /** [SyntheticNexus.VIEWER]'s, who has a name and nothing else. */
        val PROFILE_JSON = """{"name":"${SyntheticNexus.VIEWER.name}","bio":null,"image":null,"links":null,"status":null}"""

        /** Long enough to look at a publish that runs. */
        const val SLOW_MILLIS = 5_000L
    }
}
