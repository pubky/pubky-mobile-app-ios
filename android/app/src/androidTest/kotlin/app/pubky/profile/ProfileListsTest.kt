package app.pubky.profile

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.home.LocalOpenTag
import app.pubky.home.tagColour
import app.pubky.nexus.NexusCache
import app.pubky.nexus.NexusClient
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusEndpoints
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusRepository
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.NexusUser
import app.pubky.nexus.UserStreamSource
import app.pubky.nexus.V1MediaNames
import app.pubky.social.LocalTagging
import app.pubky.social.OwnTags
import app.pubky.social.SocialWrites
import app.pubky.social.TagTarget
import app.pubky.social.Tagging
import app.pubky.ui.TestTags
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.abs

/** A profile's lists alone, over answers written here: what the synthetic Nexus has no reason to answer. */
@RunWith(AndroidJUnit4::class)
class ProfileListsTest {
    @get:Rule
    val compose = createComposeRule()

    private val directory =
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "profile-lists-${UUID.randomUUID()}")
    private val tags = TestTags.profileList("test")

    @After
    fun deleteCache() {
        directory.deleteRecursively()
    }

    @Test
    fun aListThatFitsTheScreenGoesPastAFullPageOfRepeatsByItself() {
        val asked = mutableListOf<String>()
        val people = UserListViewModel(
            reader { url ->
                val skip = Regex("[?&]skip=(\\d+)").find(url)?.groupValues?.get(1) ?: "0"
                synchronized(asked) { asked += skip }
                // One person in a full page, the same page again, then someone new in a short one.
                if (skip == "20") listOf(user("second")) else List(PAGE) { user("first") }
            },
            UserStreamSource.FOLLOWERS,
            PUBKY,
        )
        compose.setContent { PubkyTheme { UserList(people, tags, "", "") {} } }

        waitFor(TestTags.userCard("second"))
        compose.onNodeWithTag(TestTags.userCard("first")).assertIsDisplayed()
        compose.onNodeWithTag(TestTags.userCard("second")).assertIsDisplayed()
        compose.waitForIdle()
        assertEquals(listOf("0", "10", "20"), synchronized(asked) { asked.toList() })
    }

    @Test
    fun everyTaggerHasATargetOfItsOwnAndTheTagKeepsItsWidth() {
        val label = "a-longer-tag"
        val taggers = (1..5).map { "tagger$it" }
        val tag = """{"label":"$label","taggers":[${taggers.joinToString(",") { "\"$it\"" }}],"taggers_count":12,"relationship":false}"""
        val holder = ProfileTagsViewModel(reader { url -> if ("/tags" in url) listOf(tag) else emptyList() }, PUBKY)
        var width by mutableStateOf(600.dp)
        var fontScale by mutableStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                PubkyTheme { Box(Modifier.requiredWidth(width)) { TaggedList(holder, known(), tags) {} } }
            }
        }
        waitFor(TestTags.tagger(label, taggers.last()))
        for (scale in listOf(1f, 2f)) {
            compose.runOnIdle {
                fontScale = scale
                width = 600.dp
            }
            val wide = bounds(TestTags.profileTagLabel(label))
            assertTargets(label, taggers)
            assertTrue("beside the tag", bounds(TestTags.tagger(label, taggers[0])).left >= wide.right)

            compose.runOnIdle { width = 320.dp }
            val narrow = bounds(TestTags.profileTagLabel(label))
            assertEquals("the tag is not squeezed at font scale $scale", wide.width.value, narrow.width.value, 1f)
            assertTargets(label, taggers)
            assertTrue("under the tag", bounds(TestTags.tagger(label, taggers[0])).top >= narrow.bottom)
            val row = bounds(TestTags.profileTag(label))
            assertTrue("inside the row", taggers.all { bounds(TestTags.tagger(label, it)).right.value <= row.right.value + 0.5f })
        }
    }

    /** As on iOS: the last picture reaches the edge that "+N" and the cards of the other tabs reach. */
    @Test
    fun theLastTaggersPictureEndsAtTheRowsEdge() {
        val label = "tag"
        val taggers = (1..5).map { "tagger$it" }
        val tag = """{"label":"$label","taggers":[${taggers.joinToString(",") { "\"$it\"" }}],"taggers_count":5,"relationship":false}"""
        val holder = ProfileTagsViewModel(reader { url -> if ("/tags" in url) listOf(tag) else emptyList() }, PUBKY)
        compose.setContent { PubkyTheme { Box(Modifier.requiredWidth(400.dp)) { TaggedList(holder, known(), tags) {} } } }
        waitFor(TestTags.tagger(label, taggers.last()))

        assertTargets(label, taggers)
        val last = bounds(TestTags.tagger(label, taggers.last()))
        // The picture is 28 dp wide, in the middle of its target.
        val picture = (last.left.value + last.right.value) / 2 + 14
        assertEquals(bounds(TestTags.profileTag(label)).right.value, picture, 0.5f)
    }

    /** Under a tag too long to stand beside, at 320 dp, in both directions, with "+N" after the pictures and without. */
    @Test
    fun peopleUnderALongTagStillEndAtTheRowsEdge() {
        val taggers = (1..5).map { "tagger$it" }
        val labels = mapOf("a-rather-long-tag" to 5, "another-rather-long-tag" to 12)
        val answer = labels.map { (label, count) ->
            """{"label":"$label","taggers":[${taggers.joinToString(",") { "\"$it\"" }}],"taggers_count":$count,"relationship":false}"""
        }
        val holder = ProfileTagsViewModel(reader { url -> if ("/tags" in url) answer else emptyList() }, PUBKY)
        var direction by mutableStateOf(LayoutDirection.Ltr)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                PubkyTheme { Box(Modifier.requiredWidth(320.dp)) { TaggedList(holder, known(), tags) {} } }
            }
        }
        for (at in LayoutDirection.entries) {
            compose.runOnIdle { direction = at }
            // How far a node's end is inside the row's.
            fun inside(row: DpRect, node: DpRect): Float =
                if (at == LayoutDirection.Ltr) (row.right - node.right).value else (node.left - row.left).value
            for ((label, count) in labels) {
                waitFor(TestTags.tagger(label, taggers.last()))
                assertTargets(label, taggers)
                val row = bounds(TestTags.profileTag(label))
                val last = bounds(TestTags.tagger(label, taggers.last()))
                assertTrue("$at: under the tag", last.top >= bounds(TestTags.profileTagLabel(label)).bottom)
                // A picture ends 10 dp before its target does.
                val end = if (count > 5) inside(row, bounds(TestTags.moreTaggers(label))) else inside(row, last) + 10
                assertEquals("$at: $label", 0f, end, 0.6f)
            }
        }
    }

    /** At 320 dp and twice the text size, for a tag that is a label and for one the viewer can add or remove. */
    @Test
    fun theSearchButtonBesideALongTagKeepsItsTarget() {
        val label = "wide-mowing-machines"
        val tag = """{"label":"$label","taggers":["tagger1"],"taggers_count":1,"relationship":false}"""
        val reader = reader { url -> if ("/tags" in url) listOf(tag) else emptyList() }
        val holder = ProfileTagsViewModel(reader, PUBKY)
        val scope = CoroutineScope(Job())
        val toggled = Tagging(OwnTags(reader), reader, NoWrites, scope) { it }
        var tagging by mutableStateOf<Tagging?>(null)
        val opened = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
                LocalTagging provides tagging,
                LocalOpenTag provides { opened += it },
            ) {
                PubkyTheme { Box(Modifier.requiredWidth(320.dp)) { TaggedList(holder, known(), tags) {} } }
            }
        }
        waitFor(TestTags.profileSearchTag(label))
        for (writer in listOf(null, toggled)) {
            compose.runOnIdle { tagging = writer }
            val kind = if (writer == null) "a label" else "a chip"
            val row = bounds(TestTags.profileTag(label))
            val chip = bounds(TestTags.profileTagLabel(label))
            val button = bounds(TestTags.profileSearchTag(label))
            assertTrue("$kind: $button", button.width.value >= 47.5f && button.height.value >= 47.5f)
            assertTrue("$kind: $button in $row", button.right.value <= row.right.value + 0.5f)
            assertTrue("$kind: $chip beside $button", chip.right.value <= button.left.value + 0.5f)
            assertTrue("$kind takes the rest: $chip", chip.width.value >= 150f)
        }
        compose.onNodeWithTag(TestTags.profileSearchTag(label)).performClick()
        compose.runOnIdle { assertEquals(listOf(label), opened) }
        scope.cancel()
    }

    @Test
    fun aFailedFirstPageOfTagsSaysSoAndItsRetryLoadsThem() {
        var failing = true
        val holder = ProfileTagsViewModel(
            reader {
                if (failing) throw IOException("no route to host")
                listOf("""{"label":"late","taggers":[],"taggers_count":0,"relationship":false}""")
            },
            PUBKY,
        )
        compose.setContent { PubkyTheme { TaggedList(holder, known(), tags) {} } }
        waitFor(tags.error)
        assertTrue(compose.onAllNodesWithTag(tags.empty).fetchSemanticsNodes().isEmpty())

        failing = false
        compose.onNodeWithTag(tags.retry).performClick()
        waitFor(TestTags.profileTag("late"))
    }

    /** As Nexus says it now, by who applied it, and as its older answers did. Both in the way the chips of a post and a profile have it. */
    @Test
    fun aTagTheViewerGaveAPersonIsMarkedInAListOfPeople() {
        val people = UserListViewModel(
            reader {
                listOf(
                    user("first", tag("mine", "someone", "viewer"), tag("theirs", "someone")),
                    user("second", """{"label":"older","taggers":[],"taggers_count":3,"relationship":true}"""),
                )
            },
            UserStreamSource.FOLLOWERS,
            PUBKY,
        )
        val opened = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalOpenTag provides { opened += it }) { PubkyTheme { UserList(people, tags, "", "") {} } }
        }
        waitFor(TestTags.userCard("second"))
        for ((label, isOwn) in mapOf("mine" to true, "theirs" to false, "older" to true)) {
            val chip = compose.onNodeWithTag(TestTags.tagChip(label)).assertIsDisplayed()
            val said = chip.fetchSemanticsNode().config
            assertEquals(label, if (isOwn) true else null, said.getOrNull(SemanticsProperties.Selected))
            assertEquals(label, Role.Button, said[SemanticsProperties.Role])
            assertEquals("$label has the border", isOwn, hasBorder(chip, tagColour(label)))
        }
        compose.onNodeWithTag(TestTags.tagChip("mine")).performClick()
        compose.runOnIdle { assertEquals("it still opens the tag", listOf("mine"), opened) }
    }

    // Helpers

    /** Whether [colour] itself is drawn above the letters of [chip], where the label's ground is a darker shade of it. */
    private fun hasBorder(chip: SemanticsNodeInteraction, colour: Color): Boolean {
        val pixels = chip.captureToImage().toPixelMap()
        // The label is 32 dp high in the middle of 48, and its letters begin 6 dp in.
        val above = with(compose.density) { 12.dp.toPx() }.toInt()
        return (0 until above).any { y ->
            val drawn = pixels[pixels.width / 2, y]
            maxOf(abs(drawn.red - colour.red), abs(drawn.green - colour.green), abs(drawn.blue - colour.blue)) < 0.1f
        }
    }

    private fun tag(label: String, vararg taggers: String): String =
        """{"label":"$label","taggers":[${taggers.joinToString(",") { "\"$it\"" }}],"taggers_count":${taggers.size}}"""

    private fun assertTargets(label: String, taggers: List<String>) {
        val targets = taggers.map { bounds(TestTags.tagger(label, it)) }
        for (target in targets) {
            assertTrue("$target", target.width.value >= 47.5f && target.height.value >= 47.5f)
        }
        targets.forEachIndexed { index, one ->
            for (other in targets.drop(index + 1)) {
                val apart = one.right.value <= other.left.value + 0.5f || other.right.value <= one.left.value + 0.5f ||
                    one.bottom.value <= other.top.value + 0.5f || other.bottom.value <= one.top.value + 0.5f
                assertTrue("$one and $other", apart)
            }
        }
    }

    private fun bounds(tag: String): DpRect = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun waitFor(tag: String) =
        compose.waitUntil(timeoutMillis = 10_000L) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    /** A user Nexus knows, whose view carries no tags. */
    private fun known(): NexusUser = NexusClient.json.decodeFromString(NexusUser.serializer(), user(PUBKY))

    private fun user(id: String, vararg tags: String): String =
        """{"details":{"id":"$id","name":"Someone","indexed_at":0},""" +
            """"counts":{"tagged":0,"tags":0,"unique_tags":0,"posts":0,"replies":0,"collections":0,"following":0,""" +
            """"followers":0,"friends":0},"tags":[${tags.joinToString(",")}],"relationship":{"following":false,"followed_by":false}}"""

    /** Reads whose answers are the entries [answer] gives for a request's address. */
    private fun reader(answer: (url: String) -> List<String>): NexusReader {
        val transport = NexusTransport { NexusHttpResponse(200, answer(it.url).joinToString(",", "[", "]").encodeToByteArray()) }
        val noMedia = object : V1MediaNames {
            override fun filename(uri: String): String? = null

            override fun mediaType(filename: String): String = "application/octet-stream"
        }
        val endpoints = NexusEndpoints(NexusConfiguration("https://nexus.invalid", "https://nexus.invalid/static"))
        return NexusReader("viewer", NexusRepository(NexusClient(transport), endpoints, noMedia, NexusCache(directory)))
    }

    private object NoWrites : SocialWrites {
        override suspend fun follow(pubky: String) = Unit

        override suspend fun unfollow(pubky: String) = Unit

        override suspend fun tag(target: TagTarget, label: String) = Unit

        override suspend fun untag(target: TagTarget, label: String) = Unit
    }

    private companion object {
        const val PUBKY = "someone"
        const val PAGE = 10
    }
}
