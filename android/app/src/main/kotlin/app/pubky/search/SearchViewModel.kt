package app.pubky.search

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.pubky.compose.ComposeRules
import app.pubky.home.HomeTimelineViewModel
import app.pubky.home.LoadPhase
import app.pubky.home.MentionNames
import app.pubky.home.ScrollAnchor
import app.pubky.nexus.FeedFilter
import app.pubky.nexus.FeedKind
import app.pubky.nexus.FeedReach
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.TimelinePost
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/** What was found for a text. */
@Immutable
class SearchResults(
    val query: String,
    val tags: List<String> = emptyList(),
    val people: List<NexusUserDetails> = emptyList(),
    val posts: List<TimelinePost> = emptyList(),
)

/** What Search shows beside its field and the recent searches. Never what was searched for in [toString]. */
@Immutable
data class SearchState(
    /** For the last text whose search has ended; null while there is none, and with tags chosen. */
    val results: SearchResults? = null,
    val isSearching: Boolean = false,
    /** All of the last search failed: whatever the reason, as no answer, as on iOS. */
    val error: NexusException? = null,
    /** Offered while nothing is searched for. */
    val hotTags: List<String> = emptyList(),
    /** The chips in the field. With any, Search shows what carries all of them. */
    val tags: List<String> = emptyList(),
    /** Labels that start with what is typed next to the chips. */
    val suggestions: List<String> = emptyList(),
    /** Of [tagPeople] and [tagCollections]: they arrive together, and one that failed is empty, as on iOS. */
    val tagPhase: LoadPhase = LoadPhase.Idle,
    val tagPeople: List<NexusUserDetails> = emptyList(),
    val tagCollections: List<TimelinePost> = emptyList(),
    /** The posts with all of [tags], a list that pages as any other. */
    val tagPosts: HomeTimelineViewModel? = null,
) {
    val isTagMode: Boolean get() = tags.isNotEmpty()

    override fun toString(): String = "SearchState(<redacted>)"
}

/**
 * Search: the iPhone app's `SearchModel`. A text is searched for as it is typed, 300 ms after the last letter, or at once with the
 * keyboard's search key: in tags, people and posts. A `#word`, or a tag that is tapped, becomes a chip in the field, and then
 * people, collections and posts with every chosen tag are shown.
 *
 * Only the newest search answers: each one, and each change of the text or the tags, ends the search before it ([stop], [loadTags]), so an
 * answer or failure that comes late changes nothing.
 *
 * One holder belongs to one account ([reader]), whose end shows and stores nothing more. Saved state has the text, the tags and the row at the
 * top, with whose they are; never what was found, which is asked for again.
 */
