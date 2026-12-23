package app.pubky.debug

import app.pubky.nexus.NexusFileDetails
import app.pubky.nexus.NexusFileUrls
import app.pubky.pictures.PictureHttp
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.Deflater

/** What a made-up picture looks like, or what goes wrong with it. [width] and [height] are those of the original. */
enum class SyntheticPicture(val width: Int, val height: Int) {
    PLAIN(640, 480),
    WIDE(1200, 300),
    TALL(300, 1200),

    /** Clear but for a disc in the middle. */
    TRANSPARENT(480, 480),

    /** Answered with 404. */
    MISSING(0, 0),

    /** Answered with bytes that are no picture. */
    CORRUPT(0, 0),

    /** Answered after [SyntheticPictures.SLOW_MILLIS], or once a test lets it go. */
    SLOW(640, 480),
}

/** An attachment of a synthetic post, of either format. Everything about it is invented. */
class SyntheticFile(
    owner: SyntheticNexus.Author,
    number: Int,
    val extension: String,
    /** What the file is a picture of; null for a video or an audio file, whose content is [SyntheticMedia]'s, or a document, whose content is never served. */
    val picture: SyntheticPicture?,
    /** A 0.x file, which Nexus keeps a name and a size for; else a v1 file, which is only an address. */
    val isLegacy: Boolean,
) {
    private val id: String =
        if (isLegacy) String.format(Locale.ROOT, "SYNTHETICF%03d", number) else String.format(Locale.ROOT, "SYNTHET1C%016d0.%s", number, extension)

    val uri: String = "pubky://${owner.id}/pub/${if (isLegacy) "pubky.app" else "social/v1"}/files/$id"

    /** The file's path on the CDN, without the variant. */
    val path: String = "${owner.id}/$id"

    val name: String = if (isLegacy) "synthetic-$number.$extension" else id

    /** What `files/by_ids` answers for a 0.x file. */
    val details: NexusFileDetails? = if (!isLegacy) {
        null
    } else {
        NexusFileDetails(
            id = id,
            name = name,
            src = uri,
            contentType = TYPES.getValue(extension),
            size = LEGACY_SIZE,
            createdAt = 0,
            indexedAt = 0,
            ownerId = owner.id,
            uri = uri,
            urls = NexusFileUrls(main = "$path/main", feed = "$path/feed".takeIf { picture != null }, small = "$path/small".takeIf { picture != null }),
        )
    }

    companion object {
        const val LEGACY_SIZE = 1_234_567L
        private val TYPES = mapOf("png" to "image/png", "mp4" to "video/mp4", "mp3" to "audio/mpeg", "pdf" to "application/pdf")
    }
}

/**
 * The synthetic Nexus's CDN: the pictures of its people and posts, drawn here as plain coloured PNGs. [client] is the app's own
 * picture client ([PictureHttp.client]) with an answer in front of the network, so no connection is ever opened.
 */
class SyntheticPictures(private val latencyMillis: Long, private val pictureAt: (path: String) -> SyntheticPicture?) {
    /** The path of every picture asked for, in order. Read it under its own lock. */
    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** While set, slow pictures wait for it. */
    @Volatile
    var gate: CountDownLatch? = null

    /** Paths answered with 503 for as long as they are here, whatever the picture is. */
    val failing: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** Every request fails, as without a network. */
    @Volatile
    var isOffline = false

    val client: OkHttpClient = PictureHttp.client().newBuilder().addInterceptor(::answer).build()

    private fun answer(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        check(url.host == HOST) { "not the synthetic CDN: ${url.host}" }
        val path = url.encodedPath
        if (isOffline) throw IOException("synthetic: offline")
        requests += path
        val picture = pictureAt(path)
        if (picture == SyntheticPicture.SLOW) {
            gate?.await(GATE_SECONDS, TimeUnit.SECONDS) ?: Thread.sleep(if (latencyMillis > 0) SLOW_MILLIS else 0)
        } else if (latencyMillis > 0) {
            Thread.sleep(latencyMillis)
        }
        val body = when {
            path in failing -> null
            picture == null || picture == SyntheticPicture.MISSING -> null
            picture == SyntheticPicture.CORRUPT -> "This is not a picture.".encodeToByteArray()
            else -> png(picture, path.hashCode())
        }
        val code = if (body != null) 200 else if (path in failing) 503 else 404
        return Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("synthetic")
            .body((body ?: ByteArray(0)).toResponseBody("image/png".toMediaType()))
            .build()
    }

    companion object {
        const val HOST = "synthetic-nexus.invalid"
        const val SLOW_MILLIS = 4_000L
        private const val GATE_SECONDS = 20L

        /** A PNG of [picture]: bands of two colours picked by [seed], so that pictures can be told apart. */
        fun png(picture: SyntheticPicture, seed: Int): ByteArray {
            val palette = PALETTE[Math.floorMod(seed, PALETTE.size)]
            val rows = ByteArrayOutputStream()
            val centreX = picture.width / 2
            val centreY = picture.height / 2
            for (y in 0 until picture.height) {
                rows.write(0) // This row is not filtered.
                for (x in 0 until picture.width) {
                    val dx = x - centreX
                    val dy = y - centreY
                    val clear = picture == SyntheticPicture.TRANSPARENT && dx * dx + dy * dy > centreX * centreX / 2
                    val colour = palette[(x / BAND + y / BAND) % 2]
                    for (shift in intArrayOf(16, 8, 0)) rows.write(colour shr shift)
                    rows.write(if (clear) 0 else 255)
                }
            }
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
            val header = ByteArrayOutputStream()
            DataOutputStream(header).run {
                writeInt(picture.width)
                writeInt(picture.height)
                write(byteArrayOf(8, 6, 0, 0, 0)) // 8 bits a channel, RGBA.
            }
            chunk(out, "IHDR", header.toByteArray())
            chunk(out, "IDAT", deflate(rows.toByteArray()))
            chunk(out, "IEND", ByteArray(0))
            return out.toByteArray()
        }

        private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
            val named = type.encodeToByteArray() + data
            DataOutputStream(out).run {
                writeInt(data.size)
                write(named)
                writeInt(CRC32().apply { update(named) }.value.toInt())
            }
        }

        private fun deflate(data: ByteArray): ByteArray {
            val deflater = Deflater(Deflater.BEST_SPEED)
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
            deflater.end()
            return out.toByteArray()
        }

        private const val BAND = 60

        /** Pairs of dark colours, on which the "+N" and white text stay readable. */
        private val PALETTE = listOf(
            intArrayOf(0x1E4D8C, 0x2B6CB0),
            intArrayOf(0x7B341E, 0x9C4221),
            intArrayOf(0x276749, 0x2F855A),
            intArrayOf(0x553C9A, 0x6B46C1),
            intArrayOf(0x97266D, 0xB83280),
            intArrayOf(0x285E61, 0x2C7A7B),
        )
    }
}
