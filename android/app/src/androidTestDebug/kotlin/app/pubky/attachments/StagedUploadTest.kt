package app.pubky.attachments

import android.content.Context
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pubky.rustadapter.MediaFileDescriptor
import app.pubky.rustadapter.RustMediaFiles
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

/** From a pick to the address it will have, over the platform and the crate. */
@RunWith(AndroidJUnit4::class)
class StagedUploadTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @get:Rule
    val folder = TemporaryFolder(app.cacheDir)

    private val provider = TestProvider(app).apply { name = "Clip.mp4" }
    private val intake by lazy { AttachmentIntake(AttachmentScratch(File(folder.root, "attachments"))) }

    private fun stageAndDescribe(): MediaFileDescriptor = runBlocking {
        withTimeout(120_000) {
            val taken = intake.accept(provider.content(), PickOrigin.DOCUMENTS) as IntakeResult.Taken
            val file = taken.attachment as PreparedAttachment
            RustMediaFiles.describe(AUTHOR, file.file.path, file.mimeType)
        }
    }

    /** `MediaIdsContractTest` (rust-adapter) has the same bytes and gets this from `v1_create_file`. */
    @Test
    fun aStagedFileHasTheAddressOfTheBytesPicked() {
        provider.serve(ByteArray(1_048_576) { (it % 251).toByte() })
        val described = stageAndDescribe()
        assertEquals("EK5M87YGGXV4SAE3D56TEGQBWC", described.id)
        assertEquals("dMtEH9CHdkypw2lNp0Lr4wy+swYKFwCcqBglx6jRA0M=", described.contentHash)
        assertEquals("pubky://$AUTHOR/pub/social/v1/files/EK5M87YGGXV4SAE3D56TEGQBWC.mp4", described.url)
        assertEquals(1_048_576L, described.size)
    }

    @Test
    fun stagingAndHashingTheLargestFileHoldNoCopyOnTheHeap() {
        val limit = AttachmentTypes.MAX_FILE_BYTES
        provider.write = { output -> val part = ByteArray(65_536); repeat((limit / part.size).toInt()) { output.write(part) } }
        val allocated = JavaHeap.allocatedBy { assertEquals(limit, stageAndDescribe().size) }
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(0, Bundle().apply { putString("staging-and-hashing-bytes", "$allocated") })
        assertTrue("$allocated bytes were allocated for $limit", allocated < limit / 10)
    }

    private companion object {
        const val AUTHOR = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy"
    }
}
