package app.pubky.rustadapter.contract

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.rustadapter.CollectionValue
import app.pubky.rustadapter.FeedConfigValue
import app.pubky.rustadapter.InvalidObjectException
import app.pubky.rustadapter.PostFile
import app.pubky.rustadapter.PostVersion
import app.pubky.rustadapter.ProfileLinkValue
import app.pubky.rustadapter.ProfileValue
import app.pubky.rustadapter.RustSocialObjects
import app.pubky.rustadapter.contract.ContractFixtures.AUTHOR
import app.pubky.rustadapter.contract.ContractFixtures.EMBED
import app.pubky.rustadapter.contract.ContractFixtures.MEDIA
import app.pubky.rustadapter.contract.ContractFixtures.OTHER
import app.pubky.rustadapter.contract.ContractFixtures.OTHER_MEDIA
import app.pubky.rustadapter.contract.ContractFixtures.PARENT
import app.pubky.rustadapter.contract.ContractFixtures.mintedAbove
import app.pubky.rustadapter.contract.ContractFixtures.mintedNow
import app.pubky.rustadapter.ffi.v1ValidationLimitsJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64

/** [RustSocialObjects], the app's way to the crate's builders: each argument arrives where it belongs, and so does each answer. */
@RunWith(AndroidJUnit4::class)
class SocialObjectsContractTest {
    private val objects = RustSocialObjects

    private fun post(content: String, parent: String? = null, embed: String? = null): PostVersion =
        mintedNow({ listOf(it.id, it.editId) }) { objects.createPost(AUTHOR, content, "note", parent, embed) }

    private fun assertInvalid(what: String, build: () -> Any?) {
        try {
            build()
        } catch (_: InvalidObjectException) {
            return
        }
        fail("$what was built")
    }

    @Test
    fun aPostNamesItsParentAndItsEmbed() {
        val post = post("  Olá 👋\n", PARENT, EMBED)
        assertEquals("""{"content":"Olá 👋","kind":"note","parent":"$PARENT","embed":"$EMBED","attachments":[]}""", post.json)
        assertEquals("pubky://$AUTHOR/pub/social/v1/posts/${post.id}", post.url)
        assertEquals(post.url, objects.postUrl(AUTHOR, post.id))
        assertEquals("${post.url}/${post.id}.json", post.versionUrl)
        assertEquals(post.id, post.editId)
        assertFalse("its text is not printed", "Olá" in post.toString())
    }

    @Test
    fun aPlainRepostNeedsNoTextAndAnyOtherPostDoes() {
        assertEquals("""{"content":"","kind":"note","parent":null,"embed":"$EMBED","attachments":[]}""", post(" ", embed = EMBED).json)
        assertInvalid("an empty post") { objects.createPost(AUTHOR, " ", "note", null, null) }
    }

    @Test
    fun aPostNamesItsFilesInOrderAndThenNeedsNoText() {
        val files = listOf(PostFile(OTHER_MEDIA, "b.bin"), PostFile(MEDIA, "a.png"))
        val stored = mintedNow({ listOf(it.id, it.editId) }) { objects.createPost(AUTHOR, "", "image", null, null, files) }.json
        val attachments = files.joinToString(",") { """{"uri":"${it.url}","name":"${it.name}"}""" }
        assertEquals("""{"content":"","kind":"image","parent":null,"embed":null,"attachments":[$attachments]}""", stored)
        assertInvalid("a post of eleven files") { objects.createPost(AUTHOR, "", "file", null, null, List(11) { files[0] }) }
        assertFalse("no file is printed", "a.png" in files.toString())
    }

    @Test
    fun whatTheCrateRefusesIsInvalid() {
        assertInvalid("text that is not Unicode") { objects.createPost(AUTHOR, "a\uD800b", "note", null, null) }
        assertInvalid("a kind there is not") { objects.createPost(AUTHOR, "a", "short", null, null) }
        assertInvalid("a post of nobody's") { objects.createPost("nobody", "a", "note", null, null) }
        assertInvalid("a long post") { objects.createPost(AUTHOR, "👍".repeat(2_001), "note", null, null) }
        assertInvalid("an edit of no post") { objects.editPost(AUTHOR, "0035Q4D3H1SF0", "0035Q4D3H1SF0", "{", "a") }
    }

