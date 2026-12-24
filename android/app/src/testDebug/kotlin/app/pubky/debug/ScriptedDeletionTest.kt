package app.pubky.debug

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import app.pubky.collections.CollectionObjects
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.OwnPosts
import app.pubky.nexus.CrateRulesV1MediaNames
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** "Delete Account" over [ScriptedWrites], which has no account to sign out. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScriptedDeletionTest {
    @get:Rule
    val disk = TemporaryFolder()

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aWriteThatWaitedForTheDeletionIsNotStoredAfterIt() = runTest {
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
        val composers = writes.composers(ComposerDraftStore(disk.newFolder(), dispatcher), scope, objects = CollectionObjects())
            .composers(reader, OwnPosts(reader, writes.login), writes.login)
        val curation = checkNotNull(composers.collections)
        val deletion = checkNotNull(composers.accountDeletion)
        val post = repository.fetchPost(SyntheticNexus.ADA.id, SyntheticNexus.compositeId(SyntheticNexus.ADA, 1).substringAfter(':'), reader.viewer)
        val held = CompletableDeferred<Unit>().also { writes.held = it }
        deletion.open()
        deletion.delete()
        runCurrent()
        assertEquals("it has begun", 1, writes.deleted.size)

        curation.sheetOpened(post)
        curation.newName.setTextAndPlaceCursorAtEnd("Too late")
        assertTrue(curation.createWith(post))
        runCurrent()
        held.complete(Unit)
        advanceUntilIdle()
        assertFalse(deletion.isOpen || curation.isCreating)
        assertNull(writes.profileJson)
        assertEquals(emptyList<Pair<String, String>>(), writes.sent.toList())
        scope.cancel()
    }
}
