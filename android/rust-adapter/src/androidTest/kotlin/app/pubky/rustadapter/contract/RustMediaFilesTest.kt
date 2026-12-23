package app.pubky.rustadapter.contract

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.rustadapter.GrantException
import app.pubky.rustadapter.MediaFileDescriptor
import app.pubky.rustadapter.RustMediaFiles
import app.pubky.rustadapter.contract.ContractFixtures.AUTHOR
import app.pubky.rustadapter.ffi.v1CreateFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.RandomAccessFile

/** [RustMediaFiles] against `v1_create_file`, which has the bytes themselves. */
@RunWith(AndroidJUnit4::class)
class RustMediaFilesTest {
    @get:Rule
    val folder = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test
    fun aPathIsDescribedAsItsBytesAre() = runBlocking {
        for ((size, type) in listOf(1 to "image/png", 65_536 to "video/mp4", 65_537 to "image/jpeg", 1 shl 20 to "text/xml")) {
            val bytes = ByteArray(size) { (it % 251).toByte() }
            val file = folder.newFile().apply { writeBytes(bytes) }
            val expected = v1CreateFile(AUTHOR, bytes, type)
                .let { MediaFileDescriptor(it.id, it.path, it.url, it.size.toLong(), it.contentHash) }
            assertEquals("$size", expected, RustMediaFiles.describe(AUTHOR, file.path, type))
            assertEquals("MediaFileDescriptor(<redacted>)", expected.toString())
        }
    }

    @Test
    fun whatCannotBeDescribedIsATypedFailure() {
        val empty = folder.newFile()
        val tooLarge = folder.newFile().apply { RandomAccessFile(this, "rw").use { it.setLength(104_857_601) } }
        assertFails<GrantException.Invalid> { RustMediaFiles.describe(AUTHOR, empty.path, "image/png") }
        assertFails<GrantException.Invalid> { RustMediaFiles.describe(AUTHOR, tooLarge.path, "image/png") }
        assertFails<GrantException.NotFound> { RustMediaFiles.describe(AUTHOR, "${empty.path}-none", "image/png") }
    }

    @Test
    fun aCancelledCallerGetsItsCancellation() {
        val large = folder.newFile().apply { RandomAccessFile(this, "rw").use { it.setLength(104_857_600) } }
        assertFails<CancellationException> {
            val described = async(start = CoroutineStart.UNDISPATCHED) { RustMediaFiles.describe(AUTHOR, large.path, "video/mp4") }
            described.cancel()
            described.await()
        }
    }

    private inline fun <reified E : Exception> assertFails(crossinline call: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) {
        try {
            runBlocking { call() }
        } catch (error: Exception) {
            if (error !is E) throw error
            return
        }
        fail("did not fail")
    }
}
