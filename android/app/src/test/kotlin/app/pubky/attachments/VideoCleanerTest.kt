package app.pubky.attachments

import app.pubky.attachments.TestMp4.Companion.AVC_CONFIGURATION
import app.pubky.attachments.TestMp4.Companion.MARKER
import app.pubky.attachments.TestMp4.Companion.aacEntry
import app.pubky.attachments.TestMp4.Companion.avcEntry
import app.pubky.attachments.TestMp4.Companion.box
import app.pubky.attachments.TestMp4.Companion.bytes
import app.pubky.attachments.TestMp4.Companion.contains
import app.pubky.attachments.TestMp4.Companion.descriptors
import app.pubky.attachments.TestMp4.Companion.find
import app.pubky.attachments.TestMp4.Companion.hevcConfiguration
import app.pubky.attachments.TestMp4.Companion.hevcEntry
import app.pubky.attachments.TestMp4.Companion.ints
import app.pubky.attachments.TestMp4.Companion.join
import app.pubky.attachments.TestMp4.Companion.positions
import app.pubky.attachments.TestMp4.Companion.shorts
import app.pubky.attachments.TestMp4.Companion.text
import app.pubky.attachments.TestMp4.Companion.videoEntry
import app.pubky.attachments.TestMp4.Companion.videoSample
import app.pubky.attachments.VideoCleaningException.Reason
import app.pubky.attachments.VideoCleaningException.Reason.DAMAGED
import app.pubky.attachments.VideoCleaningException.Reason.FAILED
import app.pubky.attachments.VideoCleaningException.Reason.NOT_MP4
import app.pubky.attachments.VideoCleaningException.Reason.TOO_LARGE
import app.pubky.attachments.VideoCleaningException.Reason.UNSUPPORTED
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import kotlin.random.Random

