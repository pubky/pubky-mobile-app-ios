package app.pubky.pictures

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.debug.SyntheticNexus
import app.pubky.debug.syntheticHomeFeed
import app.pubky.nexus.CrateV1MediaNames
import app.pubky.nexus.NexusFileDetails
import app.pubky.ui.PicturePhase
import app.pubky.ui.rememberPicture
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** The app's pictures on a device, over the synthetic CDN: real decoding, memory and disk caches, no network. */
@RunWith(AndroidJUnit4::class)
class PicturesTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cacheRoot = File(context.cacheDir, "pictures-${UUID.randomUUID()}")
    private val nexus = SyntheticNexus(latencyMillis = 0)
    private val pictures = Pictures(context, PictureUrls(SyntheticNexus.CONFIGURATION), syntheticHomeFeed(cacheRoot, nexus).pictures)

    private val plain = attachment(SyntheticNexus.ADA, 10)
    private val wide = attachment(SyntheticNexus.CY, 20)
    private val slow = attachment(SyntheticNexus.BO, 25)
    private val corrupt = attachment(SyntheticNexus.CY, 32)

    @After
    fun cleanUp() {
        nexus.pictures.gate?.countDown()
        cacheRoot.deleteRecursively()
    }

    @Test
    fun aPictureIsDecodedNoLargerThanItIsDrawnAndNeverLargerThanItIs() = runBlocking {
        val small = checkNotNull(pictures.load(PictureRequest(wide, 256)))
        assertEquals(256 to 64, small.width to small.height)
        val whole = checkNotNull(pictures.load(PictureRequest(wide, 2048)))
        assertEquals(1200 to 300, whole.width to whole.height)
        assertEquals("both sizes came from one download", 1, requestsFor(wide))
        assertEquals(4f, checkNotNull(pictures.shape(wide)), 0f)
    }

    @Test
    fun requestsAtTheSameTimeShareOneDownloadWhateverTheirSize() = runBlocking {
        nexus.pictures.gate = CountDownLatch(1)
        val asked = listOf(256, 256, 512, 256).map { async { pictures.load(PictureRequest(slow, it)) } }
        try {
            withTimeout(10_000) { while (requestsFor(slow) == 0) delay(10) }
        } finally {
            nexus.pictures.gate?.countDown()
        }
        assertTrue(asked.awaitAll().all { it != null })
        assertEquals(1, requestsFor(slow))
    }

    @Test
    fun aFailureIsNotRemembered() = runBlocking {
        val path = plain.toHttpUrl().encodedPath
        nexus.pictures.failing += path
        assertNull(pictures.load(PictureRequest(plain, 256)))
        nexus.pictures.failing -= path
        assertNotNull(pictures.load(PictureRequest(plain, 256)))

        // What cannot be decoded is not kept on disk either: it is asked for again.
        repeat(2) { assertNull(pictures.load(PictureRequest(corrupt, 256))) }
        assertEquals(2, requestsFor(corrupt))
    }

    /** The next process has only what is on disk: a copy, as this process still has the directory open. */
    @Test
    fun aPictureSeenBeforeIsShownAfterARelaunchOfflineAndAnotherOnceBackOnline() = runBlocking {
        assertNotNull(pictures.load(PictureRequest(plain, 256)))
        val relaunchedRoot = File(cacheRoot.path + "-relaunched")
        try {
            cacheRoot.copyRecursively(relaunchedRoot)
            val relaunched = Pictures(context, PictureUrls(SyntheticNexus.CONFIGURATION), syntheticHomeFeed(relaunchedRoot, nexus).pictures)
            nexus.isOffline = true
            assertNull("not in memory", relaunched.cached(PictureRequest(plain, 256)))
            assertNotNull(relaunched.load(PictureRequest(plain, 256)))
            assertNull(relaunched.load(PictureRequest(wide, 256)))

            nexus.isOffline = false
            assertNotNull(relaunched.load(PictureRequest(wide, 256)))
            assertEquals("downloaded once, by the process before", 1, requestsFor(plain))
        } finally {
            relaunchedRoot.deleteRecursively()
        }
    }

    /** What a sign-out does, while one picture is still on its way. */
    @Test
    fun removingThemAllLeavesNoneInMemoryOrOnDiskAndNoneArrivesLate() = runBlocking {
        assertNotNull(pictures.load(PictureRequest(plain, 256)))
        nexus.pictures.gate = CountDownLatch(1)
        val late = async { pictures.load(PictureRequest(slow, 256)) }
        try {
            withTimeout(10_000) { while (requestsFor(slow) == 0) delay(10) }
            withTimeout(10_000) { pictures.removeAll() }
        } finally {
            nexus.pictures.gate?.countDown()
        }
        assertNull(late.await())
        assertNull(pictures.cached(PictureRequest(plain, 256)))
        assertNull(pictures.shape(plain))
        assertNull("none until an account is in again", pictures.load(PictureRequest(plain, 256)))
        nexus.pictures.gate = null

        pictures.open()
        assertNotNull(pictures.load(PictureRequest(plain, 256)))
        assertNotNull(pictures.load(PictureRequest(slow, 256)))
        assertEquals("downloaded again", listOf(2, 2), listOf(requestsFor(plain), requestsFor(slow)))
    }

    @Test
    fun anAddressOffTheCdnIsNeverAskedFor() = runBlocking {
        for (url in listOf("https://attacker.example/a.png", plain.replace("https:", "http:"), "file://${context.filesDir}/a.png")) {
            assertNull(url, pictures.load(PictureRequest(url, 256)))
            assertNull(url, pictures.cached(PictureRequest(url, 256)))
        }
        assertEquals(0, synchronized(nexus.pictures.requests) { nexus.pictures.requests.size })
    }

    @Test
    fun aPictureInMemoryIsThereInTheFirstComposition() {
        val density = context.resources.displayMetrics.density
        runBlocking { pictures.load(PictureRequest.of(plain, 100f, density)) }
        val phases = mutableListOf<PicturePhase>()
        compose.setContent { CompositionLocalProvider(LocalPictures provides pictures) { phases += rememberPicture(plain, 100.dp) } }
        compose.waitForIdle()
        assertTrue("$phases", phases.isNotEmpty() && phases.all { it is PicturePhase.Loaded })
    }

    /** A row reused for another picture while its first one is still loading. */
    @Test
    fun aRowReusedForAnotherPictureNeverShowsTheEarlierOne() {
        nexus.pictures.gate = CountDownLatch(1)
        var url by mutableStateOf(slow)
        val shown = mutableListOf<Pair<String, PicturePhase>>()
        compose.setContent { CompositionLocalProvider(LocalPictures provides pictures) { shown += url to rememberPicture(url, 1000.dp) } }
        compose.waitUntil(10_000) { requestsFor(slow) == 1 }
        compose.runOnIdle { url = wide }
        compose.waitUntil(10_000) { compose.runOnUiThread { shown.last().second } is PicturePhase.Loaded }

        nexus.pictures.gate?.countDown()
        // The first one arrives, in memory, and is not drawn.
        compose.waitUntil(10_000) { pictures.shape(slow) != null }
        compose.waitForIdle()
        val drawn = compose.runOnUiThread { shown.mapNotNull { (url, phase) -> (phase as? PicturePhase.Loaded)?.let { url to it.image.width } } }
        assertEquals(setOf(wide to 1200), drawn.toSet())
    }

    private fun attachment(author: SyntheticNexus.Author, post: Int): String {
        val file = nexus.filesOf(SyntheticNexus.compositeId(author, post)).first()
        return PictureUrls(SyntheticNexus.CONFIGURATION).attachment(checkNotNull(file.details ?: NexusFileDetails.v1Media(file.uri, CrateV1MediaNames)))
    }

    private fun requestsFor(url: String): Int =
        synchronized(nexus.pictures.requests) { nexus.pictures.requests.count { it == url.toHttpUrl().encodedPath } }
}
