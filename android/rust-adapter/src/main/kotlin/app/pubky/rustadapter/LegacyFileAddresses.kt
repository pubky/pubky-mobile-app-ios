package app.pubky.rustadapter

import app.pubky.rustadapter.ffi.ParsedPubkyUri
import app.pubky.rustadapter.ffi.SpecsException
import app.pubky.rustadapter.ffi.blobUri
import app.pubky.rustadapter.ffi.fileUri
import app.pubky.rustadapter.ffi.parseUri
import java.nio.charset.CharacterCodingException

/**
 * Whether an address is [owner]'s 0.x file record or blob, spelled exactly as the crate builds it: iOS `FileDeletionService.isOwn`.
 * Pure: no network, and no initialisation needed. An interface so that tests can stand in for the crate; the app's is
 * [RustLegacyFileAddresses].
 */
interface LegacyFileAddresses {
    /** `pubky://{owner}/pub/pubky.app/files/{id}`, whose content names the blob. */
    fun isRecord(url: String, owner: String): Boolean

    /** `pubky://{owner}/pub/pubky.app/blobs/{id}`. */
    fun isBlob(url: String, owner: String): Boolean
}

object RustLegacyFileAddresses : LegacyFileAddresses {
    override fun isRecord(url: String, owner: String) = isOwn(url, owner, "files", ::fileUri)

    override fun isBlob(url: String, owner: String) = isOwn(url, owner, "blobs", ::blobUri)

    private fun isOwn(url: String, owner: String, resource: String, build: (owner: String, id: String) -> String): Boolean {
        val parsed = parsed(url) ?: return false
        val id = parsed.resourceId
        return parsed.userId == owner && parsed.resource == resource && !id.isNullOrEmpty() && build(owner, id) == url
    }

    /** Null also for text that is not valid Unicode, which never reaches the crate. */
    private fun parsed(url: String): ParsedPubkyUri? = try {
        parseUri(url)
    } catch (_: SpecsException) {
        null
    } catch (_: CharacterCodingException) {
        null
    }
}
