package app.pubky.rustadapter.contract

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pubky.rustadapter.contract.ContractFixtures.AUTHOR
import app.pubky.rustadapter.contract.ContractFixtures.assertSpecsValidation
import app.pubky.rustadapter.ffi.mediaTypeForFilename
import app.pubky.rustadapter.ffi.v1CreateFile
import app.pubky.rustadapter.ffi.v1HashBytes
import app.pubky.rustadapter.ffi.v1MediaFilename
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Content-addressed media across the generated Kotlin bindings: `v1_create_file`, `v1_hash_bytes`, `v1_media_filename`
 * and `media_type_for_filename` (`rust/pubky-app-specs-ffi/src/social_v1.rs`). A media ID is the first 16 bytes of the
 * BLAKE3 hash in Crockford base32, the content hash all 32 in standard base64. The expected IDs were computed for this
 * test with a BLAKE3 implementation written apart from the crate, checked against the crate's own vector (`[1, 2]`) and
 * BLAKE3's published hashes of the empty input and of 1 025 and 2 049 bytes of its test pattern.
 */
@RunWith(AndroidJUnit4::class)
class MediaIdsContractTest {
    private class Vector(val name: String, val bytes: ByteArray, val id: String, val contentHash: String)

    @Test
    fun knownBytesGetTheirKnownIds() {
        for (vector in VECTORS) {
            val file = v1CreateFile(AUTHOR, vector.bytes, "image/png")
            assertEquals(vector.name, vector.id, file.id)
            assertEquals(vector.name, vector.contentHash, file.contentHash)
            assertEquals(vector.name, vector.bytes.size.toULong(), file.size)
            assertEquals(vector.name, "${vector.id}.png", file.filename)
            assertEquals(vector.name, "/pub/social/v1/files/${vector.id}.png", file.path)
            assertEquals(vector.name, "pubky://$AUTHOR/pub/social/v1/files/${vector.id}.png", file.url)
            assertEquals(vector.name, vector.id, v1HashBytes(vector.bytes))
        }
    }

    @Test
    fun aMebibyteCrossesTheBindingsIntact() {
        // 1 MiB of BLAKE3's test pattern (byte i is i mod 251): many chunks, every byte value up to 250.
        val bytes = ByteArray(1 shl 20) { (it % 251).toByte() }
        val file = v1CreateFile(AUTHOR, bytes, "video/mp4")
        assertEquals("EK5M87YGGXV4SAE3D56TEGQBWC", file.id)
        assertEquals("dMtEH9CHdkypw2lNp0Lr4wy+swYKFwCcqBglx6jRA0M=", file.contentHash)
        assertEquals(1_048_576uL, file.size)
        assertEquals("EK5M87YGGXV4SAE3D56TEGQBWC.mp4", file.filename)
        assertEquals("EK5M87YGGXV4SAE3D56TEGQBWC", v1HashBytes(bytes))
    }

    @Test
    fun theDeclaredTypeOnlyPicksTheExtension() {
        val bytes = byteArrayOf(1, 2)
        val declared = listOf(
            "image/png" to "png",
            "IMAGE/PNG; charset=binary" to "png",
            "image/jpeg" to "jpg",
            "video/mp4" to "mp4",
            "text/xml" to "xml",
            "application/xml" to "xml",
            "image/heic" to "bin",
            "application/octet-stream" to "bin",
            " image/png" to "bin",
            "" to "bin",
        )
        for ((type, extension) in declared) {
            val file = v1CreateFile(AUTHOR, bytes, type)
            assertEquals(type, ContractFixtures.MEDIA_ID, file.id)
            assertEquals(type, "${ContractFixtures.MEDIA_ID}.$extension", file.filename)
        }
    }

    @Test
    fun emptyDataAndABadAuthorAreRefused() {
        assertSpecsValidation("Validation Error: File size cannot be zero") {
            v1CreateFile(AUTHOR, ByteArray(0), "image/png")
        }
        assertSpecsValidation("Validation Error: the string is not 52 ASCII characters") {
            v1CreateFile("not-a-pubky", byteArrayOf(1, 2), "image/png")
        }
    }