    @Test
    fun anEditChangesTheTextAlone() {
        val created = post("Caption")
        fun stored(content: String) =
            """{"content":"$content","kind":"image","parent":"$PARENT","embed":"$EMBED","attachments":[{"uri":"$MEDIA","alt":"é"}],"client_ext":[1]}"""
        val edited = mintedAbove(created.editId, { it.editId }) {
            objects.editPost(AUTHOR, created.id, created.editId, stored("Caption"), " Edited ")
        }
        assertEquals(stored("Edited"), edited.json)
        assertEquals(created.id, edited.id)
        assertEquals(created.url, edited.url)
        assertEquals("${created.url}/${edited.editId}.json", edited.versionUrl)
    }

    @Test
    fun anArticleHasItsTitleItsBodyAsTypedAndItsCoverInOneEnvelope() {
        fun article(cover: String?) = mintedNow({ listOf(it.id, it.editId) }) { objects.createArticle(AUTHOR, " Olá ", " Body\n", cover) }
        fun stored(cover: String) =
            """{"content":"{\"title\":\"Olá\",\"body\":\" Body\\n\"$cover}","kind":"article","parent":null,"embed":null,"attachments":[]}"""
        val article = article(MEDIA)
        assertEquals(stored(""",\"cover_image\":\"$MEDIA\""""), article.json)
        assertEquals("${article.url}/${article.id}.json", article.versionUrl)
        assertEquals(stored(""), article(null).json)
        assertInvalid("an article without a title") { objects.createArticle(AUTHOR, " ", "Body", null) }
        assertInvalid("a long title") { objects.createArticle(AUTHOR, "a".repeat(101), "Body", null) }
        assertInvalid("a long body") { objects.createArticle(AUTHOR, "Title", "👍".repeat(50_001), null) }
        assertInvalid("a cover that is no address") { objects.createArticle(AUTHOR, "Title", "Body", "cover") }
    }

    @Test
    fun anArticlesEditKeepsWhatTheCrateDoesNotKnowAndTakesTheCoverItIsGiven() {
        val created = objects.createArticle(AUTHOR, "Title", "Body", MEDIA)
        fun stored(title: String, body: String, cover: String) = """{"content":"{\"title\":\"$title\",\"body\":\"$body\"$cover,\"later\":[1]}",""" +
            """"kind":"article","parent":null,"embed":null,"attachments":[{"uri":"$MEDIA","alt":"é"}],"client_ext":[1]}"""
        val cover = """,\"cover_image\":\"$OTHER_MEDIA\""""
        val before = stored("Title", "Body", cover)
        fun edited(address: String?) = mintedAbove(created.editId, { it.editId }) {
            objects.editArticle(AUTHOR, created.id, created.editId, before, " New ", " Text ", address)
        }
        val edit = edited(OTHER_MEDIA)
        assertEquals(stored("New", " Text ", cover), edit.json)
        assertEquals(created.id to created.url, edit.id to edit.url)
        assertEquals("without one the cover is gone", stored("New", " Text ", ""), edited(null).json)
        fun assertRefused(what: String, json: String) =
            assertInvalid(what) { objects.editArticle(AUTHOR, created.id, created.editId, json, "New", "Text", null) }
        assertRefused("an article of a note", post("Title").json)
        assertRefused("an article without an envelope", """{"content":"words","kind":"article","parent":null,"embed":null,"attachments":[]}""")
        assertInvalid("an article edited as text") { objects.editPost(AUTHOR, created.id, created.editId, before, "words") }
    }

