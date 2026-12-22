package app.pubky.moderation

import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.staticCompositionLocalOf
import app.pubky.nexus.NexusTag

/**
 * What the viewer has chosen about other people's posts, read only. All of it is read while composing, so an implementation
 * whose answers change backs them with snapshot state; the set may be replaced or changed in place. The synthetic
 * feed's is fixed (`SyntheticViewerPolicy`); a real account's is [app.pubky.preferences.PreferencesPolicy].
 */
interface ViewerPolicy {
    /** The Privacy setting "Blur censored posts or profile pictures", on unless the viewer turned it off. */
    val blursModerated: Boolean

    /** The Privacy setting "Show confirmation before redirecting": "Leave Pubky?" before a web link opens, on unless the viewer turned it off. */
    val confirmsLinks: Boolean get() = true

    /** The pubkys the viewer muted. */
    val mutedAuthors: Set<String>
}

/**
 * What is blurred and hidden right now (iOS `ModerationModel`, and the mutes of its `PreferencesModel`): moderated content
 * is blurred while the viewer's setting is on, until they choose to see it, which holds for the rest of the session wherever
 * it is drawn. One per account and process, kept in memory only.
 *
 * Everything is read while composing, so what is moderated is never drawn before its placeholder. Without a [policy]
 * the setting counts as on.
 */
class Protections(
    private val rules: ModerationRules = ModerationRules.PRODUCTION,
    private val policy: ViewerPolicy? = null,
    private val users: ModeratedUsers? = null,
) {
    /** The composite post ids, and the pubkys for avatars, the viewer chose to see. */
    private val revealed = mutableStateSetOf<String>()

    /** Whether a web link asks "Leave Pubky?" before it opens. */
    val confirmsLinks: Boolean get() = policy?.confirmsLinks ?: true

    private val blurs: Boolean get() = policy?.blursModerated ?: true

    /** Whose posts lists leave out, as of now: a copy, so that it can be compared with a later one when the policy's changes in place. */
    val mutedAuthors: Set<String> get() = policy?.mutedAuthors.orEmpty().toSet()

    /** Whether the post [id] (`author:id`) with [tags] is shown as a placeholder. */
    fun isBlurred(id: String, tags: List<NexusTag>): Boolean = rules.isModerated(tags) && blurs && id !in revealed

    /** Whether [pubky]'s picture is blurred. */
    fun isAvatarBlurred(pubky: String): Boolean = users != null && pubky in users.flagged && blurs && pubky !in revealed

    /** Shows [id], a composite post id or the pubky of an avatar, for the rest of the session. */
    fun reveal(id: String) {
        revealed += id
    }
}

/** The protections of the feed on screen. Without a feed's own, moderated posts are blurred and nobody is muted. */
val LocalProtections = staticCompositionLocalOf { Protections() }
