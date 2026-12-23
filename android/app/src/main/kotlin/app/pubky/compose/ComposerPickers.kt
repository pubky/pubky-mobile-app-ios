package app.pubky.compose

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.pubky.attachments.AttachmentRefusal
import app.pubky.attachments.PickOrigin
import app.pubky.attachments.UriContent

/** What opens the system's pickers for a composer. */
internal class ComposerPickers(val photos: () -> Unit, val files: () -> Unit)

/**
 * The system's pickers for [model], neither of which needs a permission. They are other apps' screens, and this activity can be rebuilt
 * while one is open: what was picked then arrives in the new one, once, and goes to the composer it was picked for, which has outlived the
 * activity. If the process was killed, that composer is gone, and what was picked is dropped: it would belong to another draft.
 *
 * Called outside the composer's window, whose saved state is another.
 */
@Composable
internal fun rememberComposerPickers(model: ComposerModel): ComposerPickers {
    val context = LocalContext.current.applicationContext
    var askedFor by rememberSaveable { mutableStateOf<String?>(null) }
    fun picked(uris: List<Uri>, origin: PickOrigin) {
        if (askedFor == model.id) model.attach(uris.map { UriContent(context, it) }, origin)
        askedFor = null
    }
    val photos = rememberLauncherForActivityResult(PickPhotos) { picked(it, PickOrigin.PHOTO_LIBRARY_WITH_VIDEOS) }
    val files = rememberLauncherForActivityResult(OpenMultipleDocuments()) { picked(it, PickOrigin.DOCUMENTS) }
    return remember(model, photos, files) {
        fun ask(refusal: AttachmentRefusal, launch: () -> Unit) {
            if (!model.canAttach) return
            askedFor = model.id
            try {
                launch()
            } catch (_: ActivityNotFoundException) {
                askedFor = null
                model.pickerFailed(refusal)
            }
        }
        ComposerPickers(
            photos = { ask(AttachmentRefusal.PHOTO_LOAD_FAILED) { photos.launch(PhotoRequest(model.attachments.room, withVideos = !model.isArticle)) } },
            // Of any type: providers name the types of the same file differently, so the name decides once it is picked.
            files = { ask(AttachmentRefusal.FILE_LOAD_FAILED) { files.launch(arrayOf("*/*")) } },
        )
    }
}

/** [room] is how many may be chosen. An article's cover is a picture. */
private class PhotoRequest(val room: Int, val withVideos: Boolean)

/**
 * The photo picker. It is asked for the right types and number, and one that does not know them can give others and more: what may be attached is
 * the composer's to say ([ComposerModel.attach]).
 */
private object PickPhotos : ActivityResultContract<PhotoRequest, List<Uri>>() {
    private val several = PickMultipleVisualMedia()

    override fun createIntent(context: Context, input: PhotoRequest): Intent {
        val request = PickVisualMediaRequest(if (input.withVideos) PickVisualMedia.ImageAndVideo else PickVisualMedia.ImageOnly)
        // The contract for several takes no limit of one.
        return if (input.room > 1) PickMultipleVisualMedia(input.room).createIntent(context, request) else PickVisualMedia().createIntent(context, request)
    }

    override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> = several.parseResult(resultCode, intent)
}
