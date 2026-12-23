package app.pubky.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.compose.ComposeRules.canonicalLabel
import app.pubky.compose.ComposeRules.tidiedTag
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusHotTag
import app.pubky.nexus.NexusReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** What Nexus fixes for the onboarding, not the specs: iOS `OnboardingPolicy`. */
object OnboardingPolicy {
    const val MAX_INTERESTS = 5
    const val POPULAR_INTERESTS = 21
    const val SUGGESTIONS = 10

    /** Of a suggested person's card. */
    const val CARD_TAGS = 2

    /** The labels that are no interest, spelled as Nexus does. */
    val RESERVED_INTERESTS = setOf("hatespeech", "harassement", "terrorism", "violence", "illegal_activities", "il_adult_nu_sex_act")
}

/**
 * The onboarding's step of interests: the month's popular tags to pick from, and the user's own (iOS `InterestsModel`). What is
 * [selected] is canonical, valid ([storedLabel], the specs' answer) and in the order it was picked, which the suggestions go by. Nothing is
 * written anywhere. On the main thread.
 */
class InterestsModel(
    private val reader: NexusReader,
    private val scope: CoroutineScope,
    private val tagLength: Int,
    private val storedLabel: (String) -> String?,
) {
    /** In Nexus's order; empty also after a failure. */
    var popular: List<String> by mutableStateOf(emptyList())
        private set

    /** They are not here yet, nor known to be unavailable. */
    var isLoadingPopular by mutableStateOf(true)
        private set
    var selected: List<String> by mutableStateOf(emptyList())
        private set
    private var typed by mutableStateOf("")

    private var hasAsked = false

    /** What was picked and typed before the app was killed. */
    internal fun restore(selected: List<String>, draft: String) {
        selected.forEach(::add)
        if (!isAtLimit) this.draft = draft
    }

    /** The user's next own interest, without what no tag can hold. */
    var draft: String
        get() = typed
        set(value) {
            typed = tidiedTag(value, tagLength)
        }

    /** The step is shown. It asks once, and again only after a failure. */
    fun loadPopular() {
        if (hasAsked) return
        hasAsked = true
        isLoadingPopular = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                popular = offered(reader.read { nexus, _ -> nexus.interestTags(OnboardingPolicy.POPULAR_INTERESTS) })
            } catch (_: NexusException) {
                hasAsked = false
            }
            isLoadingPopular = false
        }
    }

    private fun offered(tags: List<NexusHotTag>): List<String> =
        tags.map { canonicalLabel(it.label) }.filter { it.isNotEmpty() && it !in OnboardingPolicy.RESERVED_INTERESTS }.distinct()

    val isAtLimit: Boolean get() = selected.size >= OnboardingPolicy.MAX_INTERESTS

    fun isSelected(label: String): Boolean = canonicalLabel(label) in selected

    fun toggle(label: String) {
        if (isSelected(label)) remove(label) else add(label)
    }

    /** Adds what is typed, if it can be an interest and there is room, and clears the field whatever came of it. Whether it was added. */
    fun addDraft(): Boolean {
        if (draft.isEmpty()) return false
        val isAdded = add(draft)
        draft = ""
        return isAdded
    }

    fun remove(label: String) {
        selected = selected - canonicalLabel(label)
    }

    private fun add(typed: String): Boolean {
        val label = interest(typed)
        if (label == null || label in selected || isAtLimit) return false
        selected = selected + label
        // The field says that no more fit.
        if (isAtLimit) draft = ""
        return true
    }

    /** [label] as an interest, or null when it cannot be one. */
    internal fun interest(label: String): String? =
        canonicalLabel(label).takeIf { it.isNotEmpty() && storedLabel(it) == it && it !in OnboardingPolicy.RESERVED_INTERESTS }

    val selectedPopularCount: Int get() = selected.count { it in popular }

    /** The user's own. None until the popular ones are known: one of those would show twice. */
    val customTags: List<String> get() = if (isLoadingPopular) emptyList() else selected - popular.toSet()
}
