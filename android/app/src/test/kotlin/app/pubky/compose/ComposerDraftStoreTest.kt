package app.pubky.compose

import app.pubky.session.PUBKY
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** iOS `ComposerDraftStoreTests`. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerDraftStoreTest {
    @get:Rule
    val disk = TemporaryFolder()
    private val directory get() = disk.root.resolve("composer-drafts")
    private val answered = nexusPost("P", FRIEND, "asked", replies = 2, original = nexusPost("Q", FRIEND, "quoted"))
    private val draft = ComposerDraft(ComposerDraft.Target.Post, " Olá \n👍", listOf("a", "b"), "c")

    private fun TestScope.store() = ComposerDraftStore(directory, UnconfinedTestDispatcher(testScheduler))

    @Test
    fun aDraftIsReadBackWithTheWholePostItIsFor() = runTest {
        for (target in listOf(ComposerDraft.Target.Post, ComposerDraft.Target.Reply(answered), ComposerDraft.Target.Repost(answered))) {
            store().write(PUBKY, draft.copy(target = target))
            assertEquals(draft.copy(target = target), store().read(PUBKY))
        }
        assertEquals("one draft", listOf("$PUBKY.json"), directory.list()?.toList())
    }

    @Test
    fun anArticleKeepsItsTitleAlsoAnEmptyOne() = runTest {
        for (title in listOf("Title \"1\"", "")) {
            store().write(PUBKY, draft.copy(articleTitle = title))
            assertEquals(draft.copy(articleTitle = title), store().read(PUBKY))
        }
    }

    @Test
    fun aDraftOfTheVersionWithoutArticlesStillOpens() = runTest {
        directory.mkdirs()
        directory.resolve("$PUBKY.json").writeText("""{"pubky":"$PUBKY","text":" Olá \n👍","tags":["a","b"],"tagDraft":"c"}""")
        assertEquals(draft, store().read(PUBKY))
    }

    @Test
    fun aFieldAddedByALaterBuildIsIgnoredAlsoInThePostItIsFor() = runTest {
        val reply = draft.copy(target = ComposerDraft.Target.Reply(answered))
        store().write(PUBKY, reply)
        val file = directory.resolve("$PUBKY.json")
        file.writeText(file.readText().replaceFirst("{", "{\"later\":[1],").replaceFirst("\"parent\":{", "\"parent\":{\"later\":{},"))
        assertEquals(reply, store().read(PUBKY))
    }

    /** The file says nothing of a kind this build does not know, so the text stays and what it was for is lost. */
    @Test
    fun aDraftForWhatOnlyALaterBuildKnowsOpensAsAPost() = runTest {
        store().write(PUBKY, draft)
        val file = directory.resolve("$PUBKY.json")
        file.writeText(file.readText().replaceFirst("{", "{\"laterTarget\":{\"id\":\"a\"},"))
        assertEquals(draft, store().read(PUBKY))
    }

    @Test
    fun eachAccountHasItsOwn() = runTest {
        store().write(PUBKY, draft)
        store().write("another", draft.copy(text = "other"))
        assertEquals(draft, store().read(PUBKY))
        store().remove(PUBKY)
        assertNull(store().read(PUBKY))
        assertEquals("other", store().read("another")?.text)
        store().removeAll()
        assertEquals(0, directory.list()?.size)
    }

    @Test
    fun aDamagedOrForeignDraftIsNoneAndCanBeReplaced() = runTest {
        store().write("another", draft.copy(target = ComposerDraft.Target.Reply(answered)))
        val file = directory.resolve("$PUBKY.json")
        val foreign = directory.resolve("another.json").readText()
        val own = foreign.replaceFirst("another", PUBKY)
        file.writeText(own)
        assertTrue(store().read(PUBKY)?.target is ComposerDraft.Target.Reply)
        val damaged = listOf(
            foreign, "", "{", "[]", "{}", own.dropLast(9),
            own.replaceFirst("\"parent\":{", "\"parent\":{\"post\":1,\"was\":{"),
            """{"pubky":"$PUBKY","text":1,"tags":[],"tagDraft":""}""",
            """{"pubky":"$PUBKY","text":"a","tags":"b","tagDraft":""}""",
        )
        for (text in damaged) {
            file.writeText(text)
            assertNull(text, store().read(PUBKY))
        }
        store().write(PUBKY, draft)
        assertEquals(draft, store().read(PUBKY))
    }

    @Test
    fun itHasContentWhenSomethingIsWorthKeeping() {
        val empty = ComposerDraft(ComposerDraft.Target.Reply(answered), " \n", listOf(" "), "\t")
        assertFalse(empty.hasContent)
        for (filled in listOf(empty.copy(text = "a"), empty.copy(tags = listOf("a")), empty.copy(tagDraft = "a"), empty.copy(articleTitle = "a"))) assertTrue(filled.hasContent)
    }

    @Test
    fun nothingOfItIsPrinted() {
        val printed = listOf(draft.copy(articleTitle = "headline"), draft.copy(target = ComposerDraft.Target.Reply(answered)).target, ComposerDraft.Target.Repost(answered)).joinToString()
        for (text in listOf("Olá", "headline", "asked", "quoted", FRIEND)) assertFalse(text, text in printed)
    }
}