    @Test
    fun aCollectionHasItsMembersInOrderInOneEnvelope() {
        fun collection(value: CollectionValue) = mintedNow({ listOf(it.id, it.editId) }) { objects.createCollection(AUTHOR, value) }
        fun stored(rest: String) = """{"content":"{\"name\":\"Olá\",$rest}","kind":"collection","parent":null,"embed":null,"attachments":[]}"""
        val items = listOf(CollectionValue.Item(PARENT, " why "), CollectionValue.Item(EMBED))
        val full = CollectionValue(" Olá ", " About ", items, MEDIA, "visual")
        val made = collection(full)
        val members = """[{\"uri\":\"$PARENT\",\"note\":\"why\"},{\"uri\":\"$EMBED\"}]"""
        assertEquals(stored("""\"description\":\"About\",\"items\":$members,\"cover_image\":\"$MEDIA\",\"layout\":\"visual\""""), made.json)
        assertEquals("${made.url}/${made.id}.json", made.versionUrl)
        assertEquals(stored("""\"items\":[],\"layout\":\"grid\""""), collection(CollectionValue("Olá", null, emptyList(), null, "grid")).json)
        val synthetic = objects.postUrl(OTHER, "SYNTHETIC0001")
        assertTrue("a synthetic post of the debug build", synthetic in collection(full.copy(items = listOf(CollectionValue.Item(synthetic)))).json)
        assertInvalid("a collection without a name") { objects.createCollection(AUTHOR, full.copy(name = " ")) }
        assertInvalid("a long name") { objects.createCollection(AUTHOR, full.copy(name = "a".repeat(101))) }
        assertInvalid("101 members") { objects.createCollection(AUTHOR, full.copy(items = List(101) { CollectionValue.Item(objects.postUrl(OTHER, "%013d".format(it))) })) }
        assertInvalid("an unknown layout") { objects.createCollection(AUTHOR, full.copy(layout = "wall")) }
        assertFalse("nothing of it is printed", "Olá" in full.toString() || PARENT in full.toString() || PARENT in items.toString())
    }

    @Test
    fun aCollectionsEditKeepsWhatTheCrateDoesNotKnow() {
        val created = objects.createCollection(AUTHOR, CollectionValue("Name", null, emptyList(), null, "grid"))
        val known = """{\"uri\":\"$PARENT\",\"note\":\"why\",\"seen\":1}"""
        fun stored(items: String) = """{"content":"{\"name\":\"Name\",\"items\":[$items],\"cover_image\":\"$MEDIA\",\"layout\":\"list\",\"later\":[1]}",""" +
            """"kind":"collection","parent":null,"embed":null,"attachments":[],"client_ext":[1]}"""
        val value = CollectionValue("Name", null, listOf(CollectionValue.Item(EMBED), CollectionValue.Item(PARENT, "why")), MEDIA, "list")
        val edit = mintedAbove(created.editId, { it.editId }) { objects.editCollection(AUTHOR, created.id, created.editId, stored(known), value) }
        assertEquals(stored("""{\"uri\":\"$EMBED\"},$known"""), edit.json)
        assertEquals(created.id to created.url, edit.id to edit.url)
        assertEquals("${created.url}/${edit.editId}.json", edit.versionUrl)
        assertInvalid("a collection of a note") { objects.editCollection(AUTHOR, created.id, created.editId, post("Name").json, value) }
        assertInvalid("a stored member that is only an address") { objects.editCollection(AUTHOR, created.id, created.editId, stored("""\"$PARENT\""""), value) }
    }

    @Test
    fun aTagIsOneFilePerTargetAndLabel() {
        val tag = objects.createTag(AUTHOR, PARENT, " Pubky ")
        val written = Regex("""\{"uri":"$PARENT","label":"pubky","created_at":[0-9]+\}""")
        assertTrue("another tag than expected", written.matches(tag.json))
        assertTrue(tag.url, Regex("pubky://$AUTHOR/pub/social/v1/tags/[0-9A-Z]{26}\\.json").matches(tag.url))
        assertEquals("written again, it is the same file", tag.url, objects.createTag(AUTHOR, PARENT, "PUBKY").url)
        assertNotEquals(tag.url, objects.createTag(AUTHOR, EMBED, "pubky").url)
        assertInvalid("a label of two words") { objects.createTag(AUTHOR, PARENT, "two words") }
    }

