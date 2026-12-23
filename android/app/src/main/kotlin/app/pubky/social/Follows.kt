package app.pubky.social

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import app.pubky.compose.WriteException
import app.pubky.compose.forget
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedReach
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository.Key
import app.pubky.nexus.UserStreamSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Whom the viewer follows, over what Nexus says: iOS `FollowModel`. A press shows at once on every button of that person and is taken
 * back when the homeserver refuses it; accepted, it holds for the rest of the login, as Nexus follows seconds to minutes later.
 *
 * Part of the login's [app.pubky.compose.Composers]. The writes run in [scope], which outlives a screen and a rotation. Once the login
 * has ended ([NexusReader.isOpen]) nothing here is shown any more, and a late answer changes nothing. On the main thread.
 */
class Follows(
    private val writes: SocialWrites,
    private val reader: NexusReader,
    private val scope: CoroutineScope,
) {
    /** What the viewer chose, by pubky. */
    private var chosen by mutableStateOf(emptyMap<String, Boolean>())

    /** Whose write is on its way. */
    private var pending by mutableStateOf(emptySet<String>())

    private var failure: WriteException? by mutableStateOf(null)

    /** Why the last write failed, until the next press or [dismissError]. */
    val lastError: WriteException? get() = failure?.takeIf { reader.isOpen }

    /** Nobody follows themselves. */
    fun canFollow(pubky: String): Boolean = pubky != reader.viewer

    /** Whether the viewer follows [pubky], for whom Nexus last said [nexus]. */
    fun isFollowing(pubky: String, nexus: Boolean): Boolean = chosen[pubky]?.takeIf { reader.isOpen } ?: nexus

    fun isPending(pubky: String): Boolean = pubky in pending

    /** Whether any write is on its way: until then [followed] is not settled. */
    val isAnyPending: Boolean get() = pending.isNotEmpty()

    /** Whom the viewer has followed in this login and not left again, as the homeserver has accepted it. */
    val followed: Set<String> get() = if (reader.isOpen) chosen.filter { (pubky, follows) -> follows && pubky !in pending }.keys else emptySet()

    /** Those of [followed] a process before this one kept, which Nexus may not know yet. */
    fun restore(followed: Collection<String>) {
        chosen = followed.filter(::canFollow).associateWith { true } + chosen
    }

    /**
     * Follows [pubky], or stops: the other of what [isFollowing] says. Nothing while their last write is on its way. The write, for who
     * waits for its end, or null without one.
     */
    fun toggle(pubky: String, nexus: Boolean): Job? {
        if (!reader.isOpen || !canFollow(pubky) || isPending(pubky)) return null
        val was = isFollowing(pubky, nexus)
        failure = null
        pending += pubky
        chosen += pubky to !was
        // Undispatched: two presses in one frame are one write.
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var isAccepted = false
            try {
                if (was) writes.unfollow(pubky) else writes.follow(pubky)
                isAccepted = true
            } catch (error: WriteException) {
                failure = error
            } finally {
                pending -= pubky
                // Back to Nexus's word where that is what was shown, so that its next one counts again.
                if (!isAccepted) chosen = if (was == nexus) chosen - pubky else chosen + (pubky to was)
            }
            if (isAccepted) reader.forget(followKeys(pubky, reader.viewer))
        }
    }

    fun dismissError() {
        failure = null
    }
}

/** The login's [Follows]; null where nothing can be written, and there is no Follow button there. */
val LocalFollows = staticCompositionLocalOf<Follows?> { null }

/** The cache keys of what depends on whether [viewer] follows [pubky] (iOS `FollowModel.invalidate`). */
internal fun followKeys(pubky: String, viewer: String): List<String> =
    listOf(Key.userView(pubky, viewer), Key.userView(viewer, viewer)) +
        listOf(FeedReach.FOLLOWING, FeedReach.FRIENDS, FeedReach.NETWORK).map { Key.timeline(FeedFilter(it), viewer) } +
        listOf(
            Key.users(UserStreamSource.FOLLOWING, viewer, viewer),
            Key.users(UserStreamSource.FRIENDS, viewer, viewer),
            Key.users(UserStreamSource.FOLLOWERS, pubky, viewer),
        )
