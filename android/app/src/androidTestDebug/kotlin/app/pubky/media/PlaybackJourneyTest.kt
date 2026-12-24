package app.pubky.media

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.AppContainer
import app.pubky.R
import app.pubky.compose.ComposerDraftStore
import app.pubky.compose.Composers
import app.pubky.debug.ScriptedWrites
import app.pubky.debug.SyntheticFile
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.SyntheticPictures
import app.pubky.debug.syntheticHomeFeed
import app.pubky.home.PostCard
import app.pubky.navigation.PubkyApp
import app.pubky.nexus.NexusConfiguration
import app.pubky.nexus.NexusPost
import app.pubky.nexus.NexusPostCounts
import app.pubky.nexus.NexusPostDetails
import app.pubky.nexus.NexusPostRelationships
import app.pubky.nexus.TimelinePost
import app.pubky.pictures.LocalPictures
import app.pubky.pictures.PictureUrls
import app.pubky.posttext.PostLink
import app.pubky.ui.NARROW_WITH_LARGE_TEXT
import app.pubky.ui.TestTags
import app.pubky.ui.assertTextsAreWhole
import app.pubky.ui.assertTouchable
import app.pubky.ui.theme.PubkyTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Videos and audio played by the real player from the synthetic Nexus's clip and tone, four seconds each (`SyntheticMedia`; no
 * network). The rules by themselves are `MediaPlaybackTest`'s. Whether anything is heard is not checked.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackJourneyTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "playback-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(
        latencyMillis = 0,
        script = SyntheticNexus.Script(newPostsPerRefresh = 0, failOlderPages = emptySet(), failReplyPages = emptySet()),
    )
    private val writes = ScriptedWrites(latencyMillis = 0)

    /** Set before the first screen: Home then has its "+". */
    private var composers: Composers.Factory? = null
    private val container by lazy { AppContainer(syntheticHomeFeed(cacheRoot, nexus, login = writes.login, composers = composers)) }
    private val opened = mutableListOf<PostLink.Post>()
    private lateinit var scenario: ActivityScenario<ComponentActivity>

    private val film = files(42).single()
    private val otherFilm = files(28).first { it.extension == "mp4" }
    private val song = files(30).first { it.isLegacy }

    @Before
    fun launch() {
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
    }

    @After
    fun cleanUp() {
        scenario.close()
        cacheRoot.deleteRecursively()
    }

    @Test
    fun aVideoPlaysInItsCardToItsEndAndNothingIsRequestedBefore() {
        showCard(film)
        waitFor { exists(TestTags.mediaPlay(film.uri)) }
        assertEquals("nothing before Play", emptyList<String>(), requests())
        node(TestTags.mediaPlay(film.uri)).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()

        waitFor { progress(film) > 0.1f }
        assertTrue(isPlaying())
        assertEquals(listOf(mainPath(film)), requests().distinct())
        node(TestTags.mediaPause(film.uri)).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        waitFor { !isPlaying() }
        val paused = progress(film)
        assertTrue("$paused", paused > 0.1f && paused < 1f)

        // On the video itself, on its controls, and a jump: none of them opens the post.
        node(TestTags.media(film.uri)).performTouchInput { click(topCenter + Offset(0f, 20f)) }
        onMain { checkNotNull(node(TestTags.mediaSeek(film.uri)).fetchSemanticsNode().config[SemanticsActions.SetProgress].action)(0.75f) }
        waitFor { progress(film) in 0.7f..0.8f }
        node(TestTags.mediaPlay(film.uri)).performClick()
        waitFor { !isPlaying() && progress(film) == 0f }
        assertTrue(exists(TestTags.mediaPlay(film.uri)))
        assertFalse("its length is still known", isDisabled(TestTags.mediaSeek(film.uri)))
        assertEquals(emptyList<PostLink.Post>(), opened)

        // And again, from the start.
        node(TestTags.mediaPlay(film.uri)).performClick()
        waitFor { progress(film) in 0.05f..0.6f }
        assertTrue(isPlaying())
    }

    @Test
    fun anAudioFilePlaysAndPausesAndStartingAnotherPausesIt() {
        showCard(film, song)
        node(TestTags.mediaPlay(song.uri)).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        waitFor { exists(TestTags.mediaPause(song.uri)) && mainPath(song) in requests() }
        node(TestTags.mediaPause(song.uri)).performClick()
        waitFor { exists(TestTags.mediaPlay(song.uri)) && !isPlaying() }

        node(TestTags.mediaPlay(song.uri)).performClick()
        waitFor { exists(TestTags.mediaPause(song.uri)) }
        node(TestTags.mediaPlay(film.uri)).performClick()
        waitFor { exists(TestTags.mediaPause(film.uri)) && exists(TestTags.mediaPlay(song.uri)) }
        waitFor { progress(film) > 0f }

        node(TestTags.mediaPlay(song.uri)).performClick()
        waitFor { exists(TestTags.mediaPause(song.uri)) && exists(TestTags.mediaPlay(film.uri)) }
        // To its end, by itself.
        waitFor { exists(TestTags.mediaPlay(song.uri)) }
        assertFalse(isPlaying())
        assertEquals(emptyList<PostLink.Post>(), opened)
    }

    /** What TalkBack is offered, which finds one item in the whole card. */
    @Test
    fun theCardsActionsPlayPauseAndJump() {
        showCard(film, song)
        fun named(label: Int, file: SyntheticFile) = context.getString(label, file.name)
        fun act(label: Int, file: SyntheticFile) {
            val action = actions().single { it.label == named(label, file) }
            onMain { action.action() }
            compose.waitForIdle()
        }
        assertEquals(listOf(named(R.string.media_play_video, film), named(R.string.media_play, song)), actions().map { it.label })
        act(R.string.media_play_video, film)
        waitFor { progress(film) > 0f }
        val whilePlaying = listOf(
            named(R.string.media_pause, film),
            named(R.string.media_play, song),
            named(R.string.media_a11y_forward, film),
            named(R.string.media_a11y_back, film),
        )
        assertEquals(whilePlaying, actions().map { it.label })
        act(R.string.media_pause, film)
        waitFor { !isPlaying() && progress(film) > 0f }
        act(R.string.media_a11y_back, film)
        waitFor { progress(film) == 0f }
        act(R.string.media_play, song)
        waitFor { exists(TestTags.mediaPause(song.uri)) }
        act(R.string.media_pause, song)
        waitFor { !isPlaying() }
    }

    @Test
    fun theBackgroundPausesAndComingBackStaysPaused() {
        showCard(film)
        node(TestTags.mediaPlay(film.uri)).performClick()
        waitFor { progress(film) > 0.1f }
        scenario.moveToState(Lifecycle.State.CREATED)
        assertFalse("nothing plays in the background", isPlaying())
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor { exists(TestTags.mediaPlay(film.uri)) }
        val paused = progress(film)
        assertTrue("where it was", paused > 0.1f)
        Thread.sleep(500)
        assertFalse(isPlaying())
        assertEquals(paused, progress(film), 0.01f)
    }

    /** What a rotation does, and a restore after process death: the activity is built from its saved state. */
    @Test
    fun aRebuiltActivityIsPausedAndPlaysOnFromWhereItWas() {
        showCard(film)
        node(TestTags.mediaPlay(film.uri)).performClick()
        waitFor { progress(film) > 0.5f }
        scenario.recreate()
        assertFalse(isPlaying())
        showCard(film)
        waitFor { exists(TestTags.mediaPlay(film.uri)) }
        assertFalse("no player until Play", exists(TestTags.mediaSeek(film.uri)))
        assertFalse(isPlaying())

        node(TestTags.mediaPlay(film.uri)).performClick()
        waitFor { isPlaying() && progress(film) > 0f }
        assertTrue("${progress(film)}", progress(film) >= 0.45f)
    }

    @Test
    fun aFileThatIsBrokenOrRefusedSaysSoAndIsTriedAgainOnlyByPlay() {
        showCard(film, song)
        nexus.media.corrupt += mainPath(film)
        nexus.media.failing += mainPath(song)
        for (file in listOf(film, song)) {
            node(TestTags.mediaPlay(file.uri)).performClick()
            waitFor { exists(TestTags.mediaFailed(file.uri)) }
            assertTrue(exists(TestTags.mediaPlay(file.uri)))
            assertFalse(isPlaying())
            assertTrue(said().any { context.getString(R.string.media_a11y_failed, file.name) in it })
        }
        val asked = requests()
        assertEquals("a refusal is not asked again", 1, asked.count { it == mainPath(song) })
        Thread.sleep(1_500)
        assertEquals("nothing tries by itself", asked, requests())

        nexus.media.corrupt.clear()
        node(TestTags.mediaPlay(film.uri)).performClick()
        waitFor { progress(film) > 0f }
        assertFalse(exists(TestTags.mediaFailed(film.uri)))
    }

    /** A tile keeps its shape, so what does not fit in it scrolls. */
    @Test
    fun onANarrowPhoneAtTwiceTheTextSizeAFailureIsWholeAndPlayInReach() {
        nexus.media.corrupt += listOf(mainPath(film), mainPath(otherFilm))
        nexus.media.failing += mainPath(song)
        var shown by mutableStateOf(listOf(film, song))
        show {
            DeviceConfigurationOverride(NARROW_WITH_LARGE_TEXT) {
                Column(Modifier.verticalScroll(rememberScrollState())) { key(shown) { Card(*shown.toTypedArray()) } }
            }
        }
        fun assertFailuresAreWhole() {
            for (file in shown) {
                node(TestTags.media(file.uri)).performScrollTo()
                node(TestTags.mediaPlay(file.uri)).performScrollTo().assertIsDisplayed().assertTouchable().performClick()
                waitFor { exists(TestTags.mediaFailed(file.uri)) }
                node(TestTags.media(file.uri)).performScrollTo()
                node(TestTags.mediaFailed(file.uri)).performScrollTo().assertIsDisplayed()
                assertEquals(1, compose.assertTextsAreWhole(TestTags.mediaFailed(file.uri)))
                node(TestTags.mediaPlay(file.uri)).performScrollTo().assertIsDisplayed().assertTouchable()
            }
        }
        assertFailuresAreWhole()
        // Beside each other, each in half the width.
        onMain { shown = listOf(otherFilm, film) }
        compose.waitForIdle()
        assertFailuresAreWhole()
    }

    @Test
    fun anotherAppTakingTheSoundPauses() {
        showCard(film)
        node(TestTags.mediaPlay(film.uri)).performClick()
        waitFor { progress(film) > 0.1f }
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val taken = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setOnAudioFocusChangeListener {}.build()
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(taken))
        try {
            waitFor { exists(TestTags.mediaPlay(film.uri)) && !isPlaying() }
        } finally {
            manager.abandonAudioFocusRequest(taken)
        }
        // Its end would have put it back at the start.
        val paused = progress(film)
        assertTrue("$paused", paused > 0.1f && paused < 1f)
        Thread.sleep(500)
        assertFalse("and does not go on by itself", isPlaying())
        assertEquals(paused, progress(film), 0.01f)
    }

    /** A chunked answer that breaks off each time. Media3 takes such a file for a live stream, and would start it over for ever. */
    @Test
    fun aFileOfUnknownLengthThatKeepsBreakingOffFails() =
        assertThatBreakingOffOnceItIsHeardFails("tone") { answer(200).addHeader("Transfer-Encoding", "chunked") }

    /** As over HTTP/2, where the status is all an answer must have. The name then says what the file is. */
    @Test
    fun aFileThatComesWithoutAnyHeaderAndBreaksOffFails() =
        assertThatBreakingOffOnceItIsHeardFails("tone.mp3") { Response.Builder().protocol(Protocol.HTTP_2).code(200).message("") }

    private fun assertThatBreakingOffOnceItIsHeardFails(name: String, answer: () -> Response.Builder) {
        val answers = AtomicInteger()
        val isHeard = CountDownLatch(1)
        val playback = playing(name) { _ ->
            answers.incrementAndGet()
            val half = bareTone.copyOf(bareTone.size / 2)
            answer().body(CutOff(half, length = -1) { isHeard.await(20, TimeUnit.SECONDS) })
        }
        // One that breaks off before it could start fails without a sound.
        waitFor { onMain { playback.position > 0 } }
        isHeard.countDown()
        waitFor { onMain { playback.hasFailed } }
        onMain {
            assertTrue(playback.engine == null && !playback.isPlaying)
            assertTrue("what had arrived was played: ${playback.position}", playback.position > 500)
        }
        assertEquals("it was not started over", 1, answers.get())
    }

    /** Before the start of the file has been read, when Media3 gives its duration as 0, and after that. */
    @Test
    fun aFileOfUnknownLengthThatBreaksOffBeforeItCouldStartFails() {
        for (size in listOf(LESS_THAN_A_FRAME, bareTone.size / 2)) {
            val answers = AtomicInteger()
            val playback = playing { _ ->
                answers.incrementAndGet()
                answer(200).addHeader("Transfer-Encoding", "chunked").body(CutOff(bareTone.copyOf(size), length = -1))
            }
            waitFor { onMain { playback.hasFailed } }
            onMain { assertTrue(playback.engine == null && !playback.isPlaying) }
            assertEquals("after $size bytes it was not started over", 1, answers.get())
        }
    }

    /** Media3 goes on counting the bytes of the first try, while a try without an answer tells no length. */
    @Test
    fun aFileOfKnownLengthThatBreaksOffAtItsStartIsAskedForAgainWhileNoAnswerComes() {
        val requests = AtomicInteger()
        val playback = playing { request ->
            when (requests.incrementAndGet()) {
                1 -> toneFrom(firstByte(request), atMost = LESS_THAN_A_FRAME)
                2, 3 -> throw IOException("no connection")
                else -> toneFrom(firstByte(request))
            }
        }
        waitFor { onMain { !playback.isPlaying } }
        onMain { assertFalse(playback.hasFailed) }
        assertEquals(4, requests.get())
        onMain { playback.release() }
    }

    /** The length an earlier answer told still holds after a second answer that tells none and breaks off too. */
    @Test
    fun aFileWhoseLengthOnlyTheFirstAnswerTellsIsAskedForAgain() {
        val starts = Collections.synchronizedList(mutableListOf<Int>())
        val playback = playing { request ->
            val from = firstByte(request)
            starts += from
            when (starts.size) {
                1 -> toneFrom(from, atMost = LESS_THAN_A_FRAME)
                2 -> answer(206).addHeader("Transfer-Encoding", "chunked")
                    .body(CutOff(bareTone.copyOfRange(from, from + LESS_THAN_A_FRAME), length = -1))
                else -> toneFrom(from)
            }
        }
        waitFor { onMain { !playback.isPlaying } }
        onMain { assertFalse(playback.hasFailed) }
        // Media3 takes nothing as read before it has a whole frame, so each request is for the start.
        assertEquals(listOf(0, 0, 0), synchronized(starts) { starts.toList() })
        onMain { playback.release() }
    }

    /** More breaks than there are retries in a row: each part that arrives starts the count again. */
    @Test
    fun aFileOfKnownLengthGoesOnFromWhereItBrokeOffToItsEnd() {
        // Whole frames: it goes on from the last one it has read.
        val part = bareTone.size / 6
        assertEquals(0, bareTone.size % 6 + part % 36)
        val starts = Collections.synchronizedList(mutableListOf<Int>())
        val playback = playing { request ->
            starts += firstByte(request)
            toneFrom(firstByte(request), atMost = part)
        }
        waitFor { onMain { !playback.isPlaying } }
        onMain { assertFalse(playback.hasFailed) }
        assertEquals(List(6) { it * part }, synchronized(starts) { starts.toList() })
        onMain { playback.release() }
    }

    /** Back at the start, the player has nothing left of the file, and must not fetch it for a play that may never come. */
    @Test
    fun afterItsEndAFileIsRequestedAgainOnlyByPlay() {
        val starts = LinkedBlockingQueue<Int>()
        val gate = Any()
        val playback = playing { request ->
            starts += firstByte(request)
            synchronized(gate) { toneFrom(firstByte(request)) }
        }
        fun assertNothingIsRequested() {
            assertFalse("it waits for nothing", onMain { playback.isWaiting })
            assertNull(starts.poll(2, TimeUnit.SECONDS))
        }
        fun waitForTheEnd() {
            waitFor { onMain { !playback.isPlaying } }
            onMain {
                assertFalse(playback.hasFailed)
                assertEquals(0L, playback.position)
            }
            assertNothingIsRequested()
        }
        /** The first request of this play is held until it was seen where the play starts. */
        fun playFrom(position: Long) {
            synchronized(gate) {
                onMain { playback.play() }
                assertEquals("the file is read from its first byte", 0, starts.poll(20, TimeUnit.SECONDS))
                onMain {
                    assertTrue(playback.isPlaying)
                    assertEquals(position, playback.position)
                }
            }
            waitFor { onMain { playback.position > position } }
        }
        assertEquals(0, starts.poll(20, TimeUnit.SECONDS))
        waitForTheEnd()
        playFrom(0)
        waitForTheEnd()

        // A jump needs the length, which is still known, and moves the position alone.
        onMain { playback.seekTo(1_000) }
        assertEquals(1_000L, onMain { playback.position })
        assertNothingIsRequested()
        playFrom(1_000)
        onMain { playback.release() }
    }

    @Test
    fun theSliderWorksWhenAFilePausedBeforeItWasReadyArrives() {
        showCard(film)
        whileNoFileArrives {
            node(TestTags.mediaPlay(film.uri)).performClick()
            node(TestTags.mediaPause(film.uri)).performClick()
            compose.waitForIdle()
            assertTrue("its length is not known", isDisabled(TestTags.mediaSeek(film.uri)))
        }
        waitFor { !isDisabled(TestTags.mediaSeek(film.uri)) }
        assertFalse(isPlaying())
    }

    /** A card taller than its list, whose last file is started by the card's action. */
    @Test
    fun whatIsStartedOutOfSightIsScrolledToOrLetGo() {
        val list = LazyListState()
        var isHeld by mutableStateOf(true)
        show {
            // A scroll that gives way to no other: the one to the file is interrupted at once.
            if (isHeld) LaunchedEffect(Unit) { list.scroll(MutatePriority.PreventUserInput) { awaitCancellation() } }
            LazyColumn(Modifier.height(200.dp), list) { item { Card(film, song) } }
        }
        fun isInSight() = !node(TestTags.media(song.uri)).fetchSemanticsNode().boundsInWindow.isEmpty
        fun play() {
            val action = actions().single { it.label == context.getString(R.string.media_play, song.name) }
            onMain {
                action.action()
                assertTrue(checkNotNull(container.pictures(context)).players.coordinator.isPlaying)
            }
        }
        whileNoFileArrives {
            assertFalse(isInSight())
            play()
            waitFor { !isPlaying() }
            assertFalse(isInSight())

            onMain { isHeld = false }
            compose.waitForIdle()
            play()
            waitFor { isInSight() }
            compose.waitForIdle()
            assertTrue(isPlaying())
        }
    }

    /** In a long post on its own screen the item stays while the video in it is out of sight. */
    @Test
    fun whatIsScrolledOutOfSightInACardThatStaysIsLetGo() {
        show {
            Column(Modifier.testTag(PAGE).verticalScroll(rememberScrollState())) {
                Card(film)
                Spacer(Modifier.height(3_000.dp))
            }
        }
        node(TestTags.mediaPlay(film.uri)).performClick()
        waitFor { progress(film) > 0f }
        node(PAGE).performTouchInput { swipeUp() }
        waitFor { !isPlaying() && !exists(TestTags.mediaSeek(film.uri)) }
    }

    @Test
    fun homeRequestsNoVideoAndScrollingAwayLetsOneGo() {
        show { PubkyApp(container) }
        val post = SyntheticNexus.compositeId(author(42), 42)
        scrollTo(post)
        assertEquals("they scrolled past", emptyList<String>(), requests())
        whileNoFileArrives {
            node(TestTags.mediaPlay(film.uri)).performClick()
            waitFor { isPlaying() }
            compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(nexus.compositeIds.first())
            waitFor { !isPlaying() && !exists(TestTags.postCard(post)) }
        }
        scrollTo(post)
        assertTrue(exists(TestTags.mediaPlay(film.uri)))
        assertFalse("no player", exists(TestTags.mediaSeek(film.uri)))

        // Leaving the screen, too.
        whileNoFileArrives {
            node(TestTags.mediaPlay(film.uri)).performClick()
            waitFor { isPlaying() }
            compose.onNodeWithTag(TestTags.TAB_SEARCH).performClick()
            waitFor { !isPlaying() }
        }
    }

    @Test
    fun aVideoPlaysOnItsPageOfTheViewerAndTurningThePageLetsItGo() {
        show { PubkyApp(container) }
        val post = SyntheticNexus.compositeId(author(28), 28)
        val picture = files(28).first { it.extension == "png" }
        scrollTo(post)
        node(TestTags.mediaPlay(otherFilm.uri)).performClick()
        waitFor { progress(otherFilm) > 0f }
        node(TestTags.media(picture.uri)).performClick()
        waitFor { exists(TestTags.MEDIA_VIEWER) && !isPlaying() }
        assertTrue("paused on the way, not at its end", progress(otherFilm) > 0f)

        node(TestTags.MEDIA_VIEWER).performTouchInput { swipeRight() }
        val page = TestTags.viewerPage(otherFilm.uri)
        waitFor { exists(page) && !exists(TestTags.viewerPage(picture.uri)) }
        // The card under the viewer keeps its paused player, with the same tags.
        fun onPage(tag: String) = compose.onNode(hasTestTag(tag) and hasAnyAncestor(hasTestTag(page)), useUnmergedTree = true)
        onPage(TestTags.mediaPlay(otherFilm.uri)).performClick()
        waitFor { isPlaying() }
        waitFor { fraction(onPage(TestTags.mediaSeek(otherFilm.uri))) > 0.1f }
        waitFor { !isPlaying() && fraction(onPage(TestTags.mediaSeek(otherFilm.uri))) == 0f }

        node(TestTags.MEDIA_VIEWER).performTouchInput { swipeLeft() }
        waitFor { exists(TestTags.viewerPage(picture.uri)) && !exists(page) }
        node(TestTags.MEDIA_VIEWER).performTouchInput { swipeRight() }
        waitFor { exists(page) && !exists(TestTags.viewerPage(picture.uri)) }
        whileNoFileArrives {
            onPage(TestTags.mediaPlay(otherFilm.uri)).performClick()
            waitFor { isPlaying() }
            node(TestTags.MEDIA_VIEWER).performTouchInput { swipeLeft() }
            waitFor { !isPlaying() && exists(TestTags.viewerPage(picture.uri)) && !exists(page) }
        }
        node(TestTags.MEDIA_VIEWER).performTouchInput { swipeRight() }
        waitFor { exists(page) && !exists(TestTags.viewerPage(picture.uri)) }
        whileNoFileArrives {
            onPage(TestTags.mediaPlay(otherFilm.uri)).performClick()
            waitFor { isPlaying() }
            compose.onNodeWithTag(TestTags.MEDIA_VIEWER_CLOSE).performClick()
            waitFor { !exists(TestTags.MEDIA_VIEWER) && !isPlaying() }
        }
    }

    @Test
    fun openingTheComposerPausesWhatPlaysInHomeAndClosingItLeavesItPaused() {
        val scope = MainScope()
        try {
            composers = writes.composers(ComposerDraftStore(File(cacheRoot, "drafts")), scope)
            show { PubkyApp(container) }
            scrollTo(SyntheticNexus.compositeId(author(42), 42))
            node(TestTags.mediaPlay(film.uri)).performClick()
            waitFor { progress(film) > 0f }
            node(TestTags.HOME_COMPOSE).performClick()
            waitFor { exists(TestTags.SCREEN_COMPOSER) && !isPlaying() }
            // Left to itself it would stop too, at its end, which is back at the start.
            val paused = progress(film)
            assertTrue("paused on the way, not at its end", paused > 0f)

            node(TestTags.COMPOSER_CANCEL).performClick()
            waitFor { !exists(TestTags.SCREEN_COMPOSER) }
            Thread.sleep(500)
            assertFalse(isPlaying())
            assertEquals(paused, progress(film), 0.01f)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun onlyAnEncryptedAddressOfTheCdnIsPlayed() {
        val details = checkNotNull(film.details)
        fun playback(cdn: String): MediaPlayback? =
            MediaPlayers(context, PictureUrls(NexusConfiguration("https://nexus.example", cdn)), MediaHttp.client()).playback(details)
        assertNull(playback("http://cdn.example/static"))
        val allowed = checkNotNull(playback("https://cdn.example/static"))
        assertFalse("it does not name the file", "example" in allowed.toString() || details.name in allowed.toString())
    }

    // The screen

    @Composable
    private fun Card(vararg files: SyntheticFile) = CompositionLocalProvider(LocalPictures provides container.pictures(context)) {
        PostCard(post = post(files.toList()), viewer = null, now = 0, openPost = { opened += it })
    }

    private fun showCard(vararg files: SyntheticFile) = show { Card(*files) }

    private fun show(content: @Composable () -> Unit) {
        scenario.onActivity { it.setContent { PubkyTheme(content) } }
        compose.waitForIdle()
    }

    private fun post(files: List<SyntheticFile>) = TimelinePost(
        post = NexusPost(
            details = NexusPostDetails(
                id = ID,
                content = "Synthetic words.",
                indexedAt = 0,
                author = SyntheticNexus.ADA.id,
                kind = "note",
                uri = "pubky://${SyntheticNexus.ADA.id}/pub/pubky.app/posts/$ID",
            ),
            counts = NexusPostCounts(tags = 0, uniqueTags = 0, replies = 0, reposts = 0),
            tags = emptyList(),
            relationships = NexusPostRelationships(mentioned = emptyList()),
        ),
        author = null,
        attachments = files.map { checkNotNull(it.details) },
        original = null,
    )

    private fun author(number: Int) = listOf(SyntheticNexus.ADA, SyntheticNexus.BO, SyntheticNexus.CY)
        .single { SyntheticNexus.compositeId(it, number) in nexus.compositeIds }

    private fun files(number: Int): List<SyntheticFile> = nexus.filesOf(SyntheticNexus.compositeId(author(number), number))

    private fun mainPath(file: SyntheticFile): String = (if (file.isLegacy) "" else "/v1") + "/static/files/${file.path}/main"

    /** Runs [block] while every file asked for is kept waiting, by the lock its request is noted under: what plays then cannot reach its end. */
    private fun whileNoFileArrives(block: () -> Unit) = synchronized(nexus.media.requests, block)

    /** The tone without its first frame, which says how long it is. */
    private val bareTone: ByteArray by lazy {
        val url = "https://${SyntheticPictures.HOST}${mainPath(song)}"
        val tone = nexus.media.client.newCall(Request.Builder().url(url).build()).execute().use { it.body.bytes() }
        val second = (1 until tone.size - 1).first { tone[it] == 0xFF.toByte() && tone[it + 1] == 0xF3.toByte() }
        tone.copyOfRange(second, tone.size)
    }

    /** The file [name] that plays, each request for it answered by [answer]. */
    private fun playing(name: String = "tone", answer: (Request) -> Response.Builder): MediaPlayback {
        val client = MediaHttp.client().newBuilder().addInterceptor { answer(it.request()).request(it.request()).build() }.build()
        return onMain {
            MediaPlayback(checkNotNull(container.pictures(context)).players.coordinator) { startAt ->
                ExoEngine(context, "https://${SyntheticPictures.HOST}/$name", client, startAt)
            }.also { it.play() }
        }
    }

    /** With its type, so that Media3 does not first look for other formats, further into the file than it may get. */
    private fun answer(code: Int) =
        Response.Builder().protocol(Protocol.HTTP_1_1).code(code).message("test").addHeader("Content-Type", "audio/mpeg")

    private fun firstByte(request: Request): Int = request.header("Range")?.substringAfter("bytes=")?.substringBefore("-")?.toInt() ?: 0

    /** The tone from its byte [from] on, breaking off after [atMost] bytes. */
    private fun toneFrom(from: Int, atMost: Int = bareTone.size): Response.Builder {
        val rest = bareTone.size - from
        return answer(if (from == 0) 200 else 206)
            .addHeader("Content-Length", "$rest")
            .addHeader("Content-Range", "bytes $from-${bareTone.size - 1}/${bareTone.size}")
            .body(CutOff(bareTone.copyOfRange(from, from + minOf(rest, atMost)), length = rest.toLong()))
    }

    /** [bytes], and then, after [beforeBreak], the connection breaks, unless they are all of [length]. */
    private class CutOff(private val bytes: ByteArray, private val length: Long, private val beforeBreak: () -> Unit = {}) : ResponseBody() {
        override fun contentType() = "audio/mpeg".toMediaType()
        override fun contentLength() = length
        override fun source(): BufferedSource = object : ForwardingSource(Buffer().write(bytes)) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                super.read(sink, byteCount).also {
                    if (it == -1L && bytes.size.toLong() != length) {
                        beforeBreak()
                        throw IOException("cut off")
                    }
                }
        }.buffer()
    }

    private fun isDisabled(tag: String) = SemanticsProperties.Disabled in node(tag).fetchSemanticsNode().config

    /** Under the list's own lock: requests are added from other threads. */
    private fun requests(): List<String> = synchronized(nexus.media.requests) { nexus.media.requests.toList() }

    private fun isPlaying(): Boolean = onMain { checkNotNull(container.pictures(context)).players.coordinator.isPlaying }

    private fun <T> onMain(block: () -> T): T = compose.runOnUiThread(block)

    private fun node(tag: String): SemanticsNodeInteraction = compose.onNodeWithTag(tag, useUnmergedTree = true)

    private fun exists(tag: String): Boolean = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** How far the video is, by its slider; below 0 without one. */
    private fun progress(file: SyntheticFile): Float = if (exists(TestTags.mediaSeek(file.uri))) fraction(node(TestTags.mediaSeek(file.uri))) else -1f

    private fun fraction(slider: SemanticsNodeInteraction): Float =
        slider.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current ?: -1f

    private fun card() = compose.onNodeWithTag(TestTags.postCard("${SyntheticNexus.ADA.id}:$ID")).fetchSemanticsNode().config

    private fun actions(): List<CustomAccessibilityAction> = card().getOrNull(SemanticsActions.CustomActions).orEmpty()

    private fun said(): List<String> = card()[SemanticsProperties.Text].map { it.text }

    /** Down Home's list, page by page, to the post [id]. */
    private fun scrollTo(id: String) {
        for (listed in nexus.compositeIds) {
            waitFor { hasKey(listed) }
            compose.onNodeWithTag(TestTags.HOME_LIST).performScrollToKey(listed)
            if (listed == id) break
        }
        compose.waitForIdle()
    }

    private fun hasKey(key: Any): Boolean = compose.onAllNodesWithTag(TestTags.HOME_LIST).fetchSemanticsNodes()
        .singleOrNull()?.config?.get(SemanticsProperties.IndexForKey)?.invoke(key)?.let { it >= 0 } == true

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(timeoutMillis = 20_000L, condition = condition)

    private companion object {
        const val ID = "0000PLAYBACK"
        const val PAGE = "test.page"

        /** Of the tone's frames of 36 bytes. */
        const val LESS_THAN_A_FRAME = 20
    }
}