    /** The 0.x ids are the crate's own vectors (`rust/pubky-app-specs-ffi/src/lib.rs`), so a tag that was migrated is found too. */
    @Test
    fun theEndOfATagDeletesItsOldFilesOfEitherSpellingThenTheNewOne() {
        val post = "0035Q4D3H1SF0"
        val old = "pubky://$AUTHOR/pub/pubky.app/tags"
        val written = objects.createTag(AUTHOR, objects.postUrl(OTHER, post), "pubky").url
        assertEquals(
            listOf("$old/8Q3MK6KBDZDWXGH4HD1MY10EC8", "$old/07WQMR6FHXCQZJTGXT7GKYB2F0", written),
            objects.tagDeletion(AUTHOR, OTHER, post, " Pubky "),
        )
        val ofProfile = objects.tagDeletion(AUTHOR, OTHER, null, "pubky")
        assertEquals("$old/NJ8GZAFS556AHAFRM58JRVXCJG", ofProfile.first())
        assertEquals(objects.createTag(AUTHOR, objects.profileUrl(OTHER), "pubky").url, ofProfile.last())
        assertEquals(3, ofProfile.distinct().size)
        assertEquals("pubky://$OTHER/pub/social/v1/profile.json", objects.profileUrl(OTHER))
        assertEquals("a synthetic post of the debug build", 3, objects.tagDeletion(AUTHOR, OTHER, "SYNTHETIC0001", "pubky").size)
        assertInvalid("a label of two words") { objects.tagDeletion(AUTHOR, OTHER, post, "two words") }
        assertInvalid("a profile of nobody's") { objects.tagDeletion(AUTHOR, "nobody", null, "pubky") }
    }

    /** The cases the app's JVM tests rely on, whose stand-in for the crate follows them (`FakeSocialObjects`). */
    @Test
    fun aLabelIsTrimmedAndFoldedOrRefused() {
        for ((label, stored) in listOf(
            " Bitcoin " to "bitcoin",
            "Art" to "art",
            "aÉCOLE" to "aÉcole",
            "a👀" to "a👀",
            "pubky.app" to "pubky.app",
            "c-d" to "c-d",
            "x".repeat(20) to "x".repeat(20),
            "x".repeat(21) to null,
            "two words" to null,
            "a:b" to null,
            "a,b" to null,
            " " to null,
            "a\uD800" to null,
        )) assertEquals(label, stored, objects.tagLabel(label))
    }

    @Test
    fun aFileIsAVersionOfItsOwnPostOnly() {
        val post = "0035Q4D3H1SF0"
        val directory = "pubky://$AUTHOR/pub/social/v1/posts/$post"
        assertEquals("0035Q4D3H1SF2", objects.editId("$directory/0035Q4D3H1SF2.json", post))
        val private = objects.privatePostUrl(AUTHOR, post)
        assertEquals("pubky://$AUTHOR/priv/social/v1/posts/$post", private)
        assertEquals("0035Q4D3H1SF2", objects.editId("$private/0035Q4D3H1SF2.json", post))
        for (url in listOf(directory, "$directory/", "pubky://$AUTHOR/pub/social/v1/posts/0035Q4D3H1SF2/$post.json", MEDIA, "x", "\uD800")) {
            assertNull(url, objects.editId(url, post))
        }
    }

    @Test
    fun aDeletionGoesFromTheOldLayoutThroughTheVersionsOldestFirst() {
        val post = "0035Q4D3H1SF0"
        val next = "0035Q4D3H1SF2"
        val public = "pubky://$AUTHOR/pub/social/v1/posts/$post"
        val private = "pubky://$AUTHOR/priv/social/v1/posts/$post"
        val legacy = "pubky://$AUTHOR/pub/pubky.app/posts/$post"
        assertEquals(
            listOf(legacy, "$public/$post.json", "$private/$post.json", "$public/$next.json"),
            objects.postDeletion(AUTHOR, post, listOf("$public/$next.json", "$public/$post.json"), listOf("$private/$post.json")),
        )
        assertEquals("nothing listed", listOf(legacy), objects.postDeletion(AUTHOR, post, emptyList(), emptyList()))
        assertInvalid("another post's file") {
            objects.postDeletion(AUTHOR, post, listOf("pubky://$AUTHOR/pub/social/v1/posts/$next/$next.json"), emptyList())
        }
        assertInvalid("another user's file") {
            objects.postDeletion(AUTHOR, post, listOf("pubky://$OTHER/pub/social/v1/posts/$post/$post.json"), emptyList())
        }
        assertInvalid("no post") { objects.postDeletion(AUTHOR, "", emptyList(), emptyList()) }
    }

