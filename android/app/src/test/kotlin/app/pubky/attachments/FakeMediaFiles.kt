package app.pubky.attachments

import app.pubky.rustadapter.MediaFileDescriptor
import app.pubky.rustadapter.MediaFiles

/** Stands in for the crate: a file's address is made of its "content", the part of its name before a dash. */
internal class FakeMediaFiles : MediaFiles {
    var failure: (path: String) -> Exception? = { null }

    override suspend fun describe(author: String, filePath: String, mimeType: String): MediaFileDescriptor {
        failure(filePath)?.let { throw it }
        val id = filePath.substringAfterLast('/').substringBefore('-')
        return MediaFileDescriptor(id, "/$id", "fake://$author/file/$id", 1, "hash")
    }
}
