package app.pubky.attachments

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * Another app's provider as the resolver sees it: its query, its descriptors and its pipes are the platform's, but it runs in this
 * process, where a test can hold and count it. Not in the manifest: [client] is what reaches it.
 */
internal class TestProvider(private val app: Context, val authority: String = "app.pubky.test.pictures") : ContentProvider() {
    val uri: Uri = Uri.parse("content://$authority/item")
    var name: String? = null
    var size: Long? = null

    /** What is opened. A pipe of [write] unless told otherwise. */
    var open: () -> ParcelFileDescriptor? = { pipe() }
    var write: (OutputStream) -> Unit = {}

    /** The part of what is opened that is the item: where it starts and how long it is. All of it unless told otherwise. */
    var part = 0L to AssetFileDescriptor.UNKNOWN_LENGTH

    /** Reported to the reader once [write] has ended, instead of the end. */
    var failure: String? = null

    /** Ends once the writer of the last pipe has. */
    val written = CountDownLatch(1)

    /** The app's context, with a resolver that asks this for every address. */
    private val client: Context = object : ContextWrapper(app) {
        override fun getContentResolver(): ContentResolver = ContentResolver.wrap(this@TestProvider)
    }

    init {
        attachInfo(app, ProviderInfo().also { it.authority = authority })
    }

    fun content(address: Uri = uri) = UriContent(client, address)

    fun serve(bytes: ByteArray) = apply { write = { it.write(bytes) } }

    private fun pipe(): ParcelFileDescriptor {
        val (reader, writer) = ParcelFileDescriptor.createReliablePipe()
        val output = ParcelFileDescriptor.AutoCloseOutputStream(writer.dup())
        thread(isDaemon = true) {
            try {
                write(output)
            } catch (_: IOException) {
                // The reader has gone.
            } finally {
                // The status goes first: the reader looks for it at the end, which comes once both are closed.
                failure?.let(writer::closeWithError) ?: writer.close()
                output.close()
                written.countDown()
            }
        }
        return reader
    }

    override fun onCreate() = true

    override fun query(uri: Uri, columns: Array<String>?, selection: String?, arguments: Array<String>?, order: String?): Cursor =
        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf<Any?>(name, size)) }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = open()
    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? =
        openFile(uri, mode)?.let { AssetFileDescriptor(it, part.first, part.second) }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, arguments: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, arguments: Array<String>?) = 0
}