    @Test
    fun aFollowIsOneFilePerPersonAndIsDeletedFromTheOldLayoutFirst() {
        val follow = objects.createFollow(AUTHOR, OTHER)
        val url = "pubky://$AUTHOR/pub/social/v1/follows/$OTHER.json"
        assertEquals(url, follow.url)
        assertTrue("another follow than expected", Regex("""\{"created_at":[0-9]+\}""").matches(follow.json))
        assertEquals(listOf("pubky://$AUTHOR/pub/pubky.app/follows/$OTHER", url), objects.followDeletion(AUTHOR, OTHER))
        assertInvalid("a follow of nobody") { objects.createFollow(AUTHOR, "not-a-pubky") }
        assertInvalid("the end of a follow of nobody") { objects.followDeletion(AUTHOR, "not-a-pubky") }
    }

    @Test
    fun aMuteIsOnePrivateFilePerPersonAndIsDeletedFromTheOldLayoutFirst() {
        val mute = objects.createMute(AUTHOR, OTHER)
        val url = "pubky://$AUTHOR/priv/social/v1/mutes/$OTHER.json"
        assertEquals(url, mute.url)
        assertTrue("another mute than expected", Regex("""\{"created_at":[0-9]+\}""").matches(mute.json))
        assertEquals(listOf("pubky://$AUTHOR/pub/pubky.app/mutes/$OTHER", url), objects.muteDeletion(AUTHOR, OTHER))
        assertInvalid("a mute of nobody") { objects.createMute(AUTHOR, "not-a-pubky") }
        assertInvalid("the end of a mute of nobody") { objects.muteDeletion(AUTHOR, "not-a-pubky") }
    }

    @Test
    fun aBookmarkIsOnePrivateFileThatNamesThePostOrHoldsALongAddress() {
        val bookmark = objects.createBookmark(AUTHOR, PARENT)
        val named = Base64.getUrlEncoder().withoutPadding().encodeToString(PARENT.toByteArray())
        val url = "pubky://$AUTHOR/priv/social/v1/bookmarks/$named.json"
        assertEquals(url, bookmark.url)
        assertTrue("another bookmark than expected", Regex("""\{"created_at":[0-9]+\}""").matches(bookmark.json))
        assertEquals("nothing of the old layout, which was public", listOf(url), objects.bookmarkDeletion(AUTHOR, PARENT))
        assertEquals("its name is enough", PARENT, objects.bookmarkTarget(named))
        assertNull(objects.bookmarkTarget("no name"))

        val address = "https://example.org/" + "a".repeat(400)
        val long = objects.createBookmark(AUTHOR, address)
        val hashed = long.url.substringAfterLast('/').removeSuffix(".json")
        assertTrue("the name is a hash", hashed.startsWith("~"))
        assertEquals(address, objects.bookmarkTarget(hashed, long.json))
        assertNull("a hash alone says nothing", objects.bookmarkTarget(hashed))
        assertFalse("what is saved is not printed", named in bookmark.toString())
        assertInvalid("a bookmark of nothing") { objects.createBookmark(AUTHOR, "not a uri") }
        assertInvalid("the end of a bookmark of nothing") { objects.bookmarkDeletion(AUTHOR, "not a uri") }
    }

