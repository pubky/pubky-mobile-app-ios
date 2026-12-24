package app.pubky.attachments

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.attachments.AttachmentRefusal.FILE_LOAD_FAILED
import app.pubky.attachments.AttachmentRefusal.FILE_TOO_LARGE
import app.pubky.attachments.AttachmentRefusal.PHOTO_LOAD_FAILED
import app.pubky.attachments.PickOrigin.DOCUMENTS
import app.pubky.attachments.PickOrigin.PHOTO_LIBRARY
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** [UriContent] and the copy made of it, over the platform's resolver, descriptors and pipes. */
@RunWith(AndroidJUnit4::class)
class StagingTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @get:Rule
    val folder = TemporaryFolder(app.cacheDir)

    private val provider = TestProvider(app)
    private val directory by lazy { File(folder.root, "attachments") }
    private val intake by lazy { AttachmentIntake(AttachmentScratch(directory)) }
    private val hold = CountDownLatch(1)

    @After
    fun letGo() = hold.countDown()

    private fun files() = directory.listFiles().orEmpty().map { it.name }

    private fun accept(origin: PickOrigin = DOCUMENTS, address: Uri = provider.uri) =
        runBlocking { withTimeout(60_000) { intake.accept(provider.content(address), origin) } }

    private fun assertRefused(reason: AttachmentRefusal, result: IntakeResult) {
        assertEquals(IntakeResult.Refused(reason), result)
        assertEquals("no part of it is left", emptyList<String>(), files())
    }

    @Test
    fun aFileArrivesWholeWhateverSizeIsDeclared() {
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        provider.serve(bytes).name = "Report.pdf"
        for (declared in listOf(null, 7L, 90_000_000L)) {
            provider.size = declared
            val taken = (accept() as IntakeResult.Taken).attachment as PreparedAttachment
            assertEquals(bytes.size.toLong(), taken.byteCount)
            assertArrayEquals("declared $declared", bytes, taken.file.readBytes())
        }
    }

    @Test
    fun anEndlessStreamIsCutAtTheLimit() {
        provider.name = "Report.pdf"
        provider.size = 10
        var sent = 0L
        provider.write = { output -> val zeros = ByteArray(65_536); while (true) { output.write(zeros); sent += zeros.size } }
        assertRefused(FILE_TOO_LARGE, accept())
        assertTrue("the writer is told", provider.written.await(10, TimeUnit.SECONDS))
        assertTrue("$sent", sent <= AttachmentTypes.MAX_FILE_BYTES + 1_048_576)
    }

    @Test
    fun aFailureHalfWayIsNotAShortFile() {
        provider.serve(ByteArray(100_000)).name = "Report.pdf"
        provider.failure = "synthetic"
        assertRefused(FILE_LOAD_FAILED, accept())
        provider.open = { null }
        assertRefused(FILE_LOAD_FAILED, accept())
        provider.open = { throw FileNotFoundException() }
        assertRefused(PHOTO_LOAD_FAILED, accept(PHOTO_LIBRARY))
    }

    @Test
    fun aPartOfAFileIsTakenWholeOrNotAtAll() {
        val bytes = ByteArray(50_000) { (it % 251).toByte() }
        // Not in the private storage, which is refused.
        val shared = File(app.externalCacheDir, "staging-part-test").apply { writeBytes(bytes) }
        try {
            provider.name = "Report.pdf"
            provider.open = { ParcelFileDescriptor.open(shared, ParcelFileDescriptor.MODE_READ_ONLY) }
            provider.part = 0L to 100_000L
            assertRefused(FILE_LOAD_FAILED, accept())
            for ((start, length) in listOf(0L to 50_000L, 10_000L to 30_000L)) {
                provider.part = start to length
                val taken = (accept() as IntakeResult.Taken).attachment
                assertArrayEquals(bytes.copyOfRange(start.toInt(), (start + length).toInt()), taken.file.readBytes())
            }
        } finally {
            shared.delete()
        }
    }

    @Test
    fun aProviderThatHangsHoldsNoCancelledCaller() = runBlocking {
        provider.name = "Report.pdf"
        // Before it opens anything, and in the middle of the bytes with the pipe left open.
        val reached = List(2) { CompletableDeferred<Unit>() }
        val stages: List<() -> Unit> = listOf(
            { provider.open = { reached[0].complete(Unit); hold.await(); null } },
            {
                provider.open = { ParcelFileDescriptor.createPipe().let { (reader, writer) ->
                    ParcelFileDescriptor.AutoCloseOutputStream(writer.dup()).use { it.write(ByteArray(1_000)) }
                    reached[1].complete(Unit)
                    held = writer
                    reader
                } }
            },
        )
        for ((stage, prepare) in stages.withIndex()) {
            prepare()
            val caller = async(Dispatchers.Default) { intake.accept(provider.content(), DOCUMENTS) }
            withTimeout(10_000) { reached[stage].await() }
            delay(300)
            assertTrue("it waits", caller.isActive)
            caller.cancel()
            withTimeout(5_000) {
                try {
                    caller.await()
                    fail("not cancelled")
                } catch (_: CancellationException) {
                    assertEquals(emptyList<String>(), files())
                }
            }
        }
        hold.countDown()
        delay(500)
        assertEquals("nor does the copy left behind add one", emptyList<String>(), files())
        held?.close()
        Unit
    }

    /** The end of a pipe nobody writes to any more, kept open. */
    private var held: ParcelFileDescriptor? = null

    // What must not be published

    @Test
    fun onlyAnotherAppsContentIsAccepted() {
        val text = "synthetic".toByteArray()
        provider.serve(text).name = "notes.txt"
        assertTrue(accept() is IntakeResult.Taken)
        directory.listFiles()!!.forEach { it.delete() }

        // An authority of this app's own, with something behind it that would answer.
        val own = "${app.packageName}.androidx-startup"
        assertNotNull("the app has that provider", app.packageManager.resolveContentProvider(own, 0))
        val ownProvider = TestProvider(app, own).serve(text).apply { name = "notes.txt" }
        for (address in listOf("content://$own/item", "content://0@$own/item")) {
            assertRefused(FILE_LOAD_FAILED, runBlocking { intake.accept(ownProvider.content(Uri.parse(address)), DOCUMENTS) })
        }
        for (address in listOf("file:///system/etc/hosts", "https://example.invalid/notes.txt", "content:///item", "notes.txt")) {
            assertRefused(FILE_LOAD_FAILED, accept(address = Uri.parse(address)))
        }
    }

    @Test
    fun aFileOfThisAppsOwnIsRefusedWhoeverHandsItOver() {
        val secret = folder.newFile().apply { writeText("synthetic secret") }
        provider.name = "notes.txt"
        provider.open = { ParcelFileDescriptor.open(secret, ParcelFileDescriptor.MODE_READ_ONLY) }
        assertRefused(FILE_LOAD_FAILED, accept())

        // The same through a file that is not.
        val shared = File(app.externalCacheDir, "staging-test").apply { writeText("synthetic") }
        try {
            provider.open = { ParcelFileDescriptor.open(shared, ParcelFileDescriptor.MODE_READ_ONLY) }
            assertTrue(accept() is IntakeResult.Taken)
        } finally {
            shared.delete()
        }
    }

    /** The one provider here in another process: the system's, which needs no permission for what the app itself put there. */
    @Test
    fun aPictureOfTheMediaStoreIsStaged() {
        val png = TestPictures.png(TestPictures.marked(40, 30))
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "pubky-synthetic-${UUID.randomUUID()}.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
        }
        val address = app.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        try {
            app.contentResolver.openOutputStream(address)!!.use { it.write(png) }
            val taken = runBlocking { intake.accept(UriContent(app, address), DOCUMENTS) } as IntakeResult.Taken
            assertTrue(taken.attachment is OriginalPicture)
            assertArrayEquals(png, taken.attachment.file.readBytes())
        } finally {
            app.contentResolver.delete(address, null, null)
        }
    }

    // Memory

    @Test
    fun stagingTheLargestFileHoldsNoCopyOnTheHeap() {
        val limit = AttachmentTypes.MAX_FILE_BYTES
        provider.name = "Clip.mp4"
        provider.write = { output -> val part = ByteArray(65_536); repeat((limit / part.size).toInt()) { output.write(part) } }
        val allocated = JavaHeap.allocatedBy {
            assertEquals(limit, ((accept() as IntakeResult.Taken).attachment as PreparedAttachment).byteCount)
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("staging-bytes", "$allocated") })
        assertTrue("$allocated bytes were allocated for $limit", allocated < limit / 10)
        assertTrue("the measure sees a copy", JavaHeap.allocatedBy { JavaHeap.sink = ByteArray(limit.toInt() / 4) } >= limit / 4)
    }
}

/** What is allocated on the Java heap, freed or not: a copy in parts counts as much as one in a piece. */
internal object JavaHeap {
    @Volatile
    var sink: Any? = null

    fun allocatedBy(work: () -> Unit): Long {
        val before = allocated()
        work()
        return (allocated() - before).also { sink = null }
    }

    private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
}