    @Test
    fun onlyV1PublicMediaHasAFilename() {
        // The crate's own cases (src/social_v1.rs, `v1_public_media_gives_the_raw_filename` and
        // `anything_but_v1_public_media_gives_none`).
        for (extension in listOf("jpg", "png", "mp4", "bin")) {
            val filename = "$HASH.$extension"
            assertEquals(filename, v1MediaFilename("pubky://$AUTHOR/pub/social/v1/files/$filename"))
        }
        val refused = listOf(
            "pubky://$AUTHOR/pub/pubky.app/files/0034A0X7NJ52G",
            "pubky://$AUTHOR/priv/social/v1/files/$HASH.png",
            HASH,
            "pubky://$AUTHOR",
            "pubky://$AUTHOR/pub/pubky.app/posts/0034A0X7NJ52G",
            "pubky://$AUTHOR/pub/social/v1/posts/0034A0X7NJ52G",
            "pubky://$AUTHOR/pub/social/v1/files/$HASH",
            "pubky://$AUTHOR/pub/social/v1/files/$HASH.JPG",
            "pubky://$AUTHOR/pub/social/v2/files/$HASH.png",
            "https://example.com/a.png",
            "",
        )
        for (uri in refused) assertNull(uri, v1MediaFilename(uri))
    }

    @Test
    fun eachExtensionStandsForOneType() {
        val expected = listOf(
            "bin" to "application/octet-stream", "css" to "text/css", "csv" to "text/csv", "gif" to "image/gif",
            "html" to "text/html", "jpg" to "image/jpeg", "js" to "application/javascript",
            "json" to "application/json", "mp3" to "audio/mpeg", "mp4" to "video/mp4", "mpeg" to "video/mpeg",
            "pdf" to "application/pdf", "png" to "image/png", "svg" to "image/svg+xml", "txt" to "text/plain",
            "wav" to "audio/wav", "webp" to "image/webp", "xml" to "application/xml", "zip" to "application/zip",
        )
        for ((extension, type) in expected) assertEquals(extension, type, mediaTypeForFilename("$HASH.$extension"))
        assertEquals("application/octet-stream", mediaTypeForFilename("$HASH.heic"))
        assertEquals("application/octet-stream", mediaTypeForFilename("$HASH.JPG"))
        assertEquals("application/octet-stream", mediaTypeForFilename(HASH))
        assertEquals("application/octet-stream", mediaTypeForFilename(""))
        assertEquals("image/png", mediaTypeForFilename("a.b.png"))
    }

    private companion object {
        const val HASH = "AKSZ57W2RFKHV1EHK007FQQ8TW"

        val VECTORS = listOf(
            Vector("the crate's [1, 2]", byteArrayOf(1, 2), ContractFixtures.MEDIA_ID, "t9dwBA94Dp3v9rwDir6mbhCLiNCY0W0kzXSG62cQYLI="),
            Vector("one zero byte", byteArrayOf(0), "5MXDXQZH3DGZ2K48DRTTZ81PEC", "LTre3/EbYfFMiG41r6A2c23Nh6dNJ7XBUQIl0PWS4hM="),
            Vector(
                "zero and high bytes",
                byteArrayOf(0x00, 0xFF.toByte(), 0x80.toByte(), 0x7F, 0x00, 0xFE.toByte(), 0x01),
                "1SVY3CGK7BZWH83QEPR6E3NXN4",
                "DnfhshM6/8igd3WwZw69qS2buI0HJr6+57nHWD/LyQ0=",
            ),
            Vector("every byte value", ByteArray(256) { it.toByte() }, "994NQ914C5T8XJMFVBB1HYBPN8", "SklbpCRhdI7Kj9rWGPl2qnJswpA96fy0BzWnhqwcGWs="),
            Vector(
                "1 025 bytes, two chunks",
                ByteArray(1025) { (it % 251).toByte() },
                "T017HBJ7XCKV6KXESXKV9ZH67W",
                "0AJ4rkfrJ7NPrs9ntP4mP4LVQSkWwf/ZfIy3+4FLhEQ=",
            ),
        )
    }
}