    @Test
    fun aSavedFeedIsOnePrivateFilePerConfigAndIsDeletedWithItsPublishedCopy() {
        val config = FeedConfigValue(listOf("pubky", "Bitcoin"), domainTags = null, "all", "columns", "recent", content = null)
        val feed = objects.createFeed(AUTHOR, " Olá ", "activity", config)
        assertEquals("pubky://$AUTHOR/priv/social/v1/feeds/${feed.id}.json", feed.url)
        val filters = """"tags":["bitcoin","pubky"],"reach":"all","layout":"columns","sort":"recent","content":null"""
        val written = Regex(Regex.escape("""{"feed":{$filters},"name":"Olá","icon":"activity","created_at":""") + "[0-9]+" + Regex.escape("}"))
        assertTrue("another feed than expected", written.matches(feed.json))
        assertEquals("another name and icon is the same file", feed.id, objects.createFeed(AUTHOR, "B", "tag", config).id)
        val tagged = objects.createFeed(AUTHOR, "A", "tag", FeedConfigValue(null, listOf("pubky"), "wot", "visual", "popularity", "image"))
        assertNotEquals(feed.id, tagged.id)
        assertTrue("""{"tags":null,"domain_tags":["pubky"],"reach":"wot","layout":"visual","sort":"popularity","content":"image"}""" in tagged.json)
        assertEquals(listOf("pubky://$AUTHOR/pub/social/v1/feeds/${feed.id}.json", feed.url), objects.feedDeletion(AUTHOR, feed.id))
        assertInvalid("a feed of an empty list") { objects.createFeed(AUTHOR, "A", "tag", config.copy(tags = emptyList())) }
        assertInvalid("a feed of six tags") { objects.createFeed(AUTHOR, "A", "tag", config.copy(tags = List(6) { "t$it" })) }
        assertInvalid("a reach there is not") { objects.createFeed(AUTHOR, "A", "tag", config.copy(reach = "everyone")) }
        assertInvalid("a layout there is not") { objects.createFeed(AUTHOR, "A", "tag", config.copy(layout = "mosaic")) }
        assertInvalid("a content there is not") { objects.createFeed(AUTHOR, "A", "tag", config.copy(content = "hologram")) }
        assertInvalid("a content in another case") { objects.createFeed(AUTHOR, "A", "tag", config.copy(content = "IMAGE")) }
        // By UTF-16 unit it would be the other way round.
        val sorted = objects.createFeed(AUTHOR, "A", "tag", config.copy(tags = listOf("\uD83D\uDC4D", "\uFF61")))
        assertTrue("sorted by code point", "\"tags\":[\"\uFF61\",\"\uD83D\uDC4D\"]" in sorted.json)
        assertInvalid("the end of no feed") { objects.feedDeletion(AUTHOR, "not-a-feed") }
        assertFalse("nothing of it is printed", "Olá" in "$feed" || "pubky" in "$config")
    }

    @Test
    fun aProfileIsWrittenOverTheStoredOneAndKeepsWhatTheAppDoesNotKnow() {
        val image = "pubky://$AUTHOR/pub/pubky.app/files/0035Q4D3H1SF0"
        val stored = """{"name":"Before","bio":"Old","image":"$image","links":[],"status":"away","client_ext":{"a":[1]}}"""
        val value = ProfileValue(" Olá ", bio = " Bio\n", image, listOf(ProfileLinkValue(" Web ", "https://example.com/")), status = "sick")
        val profile = objects.editProfile(AUTHOR, stored, value)
        assertEquals("pubky://$AUTHOR/pub/social/v1/profile.json", profile.url)
        assertEquals(profile.url, objects.profileUrl(AUTHOR))
        val json = """{"name":"Olá","bio":"Bio","image":"$image","links":[{"title":"Web","url":"https://example.com/"}],"status":"sick","client_ext":{"a":[1]}}"""
        assertEquals(json, profile.json)
        assertFalse("nothing of it is printed", "Olá" in "$profile$value${value.links}")

        val emptied = objects.editProfile(AUTHOR, json, ProfileValue("Olá", bio = " ", image = null, links = null, status = null))
        assertEquals("""{"name":"Olá","bio":null,"image":null,"links":null,"status":null,"client_ext":{"a":[1]}}""", emptied.json)
        assertInvalid("a profile over none") { objects.editProfile(AUTHOR, "{", value) }
        assertInvalid("a name too short") { objects.editProfile(AUTHOR, stored, value.copy(name = "ab")) }
        assertInvalid("an empty address for the picture") { objects.editProfile(AUTHOR, stored, value.copy(image = "")) }
        assertInvalid("a status too long") { objects.editProfile(AUTHOR, stored, value.copy(status = "a".repeat(51))) }
    }

    @Test
    fun aFirstProfileIsWrittenOverNoneAndIsTheSameEachTime() {
        val value = ProfileValue(" Olá ", bio = " Bio\n", image = null, listOf(ProfileLinkValue(" Web ", "https://example.com/")), status = null)
        val profile = objects.createProfile(AUTHOR, value)
        assertEquals("pubky://$AUTHOR/pub/social/v1/profile.json", profile.url)
        assertEquals("""{"name":"Olá","bio":"Bio","image":null,"links":[{"title":"Web","url":"https://example.com/"}],"status":null}""", profile.json)
        assertEquals(profile.json, objects.createProfile(AUTHOR, value).json)
        assertInvalid("a name too short") { objects.createProfile(AUTHOR, value.copy(name = "ab")) }
    }

    /** That the limits hold is [ValidationLimitsContractTest]'s. */
    @Test
    fun theLimitsAreTheCrates() = assertEquals(v1ValidationLimitsJson(), objects.validationLimitsJson())
}
