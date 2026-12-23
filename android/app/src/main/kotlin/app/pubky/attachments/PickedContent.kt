package app.pubky.attachments

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.IOException
import java.io.InputStream

/** What a provider says of a file. Neither is trusted: the name is never a path, and the size ends no copy and excuses none. */
data class DeclaredFile(val name: String?, val size: Long?) {
    override fun toString(): String = "DeclaredFile(<redacted>)"
}

/**
 * One picked item, in the hands of another app: each call may block for as long as that app likes, and throw anything. Used once.
 * The app's is [UriContent].
 */
interface PickedContent {
    /** Null when the provider knows no such item. */
    fun declared(): DeclaredFile?

    fun open(): InputStream

    /** Nobody waits any more: makes a call under way end, where the provider lets it. From any thread. */
    fun cancel()
}

/**
 * A `content:` address. Any other scheme is refused, and so is what leads back into this app, by its own provider or by a file of its
 * own private storage: whoever gives the address must not get this app to publish what only it can read.
 */
class UriContent(private val context: Context, private val uri: Uri) : PickedContent {
    private val signal = CancellationSignal()

    override fun declared(): DeclaredFile? {
        checkForeign()
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return context.contentResolver.query(uri, columns, null, null, null, signal)?.use { row ->
            if (!row.moveToFirst()) return null
            val name = row.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val size = row.getColumnIndex(OpenableColumns.SIZE)
            DeclaredFile(
                name = if (name < 0) null else row.getString(name),
                size = if (size < 0 || row.isNull(size)) null else row.getLong(size),
            )
        }
    }

    override fun open(): InputStream {
        checkForeign()
        val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r", signal) ?: throw IOException()
        try {
            val path = Os.readlink("/proc/self/fd/${descriptor.parcelFileDescriptor.fd}")
            if (isPrivatePath(path, context.packageName)) throw IOException()
            return CancellableStream(descriptor, signal)
        } catch (error: Exception) {
            descriptor.close()
            throw error
        }
    }

    override fun cancel() = signal.cancel()

    private fun checkForeign() {
        // The resolver drops a user's id before the authority ("0@authority"), so it is dropped here too.
        val authority = uri.authority?.substringAfterLast('@')
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || authority.isNullOrEmpty()) throw IOException()
        if (context.packageManager.resolveContentProvider(authority, 0)?.packageName == context.packageName) throw IOException()
    }
}

/** Whether [path], of an open file, is in the internal storage of [packageName], under whichever of its names. */
internal fun isPrivatePath(path: String, packageName: String): Boolean =
    (path.startsWith("/data/") || path.startsWith("/mnt/expand/")) && packageName in path.split('/')

/**
 * The bytes of [descriptor]. A read of a pipe whose writer says nothing would last until it does, and closing the pipe does not end it, so
 * this waits for data in short turns and looks at [signal] between them. A provider that reports a failure instead of the end is a failure,
 * and so is the end of a part of a file before the length its descriptor declares.
 */
private class CancellableStream(private val descriptor: AssetFileDescriptor, private val signal: CancellationSignal) : InputStream() {
    private val input = descriptor.createInputStream()
    private val length = descriptor.declaredLength
    private var total = 0L
    private val poll = arrayOf(
        StructPollfd().apply {
            fd = descriptor.fileDescriptor
            events = OsConstants.POLLIN.toShort()
        },
    )

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
        // The end of a part of a file. Its writer may still have the pipe open.
        if (length != AssetFileDescriptor.UNKNOWN_LENGTH && total >= length) return -1
        awaitData()
        val read = input.read(buffer, offset, count)
        if (read < 0) {
            descriptor.parcelFileDescriptor.run { if (canDetectErrors()) checkError() }
            if (length != AssetFileDescriptor.UNKNOWN_LENGTH && total < length) throw IOException()
        } else {
            total += read
        }
        return read
    }

    private fun awaitData() {
        while (true) {
            signal.throwIfCanceled()
            val ready = try {
                Os.poll(poll, POLL_MILLIS)
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.EINTR) throw error
                0
            }
            if (ready > 0) return
        }
    }

    override fun close() = input.close()

    private companion object {
        const val POLL_MILLIS = 200
    }
}
