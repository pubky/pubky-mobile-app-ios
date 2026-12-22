package app.pubky

import app.pubky.moderation.Protections
import app.pubky.nexus.NexusReader
import app.pubky.pictures.Pictures
import java.util.UUID

/** What the shell shows posts from: the reads of one viewer, what is blurred and hidden for them, and the pictures. */
class Feed(
    val reader: NexusReader,
    val protections: Protections,
    val pictures: Pictures?,
) {
    /** No two feeds share it, in this process or another. */
    val id: String = UUID.randomUUID().toString()
}
