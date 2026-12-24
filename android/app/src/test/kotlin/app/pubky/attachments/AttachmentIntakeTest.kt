package app.pubky.attachments

import app.pubky.attachments.AttachmentRefusal.EMPTY
import app.pubky.attachments.AttachmentRefusal.FILE_LOAD_FAILED
import app.pubky.attachments.AttachmentRefusal.FILE_TOO_LARGE
import app.pubky.attachments.AttachmentRefusal.PHOTO_LOAD_FAILED
import app.pubky.attachments.AttachmentRefusal.PICTURE_TOO_LARGE
import app.pubky.attachments.AttachmentRefusal.UNSUPPORTED_TYPE
import app.pubky.attachments.PickOrigin.DOCUMENTS
import app.pubky.attachments.PickOrigin.PHOTO_LIBRARY
import app.pubky.attachments.PickOrigin.PHOTO_LIBRARY_WITH_VIDEOS
import app.pubky.attachments.TestMp4.Companion.MARKER
import app.pubky.attachments.TestMp4.Companion.box
import app.pubky.attachments.TestMp4.Companion.contains
import app.pubky.attachments.TestMp4.Companion.text
import app.pubky.profile.AvatarPick
import app.pubky.profile.DeviceAvatarTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** iOS `AttachmentIntakeTests` and `AttachmentPickTests`, and the lifetime of the files (`MediaScratchTests`). */
class AttachmentIntakeTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val directory by lazy { File(folder.root, "attachments") }
    private val scratch by lazy { AttachmentScratch(directory) }
    private val intake by lazy { AttachmentIntake(scratch) }

    private fun files() = directory.listFiles().orEmpty().toList()

    /** A provider that answers at once, unless told otherwise. */
    private class Picked(
        val name: String? = null,
        val declaredSize: Long? = null,
        val bytes: () -> InputStream,
    ) : PickedContent {
        constructor(name: String?, bytes: ByteArray) : this(name, bytes.size.toLong(), { ByteArrayInputStream(bytes) })

        var opened = 0
        var declare: () -> DeclaredFile? = { DeclaredFile(name, declaredSize) }

        @Volatile
        var cancelled = false

        override fun declared() = declare()
        override fun open(): InputStream {
            opened += 1
            return bytes()
        }

        override fun cancel() {
            cancelled = true
        }
    }

    /** [head], then zeros up to [size]. Counts what is asked of it. */
    private class Bytes(private val head: ByteArray, private val size: Long) : InputStream() {
        var given = 0L
        override fun read() = throw UnsupportedOperationException()
        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            if (given == size) return -1
            val given = minOf(count.toLong(), size - given).toInt()
            for (index in 0 until given) buffer[offset + index] = head.getOrElse((this.given + index).toInt()) { 0 }
            this.given += given
            return given
        }
    }

    private fun accept(picked: Picked, origin: PickOrigin = DOCUMENTS) = runBlocking { intake.accept(picked, origin) }

    private fun taken(result: IntakeResult): Attachment = (result as IntakeResult.Taken).attachment

    private fun assertRefused(reason: AttachmentRefusal, picked: Picked, origin: PickOrigin = DOCUMENTS) {
        assertEquals(IntakeResult.Refused(reason), accept(picked, origin))
        assertEquals("nothing is left of it", emptyList<File>(), files())
    }

    // The checks

    @Test
    fun aDocumentIsTakenAsItIsUnderItsName() {
        val bytes = "%PDF-1.7 synthetic".toByteArray()
        val taken = taken(accept(Picked("Report.pdf", bytes))) as PreparedAttachment
        assertEquals(PreparedAttachment(taken.file, "Report.pdf", "application/pdf", bytes.size.toLong()), taken)
        assertArrayEquals(bytes, taken.file.readBytes())
        assertTrue(scratch.contains(taken.file))
        assertFalse("nobody changes it afterwards", taken.file.canWrite())
        for (printed in listOf(taken.toString(), OriginalPicture(taken.file).toString(), DeclaredFile("Report.pdf", 1).toString())) {
            assertFalse(printed, "Report" in printed || "pdf" in printed || taken.file.name in printed)
        }
    }

    @Test
    fun aNameIsNeverAPath() {
        val taken = taken(accept(Picked("../../databases/evil.txt", "text".toByteArray()))) as PreparedAttachment
        assertEquals("evil.txt", taken.name)
        assertEquals(directory, taken.file.parentFile)
        assertFalse("evil" in taken.file.name)
        assertNotEquals(taken.file, taken(accept(Picked("evil.txt", "text".toByteArray()))).file)
    }

    @Test
    fun aPictureUnderAnyAllowedNameTakesThePhotoRules() {
        for (name in listOf("photo.jpg", "Report.pdf")) {
            assertTrue(name, taken(accept(Picked(name, AttachmentTypesTest.JPEG))) is OriginalPicture)
        }
        scratch.purge()
        assertRefused(UNSUPPORTED_TYPE, Picked("Report.md", AttachmentTypesTest.JPEG))
        assertRefused(UNSUPPORTED_TYPE, Picked("notes.jpg", "just text".toByteArray()))
        assertRefused(PICTURE_TOO_LARGE, Picked("Report.pdf") { Bytes(AttachmentTypesTest.JPEG, PicturePreparer.MAX_RAW_BYTES + 1) })
    }

    @Test
    fun aPictureThatCannotBeSanitizedIsRefusedUnderAnyName() {
        assertRefused(UNSUPPORTED_TYPE, Picked("drawing.xml", "<svg width=\"1\"/>".toByteArray()))
        assertRefused(UNSUPPORTED_TYPE, Picked("Clip.pdf", AttachmentTypesTest.webP("VP8X", flags = 2)))
        assertRefused(UNSUPPORTED_TYPE, Picked("still.webp", AttachmentTypesTest.webP("VP8X", flags = 2)), PHOTO_LIBRARY)
        assertTrue(taken(accept(Picked("data.xml", "<?xml version=\"1.0\"?><note/>".toByteArray()))) is PreparedAttachment)
    }

    @Test
    fun aPhotoGoesByItsBytesAndIsNotAskedForItsName() {
        val photo = Picked("photo.txt", AttachmentTypesTest.PNG).apply { declare = { throw SecurityException() } }
        assertTrue(taken(accept(photo, PHOTO_LIBRARY)) is OriginalPicture)
        scratch.purge()
        // A video of the library is no photo.
        for (bytes in listOf("not a picture".toByteArray(), AttachmentTypesTest.ftyp("isom", "mp42"), ByteArray(0))) {
            assertRefused(UNSUPPORTED_TYPE, Picked("photo.jpg", bytes), PHOTO_LIBRARY)
        }
    }

    @Test
    fun theTypeIsCheckedBeforeTheSize() {
        val tooLarge = AttachmentTypes.MAX_FILE_BYTES + 1
        for ((name, size, reason) in listOf(
            Triple("notes.md", tooLarge, UNSUPPORTED_TYPE),
            Triple("Big.pdf", tooLarge, FILE_TOO_LARGE),
            Triple("Big.jpg", PicturePreparer.MAX_RAW_BYTES + 1, PICTURE_TOO_LARGE),
        )) {
            val picked = Picked(name, size) { throw AssertionError() }
            assertRefused(reason, picked)
            assertEquals("$name is not even copied", 0, picked.opened)
        }
        // Whatever was declared, the bytes that did arrive decide in the same order.
        assertRefused(UNSUPPORTED_TYPE, Picked("notes.jpg") { Bytes(ByteArray(0), tooLarge) })
        assertRefused(UNSUPPORTED_TYPE, Picked { Bytes(ByteArray(0), tooLarge) }, PHOTO_LIBRARY)
        assertRefused(PICTURE_TOO_LARGE, Picked { Bytes(AttachmentTypesTest.PNG, tooLarge) }, PHOTO_LIBRARY)
    }

    @Test
    fun anEmptyFileIsRefused() {
        assertRefused(EMPTY, Picked("Report.pdf", ByteArray(0)))
        assertRefused("a declared size excuses nothing", EMPTY, Picked("Report.pdf", 9L) { ByteArrayInputStream(ByteArray(0)) })
    }

    private fun assertRefused(message: String, reason: AttachmentRefusal, picked: Picked) =
        assertEquals(message, IntakeResult.Refused(reason), accept(picked))

    // Videos of the photo library

    /** Says in its movie and around it where it was taken. */
    private val marked = TestMp4().apply {
        movieBoxes = listOf(box("udta", box("\u00a9xyz", text(MARKER))))
        trailer = text(MARKER)
    }.build()

    /** Named by the time it was taken, and nothing may ask. */
    private fun video(bytes: ByteArray = marked) =
        Picked("PXL_20261223_153000.mp4", bytes).apply { declare = { throw AssertionError("asked for its name") } }

    @Test
    fun aVideoOfTheLibraryIsTakenCleanAndUnderARandomName() {
        assertTrue(MARKER in marked)
        val told = mutableListOf<List<File>>()
        val result = runBlocking { intake.accept(video(), PHOTO_LIBRARY_WITH_VIDEOS) { told += files() } }
        val taken = taken(result) as PreparedAttachment
        assertEquals("what was picked is gone", listOf(taken.file), files())
        val bytes = taken.file.readBytes()
        assertFalse(MARKER in bytes)
        assertEquals(ReadMp4(marked).video.samples.map { it.bytes }, ReadMp4(bytes).video.samples.map { it.bytes })
        assertEquals("video/mp4" to bytes.size.toLong(), taken.mimeType to taken.byteCount)
        assertTrue(taken.name, Regex("[0-9a-f]{32}\\.mp4").matches(taken.name))
        assertFalse(taken.file.canWrite())
        assertEquals("said once, before the cleaning", 1, told.single().size)
        assertNotEquals("another name for the same video", taken.name, (taken(accept(video(), PHOTO_LIBRARY_WITH_VIDEOS)) as PreparedAttachment).name)
    }

    @Test
    fun theBytesSayWhetherItIsAPictureOrAVideo() {
        val picture = accept(Picked("clip.mp4", AttachmentTypesTest.JPEG), PHOTO_LIBRARY_WITH_VIDEOS)
        assertTrue(taken(picture) is OriginalPicture)
        // Also when they come one at a time.
        val slow = object : ByteArrayInputStream(marked) {
            override fun read(buffer: ByteArray, offset: Int, count: Int) = super.read(buffer, offset, minOf(count, 1))
        }
        val video = taken(accept(Picked("photo.jpg") { slow }, PHOTO_LIBRARY_WITH_VIDEOS))
        assertEquals("video/mp4", (video as PreparedAttachment).mimeType)
        assertFalse(MARKER in video.file.readBytes())
        scratch.purge()
        for (bytes in listOf(text("neither"), ByteArray(0), AttachmentTypesTest.ftyp("avif", "mif1"))) {
            assertRefused(UNSUPPORTED_TYPE, Picked("clip.mp4", bytes), PHOTO_LIBRARY_WITH_VIDEOS)
        }
        assertRefused(PICTURE_TOO_LARGE, Picked { Bytes(AttachmentTypesTest.PNG, PicturePreparer.MAX_RAW_BYTES + 1) }, PHOTO_LIBRARY_WITH_VIDEOS)
    }

    @Test
    fun aVideoThatCannotBeCleanedIsAFailedLoadAndNothingOfItIsLeft() {
        val refused = mapOf<String, TestMp4.() -> Unit>(
            "QuickTime" to { brands = listOf("qt  ") },
            "another codec" to { video.entry = TestMp4.videoEntry("av01", box("av1C", ByteArray(4))) },
            "damaged" to { audio.shift = { chunk, place -> if (chunk == 0) 4 else place } },
        )
        for ((what, change) in refused) {
            assertEquals(what, IntakeResult.Refused(FILE_LOAD_FAILED), accept(video(TestMp4().apply(change).build()), PHOTO_LIBRARY_WITH_VIDEOS))
            assertEquals(what, emptyList<File>(), files())
        }
        for (reason in VideoCleaningException.Reason.entries) {
            val failing = AttachmentIntake(scratch, cleanVideo = { throw VideoCleaningException(reason) })
            val expected = if (reason == VideoCleaningException.Reason.TOO_LARGE) FILE_TOO_LARGE else FILE_LOAD_FAILED
            assertEquals("$reason", IntakeResult.Refused(expected), runBlocking { failing.accept(video(), PHOTO_LIBRARY_WITH_VIDEOS) })
            assertEquals("$reason", emptyList<File>(), files())
        }
        // The provider fails once it is known to be a video.
        val halfWay = Picked {
            object : ByteArrayInputStream(marked) {
                override fun read(buffer: ByteArray, offset: Int, count: Int) = super.read(buffer, offset, count).also { if (it < 0) throw IOException() }
            }
        }
        assertRefused(FILE_LOAD_FAILED, halfWay, PHOTO_LIBRARY_WITH_VIDEOS)
        // Also within its first bytes.
        val atOnce = Picked {
            object : ByteArrayInputStream(marked) {
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int =
                    if (pos > 0) throw IOException() else super.read(buffer, offset, 100)
            }
        }
        assertRefused(FILE_LOAD_FAILED, atOnce, PHOTO_LIBRARY_WITH_VIDEOS)
    }

    @Test
    fun aVideoOverTheLimitIsTooLargeBeforeAndAfterTheCleaning() {
        val limit = AttachmentTypes.MAX_FILE_BYTES
        val endless = Bytes(marked, Long.MAX_VALUE)
        val untouched = AttachmentIntake(scratch, cleanVideo = { throw AssertionError() })
        assertEquals(IntakeResult.Refused(FILE_TOO_LARGE), runBlocking { untouched.accept(Picked { endless }, PHOTO_LIBRARY_WITH_VIDEOS) })
        assertEquals("it is not read to its end", limit + 1, endless.given)
        assertEquals(emptyList<File>(), files())

        for ((size, reason) in listOf(limit + 1 to FILE_TOO_LARGE, 0L to FILE_LOAD_FAILED)) {
            val written = AttachmentIntake(scratch, cleanVideo = { cleaned(size) })
            assertEquals(IntakeResult.Refused(reason), runBlocking { written.accept(video(), PHOTO_LIBRARY_WITH_VIDEOS) })
            assertEquals(emptyList<File>(), files())
        }
        val exact = AttachmentIntake(scratch, cleanVideo = { cleaned(limit) })
        assertEquals(limit, (taken(runBlocking { exact.accept(video(), PHOTO_LIBRARY_WITH_VIDEOS) }) as PreparedAttachment).byteCount)
    }

    /** What a cleaner could have written, of [size] bytes that take no room. */
    private fun cleaned(size: Long): File {
        val (file, output) = scratch.create(scratch.generation, "mp4")
        output.close()
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        return file
    }

    @Test(timeout = 30_000)
    fun aVideoCancelledWhileItIsCopiedOrCleanedLeavesNothing() = runBlocking {
        val hangs = CountDownLatch(1)
        val copying = CompletableDeferred<Unit>()
        val hanging = Picked {
            object : ByteArrayInputStream(marked) {
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    if (pos >= AttachmentTypes.HEADER_BYTES) {
                        copying.complete(Unit)
                        hangs.await()
                    }
                    return super.read(buffer, offset, count)
                }
            }
        }
        val cleaning = CompletableDeferred<Unit>()
        val waiting = AttachmentIntake(scratch, cleanVideo = { cleaning.complete(Unit); CompletableDeferred<File>().await() })
        // And at the last moment: there is a clean file, and the caller is gone as it comes.
        val done = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val finished = AttachmentIntake(scratch, cleanVideo = { withContext(NonCancellable) { cleaned(9).also { done.complete(Unit); goOn.await() } } })
        try {
            for ((picked, by, reached) in listOf(Triple(hanging, intake, copying), Triple(video(), waiting, cleaning), Triple(video(), finished, done))) {
                val caller = async(Dispatchers.Default) { by.accept(picked, PHOTO_LIBRARY_WITH_VIDEOS) }
                reached.await()
                assertTrue(files().isNotEmpty())
                caller.cancel()
                // Only for the case that waits for it: completed by an earlier one, it would let the caller end before it is cancelled.
                if (by === finished) goOn.complete(Unit)
                caller.join()
                assertTrue(caller.isCancelled)
                assertEquals(emptyList<File>(), files())
            }
        } finally {
            // Its thread is one of all tests'.
            hangs.countDown()
            // Its cleaner cannot be cancelled: without this a failure above would end as a timeout.
            goOn.complete(Unit)
        }
        delay(200)
        assertEquals("nor does the copy left behind add one", emptyList<File>(), files())
    }

    @Test
    fun aPurgeWhileAVideoIsCopiedOrCleanedLeavesNothing() {
        val copied = Picked { object : ByteArrayInputStream(marked) { override fun close() = scratch.purge() } }
        assertRefused(PHOTO_LOAD_FAILED, copied, PHOTO_LIBRARY_WITH_VIDEOS)
        val cleaner = VideoCleaner(scratch)
        for (clean in listOf<suspend (File) -> File>(
            { scratch.purge(); cleaner.clean(it) },
            { staged -> cleaner.clean(staged).also { scratch.purge() } },
        )) {
            val purged = AttachmentIntake(scratch, cleanVideo = clean)
            assertEquals(IntakeResult.Refused(PHOTO_LOAD_FAILED), runBlocking { purged.accept(video(), PHOTO_LIBRARY_WITH_VIDEOS) })
            assertEquals(emptyList<File>(), files())
        }
    }

    /** A phone without the photo picker opens the document picker, which can return a video for either. */
    @Test
    fun aVideoIsNeitherACoverNorAnAvatar() {
        val untouched = AttachmentIntake(scratch, cleanVideo = { throw AssertionError() })
        assertEquals(IntakeResult.Refused(UNSUPPORTED_TYPE), runBlocking { untouched.accept(video(), PHOTO_LIBRARY) })
        assertEquals(emptyList<File>(), files())

        var written = 0
        val counting = AttachmentScratch(directory) { file -> file.outputStream().also { written += 1 } }
        val avatars = DeviceAvatarTools(counting, uploadAlone = { throw AssertionError() })
        assertEquals(AvatarPick.NotAPicture, runBlocking { avatars.open(video()) })
        assertEquals("only the copy, which is gone: it was not even cleaned", 1, written)
        assertEquals(emptyList<File>(), files())
    }

    // The copy

    @Test
    fun theCopyStopsAtTheLimitWhateverWasDeclared() {
        val limit = AttachmentTypes.MAX_FILE_BYTES
        val endless = Bytes(ByteArray(0), Long.MAX_VALUE)
        assertRefused(FILE_TOO_LARGE, Picked("Big.pdf", 10L) { endless })
        assertEquals("one byte more than allowed is asked for", limit + 1, endless.given)

        val exact = taken(accept(Picked("Exact.pdf", null) { Bytes(ByteArray(0), limit) })) as PreparedAttachment
        assertEquals(limit, exact.byteCount)
        assertEquals(limit, exact.file.length())
    }

    @Test
    fun aProviderThatFailsIsAFailedLoad() {
        val halfWay = {
            object : InputStream() {
                private var left = 100_000
                override fun read() = throw UnsupportedOperationException()
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    if (left == 0) throw IOException("half way")
                    return minOf(count, left).also { left -= it }
                }
            }
        }
        for (open in listOf(halfWay, { throw SecurityException() }, { throw IOException() })) {
            assertRefused(PHOTO_LOAD_FAILED, Picked(null, null, open), PHOTO_LIBRARY)
            assertRefused(FILE_LOAD_FAILED, Picked("Report.pdf", null, open))
        }
        val bytes = "text".toByteArray()
        assertRefused(FILE_LOAD_FAILED, Picked("a.txt", bytes).apply { declare = { null } })
        assertRefused(FILE_LOAD_FAILED, Picked("a.txt", bytes).apply { declare = { throw IllegalStateException() } })
    }

    @Test
    fun aFullDiskIsAFailedLoadAndLeavesNothing() {
        val full = AttachmentScratch(directory) { file ->
            object : OutputStream() {
                private val output = file.outputStream()
                private var room = 100_000
                override fun write(byte: Int) = throw UnsupportedOperationException()
                override fun write(bytes: ByteArray, offset: Int, count: Int) {
                    if (count > room) throw IOException("ENOSPC")
                    room -= count
                    output.write(bytes, offset, count)
                }

                override fun close() = output.close()
            }
        }
        val picked = Picked("Big.pdf") { Bytes(ByteArray(0), 1_000_000) }
        assertEquals(IntakeResult.Refused(FILE_LOAD_FAILED), runBlocking { AttachmentIntake(full).accept(picked, DOCUMENTS) })
        assertEquals(emptyList<File>(), files())
    }

    @Test(timeout = 30_000)
    fun aCancelledCallerWaitsForNoProvider() = runBlocking {
        val hangs = CountDownLatch(1)
        for (picked in listOf(
            Picked("a.txt", ByteArray(0)).apply { declare = { hangs.await(); null } },
            Picked("a.txt") { hangs.await(); ByteArrayInputStream(ByteArray(9)) },
            Picked("a.txt") {
                object : InputStream() {
                    private var reads = 0
                    override fun read() = throw UnsupportedOperationException()
                    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                        when (reads++) {
                            0 -> Unit
                            1 -> hangs.await()
                            else -> return -1
                        }
                        return count
                    }
                }
            },
        )) {
            val started = CountDownLatch(1)
            val watched = object : PickedContent by picked {
                override fun declared() = picked.also { started.countDown() }.declared()
            }
            val caller = async(Dispatchers.Default) { intake.accept(watched, DOCUMENTS) }
            started.await()
            // Whether it got to the copy or not, the outcome is the same.
            Thread.sleep(50)
            caller.cancel()
            try {
                caller.await()
                fail("not cancelled")
            } catch (_: CancellationException) {
                assertTrue("the provider is told", picked.cancelled)
                assertEquals(emptyList<File>(), files())
            }
        }
        // The provider lets go of the threads left behind: they add nothing.
        hangs.countDown()
        Thread.sleep(200)
        assertEquals(emptyList<File>(), files())
    }

    @Test(timeout = 30_000)
    fun providersThatHangHoldUpNothingButOtherPicks() = runBlocking {
        val letGo = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val entered = AtomicInteger()
        try {
            // A pick that will have to be refused, which deletes its file.
            val copied = CountDownLatch(1)
            val refused = async(Dispatchers.Default) {
                intake.accept(Picked("notes.jpg") { copied.countDown(); finish.await(); ByteArrayInputStream(ByteArray(9)) }, DOCUMENTS)
            }
            copied.await()
            // More than Dispatchers.IO has threads.
            val hung = List(100) {
                val picked = Picked("a.txt", ByteArray(0)).apply { declare = { entered.incrementAndGet(); letGo.await(); null } }
                async(Dispatchers.Default) { intake.accept(picked, DOCUMENTS) }
            }
            while (entered.get() < 3) delay(10)
            delay(200)
            finish.countDown()
            assertEquals(IntakeResult.Refused(UNSUPPORTED_TYPE), withTimeout(5_000) { refused.await() })
            assertEquals(emptyList<File>(), files())

            while (entered.get() < 4) delay(10)
            withTimeout(5_000) {
                // Those that hang and those that wait for a place.
                hung.forEach { it.cancelAndJoin() }
                withContext(Dispatchers.IO) { }
            }
            assertEquals(4, entered.get())
        } finally {
            finish.countDown()
            letGo.countDown()
        }
    }

    // The files' lifetime

    @Test
    fun aDroppedAttachmentsFileGoesAndNoOther() {
        val first = taken(accept(Picked("a.txt", "a".toByteArray()))).file
        val second = taken(accept(Picked("b.txt", "b".toByteArray()))).file
        scratch.remove(first)
        assertEquals(listOf(second), files())

        val foreign = folder.newFile()
        for (file in listOf(foreign, File(directory, "../${foreign.name}"), directory)) scratch.remove(file)
        assertTrue(foreign.exists() && second.exists())
    }

    @Test
    fun aPurgeEmptiesTheDirectoryAndStopsTheCopiesUnderWay() {
        accept(Picked("a.txt", "a".toByteArray()))
        // The user signs out: before the copy has a file, and while it is written.
        val before = Picked("b.txt") { scratch.purge(); ByteArrayInputStream(ByteArray(9)) }
        val during = Picked("c.txt") {
            object : InputStream() {
                private var isPurged = false
                override fun read() = throw UnsupportedOperationException()
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    if (isPurged) return -1
                    isPurged = true
                    assertEquals(1, files().size)
                    scratch.purge()
                    return count
                }
            }
        }
        assertRefused(FILE_LOAD_FAILED, before)
        assertRefused(FILE_LOAD_FAILED, during)
        // And while the provider has not even said what it is.
        assertRefused(FILE_LOAD_FAILED, Picked("e.txt", ByteArray(9)).apply { declare = { scratch.purge(); DeclaredFile("e.txt", 9) } })
        // And when the copy is whole, but the provider's stream is not closed yet.
        for ((origin, reason) in listOf(DOCUMENTS to FILE_LOAD_FAILED, PHOTO_LIBRARY to PHOTO_LOAD_FAILED)) {
            val closing = Picked("f.jpg") {
                object : ByteArrayInputStream(AttachmentTypesTest.JPEG) {
                    override fun close() = scratch.purge()
                }
            }
            assertRefused(reason, closing, origin)
        }
        assertTrue("what comes after it is kept", taken(accept(Picked("d.txt", ByteArray(9)))).file.exists())
    }
}
