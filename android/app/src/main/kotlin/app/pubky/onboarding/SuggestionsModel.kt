package app.pubky.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.compose.ComposeRules.canonicalLabel
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUser
import app.pubky.social.Follows
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * The onboarding's step of people to follow: up to ten for the interests picked, and "Follow all" (iOS `SuggestionsModel`). Every follow
 * goes through the login's [follows], so Home knows of it. On the main thread.
 */
class SuggestionsModel(
    private val reader: NexusReader,
    private val follows: Follows,
    private val scope: CoroutineScope,
) {
    enum class Phase { IDLE, LOADING, LOADED, FAILED }

    /** A person, and those of their tags that are among the interests. */
    data class Suggestion(val user: NexusUser, val matchingTags: List<String>) {
        val pubky: String get() = user.details.id

        override fun toString(): String = "Suggestion(<redacted>)"
    }

    data class Progress(val completed: Int, val total: Int)

    /** What "Follow all" came to. */
    data class Summary(val followed: Int, val failed: Int)

    var phase by mutableStateOf(Phase.IDLE)
        private set

    /** In Nexus's order. Who is followed from here stays. */
    var suggestions: List<Suggestion> by mutableStateOf(emptyList())
        private set

    /** How far "Follow all" is; null while it does not run. */
    var progress: Progress? by mutableStateOf(null)
        private set
    val isFollowingAll: Boolean get() = progress != null

    /** The interests of the last load; only its answer counts. */
    private var requested: List<String>? = null
    private var loads = 0

    /** The step is shown. It loads again only for other [interests], or the same in another order, and after a failure. */
    fun load(interests: List<String>) {
        if (requested == interests && phase != Phase.FAILED) return
        requested = interests
        phase = Phase.LOADING
        suggestions = emptyList()
        loads += 1
        val load = loads
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val users = try {
                reader.read { nexus, epoch ->
                    if (interests.isEmpty()) {
                        nexus.mostActiveUsers(reader.viewer, OnboardingPolicy.SUGGESTIONS, epoch)
                    } else {
                        nexus.starterPack(interests, reader.viewer, OnboardingPolicy.SUGGESTIONS, epoch)
                    }
                }
            } catch (_: NexusException) {
                null
            }
            if (load != loads) return@launch
            suggestions = users.orEmpty()
                .filter { it.details.id != reader.viewer && !it.relationship.following }
                .map { Suggestion(it, matchingTags(it.tags.map { tag -> tag.label }, interests)) }
            phase = if (users == null) Phase.FAILED else Phase.LOADED
        }
    }

    /** Those the viewer does not follow now, whom "Follow all" would. */
    val unfollowed: List<Suggestion> get() = suggestions.filterNot { isFollowed(it) }

    private fun isFollowed(suggestion: Suggestion) = follows.isFollowing(suggestion.pubky, suggestion.user.relationship.following)

    /**
     * Follows the [unfollowed] one after the other. A refusal says nothing of its own; the summary counts it. Null when there was nobody,
     * when it runs already, and when the login has ended meanwhile: then the rest is not asked for.
     */
    suspend fun followAll(): Summary? {
        val people = unfollowed
        if (isFollowingAll || people.isEmpty()) return null
        progress = Progress(0, people.size)
        var followed = 0
        try {
            for ((index, person) in people.withIndex()) {
                // Their own card's press may be on its way, or have been answered since this began.
                if (!isFollowed(person)) follows.toggle(person.pubky, person.user.relationship.following)?.join()
                if (!reader.isOpen) return null
                if (isFollowed(person)) followed += 1
                follows.dismissError()
                progress = Progress(index + 1, people.size)
            }
        } finally {
            progress = null
        }
        return Summary(followed, people.size - followed)
    }

    companion object {
        /** Those of [labels] that are among [interests], canonical, in their order, each once and at most [max]. */
        internal fun matchingTags(labels: List<String>, interests: List<String>, max: Int = OnboardingPolicy.CARD_TAGS): List<String> {
            val wanted = interests.map(::canonicalLabel).toSet()
            return labels.map(::canonicalLabel).filter { it in wanted }.distinct().take(max)
        }
    }
}