/** iOS `VideoRemuxerTests`, and what the system does there: files built box by box, and the bytes that come out. */
class VideoCleanerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val directory by lazy { File(folder.root, "attachments") }
    private val scratch by lazy { AttachmentScratch(directory) }

    private fun staged(bytes: ByteArray) = File(folder.root, "staged").also { it.writeBytes(bytes) }

    private fun clean(bytes: ByteArray): ByteArray = runBlocking {
        val cleaned = VideoCleaner(scratch).clean(staged(bytes))
        cleaned.readBytes().also { scratch.remove(cleaned) }
    }

    private fun clean(change: TestMp4.() -> Unit = {}): ByteArray = clean(TestMp4().apply(change).build())

    private fun assertRefused(what: String, reason: Reason, staged: File, scratch: AttachmentScratch = this.scratch) {
        try {
            runBlocking { VideoCleaner(scratch).clean(staged) }
            fail("$what: not refused")
        } catch (refused: VideoCleaningException) {
            assertEquals(what, reason, refused.reason)
            assertNull("it names nothing", refused.message)
            assertNull(refused.cause)
            assertEquals("$what: nothing hangs on it", emptyList<Throwable>(), refused.suppressed.toList())
        }
        assertEquals("$what: nothing is left", emptyList<File>(), directory.listFiles().orEmpty().toList())
    }

    private fun assertRefused(what: String, reason: Reason, change: TestMp4.() -> Unit) = assertRefused(what, reason, staged(TestMp4().apply(change).build()))

    /** Bytes, times and sync samples of each track, and what else says how it is played. */
    private fun assertSameVideo(what: String, input: ByteArray, output: ByteArray) {
        val before = ReadMp4(input)
        val after = ReadMp4(output)
        assertEquals("$what: the kept tracks alone", listOf("vide", "soun").filter { kind -> before.tracks.any { it.handler == kind } }, after.tracks.map { it.handler })
        for (kept in after.tracks) {
            val original = before.tracks.single { it.handler == kept.handler }
            fun samples(track: ReadMp4.Track) = track.samples.map { listOf(it.bytes, it.decodedAt, it.shownAt, it.isSync) }
            assertEquals(what, samples(original), samples(kept))
            assertEquals("$what: edits", original.edits, kept.edits)
        }
    }

    // What survives

    @Test
    fun everySampleItsTimingAndTheEditsSurviveInEveryLayout() {
        val layouts = mapOf<String, TestMp4.() -> Unit>(
            "as Android writes it" to {},
            "the movie first" to { movieFirst = true },
            "64-bit sizes and places" to {
                longSizes = true
                tracks.forEach { it.hasLongOffsets = true }
            },
            "64-bit times" to { version = 1 },
            "media data to the end of the file" to {
                movieFirst = true
                openEnd = true
            },
            "gaps between the chunks" to { gap = ByteArray(5) },
            "one sample to a chunk" to { video.chunks = List(12) { 1 } },
            "samples of one size" to {
                audio.samples = List(8) { index -> ByteArray(16) { index.toByte() } }
                audio.constantSize = true
            },
            "offsets below zero" to {
                video.offsets = listOf(6 to -1000, 6 to 500)
                video.offsetsVersion = 1
            },
            "H.264 without sound" to {
                video.avc()
                tracks = listOf(video)
            },
            "sound first" to { tracks = listOf(audio, video) },
            "two parts of media data" to { topLevelBoxes = listOf(box("mdat", ByteArray(9))) },
        )
        for ((what, change) in layouts) {
            val input = TestMp4().apply(change).build()
            val output = clean(input)
            assertSameVideo(what, input, output)
            assertEquals("$what: a player can start at once", listOf("ftyp", "moov", "mdat"), ReadMp4(output).order)
        }
    }

    @Test
    fun rotationColourHdrAndTheConfigurationSurvive() {
        val input = TestMp4()
        val output = ReadMp4(clean(input.build()))
        assertArrayEquals("the description, whole", input.video.entry, output.video.entry)
        assertArrayEquals("turn, width and height", ints(*TestMp4.QUARTER_TURN, 1920 shl 16, 1080 shl 16), output.video.header.copyOfRange(40, 84))
        assertTrue("the sound's configuration", text(String(bytes(0x40, 0x15, 0, 3, 0) + ints(256000, 192000) + bytes(5, 2, 0x11, 0x90), Charsets.ISO_8859_1)).let { String(it, Charsets.ISO_8859_1) in output.audio.entry })
        assertArrayEquals("H.264's", avcEntry(), ReadMp4(clean { video.avc() }).video.entry)
    }

    @Test
    fun theOutputIsAReadOnlyFileOfTheScratchAndTheInputStays() {
        val input = TestMp4().build()
        val staged = staged(input)
        val output = runBlocking { VideoCleaner(scratch).clean(staged) }
        assertTrue(scratch.contains(output))
        assertEquals("mp4", output.extension)
        assertFalse(output.canWrite())
        assertArrayEquals(input, staged.readBytes())
    }

    // What does not

    /** Each of these holds the marker, or a time. */
    private val metadata = mapOf<String, TestMp4.() -> Unit>(
        "the place in the movie (©xyz)" to { movieBoxes = listOf(box("udta", box("\u00a9xyz", shorts(18, 0x15C7), text(MARKER)))) },
        "the place in 3GP's form" to { movieBoxes = listOf(box("udta", box("loci", ints(0), shorts(0), text(MARKER)))) },
        "keys, as iPhones and Android write them" to {
            movieBoxes = listOf(
                box(
                    "meta", box("hdlr", ints(0, 0), text("mdta"), ByteArray(13)),
                    box("keys", ints(0, 1), box("mdta", text("com.apple.quicktime.location.ISO6709$MARKER"))),
                    box("ilst", box("\u0000\u0000\u0000\u0001", box("data", ints(1, 0), text(MARKER)))),
                ),
            )
        },
        "the device, a title and a comment" to {
            movieBoxes = listOf(box("udta", *listOf("\u00a9mak", "\u00a9mod", "\u00a9swr", "\u00a9nam", "\u00a9cmt", "auth").map { box(it, text(MARKER)) }.toTypedArray()))
        },
        "the same in a track" to { video.boxes = listOf(box("udta", box("name", text(MARKER))), box("meta", ints(0), text(MARKER))) },
        "a vendor's box around the movie" to { topLevelBoxes = listOf(box("uuid", ByteArray(16), text(MARKER)), box("XMP_", text(MARKER))) },
        "a vendor's box in the movie" to { movieBoxes = listOf(box("uuid", ByteArray(16), text(MARKER))) },
        "a vendor's box in a track, its media and its table" to {
            video.boxes = listOf(box("uuid", ByteArray(16), text(MARKER)))
            video.mediaBoxes = listOf(box("vndr", text(MARKER)))
            video.tableBoxes = listOf(box("vndr", text(MARKER)), box("sgpd", text(MARKER)), box("sdtp", text(MARKER)))
        },
        "room with content" to {
            topLevelBoxes = listOf(box("free", text(MARKER)), box("skip", text(MARKER)), box("wide"))
            movieBoxes = listOf(box("free", text(MARKER)))
            video.entry = hevcEntry(box("free", text(MARKER)))
            audio.entry = aacEntry(box("free", text(MARKER)))
        },
        "a trailer that is a box" to { trailer = box("sefd", text(MARKER)) },
        "a trailer that is none" to { trailer = text("SEFH$MARKER") },
        "names of handlers" to { tracks.forEach { it.handlerName = MARKER } },
        "the encoder's name" to { video.avc(videoEntry("avc1", box("avcC", AVC_CONFIGURATION), encoder = MARKER)) },
        "the vendor's code" to { video.avc(videoEntry("avc1", box("avcC", AVC_CONFIGURATION), vendor = MARKER.take(4))) },
        "bytes of the media data that nothing refers to" to { gap = text(MARKER) },
        "a track of positions" to { tracks = listOf(video, audio, positions()) },
        "a track of positions before the others" to { tracks = listOf(positions("camm"), video, audio) },
        "a track of text" to { tracks = listOf(video, positions("text"), audio) },
        "a colour's spare bits and Dolby Vision's" to {
            video.entry = videoEntry(
                "hvc1", box("hvcC", hevcConfiguration()), box("colr", text("nclx"), shorts(9, 18, 9), bytes(0x7F)),
                box("dvvC", bytes(1, 0, 0x10, 0x35, 0x40), text(MARKER), ByteArray(1)),
            )
        },
    )

    @Test
    fun noKindOfMetadataIsInTheBytesThatComeOut() {
        val plain = clean()
        for ((what, change) in metadata) {
            val input = TestMp4().apply(change).build()
            assertTrue("$what: the input has it", MARKER.take(4) in input)
            val output = clean(input)
            assertFalse(what, MARKER.take(4) in output)
            assertSameVideo(what, input, output)
            // Not a trace of it, when the rest is the same: not its length, not a number.
            if ("entry" !in what && ReadMp4(input).video.entry.contentEquals(TestMp4().video.entry)) assertArrayEquals(what, plain, output)
        }
    }

    @Test
    fun allOfItTogetherIsGoneToo() {
        val input = marked().build()
        assertArrayEquals(clean(), clean(input))
    }

    @Test
    fun timesOfCreationAndTheLanguageAreGone() {
        for (version in 0..1) {
            val output = clean {
                this.version = version
                times = 0x5A5B5C5D
                tracks.forEach { it.language = 0x15C7 }
            }
            assertFalse("Z[\\]" in output)
            assertArrayEquals(clean(), output)
        }
    }

    /** Whatever the input, these are the only boxes there can be. */
    @Test
    fun theOutputHasNoOtherBoxThanThese() {
        val output = ReadMp4(clean(marked().build()))
        assertEquals(KNOWN_BOXES, output.types)
    }

    // What is refused

    @Test
    fun whatIsNoMp4IsRefused() {
        for (bytes in listOf(ByteArray(0), ByteArray(7), text("not a movie, whatever its name says"), ByteArray(4096))) {
            assertRefused("${bytes.size} bytes", NOT_MP4, staged(bytes))
        }
        assertRefused("QuickTime", NOT_MP4) { brands = listOf("qt  ", "qt  ") }
        assertRefused("QuickTime that says MP4 too", NOT_MP4) { brands = listOf("qt  ", "mp42") }
        assertRefused("a HEIC", NOT_MP4) { brands = listOf("heic", "mif1") }
        assertRefused("a brand box that goes on", NOT_MP4) { brands = List(100) { "isom" } }
    }

    @Test
    fun whatIsNotKnownIsRefused() {
        val refusals = mapOf<String, TestMp4.() -> Unit>(
            "fragments" to { trailer = box("moof", box("mfhd", ints(0, 1))) },
            "a movie that announces fragments" to { movieBoxes = listOf(box("mvex", box("trex", ints(0, 1, 1, 0, 0, 0)))) },
            "an unknown box in the video's description" to { video.entry = hevcEntry(box("vndr", text(MARKER))) },
            "an unknown box in the sound's description" to { audio.entry = aacEntry(box("vndr", text(MARKER))) },
            "a colour profile" to { video.avc(avcEntry(box("colr", text("prof"), text(MARKER)))) },
            "another video codec" to { video.entry = videoEntry("av01", box("av1C", ByteArray(4))) },
            "encrypted video" to { video.avc(videoEntry("encv", box("avcC", AVC_CONFIGURATION))) },
            "another audio codec" to { audio.entry = aacEntry(type = "samr") },
            "MP3 as MPEG-4 audio" to {
                audio.entry = box("mp4a", ByteArray(6), shorts(1, 0, 0, 0, 0, 2, 16, 0, 0), ints(48000 shl 16), box("esds", descriptors(bytes(0x11, 0x90), objectType = 0x6B)))
            },
            "QuickTime's audio fields" to { audio.entry = aacEntry(version = 1) },
            "a layout of channels with room for text" to { audio.entry = aacEntry(configuration = bytes(0x11, 0x80)) },
            "text after the sound's configuration" to { audio.entry = aacEntry(configuration = bytes(0x11, 0x90) + text(MARKER)) },
            "text after H.264's configuration" to { video.avc(videoEntry("avc1", box("avcC", AVC_CONFIGURATION, text(MARKER)))) },
            "text after HEVC's configuration" to { video.entry = videoEntry("hvc1", box("hvcC", hevcConfiguration(), text(MARKER))) },
            "text after the sound's fields" to { audio.entry = aacEntry(configuration = bytes(0x11, 0x90) + text("Pixel9")) },
            "text after the sound's extension" to { audio.entry = aacEntry(configuration = bytes(0x11, 0x90, 0x56, 0xE5, 0) + text("Px9")) },
            "a sound that needs another coder" to { audio.entry = aacEntry(configuration = bytes(0x11, 0x92)) },
            "H.264's extension in the baseline profile" to {
                video.avc(videoEntry("avc1", box("avcC", AVC_CONFIGURATION.copyOf().also { bytes(66).copyInto(it, 1); bytes(66).copyInto(it, 9) })))
            },
            "a movie at twice the speed" to { rate = 0x20000 },
            "a message with text in HEVC's configuration" to {
                video.entry = videoEntry("hvc1", box("hvcC", hevcConfiguration(bytes(0x4E, 1, 5, 16 + MARKER.length) + ByteArray(16) { 7 } + text(MARKER) + bytes(0x80))))
            },
            "text after a message about light" to { video.entry = videoEntry("hvc1", box("hvcC", hevcConfiguration(TestMp4.LIGHT_MESSAGE + text(MARKER)))) },
            "a unit that is no parameter set" to {
                video.avc(videoEntry("avc1", box("avcC", AVC_CONFIGURATION.copyOf().also { it[8] = 6 })))
            },
            "samples in another file" to { video.dataReference = box("url ", ints(0), text("file:///$MARKER")) },
            "two videos" to { tracks = listOf(video, TestMp4().video, audio) },
            "two sounds" to { tracks = listOf(video, audio, TestMp4().audio) },
            "no video" to { tracks = listOf(audio) },
            "a slanted picture" to { video.matrix = TestMp4.IDENTITY.copyOf().also { it[1] = 77 } },
            "a changed speed" to { video.edits = listOf(longArrayOf(400, 0, 2)) },
            "more boxes than any phone writes" to { topLevelBoxes = List(2000) { box("free") } },
            "more tracks than any phone writes" to { tracks = listOf(video) + List(40) { positions() } },
        )
        for ((what, change) in refusals) assertRefused(what, UNSUPPORTED, change)
    }

    @Test
    fun whatContradictsItselfIsRefused() {
        val refusals = mapOf<String, TestMp4.() -> Unit>(
            "a chunk outside the media data" to { audio.shift = { chunk, place -> if (chunk == 0) 4 else place } },
            "a chunk outside the file" to { audio.shift = { chunk, place -> if (chunk == 3) 0x7FFFFFF0 else place } },
            "a place below zero" to {
                audio.hasLongOffsets = true
                audio.shift = { chunk, place -> if (chunk == 0) -8 else place }
            },
            "chunks that overlap" to { audio.shift = { chunk, place -> if (chunk == 1) place - 200 else place } },
            "one track's samples as another's" to {
                tracks = listOf(video, audio, positions())
                // Room, so that nothing but the other track is in the way.
                gap = ByteArray(64)
                audio.shift = { chunk, place -> if (chunk == 3) place + audio.samples.takeLast(2).sumOf { it.size } + 64 else place }
            },
            "chunks out of order" to { video.shift = { chunk, place -> if (chunk == 0) place + 900 else place } },
            "a video that starts a byte late" to {
                gap = ByteArray(4)
                video.shift = { _, place -> place + 1 }
            },
            "a video sample that is text" to { video.samples = List(11) { videoSample(it) } + text(MARKER.repeat(3)) },
            "a unit that is none" to { video.samples = List(11) { videoSample(it) } + (ints(4) + bytes(0x80, 1, 2, 3)) },
            "times for too few samples" to { video.durations = listOf(11 to 3000) },
            "times for far too many" to { video.durations = listOf(-1 to 3000, 13 to 3000) },
            "a sync sample that is not there" to { video.syncSamples = listOf(1, 13) },
            "more samples in the chunks than there are" to { audio.chunks = listOf(2, 2, 2, 2).also { audio.tableBoxes = listOf(box("stsz", ints(0, 0, 0))) } },
            "no samples" to {
                video.samples = emptyList()
                video.chunks = emptyList()
                video.durations = emptyList()
                video.offsets = null
                video.syncSamples = null
            },
            "a video of empty samples" to { video.samples = List(12) { ByteArray(0) } },
            "H.264 of messages alone" to {
                video.avc()
                video.samples = List(12) { ints(3) + bytes(6, 1, it) }
            },
            "HEVC of messages alone" to { video.samples = List(12) { ints(3) + bytes(0x4E, 1, it) } },
            "H.264 of marks between pictures alone" to {
                video.avc()
                video.samples = List(12) { ints(2) + bytes(9, 0xF0) }
            },
            "HEVC of marks between pictures alone" to { video.samples = List(12) { ints(3) + bytes(0x46, 1, 0x50) } },
            "a video of units without a byte" to { video.samples = List(12) { ints(0) } },
            "one unit without a byte" to { video.samples = List(11) { videoSample(it) } + (videoSample(1) + ints(0)) },
            "two tables of sizes" to { video.tableBoxes = listOf(box("stz2", ints(0, 8, 0))) },
            "an edit longer than its track" to { video.edits = listOf(longArrayOf(700, 0, 1)) },
            "an edit that starts after its track" to { video.edits = listOf(longArrayOf(1, 90000, 1)) },
            "an edit in the 64-bit form that is text" to {
                version = 1
                video.edits = listOf(longArrayOf(0x47505321475053, 0, 1))
            },
            "a pause longer than the video" to { video.edits = listOf(longArrayOf(0x47505321, -1, 1), longArrayOf(400, 0, 1)) },
            "a picture shown long after the video" to { video.offsets = listOf(11 to 0, 1 to 0x47505321) },
            "a picture shown long before it" to {
                video.offsets = listOf(11 to 0, 1 to -0x47505321)
                video.offsetsVersion = 1
            },
            "a picture moved out of sight" to { video.matrix = TestMp4.QUARTER_TURN.copyOf().also { it[6] = 0x47505321 } },
            "a picture moved without a turn" to { video.matrix = TestMp4.IDENTITY.copyOf().also { it[7] = 1080 shl 16 } },
            "a movie moved out of sight" to { matrix = TestMp4.IDENTITY.copyOf().also { it[6] = 0x47505321 } },
            "a sound with a place" to { audio.matrix = TestMp4.IDENTITY.copyOf().also { it[6] = 1 shl 16 } },
            "HEVC's profile as its parameter sets do not have it" to { video.entry = videoEntry("hvc1", box("hvcC", hevcConfiguration(profile = text(MARKER).copyOf(12)))) },
            "one field of it that they do not have" to {
                video.entry = videoEntry("hvc1", box("hvcC", hevcConfiguration(profile = TestMp4.PROFILE.copyOf().also { it[7] = 1 })))
            },
            "H.264's profile as its parameter set does not have it" to {
                video.avc(videoEntry("avc1", box("avcC", AVC_CONFIGURATION.copyOf().also { it[2] = 'G'.code.toByte() })))
            },
            "a display that is text" to { video.entry = hevcOf(box("mdcv", text(MARKER + MARKER).copyOf(24))) },
            "a display darker at its brightest" to { video.entry = hevcOf(box("mdcv", ByteArray(16), ints(1, 2))) },
            "colours that are text" to { video.entry = hevcOf(box("colr", text("nclx"), text(MARKER).copyOf(7))) },
            "an aperture that is text" to { video.entry = hevcOf(box("clap", text(MARKER + MARKER).copyOf(32))) },
            "an aperture over nothing" to { video.entry = hevcOf(box("clap", ints(1920, 0, 1080, 1, 0, 1, 0, 1))) },
            "an aperture larger than the picture" to { video.entry = hevcOf(box("clap", ints(1920, 1, 1080, 1, 30, 1, 0, 1))) },
            "a pixel's shape that is text" to { video.entry = hevcOf(box("pasp", text(MARKER).copyOf(8))) },
            "fields that are text" to { video.entry = hevcOf(box("fiel", text("GP"))) },
            "brightness that is text" to { video.entry = hevcOf(box("clli", text("GPS+"))) },
            "surroundings that are text" to { video.entry = hevcOf(box("amve", text("GPS+47.3"))) },
            "two movies" to { trailer = box("moov") },
            "two configurations" to { video.avc(avcEntry(box("avcC", AVC_CONFIGURATION))) },
        )
        for ((what, change) in refusals) assertRefused(what, DAMAGED, change)
    }

    private fun hevcOf(box: ByteArray) = videoEntry("hvc1", box("hvcC", hevcConfiguration()), box)

    /** What phones, their muxers and ffmpeg write into the fields that are checked: all of it is kept as it is. */
    @Test
    fun ordinaryValuesAreKept() {
        val boxes = mapOf(
            "unspecified colours" to box("colr", text("nclx"), shorts(2, 2, 2), bytes(0x80)),
            "sRGB" to box("colr", text("nclx"), shorts(1, 13, 0), bytes(0)),
            "QuickTime's colours" to box("colr", text("nclc"), shorts(1, 1, 1)),
            "an unknown display" to box("mdcv", ByteArray(24)),
            "an unknown brightness" to box("clli", shorts(0, 0)),
            "surroundings of an iPhone" to box("amve", ints(3_140_000), shorts(15635, 16450)),
            "an aperture" to box("clap", ints(1920, 1, 1080, 1, 0, 1, -8, 16)),
            "wide pixels" to box("pasp", ints(4, 3)),
            "one field" to box("fiel", bytes(1, 0)),
        )
        for ((what, box) in boxes) {
            val entry = hevcOf(box)
            assertArrayEquals(what, entry, ReadMp4(clean { video.entry = entry }).video.entry)
        }
        val sounds = mapOf(
            "AAC-LC" to bytes(0x12, 0x10),
            "AAC-LC that says it is not more, from ffmpeg" to bytes(0x12, 0x10, 0x56, 0xE5, 0),
            "HE-AAC in the older form" to bytes(0x13, 0x10, 0x56, 0xE5, 0x98),
            "HE-AAC v2 in the older form" to bytes(0x13, 0x08, 0x56, 0xE5, 0x9D, 0x48, 0x80),
            "HE-AAC" to bytes(0x2B, 0x11, 0x88, 0),
            "HE-AAC v2" to bytes(0xEB, 0x09, 0x88, 0),
        )
        for ((what, configuration) in sounds) {
            val output = ReadMp4(clean { audio.entry = aacEntry(configuration = configuration) })
            assertArrayEquals(what, configuration, output.audio.entry.takeLast(configuration.size + 3).dropLast(3).toByteArray())
        }
    }

    /** Neither half turns nor mirrors, with the move back into sight and, as Android writes them, without, nor the sizes and times that round. */
    @Test
    fun turnsAndRoundedTimesAreKept() {
        val one = 0x10000
        val width = 1920 shl 16
        val height = 1080 shl 16
        fun matrix(a: Int, b: Int, c: Int, d: Int, x: Int, y: Int) = intArrayOf(a, b, 0, c, d, 0, x, y, 0x40000000)
        val matrices = listOf(
            matrix(0, one, -one, 0, height, 0), matrix(0, one, -one, 0, 0, 0), matrix(-one, 0, 0, -one, width, height), matrix(-one, 0, 0, -one, 0, 0),
            matrix(0, -one, one, 0, 0, width), matrix(-one, 0, 0, one, width, 0), matrix(0, one, one, 0, 0, 0), matrix(0, one, -one, 0, 1088 shl 16, 0),
        )
        for (matrix in matrices) {
            assertArrayEquals(ints(*matrix), ReadMp4(clean { video.matrix = matrix }).video.header.copyOfRange(40, 76))
            clean {
                video.matrix = TestMp4.IDENTITY
                this.matrix = matrix
            }
        }
        val edits = listOf(
            // 36,021 ticks of 1/90,000 are 400.2 of 1/1000, from where the first picture is shown.
            listOf(longArrayOf(401, 1500, 1)),
            // The sound's length, 26 ms more than the video's.
            listOf(longArrayOf(427, 0, 1)),
            listOf(longArrayOf(400, -1, 1), longArrayOf(401, 0, 1)),
        )
        for (edit in edits) assertSameVideo("$edit", TestMp4().apply { video.edits = edit }.build(), clean { video.edits = edit })
    }

    /** No recorder is known to write one, but it contradicts nothing and carries nothing. */
    @Test
    fun oneEmptySampleAmongOthersStays() {
        val input = TestMp4().apply { video.samples = List(11) { videoSample(it) } + ByteArray(0) }.build()
        assertSameVideo("an empty sample", input, clean(input))
    }

    /** What the format reserves is written as the format has it. */
    @Test
    fun reservedBitsOfTheConfigurationsAreNotCopied() {
        val avc = AVC_CONFIGURATION.copyOf()
        for ((at, value) in listOf(4 to 3, 5 to 1, avc.size - 4 to 1, avc.size - 3 to 0, avc.size - 2 to 0)) avc[at] = value.toByte()
        assertArrayEquals(avcEntry(), ReadMp4(clean { video.avc(videoEntry("avc1", box("avcC", avc))) }).video.entry)
        val hevc = hevcConfiguration()
        val expected = hevc.copyOf()
        for ((at, value) in listOf(13 to 0, 15 to 0, 16 to 1, 17 to 2, 18 to 2, 23 to 0xE0)) hevc[at] = value.toByte()
        val output = ReadMp4(clean { video.entry = videoEntry("hvc1", box("hvcC", hevc)) }).video.entry
        assertArrayEquals(videoEntry("hvc1", box("hvcC", expected)), output)
    }

    /**
     * The case the unit check is for: nothing is missing, and the table leads to a length that fits. Text has no header of a unit. Bytes that have one as
     * well would be taken.
     */
    @Test
    fun aPlaceThatLeadsToTextWithALengthIsRefused() {
        for ((entry, header) in listOf(hevcEntry() to bytes(0x26, 1), avcEntry() to bytes(0x65, 1))) {
            assertRefused("text with a length", DAMAGED) {
                video.entry = entry
                video.samples = List(12) { ints(47) + header + ByteArray(45) }
                video.chunks = List(12) { 1 }
                gap = ints(47) + text(MARKER).copyOf(47)
                video.shift = { chunk, place -> if (chunk == 0) place - 51 else place }
            }
        }
    }

    /** A count is compared with the box it is in before anything is allocated or read for it. */
    @Test
    fun countsAndSizesThatAreNotThereAreRefusedAtOnce() {
        val input = TestMp4().build()
        for (type in listOf("stsz", "stco", "stsc", "stts", "ctts", "stss", "elst", "stsd", "dref")) {
            for (count in listOf(0x7FFFFFFF, -1, 0x20000000, 0x15555556)) {
                val changed = input.copyOf()
                val at = changed.find(type) + 4 + (if (type == "stsz") 8 else 4)
                ints(count).copyInto(changed, at)
                assertRefusedSomehow("$type of $count", changed)
            }
        }
        for (type in listOf("ftyp", "mdat", "moov", "mvhd", "trak", "mdia", "stbl", "hvcC", "esds")) {
            for (size in listOf(0, 1, 7, 0x7FFFFFFF, -1)) {
                // The last box of a file may go on to its end.
                if (type == "moov" && size == 0) continue
                val changed = input.copyOf()
                ints(size).copyInto(changed, changed.find(type) - 4)
                assertRefusedSomehow("$type of $size bytes", changed)
            }
        }
    }

    private fun assertRefusedSomehow(what: String, bytes: ByteArray) {
        try {
            clean(bytes)
            fail("$what: not refused")
        } catch (_: VideoCleaningException) {
        }
    }

    /** The size is the same for all, so no table says how many there are. */
    @Test
    fun aCountThatNeedsNoTableIsLimitedToo() = assertRefused("a billion samples", UNSUPPORTED, staged(
        TestMp4().apply {
            audio.samples = List(8) { ByteArray(16) }
            audio.constantSize = true
        }.build().also { bytes -> ints(1_000_000_000).copyInto(bytes, bytes.indexOfLast(text("stsz")) + 12) },
    ))

    private fun ByteArray.indexOfLast(needle: ByteArray) = (size - needle.size downTo 0).first { at -> needle.indices.all { this[at + it] == needle[it] } }

    @Test
    fun moreThanTheLimitOfTheAppIsRefusedAndTheLimitItselfIsNot() {
        val bytes = TestMp4().apply {
            movieFirst = true
            trailer = ints(0) + text("free")
        }.build()
        val staged = staged(bytes)
        RandomAccessFile(staged, "rw").use { it.setLength(AttachmentTypes.MAX_FILE_BYTES + 1) }
        assertRefused("a byte more than 100 MiB", TOO_LARGE, staged)
        RandomAccessFile(staged, "rw").use { it.setLength(AttachmentTypes.MAX_FILE_BYTES) }
        assertArrayEquals(clean(), runBlocking { VideoCleaner(scratch).clean(staged) }.readBytes())
    }

    /**
     * 3000 files changed or cut in one to three places, half of them where the tables are. Where bytes were taken out of the file or put into it, its own
     * tables can call other bytes a sample, and no check here can tell. In those files a marker is looked for everywhere but
     * - in sound, which has no structure to contradict the tables;
     * - in the last unit of the video's last sample: what followed the video is then its end.
     */
    @Test(timeout = 120_000)
    fun aChangedFileIsRefusedOrComesOutCleanAndReadable() {
        val random = Random(20261223)
        val inputs = listOf(marked().build(), marked().apply { movieFirst = true; version = 1; longSizes = true; video.avc() }.build())
        var refused = 0
        repeat(3000) { round ->
            val input = inputs[round % inputs.size]
            var changed = input
            var hasMoved = false
            repeat(1 + random.nextInt(3)) {
                val before = changed.size
                changed = change(changed, random)
                hasMoved = hasMoved || changed.size != before
            }
            val output = try {
                clean(changed)
            } catch (refusal: VideoCleaningException) {
                assertNotEquals("round $round: something unexpected was thrown", FAILED, refusal.reason)
                refused += 1
                return@repeat
            }
            val read = ReadMp4(output)
            assertTrue("round $round: ${read.types - KNOWN_BOXES}", (KNOWN_BOXES + "avc1").containsAll(read.types))
            if (hasMoved) {
                for (sample in read.tracks.filter { it.handler == "soun" }.flatMap { it.samples }) output.fill(0, sample.place, sample.place + sample.bytes.size)
                read.video.samples.last { it.bytes.isNotEmpty() }.let { output.fill(0, it.place + lastUnit(it.bytes), it.place + it.bytes.size) }
            }
            assertFalse("round $round", MARKER in output)
        }
        assertTrue("both happen: $refused refused", refused in 500..2900)
        assertEquals(emptyList<File>(), directory.listFiles().orEmpty().toList())
    }

    /** Where the last unit of a sample begins, after its length. */
    private fun lastUnit(sample: List<Byte>): Int {
        var at = 0
        while (true) {
            val length = sample.subList(at, at + 4).fold(0) { length, byte -> (length shl 8) or (byte.toInt() and 0xFF) }
            if (at + 4 + length >= sample.size) return at + 4
            at += 4 + length
        }
    }

    private fun change(bytes: ByteArray, random: Random): ByteArray {
        if (bytes.size < 16) return bytes
        val movie = bytes.find("moov").coerceAtLeast(0)
        val at = if (random.nextBoolean()) random.nextInt(movie, bytes.size) else random.nextInt(bytes.size)
        val length = random.nextInt(1, 40).coerceAtMost(bytes.size - at)
        return when (random.nextInt(8)) {
            0 -> bytes.copyOf(at)
            1 -> bytes.copyOf(at) + bytes.copyOfRange(at + length, bytes.size)
            2 -> bytes.copyOf(at) + random.nextBytes(length) + bytes.copyOfRange(at, bytes.size)
            3 -> bytes.copyOf(at + length) + bytes.copyOfRange(at, bytes.size)
            4 -> bytes.copyOf().also { ints(listOf(0, 1, -1, Int.MAX_VALUE, Int.MIN_VALUE, random.nextInt(4096)).random(random)).copyInto(it, at.coerceAtMost(it.size - 4)) }
            else -> bytes.copyOf().also { it[at] = random.nextInt().toByte() }
        }
    }

    /** With every kind of metadata there is a place for. */
    private fun marked() = TestMp4().apply {
        times = 0x5A5B5C5D
        gap = text(MARKER)
        tracks = listOf(video, positions(), audio, positions("camm"))
        tracks.forEach {
            it.handlerName = MARKER
            it.boxes = listOf(box("udta", text(MARKER)))
            it.tableBoxes = listOf(box("vndr", text(MARKER)))
        }
        movieBoxes = listOf(box("udta", box("\u00a9xyz", text(MARKER))), box("meta", text(MARKER)), box("uuid", text(MARKER)))
        topLevelBoxes = listOf(box("free", text(MARKER)))
        trailer = join(box("uuid", text(MARKER)), text(MARKER))
    }

    // Its files

    @Test
    fun aFullDiskAMissingFileAndASignOutLeaveNothing() {
        val staged = staged(TestMp4().build())
        assertRefused("a missing file", FAILED, File(folder.root, MARKER))
        val full = AttachmentScratch(directory) { file ->
            val output = FileOutputStream(file)
            object : OutputStream() {
                override fun write(byte: Int) = throw IOException(file.path)
                override fun close() = output.close()
            }
        }
        assertRefused("a full disk", FAILED, staged, full)
        assertRefused("a disk that is full at the end, too, when a refusal is on its way", DAMAGED, staged(brokenAtItsEnd()), failingAtClose())
        assertRefused("a disk that is full at the end", FAILED, staged(TestMp4().build()), failingAtClose())
        val cancellation = CancellationException(MARKER).apply {
            initCause(IOException(MARKER))
            addSuppressed(IOException(MARKER))
        }
        // The last one is no cancellation of the caller's, who still waits.
        for (failure in listOf(IllegalStateException(MARKER), SecurityException(MARKER), cancellation)) {
            assertRefused("another failure at the end", FAILED, staged(TestMp4().build()), failingAtClose { failure })
            assertRefused("and with a refusal on its way", DAMAGED, staged(brokenAtItsEnd()), failingAtClose { failure })
        }
        try {
            runBlocking { VideoCleaner(failingAtClose { AssertionError() }).clean(staged(TestMp4().build())) }
            fail("no error")
        } catch (_: AssertionError) {
            assertEquals("not even an error leaves a file", emptyList<File>(), directory.listFiles().orEmpty().toList())
        }
        lateinit var purged: AttachmentScratch
        purged = AttachmentScratch(directory) { file -> FileOutputStream(file).also { purged.purge() } }
        assertRefused("a sign-out on the way", FAILED, staged, purged)
        assertTrue("the input is the caller's", staged.exists())
    }

    /** Refused only once its last sample is reached. */
    private fun brokenAtItsEnd() = TestMp4().apply { video.samples = List(11) { videoSample(it) } + (ints(4) + bytes(0x80, 1, 2, 3)) }.build()

    private fun failingAtClose(onOpen: () -> Unit = {}, failure: (File) -> Throwable = { IOException(it.path) }) = AttachmentScratch(directory) { file ->
        val output = FileOutputStream(file)
        onOpen()
        object : OutputStream() {
            override fun write(byte: Int) = output.write(byte)
            override fun close() {
                output.close()
                throw failure(file)
            }
        }
    }

    @Test
    fun aCancellationStaysOneAndNothingHangsOnIt() = runBlocking {
        val staged = staged(TestMp4().build())
        lateinit var cleaning: Deferred<File>
        val isKnown = CountDownLatch(1)
        val cleaner = VideoCleaner(failingAtClose({ isKnown.await(); cleaning.cancel() }))
        var caught: Throwable? = null
        cleaning = async(Dispatchers.Default) {
            try {
                cleaner.clean(staged)
            } catch (error: Throwable) {
                caught = error
                throw error
            }
        }
        isKnown.countDown()
        cleaning.join()
        assertTrue("$caught", caught is CancellationException)
        for (error in generateSequence(caught) { it.cause }) {
            assertTrue("$error", error is CancellationException)
            assertEquals(emptyList<Throwable>(), error.suppressed.toList())
        }
        assertEquals(emptyList<File>(), directory.listFiles().orEmpty().toList())
    }

    @Test
    fun aCancelledOneLeavesNothing() = runBlocking {
        val isWriting = CompletableDeferred<Unit>()
        val goOn = CountDownLatch(1)
        val slow = AttachmentScratch(directory) { file ->
            isWriting.complete(Unit)
            goOn.await()
            FileOutputStream(file)
        }
        val staged = staged(TestMp4().build())
        val cleaning = async(Dispatchers.Default) { VideoCleaner(slow).clean(staged) }
        isWriting.await()
        cleaning.cancel()
        goOn.countDown()
        cleaning.cancelAndJoin()
        try {
            cleaning.await()
            fail("not cancelled")
        } catch (_: CancellationException) {
        }
        assertEquals(emptyList<File>(), directory.listFiles().orEmpty().toList())
        assertTrue(staged.exists())
    }

    private companion object {
        val KNOWN_BOXES = setOf(
            "ftyp", "moov", "mvhd", "trak", "tkhd", "edts", "elst", "mdia", "mdhd", "hdlr", "minf", "vmhd", "smhd", "dinf", "dref", "url ",
            "stbl", "stsd", "hvc1", "mp4a", "stts", "ctts", "stss", "stsz", "stsc", "stco", "mdat",
        )
    }
}
