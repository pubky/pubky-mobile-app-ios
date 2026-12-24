package app.pubky.debug

import app.pubky.attachments.AttachmentScratch
import app.pubky.attachments.AttachmentTools
import app.pubky.bookmarks.BookmarkService
import app.pubky.collections.CollectionWriteService
import app.pubky.compose.ComposeRules
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.Composers
import app.pubky.compose.PostKind
import app.pubky.compose.PostWriteService
import app.pubky.compose.PostWrites
import app.pubky.compose.PreparedPost
import app.pubky.compose.WriteException
import app.pubky.deletion.AccountDeletion
import app.pubky.deletion.AccountDeletionService
import app.pubky.feeds.SavedFeeds
import app.pubky.feeds.SavedFeedsService
import app.pubky.nexus.SocialUri.PostRef
import app.pubky.notifications.LastReadService
import app.pubky.notifications.LastReadStore
import app.pubky.notifications.Notifications
import app.pubky.preferences.ViewerPreferences
import app.pubky.preferences.ViewerPreferencesReader
import app.pubky.preferences.ViewerPreferencesStore
import app.pubky.preferences.ViewerPreferencesWriter
import app.pubky.profile.DeviceAvatarTools
import app.pubky.profile.ProfileWriteService
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.GrantSession
import app.pubky.rustadapter.MigrationProgress
import app.pubky.rustadapter.MigrationReport
import app.pubky.rustadapter.PostVersion
import app.pubky.rustadapter.PublicReadException
import app.pubky.rustadapter.RustMediaFiles
import app.pubky.rustadapter.RustSocialObjects
import app.pubky.rustadapter.SocialObjects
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

        /** The next post, deletion, or change of a follow, a mute, the settings, the profile or a saved feed is not taken, and the one after it is. */
        FAIL_ONCE("failOnce"),

        /** The next one is taken, but its answer is lost, and the one after it is answered. */
        LOSE_ONCE("loseOnce"),

        /** The post is taken and none of its tags. */
        FAIL_TAGS("failTags"),

        /** The next file, of a post, an avatar or a collection, is refused. */
        FAIL_UPLOAD("failUpload"),

        /** The next post is refused for certain, after its files were taken. */
        REFUSE_POST("refusePost"),

        /** The next post is stored, and its answer lost. */
        LOSE_ANSWER("loseAnswer"),

        /** The next change of the settings, a mute or a saved feed is refused for certain. */
        REFUSE_PREFERENCE("refusePreference"),

        /** The next file cannot be deleted, however often it is tried, and the ones after it can. */
        FAIL_DELETE("failDelete"),
    }

    private val session = Session()
    private val holder = SessionHolder()

    /** The made-up viewer's login, which the feed has to have too. */
    val login = holder.install(session)

    /** Where its messages to the support desk end. */
    val support = ScriptedSupport(latencyMillis)

    /** Each file asked to be stored, in order, whatever came of it: address and text, which a file has none of. */
    val sent: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

    /** The address of each file asked to be deleted, in order, whatever came of it. */
    val deleted: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** For tests: sees each file as it is uploaded. */
    @Volatile var onUpload: (url: String, file: File) -> Unit = { _, _ -> }

    /** For a feed of [login]: what is published in another is not shown. Without [scratch] nothing can be attached, nor an avatar or a cover picked. */
    fun composers(
        drafts: ComposerDraftStore,
        scope: CoroutineScope,
        scratch: AttachmentScratch? = null,
        /** The JVM tests, which cannot load the crate, bring a stand-in. */
        objects: SocialObjects = RustSocialObjects,
    ) = Composers.Factory { reader, ownPosts, _ ->
        val posts = SyntheticPosts(PostWriteService(holder, login, objects))
        val tools = scratch?.let { AttachmentTools.of(holder, login, posts, RustMediaFiles, it) }
        val profile = ProfileWriteService(holder, login, objects)
        val deletion = AccountDeletionService(holder, login)
        val collections = CollectionWriteService(holder, login, objects, tools?.let { it.publisher::uploadAlone })
        Composers(
            posts, reader, ownPosts, drafts, scope,
            SocialWriteService(holder, login, objects), profile, tools,
            tools?.let { DeviceAvatarTools(it.scratch, it.publisher::uploadAlone) },
            bookmarkStore = BookmarkService(holder, login, objects),
            collectionWrites = collections,
            support = support.service,
            // No account signs out: the sheet closes over the feed. But the login ends as a real one, so that nothing which waited is stored after it.
            accountDeletion = AccountDeletion(
                deletion::deleteAll,
                withoutOtherWrites = { delete -> deletion.withoutOtherWrites(listOf(profile.oneAtATime, collections.oneAtATime), delete) },
                signOut = { holder.drop() },
                scope,
            ),
        )
    }

    /**
     * The viewer's settings and mutes, on this homeserver as everything they write. It begins anew with each process, so what an earlier one saved in
     * [directory] is deleted first. Whoever shows them calls [ViewerPreferences.load] with [login]. On the main thread, which [scope] is of.
     */
    fun preferences(directory: File, scope: CoroutineScope): ViewerPreferences {
        directory.deleteRecursively()
        val reader = ViewerPreferencesReader(holder, getPublic = { throw PublicReadException.NotFound() })
        return ViewerPreferences(scope, holder, reader, ViewerPreferencesWriter(holder, RustSocialObjects), ViewerPreferencesStore(directory))
    }

    /** For tests: the viewer's settings file as the homeserver has it. */
    val settingsJson: String? get() = session.stored[session.settingsUrl]

    /** The viewer's notifications, read until [readUntil] when nothing on this homeserver says otherwise yet. */
    fun notifications(store: LastReadStore, scope: CoroutineScope, readUntil: Long): Notifications.Factory {
        session.stored.putIfAbsent(session.lastReadUrl, """{"timestamp":$readUntil}""")
        return Notifications.Factory { reader, login ->
            Notifications(reader, LastReadService(holder, login, getPublic = { throw PublicReadException.NotFound() }), store.of(login.owner), scope)
        }
    }

    /** The viewer's saved feeds: [FEEDS], until they change them. */
    fun savedFeeds(scope: CoroutineScope) = SavedFeeds.Factory { reader, _ -> SavedFeeds(SavedFeedsService(holder, login, RustSocialObjects), reader, scope) }

    /** For tests: the read mark as the homeserver has it. */
    val lastReadJson: String? get() = session.stored[session.lastReadUrl]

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
        val isPreference = "/priv/" in url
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
            asked == Script.FAIL_UPLOAD && isFile || asked == Script.REFUSE_POST && isPost ||
                asked == Script.REFUSE_PREFERENCE && isPreference -> {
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
        val lastReadUrl = "pubky://$pubky/priv/app.pubky/v1/last_read.json"

        val settingsUrl = "pubky://$pubky/priv/app.pubky/v1/settings.json"

        /** The viewer has a profile, as Nexus has it, a settings file that says nothing, the mutes of [SyntheticViewerPolicy] and [FEEDS]. */
        val stored: MutableMap<String, String> = Collections.synchronizedMap(
            (
                listOf(profileUrl to PROFILE_JSON, settingsUrl to """{"updatedAt":1,"version":1}""") +
                    SyntheticViewerPolicy.mutedAuthors.map { "pubky://$pubky/priv/social/v1/mutes/$it.json" to "{}" } +
                    FEEDS.map { (id, json) -> "pubky://$pubky/priv/social/v1/feeds/$id.json" to json }
            ).toMap(mutableMapOf()),
        )

        override val capabilities = emptyList<String>()

        /** Of [Script.FAIL_DELETE]: the file, and how often it is tried still. */
        private var failing: String? = null
        private var attemptsLeft = 0

        override suspend fun getText(url: String): String? = stored[url]

        override suspend fun exists(url: String): Boolean = url in stored

        override suspend fun listAll(url: String): List<String> = synchronized(stored) { stored.keys.filter { it.startsWith(url) } }

        override suspend fun putText(url: String, text: String) {
            // Written because a list was looked at, so it takes no turn of the script's, which is about what the viewer does.
            if (url == lastReadUrl) {
                delay(latencyMillis)
                stored[url] = text
                return
            }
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
            if (script == Script.FAIL_DELETE) {
                held?.join()
                delay(latencyMillis)
                if (url != failing) attemptsLeft = DELETE_ATTEMPTS
                failing = url
                if (--attemptsLeft == 0) {
                    failing = null
                    script = Script.SUCCESS
                }
                throw GrantException.Network()
            }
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

        /** Apart from the real accounts' copies. */
        const val PREFERENCES_DIRECTORY_NAME = "viewer-preferences-synthetic"

        /** Apart from the real accounts' drafts. */
        const val DRAFTS_DIRECTORY_NAME = "composer-drafts-synthetic"

        /** Apart from the real accounts' marks. */
        const val LAST_READ_DIRECTORY_NAME = "notifications-last-seen-synthetic"

        /** [SyntheticNexus.VIEWER]'s, who has a name and nothing else. */
        val PROFILE_JSON = """{"name":"${SyntheticNexus.VIEWER.name}","bio":null,"image":null,"links":null,"status":null}"""

        /** Two saved feeds by their ids, the oldest first: of tags the synthetic feed has posts with. The first one's icon the app does not have. */
        val FEEDS = listOf(
            "FEED0000000000000000000004" to feedJson("Bitcoin", "bitcoin", 1_789_000_000_000, "bitcoin", "all", "recent", null),
            "FEED0000000000000000000008" to feedJson("Pubky", "link", 1_789_100_000_000, "pubky", "following", "popularity", null),
        )

        private fun feedJson(name: String, icon: String, createdAt: Long, tag: String, reach: String, sort: String, content: String?) =
            """{"feed":{"tags":["$tag"],"domain_tags":null,"reach":"$reach","layout":"columns","sort":"$sort","content":${content?.let { "\"$it\"" }}},""" +
                """"name":"$name","icon":"$icon","created_at":$createdAt}"""

        /** Long enough to look at a publish that runs. */
        const val SLOW_MILLIS = 5_000L

        /** How often the app tries to delete a file. */
        private const val DELETE_ATTEMPTS = 3
    }
}
