package app.pubky.feeds

import app.pubky.R
import app.pubky.compose.ComposeLimits
import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.WriteException
import app.pubky.feeds.FeedForm.TagProblem
import app.pubky.rustadapter.FeedConfigValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** iOS's `CustomFeedFormModelTests`, and the rules of its `CustomFeedWritesTests`. */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedFormTest {
    private val crate = FakeSocialObjects()
    private val rules = FeedRules(ComposeLimits.from(crate.validationLimitsJson()))

    private val store = object : SavedFeedsStore {
        override val limits = ComposeLimits.from(crate.validationLimitsJson())
        override val isCurrent = true
        override suspend fun list() = emptyList<CustomFeed>()
        override fun storedLabel(label: String) = crate.tagLabel(label)
        override suspend fun save(draft: FeedDraft, old: CustomFeed?) = error("the form does not call it")
        override suspend fun delete(feed: CustomFeed) = error("the form does not call it")
    }
    private val written = mutableListOf<FeedDraft>()
    private val removed = mutableListOf<CustomFeed>()
    private var fails = false

    private fun TestScope.form(feed: CustomFeed? = null) = FeedForm(
        feed, store, this,
        write = { if (fails) throw WriteException.TryAgain() else written += it },
        remove = { if (fails) throw WriteException.TryAgain() else removed += it },
    )

    private fun stored(
        name: String = "Stored",
        icon: String? = "pickaxe",
        tags: List<String>? = listOf("mining"),
        domainTags: List<String>? = null,
        reach: String = "all",
        layout: String = "columns",
        sort: String = "recent",
        content: String? = null,
    ) = CustomFeed("FEEDX", name, icon, CustomFeedConfig(tags, domainTags, reach, layout, sort, content), createdAt = 1)

    private val FeedForm.values get() = listOf(reach, sort, layout, content)

    @Test
    fun aSaveNeedsANameAndATag() = runTest {
        val form = form()
        assertEquals(listOf("all", "recent", "columns", null), form.values)
        assertFalse(form.canSave)
        form.name = " \n "
        assertTrue(form.add("pubky"))
        assertFalse("a blank name", form.canSave)
        form.name = " Pubky "
        assertTrue(form.canSave)
        form.removeTag("pubky")
        assertFalse("no tag", form.canSave)
        form.save()
        form.delete()
        runCurrent()
        assertEquals("neither sent, nor is there anything to delete", 0, written.size + removed.size)

        val tagged = form(stored(tags = null, domainTags = listOf("pubky"), reach = "wot"))
        assertTrue("profile tags are enough", tagged.canSave)
        tagged.pickReach("all")
        assertFalse(tagged.canSave)
    }

    @Test
    fun anEditStartsFromWhatIsStored() = runTest {
        val form = form(stored())
        assertEquals("Stored" to listOf("mining"), form.name to form.tags)
        assertEquals(listOf(R.string.filter_reach_all, R.string.filter_content_all), listOf(form.reachOption, form.contentOption).map { it?.title })
        assertTrue(form.canSave)

        val tagged = form(stored(domainTags = listOf("pubky"), reach = "wot"))
        assertTrue(tagged.isTaggedAs)
        assertNull(tagged.reachOption)
        assertEquals(listOf("pubky"), tagged.domainTags)
        val network = form(stored(reach = "wot"))
        assertFalse(network.isTaggedAs)
        assertEquals(R.string.filter_reach_network, network.reachOption?.title)

        // What the menus do not have: said, and for a sort or a layout the default.
        assertNull(form(stored(reach = "followers")).reachOption)
        assertNull(form(stored(content = "hologram")).contentOption)
        assertEquals(R.string.filter_content_posts, form(stored(content = "short")).contentOption?.title)
        assertEquals(listOf("all", "recent", "columns", null), form(stored(sort = "weird", layout = "")).values)
    }

    @Test
    fun aKnownContentIsShownAndWrittenAsTheSpecsSpellIt() = runTest {
        for ((raw, canonical) in mapOf("IMAGE" to "image", "Short" to "note", "LONG" to "article")) {
            val form = form(stored(content = raw))
            assertEquals(raw, canonical, form.contentOption?.value)
            form.save()
            runCurrent()
            assertEquals(raw, canonical, written.last().content)
            assertEquals(raw, canonical, rules.configOf(FeedDraft(content = raw)).content)
        }
        assertEquals("a picture for the Visual layout too", "image", form(stored(layout = "visual", content = "IMAGE")).content)
    }

    @Test
    fun aContentThatIsNotKnownStaysAsItWasStored() = runTest {
        val form = form(stored(content = "Hologram"))
        assertNull(form.contentOption)
        form.save()
        runCurrent()
        assertEquals("Hologram", written.single().content)
        assertEquals("Hologram", rules.configOf(written.single()).content)
    }

    @Test
    fun anotherReachDropsTheProfileTags() = runTest {
        val form = form(stored(domainTags = listOf("pubky"), reach = "wot"))
        form.pickReach("wot")
        assertFalse("also My network", form.isTaggedAs)
        assertEquals(emptyList<String>(), form.domainTags)
        assertEquals(listOf("wot", "following", "friends", "me", "all"), FeedForm.REACHES.map { it.value })
    }

    @Test
    fun theVisualLayoutShowsAllPicturesOrVideos() = runTest {
        val form = form()
        assertEquals(listOf("all", "note", "article", "collection", "image", "video", "link", "file"), form.contents.map { it.value })
        form.pickContent("note")
        form.pickLayout("visual")
        assertEquals(listOf("all", "image", "video"), form.contents.map { it.value })
        assertNull("posts it cannot show", form.content)
        form.pickContent("image")
        form.pickLayout("list")
        form.pickLayout("visual")
        assertEquals("image", form.content)
        form.pickContent("all")
        assertNull(form.content)
        assertNull("a stored pair the form cannot show", form(stored(layout = "visual", content = "short")).content)
    }

    @Test
    fun tagsAreAsTheSpecsStoreThemOnceEachAndNoMoreThanFive() = runTest {
        val form = form()
        assertTrue(form.add("  Bitcoin "))
        assertTrue("a repeat only empties the field", form.add("BITCOIN"))
        assertEquals(listOf("bitcoin") to "", form.tags to form.tagDraft)

        assertFalse(form.add("two words"))
        assertEquals("two words" to TagProblem.INVALID, form.tagDraft to form.tagProblem)
        assertTrue("nothing to add", form.add(" "))

        for (tag in listOf("a", "b", "c", "d")) assertTrue(form.add(tag))
        assertNull(form.tagProblem)
        assertFalse(form.canAddTag)
        assertFalse(form.add("sixth"))
        assertEquals(TagProblem.TOO_MANY, form.tagProblem)
        form.removeTag("a")
        assertNull(form.tagProblem)
        assertEquals(listOf("bitcoin", "b", "c", "d"), form.tags)
        assertTrue(form.canAddTag)
    }

    @Test
    fun aSaveWritesWhatChangedAndKeepsTheRest() = runTest {
        val form = form(stored(tags = listOf("mining"), domainTags = listOf("pubky"), reach = "wot"))
        form.name = "New"
        form.pickSort("popularity")
        form.pickLayout("cards")
        form.pickContent("image")
        form.save()
        runCurrent()
        assertEquals(FeedDraft("New", "pickaxe", listOf("mining"), listOf("pubky"), "wot", "popularity", "cards", "image"), written.single())
        // A reach set elsewhere survives an unrelated edit, and a feed from before there were icons gets the default one.
        form(stored(reach = "followers", icon = null)).save()
        runCurrent()
        assertEquals("followers" to "activity", written.last().let { it.reach to it.icon })
    }

    @Test
    fun aFailureIsSaidAndTheNextTryTakesItAway() = runTest {
        fails = true
        val edit = form(stored())
        edit.save()
        runCurrent()
        assertEquals(R.string.feed_update_failed, edit.error)
        edit.delete()
        assertNull("while it is tried", edit.error)
        runCurrent()
        assertEquals(R.string.feed_delete_failed, edit.error)
        val new = form()
        new.name = "New"
        new.add("new")
        new.save()
        runCurrent()
        assertEquals(R.string.feed_create_failed, new.error)
        assertEquals(listOf("New", listOf("new"), false), listOf(new.name, new.tags, new.isWorking))
        fails = false
        new.save()
        edit.delete()
        runCurrent()
        assertNull(new.error)
        assertEquals(1 to 1, written.size to removed.size)
    }

    // The rules

    @Test
    fun whatIsWrittenIsNormalizedAsOnTheWeb() {
        val messy = FeedDraft(tags = listOf(" Bitcoin ", "bitcoin", "", "PUBKY", "  "), domainTags = listOf("Zed", "alpha", "ALPHA", " "), reach = "wot", content = "long")
        assertEquals(FeedConfigValue(listOf("bitcoin", "pubky"), listOf("alpha", "zed"), "wot", "columns", "recent", "article"), rules.configOf(messy))
        assertEquals("none is null, never empty", FeedConfigValue(null, null, "all", "columns", "recent", null), rules.configOf(FeedDraft()))

        for (icon in listOf("", "   ", "Bad Icon", "-house", "a--b", "pick_axe", "a".repeat(51))) assertEquals(icon, "activity", rules.iconOf(icon))
        assertEquals("circle-play", rules.iconOf(" Circle-Play "))
        assertEquals("one this app does not have", "a".repeat(50), rules.iconOf("a".repeat(50)))
    }

    @Test
    fun aFeedHasATagAndNoMoreThanFiveOfAKindAndProfileTagsOnlyWhereTheReachTakesThem() {
        val six = List(6) { "tag$it" }
        val profile = FeedDraft(domainTags = listOf("pubky"))
        assertFalse(rules.admits(FeedDraft()))
        assertFalse("tags that normalize away", rules.admits(FeedDraft(tags = listOf("  ", ""))))
        assertFalse(rules.admits(FeedDraft(tags = six)))
        assertFalse(rules.admits(FeedDraft(domainTags = six, reach = "wot")))
        assertTrue("five without the repeats", rules.admits(FeedDraft(tags = six.drop(1) + "TAG1")))
        for (reach in listOf("wot", "following", "friends", "me")) assertTrue(reach, rules.admits(profile.copy(reach = reach)))
        for (reach in listOf("all", "followers")) assertFalse(reach, rules.admits(profile.copy(reach = reach)))
    }
}