class SearchViewModel(
    private val reader: NexusReader,
    private val savedState: SavedStateHandle,
    private val recentSearches: RecentSearches,
    /** What it opens with, when another screen's tag opened it. It is not remembered as a search, as on web. */
    initialTag: String? = null,
) : ViewModel() {
    /** What is typed. State of the composition's own, so that the field never shows an older text than was typed. */
    var field by mutableStateOf(TextFieldValue())
        private set

    private val mutableState = MutableStateFlow(SearchState())
    val state: StateFlow<SearchState> = mutableState.asStateFlow()

    val recent: StateFlow<List<String>> = recentSearches.terms

    val mentionNames = MentionNames(reader, viewModelScope)

    /** The row to return to after process death, once what it is in has loaded; null when there is none, or it was used. */
    var restoredAnchor: ScrollAnchor? = null
        private set

    private var searchJob: Job? = null
    private var tagsJob: Job? = null
    private var hotTagsJob: Job? = null

    /** The text a search was started for, until typing supersedes it: a space after it asks for nothing new. */
    private var searchedText: String? = null

    /** Whether the text and tags it started with still have to be asked for. */
    private var startsWithSearch: Boolean

    init {
        if (savedState.get<String>(KEY_VIEWER) == reader.viewer) {
            val text = savedState.get<String>(KEY_TEXT).orEmpty()
            field = TextFieldValue(text, TextRange(text.length))
            mutableState.update { it.copy(tags = savedState.get<ArrayList<String>>(KEY_TAGS).orEmpty()) }
            restoredAnchor = savedState.get<String>(KEY_ROW)?.let { ScrollAnchor(it, savedState.get<Int>(KEY_OFFSET) ?: 0) }
        } else {
            initialTag?.let(::searchLabel)?.takeIf { it.isNotEmpty() }?.let { label -> mutableState.update { it.copy(tags = listOf(label)) } }
        }
        startsWithSearch = typed.isNotEmpty() || state.value.isTagMode
    }

    private val typed: String get() = this.field.text.trim()

    /** Whether nothing is typed or chosen: the screen offers what was searched for before, and hot tags. */
    val isEmpty: Boolean get() = typed.isEmpty() && !state.value.isTagMode

    fun onAppear() {
        viewModelScope.launch { recentSearches.load() }
        loadHotTags()
        if (!startsWithSearch) return
        startsWithSearch = false
        if (state.value.isTagMode) loadTags()
        val text = typed
        if (text.isNotEmpty()) searchJob = viewModelScope.launch { if (state.value.isTagMode) suggest(text) else search(text) }
    }

    private fun loadHotTags() {
        if (state.value.hotTags.isNotEmpty() || hotTagsJob?.isActive == true) return
        hotTagsJob = viewModelScope.launch {
            val tags = try {
                val cached = reader.read { repository, _ -> repository.cachedSearchHotTags(reader.viewer) }
                (cached as? LocalFirstRead.Fresh)?.value ?: reader.read { repository, epoch -> repository.fetchSearchHotTags(reader.viewer, epoch) }
            } catch (_: NexusException) {
                // Nothing is offered, and it is asked for again the next time Search shows.
                return@launch
            }
            mutableState.update { state -> state.copy(hotTags = tags.map { it.label }) }
        }
    }

    // Typing

    /** The field has changed: its text, or only the cursor in it. */
    fun type(value: TextFieldValue) {
        val isTyped = value.text != field.text
        field = value
        if (isTyped) textChanged()
    }

    private fun textChanged() {
        save()
        val text = typed
        if (text.isNotEmpty() && text == searchedText) return
        stop()
        if (text.isEmpty()) {
            mutableState.update { it.copy(results = null, suggestions = emptyList(), error = null) }
            return
        }
        searchJob = viewModelScope.launch {
            delay(DEBOUNCE)
            if (state.value.isTagMode) suggest(text) else search(text)
        }
    }

    /** Ends the search that is waiting or out. Everything runs on the main thread, so it changes nothing from here on. */
    private fun stop() {
        searchJob?.cancel()
        searchedText = null
        mutableState.update { it.copy(isSearching = false) }
    }

    /** The keyboard's search key: with tags chosen, or after a `#`, the text becomes a tag; else it is searched for at once. */
    fun submit() {
        val text = typed
        if (text.isEmpty()) return
        if (state.value.isTagMode || text.startsWith("#")) {
            addTag(text)
        } else {
            remember(text)
            searchNow(text)
        }
    }

    /** Asks again after a search that failed. */
    fun retry() {
        val text = typed
        if (text.isNotEmpty()) searchNow(text)
    }

    private fun searchNow(text: String) {
        stop()
        searchJob = viewModelScope.launch { search(text) }
    }

    private suspend fun search(text: String) {
        searchedText = text
        mutableState.update { it.copy(isSearching = true, error = null) }
        val prefix = text.removePrefix("#")
        val label = searchLabel(prefix)
        val (tags, people, posts) = coroutineScope {
            val tags = async { lookUp { repository, _ -> if (label.isEmpty()) emptyList() else repository.searchTags(label) } }
            val people = async { lookUp { repository, epoch -> if (prefix.isBlank()) emptyList() else repository.searchUsersByName(prefix, reader.viewer, epoch) } }
            val posts = async { lookUp { repository, epoch -> repository.searchPosts(text, reader.viewer, epoch) } }
            Triple(tags.await(), people.await(), posts.await())
        }
        currentCoroutineContext().ensureActive()
        val errors = listOfNotNull(tags.error, people.error, posts.error)
        if (errors.any { it is NexusException.Cancelled }) {
            // The login has ended: nothing was found, and nothing failed.
            mutableState.update { it.copy(isSearching = false) }
            return
        }
        // One that failed is empty, as on iOS; it is only told when all three did.
        val results = SearchResults(text, tags.found, people.found, posts.found)
        mutableState.update { it.copy(results = results, isSearching = false, error = if (errors.size == 3) NexusException.Network(errors.first()) else null) }
    }

    private class Lookup<T>(val found: List<T>, val error: NexusException? = null)

    private suspend fun <T> lookUp(ask: suspend (NexusRepository, epoch: Long) -> List<T>): Lookup<T> = try {
        Lookup(reader.read(ask))
    } catch (error: NexusException) {
        Lookup(emptyList(), error)
    }

    private suspend fun suggest(text: String) {
        val label = searchLabel(text.removePrefix("#"))
        val found = if (label.isEmpty()) emptyList() else lookUp { repository, _ -> repository.searchTags(label) }.found
        currentCoroutineContext().ensureActive()
        mutableState.update { state -> state.copy(suggestions = found.filterNot { it in state.tags }) }
    }

    // Tags

    /** Chooses the tag [raw], with or without its `#`, and empties the field. */
    fun addTag(raw: String) {
        val label = searchLabel(raw.replace("#", ""))
        if (label.isEmpty()) return
        stop()
        field = TextFieldValue()
        val isNew = label !in state.value.tags
        mutableState.update { it.copy(results = null, error = null, suggestions = emptyList(), tags = if (isNew) it.tags + label else it.tags) }
        save()
        if (!isNew) return
        remember("#$label")
        loadTags()
    }

    fun removeTag(label: String) {
        mutableState.update { it.copy(tags = it.tags - label) }
        if (state.value.isTagMode) loadTags() else leaveTags()
        save()
    }

    /** The "x" of the field: the text and the tags go. */
    fun clear() {
        field = TextFieldValue()
        leaveTags()
        textChanged()
    }

    private fun leaveTags() {
        endTags()
        mutableState.update {
            it.copy(tags = emptyList(), suggestions = emptyList(), tagPhase = LoadPhase.Idle, tagPeople = emptyList(), tagCollections = emptyList(), tagPosts = null)
        }
    }

    /** What the tags chosen before are still waiting for is neither shown nor told as a failure. */
    private fun endTags() {
        tagsJob?.cancel()
        state.value.tagPosts?.viewModelScope?.cancel()
    }

    private fun loadTags() {
        endTags()
        val tags = state.value.tags
        val filter = FeedFilter(reach = FeedReach.ALL, tags = tags)
        // Where the reader was is a row of this screen's list, which saves it.
        val posts = HomeTimelineViewModel(reader, savedState = null, filter)
        posts.onAppear()
        mutableState.update { it.copy(tagPhase = LoadPhase.Loading, tagPeople = emptyList(), tagCollections = emptyList(), tagPosts = posts) }
        tagsJob = viewModelScope.launch {
            val (people, collections) = coroutineScope {
                val people = async { lookUp { repository, epoch -> repository.searchUsersByTags(tags, reader.viewer, epoch) } }
                val collections = async { lookUp { repository, epoch -> repository.fetchTimeline(filter.copy(kind = FeedKind.COLLECTIONS), reader.viewer, epoch).posts } }
                people.await() to collections.await()
            }
            currentCoroutineContext().ensureActive()
            if (people.error is NexusException.Cancelled || collections.error is NexusException.Cancelled) {
                mutableState.update { it.copy(tagPhase = LoadPhase.Idle) }
                return@launch
            }
            mutableState.update { it.copy(tagPhase = LoadPhase.Loaded, tagPeople = people.found, tagCollections = collections.found) }
        }
    }

    // Recent searches

    /** Someone found for the text was opened: the search was worth remembering. */
    fun onPersonOpened() {
        state.value.results?.let { remember(it.query) }
    }

    /** Searches for [term] again: a tag becomes a chip, a text goes into the field. */
    fun recall(term: String) {
        if (term.startsWith("#")) {
            addTag(term)
        } else {
            field = TextFieldValue(term, TextRange(term.length))
            save()
            submit()
        }
    }

    fun clearRecent() = keep { recentSearches.clear() }

    private fun remember(term: String) = keep { recentSearches.remember(term) }

    /** Finishes also when the screen closes meanwhile. */
    private fun keep(change: suspend () -> Unit) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { change() } }
    }

    // Saved state

    fun onScrolled(anchor: ScrollAnchor) {
        if (restoredAnchor == null) save(anchor)
    }

    fun consumeRestoredAnchor() {
        restoredAnchor = null
    }

    private fun save(anchor: ScrollAnchor? = null) {
        if (anchor == null) restoredAnchor = null
        savedState[KEY_VIEWER] = reader.viewer
        savedState[KEY_TEXT] = field.text
        savedState[KEY_TAGS] = ArrayList(state.value.tags)
        savedState[KEY_ROW] = anchor?.postId
        savedState[KEY_OFFSET] = anchor?.offset
    }

    override fun onCleared() {
        // It is in no store of its own to be cleared by.
        state.value.tagPosts?.viewModelScope?.cancel()
    }

    companion object {
        /** How long typing pauses before a search starts. */
        val DEBOUNCE = 300.milliseconds

        private const val KEY_VIEWER = "search.viewer"
        private const val KEY_TEXT = "search.text"
        private const val KEY_TAGS = "search.tags"
        private const val KEY_ROW = "search.row"
        private const val KEY_OFFSET = "search.offset"

        fun factory(reader: NexusReader, recentSearches: RecentSearches, initialTag: String?): ViewModelProvider.Factory =
            viewModelFactory { initializer { SearchViewModel(reader, createSavedStateHandle(), recentSearches, initialTag) } }
    }
}

/**
 * [label] as tags are stored, by the crate's `sanitize_tag_label`: trimmed, and its ASCII letters in lower case. Unlike
 * [app.pubky.rustadapter.SocialObjects.tagLabel] it refuses nothing, as on iOS: the start of a label need not be one.
 */
internal fun searchLabel(label: String): String =
    ComposeRules.trimmed(label).map { if (it in 'A'..'Z') it + ('a' - 'A') else it }.joinToString("")
