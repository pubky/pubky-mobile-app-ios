package app.pubky.collections

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.SavedStateHandle
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.OwnPosts
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticNexus
import app.pubky.home.LoadPhase
import app.pubky.home.link
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.post.PostDetailViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The page of a collection Nexus has never heard of, over what `OwnCollectionJourneyTest` runs on: the synthetic Nexus and [ScriptedWrites]. */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnCollectionPageTest {
    @get:Rule
    val disk = TemporaryFolder()

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aCollectionJustMadeAndChangedOpensWithThePostThatWasPutBack() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val repository = NexusRepository(
            NexusClient(SyntheticNexus(latencyMillis = 0), dispatcher),
            NexusEndpoints(SyntheticNexus.CONFIGURATION),
            CrateRulesV1MediaNames,
            NexusCache(disk.newFolder(), ioDispatcher = dispatcher),
        )
        val writes = ScriptedWrites(latencyMillis = 0)
        val reader = NexusReader(writes.login.owner, repository)
        val own = OwnPosts(reader, writes.login)
        val composers = writes.composers(ComposerDraftStore(disk.newFolder(), dispatcher), scope, objects = CollectionObjects()).composers(reader, own, writes.login)
        val curation = checkNotNull(composers.collections)
        val post = repository.fetchPost(SyntheticNexus.ADA.id, SyntheticNexus.compositeId(SyntheticNexus.ADA, 1).substringAfter(':'), reader.viewer)

        curation.sheetOpened(post)
        curation.newName.setTextAndPlaceCursorAtEnd("My own list")
        assertTrue(curation.createWith(post))
        advanceUntilIdle()
        val made = curation.collections.first { curation.canDelete(it) && it.details.kind == "collection" && own.collections.contains(post, it) }
        repeat(2) {
            curation.toggle(post, made)
            advanceUntilIdle()
        }
        assertEquals("made, taken out of and put back into", 3, writes.sent.size)

        // As its route makes it: from the viewer's own copy, as Home has none.
        val seed = checkNotNull(own.published.post(made.id))
        val page = PostDetailViewModel(reader, made.link, SavedStateHandle(), seed, reading = dispatcher, seedIsLocal = true)
        page.onAppear()
        advanceUntilIdle()

        val loaded = page.state.value
        assertEquals(LoadPhase.Loaded, loaded.itemsPhase)
        val shown = own.deleted.visible(own.collections.items(checkNotNull(loaded.post), loaded.items, kept = null))
        assertEquals(listOf(post.id), shown.map { it.id })
        scope.cancel()
    }
}
