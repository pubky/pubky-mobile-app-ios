package app.pubky.attachments

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import kotlin.random.Random

/** Pictures drawn and tagged here, and a reader of what a file really holds, which trusts no decoder. */
internal object TestPictures {
    /** In every tag, comment and profile a fixture carries. */
    const val SENTINEL = "SENTINEL"

    /** White, or half transparent white, with a red top left quarter. */
    fun marked(width: Int, height: Int, isTransparent: Boolean = false): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, isTransparent).apply {
            eraseColor(if (isTransparent) Color.argb(128, 255, 255, 255) else Color.WHITE)
            Canvas(this).drawRect(0f, 0f, width / 2f, height / 2f, Paint().apply { color = Color.RED })
        }

    fun solid(color: Int): Bitmap = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888, false).apply { eraseColor(color) }

    /** Nothing compresses it. */
    fun noise(edge: Int): Bitmap {
        val random = Random(7)
        return Bitmap.createBitmap(IntArray(edge * edge) { random.nextInt() or (0xFF shl 24) }, edge, edge, Bitmap.Config.ARGB_8888)
            .apply { setHasAlpha(false) }
    }

    fun png(bitmap: Bitmap) = encode(bitmap, Bitmap.CompressFormat.PNG)
    fun jpeg(bitmap: Bitmap, quality: Int = 90) = encode(bitmap, Bitmap.CompressFormat.JPEG, quality)
    fun webP(bitmap: Bitmap) = encode(bitmap, Bitmap.CompressFormat.WEBP_LOSSLESS)

    private fun encode(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int = 100): ByteArray =
        ByteArrayOutputStream().also { check(bitmap.compress(format, quality, it)) }.toByteArray()

    // Metadata

    /** A TIFF block, as EXIF is: an orientation, the camera, and a place. */
    fun exif(orientation: Int = 1): ByteArray {
        val make = "${SENTINEL}MAKE\u0000".toByteArray()
        val entries = 3
        val dataAt = 8 + 2 + 12 * entries + 4
        val gpsAt = dataAt + make.size + make.size % 2
        val degreesAt = gpsAt + 2 + 12 * 4 + 4
        return ByteBuffer.allocate(degreesAt + 48).apply {
            put("MM".toByteArray()).putShort(42).putInt(8)
            putShort(entries.toShort())
            putShort(0x010F).putShort(2).putInt(make.size).putInt(dataAt)
            putShort(0x0112).putShort(3).putInt(1).putShort(orientation.toShort()).putShort(0)
            putShort(0x8825.toShort()).putShort(4).putInt(1).putInt(gpsAt)
            putInt(0)
            put(make)
            position(gpsAt)
            putShort(4)
            putShort(1).putShort(2).putInt(2).put("N\u0000\u0000\u0000".toByteArray())
            putShort(2).putShort(5).putInt(3).putInt(degreesAt)
            putShort(3).putShort(2).putInt(2).put("W\u0000\u0000\u0000".toByteArray())
            putShort(4).putShort(5).putInt(3).putInt(degreesAt + 24)
            putInt(0)
            for (degree in listOf(51, 30, 0, 0, 7, 0)) putInt(degree).putInt(1)
        }.array()
    }

    private val XMP = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><a>${SENTINEL}XMP</a></x:xmpmeta>""".toByteArray()

    /** Display P3's primaries with a gamma of 2.2: a profile that is not sRGB and names a device. */
    val profile: ByteArray by lazy {
        fun fixed(value: Double) = (value * 65_536).toInt()
        fun xyz(x: Double, y: Double, z: Double) =
            ByteBuffer.allocate(20).put("XYZ ".toByteArray()).putInt(0).putInt(fixed(x)).putInt(fixed(y)).putInt(fixed(z)).array()
        val name = "$SENTINEL phone\u0000".toByteArray()
        val description = ByteBuffer.allocate((12 + name.size + 78 + 3) / 4 * 4)
            .put("desc".toByteArray()).putInt(0).putInt(name.size).put(name).array()
        val curve = ByteBuffer.allocate(16).put("curv".toByteArray()).putInt(0).putInt(1).putShort((2.2 * 256).toInt().toShort()).array()
        val tags = listOf(
            "desc" to description,
            "cprt" to ByteBuffer.allocate(12).put("text".toByteArray()).putInt(0).put("no\u0000".toByteArray()).array(),
            "wtpt" to xyz(0.9642, 1.0, 0.8249),
            "rXYZ" to xyz(0.5151, 0.2412, -0.0011),
            "gXYZ" to xyz(0.2920, 0.6922, 0.0419),
            "bXYZ" to xyz(0.1571, 0.0666, 0.7841),
            "rTRC" to curve, "gTRC" to curve, "bTRC" to curve,
        )
        val start = 128 + 4 + 12 * tags.size
        ByteBuffer.allocate(start + tags.sumOf { it.second.size }).apply {
            putInt(capacity()).putInt(0).putInt(0x02100000).put("mntrRGB XYZ ".toByteArray())
            position(36)
            put("acsp".toByteArray())
            position(68)
            putInt(fixed(0.9642)).putInt(fixed(1.0)).putInt(fixed(0.8249))
            position(128)
            putInt(tags.size)
            var at = start
            for ((tag, data) in tags) {
                put(tag.toByteArray()).putInt(at).putInt(data.size)
                at += data.size
            }
            for ((_, data) in tags) put(data)
        }.array()
    }

    /** [jpeg] with every kind of metadata a camera or an editor writes, and none of the segments the encoder wrote for itself. */
    fun taggedJpeg(jpeg: ByteArray, orientation: Int = 1, withProfile: Boolean = true): ByteArray {
        fun segment(marker: Int, data: ByteArray) =
            ByteBuffer.allocate(4 + data.size).put(-1).put(marker.toByte()).putShort((data.size + 2).toShort()).put(data).array()
        val iptc = "Photoshop 3.0\u00008BIM".toByteArray() + byteArrayOf(4, 4, 0, 0, 0, 0, 0, 17, 0x1C, 2, 120, 0, 12) +
            "${SENTINEL}IPTC".toByteArray() + 0
        var tagged = jpeg.copyOf(2) + segment(0xE1, "Exif\u0000\u0000".toByteArray() + exif(orientation)) +
            segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000".toByteArray() + XMP) + segment(0xED, iptc) +
            segment(0xFE, "${SENTINEL}COMMENT".toByteArray())
        if (withProfile) tagged += segment(0xE2, "ICC_PROFILE\u0000".toByteArray() + byteArrayOf(1, 1) + profile)
        for ((marker, at, length) in segments(jpeg)) if (marker !in 0xE0..0xEF) tagged += jpeg.copyOfRange(at, at + length)
        return tagged + jpeg.copyOfRange(segments(jpeg).last().let { it.second + it.third }, jpeg.size)
    }

    fun taggedPng(png: ByteArray, withProfile: Boolean = true): ByteArray {
        var tagged = png.copyOf(8)
        for ((type, data) in chunks(png)) {
            if (type in listOf("sRGB", "iCCP", "gAMA", "cHRM")) continue
            tagged += chunk(type, data)
            if (type != "IHDR") continue
            if (withProfile) tagged += chunk("iCCP", "$SENTINEL\u0000\u0000".toByteArray() + deflate(profile))
            tagged += chunk("eXIf", exif())
            tagged += chunk("tEXt", "Comment\u0000${SENTINEL}TEXT".toByteArray())
            tagged += chunk("iTXt", "XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000".toByteArray() + XMP)
        }
        return tagged
    }

    /** The picture of [webP] in the extended format, with EXIF and XMP. The encoder may have used that format too, for its colour profile. */
    fun taggedWebP(webP: ByteArray, width: Int, height: Int, isTransparent: Boolean, orientation: Int = 1): ByteArray {
        fun little(value: Int, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }
        fun part(type: String, data: ByteArray) = type.toByteArray() + little(data.size, 4) + data + ByteArray(data.size % 2)
        val flags = 0x08 or 0x04 or if (isTransparent) 0x10 else 0
        val extended = part("VP8X", little(flags, 4) + little(width - 1, 3) + little(height - 1, 3))
        val body = "WEBP".toByteArray() + extended + pictureOfWebP(webP) + part("EXIF", exif(orientation)) + part("XMP ", XMP)
        return "RIFF".toByteArray() + little(body.size, 4) + body
    }

    /** Its `VP8L` chunk, whole: the fixtures are lossless. */
    private fun pictureOfWebP(webP: ByteArray): ByteArray {
        val buffer = ByteBuffer.wrap(webP).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        while (true) {
            val end = at + 8 + buffer.getInt(at + 4).let { it + it % 2 }
            if (String(webP, at, 4, Charsets.ISO_8859_1) == "VP8L") return webP.copyOfRange(at, end)
            at = end
        }
    }

    // Reading

    /** Marker, position and whole length of each segment before the picture's data, the start of which is the last. */
    fun segments(jpeg: ByteArray): List<Triple<Int, Int, Int>> {
        val found = mutableListOf<Triple<Int, Int, Int>>()
        var at = 2
        while (true) {
            check(jpeg[at] == 0xFF.toByte()) { "no marker at $at" }
            val marker = jpeg[at + 1].toInt() and 0xFF
            val length = 2 + (jpeg[at + 2].toInt() and 0xFF shl 8 or (jpeg[at + 3].toInt() and 0xFF))
            found += Triple(marker, at, length)
            if (marker == 0xDA) return found
            at += length
        }
    }

    fun chunks(png: ByteArray): List<Pair<String, ByteArray>> {
        val buffer = ByteBuffer.wrap(png).apply { position(8) }
        return buildList {
            while (buffer.hasRemaining()) {
                val data = ByteArray(buffer.getInt())
                val type = ByteArray(4).also(buffer::get)
                buffer.get(data).getInt()
                add(String(type) to data)
            }
        }
    }

    /** What a JPEG or PNG holds beside its pixels: each part that is neither needed to decode it nor a plain sRGB tag. */
    fun metadata(file: ByteArray): List<String> = buildList {
        if (SENTINEL in String(file, Charsets.ISO_8859_1)) add("a sentinel")
        if (PictureType.of(file) == PictureType.PNG) {
            for ((type, data) in chunks(file)) when (type) {
                "IHDR", "PLTE", "tRNS", "IDAT", "IEND", "sRGB", "gAMA", "cHRM", "sBIT" -> Unit
                "iCCP" -> addAll(foreignProfile(inflate(data.copyOfRange(data.indexOf(0) + 2, data.size))))
                else -> add(type)
            }
        } else {
            for ((marker, at, length) in segments(file)) when (marker) {
                0xE2 -> addAll(foreignProfile(file.copyOfRange(at + 18, at + length)))
                0xE0, 0xDB, 0xC4, 0xDD, in 0xC0..0xCF, 0xDA -> Unit
                else -> add("%02X".format(marker))
            }
        }
    }

    private fun foreignProfile(profile: ByteArray): List<String> {
        // Names are in ASCII or in UTF-16, depending on the profile's version.
        val text = String(profile, Charsets.ISO_8859_1).replace("\u0000", "")
        return if (SENTINEL in text || "sRGB" !in text) listOf("a profile that is not sRGB") else emptyList()
    }

    private fun ByteArray.indexOf(value: Int) = indices.first { this[it] == value.toByte() }

    // PNG

    fun chunk(type: String, data: ByteArray): ByteArray {
        val body = type.toByteArray() + data
        val sum = CRC32().apply { update(body) }.value.toInt()
        return ByteBuffer.allocate(8 + body.size).putInt(data.size).put(body).putInt(sum).array()
    }

    /** A black and white PNG of [edge] by [edge] pixels, of which it has the first [rows] rows. */
    fun hugePng(edge: Int, rows: Int): ByteArray {
        val header = ByteBuffer.allocate(13).putInt(edge).putInt(edge).put(1).put(0).put(0).put(0).put(0).array()
        val pixels = deflate(ByteArray(rows * (1 + (edge + 7) / 8)))
        return png(marked(1, 1)).copyOf(8) + chunk("IHDR", header) + chunk("IDAT", pixels) + chunk("IEND", ByteArray(0))
    }

    /** A black RGB PNG of [edge] by [edge] pixels, whole, with 16 bits a sample and interlaced (Adam7). */
    fun deepInterlacedPng(edge: Int): ByteArray {
        val header = ByteBuffer.allocate(13).putInt(edge).putInt(edge).put(16).put(2).put(0).put(0).put(1).array()
        // The first column, the first row and the steps of each pass.
        val passes = listOf(
            listOf(0, 0, 8, 8), listOf(4, 0, 8, 8), listOf(0, 4, 4, 8), listOf(2, 0, 4, 4),
            listOf(0, 2, 2, 4), listOf(1, 0, 2, 2), listOf(0, 1, 1, 2),
        )
        val size = passes.sumOf { (left, top, across, down) ->
            val width = (edge - left + across - 1) / across
            val height = (edge - top + down - 1) / down
            if (width == 0) 0L else height * (1L + width * 6L)
        }
        // Up to hundreds of megabytes, so never in one piece.
        val output = ByteArrayOutputStream()
        DeflaterOutputStream(output).use { deflated ->
            val part = ByteArray(65_536)
            var left = size
            while (left > 0) minOf(left, part.size.toLong()).toInt().let { deflated.write(part, 0, it); left -= it }
        }
        return png(marked(1, 1)).copyOf(8) + chunk("IHDR", header) + chunk("IDAT", output.toByteArray()) + chunk("IEND", ByteArray(0))
    }

    private fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater().apply { setInput(data); finish() }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(65_536)
        while (!deflater.finished()) output.write(buffer, 0, deflater.deflate(buffer))
        return output.toByteArray().also { deflater.end() }
    }

    private fun inflate(data: ByteArray): ByteArray {
        val inflater = Inflater().apply { setInput(data) }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(65_536)
        while (!inflater.finished()) output.write(buffer, 0, inflater.inflate(buffer).also { check(it > 0) })
        return output.toByteArray().also { inflater.end() }
    }

    /** 64 by 48 pixels, white with a red top left quarter, and [exif]'s kind of tags. Made with libheif, as Android writes none itself. */
    val heic: ByteArray by lazy {
        Base64.getDecoder().decode(
            "AAAAHGZ0eXBoZWljAAAAAG1pZjFoZWljbWlhZgAAAb5tZXRhAAAAAAAAACFoZGxyAAAAAAAAAABwaWN0AAAAAAAAAAAAAAAAAAAAADRpbG9jAAAA" +
            "AERAAAIAAQAAAAAB4gABAAAAAAAAAE0AAgAAAAACLwABAAAAAAAAAKQAAAA4aWluZgAAAAAAAgAAABVpbmZlAgAAAAABAABodmMxAAAAABVpbmZl" +
            "AgAAAQACAABFeGlmAAAAAA5waXRtAAAAAAABAAAA/WlwcnAAAADdaXBjbwAAAHZodmNDAQNwAAAAkAAAAAAAHvAA/P34+AAADwNgAAEAGEABDAH/" +
            "/wNwAAADAJAAAAMAAAMAHroCQGEAAQAqQgEBA3AAAAMAkAAAAwAAAwAeoCCBBZbq5Ka5uAhoMCAAAAMDIAAAAwAhYgABAAZEAcFzwIkAAAATY29s" +
            "cm5jbHgAAQANAAaAAAAAFGlzcGUAAAAAAAAAQAAAAEAAAAAoY2xhcAAAAEAAAAABAAAAMAAAAAEAAAAAAAAAAv////AAAAACAAAAEHBpeGkAAAAA" +
            "AwgICAAAABhpcG1hAAAAAAAAAAEAAQWBAgMFhAAAABppcmVmAAAAAAAAAA5jZHNjAAIAAQABAAAA+W1kYXQAAABJKAGvE4DlNrf/pK9f3xgB7wAp" +
            "ruSLKF+RwH1ot/S4liDck4hrsP6/NGPBx//RpNC6dqX//jOeK923A4sri7ckxKJdxgXr8OncZAAAAAZFeGlmAABNTQAqAAAACAACAQ8AAgAAAA0A" +
            "AAAmiCUABAAAAAEAAAA0AAAAAFNFTlRJTkVMTUFLRQAAAAQAAQACAAAAAk4AAAAAAgAFAAAAAwAAAGoAAwACAAAAAlcAAAAABAAFAAAAAwAAAIIA" +
            "AAAAAAAAMwAAAAEAAAAeAAAAAQAAAAAAAAABAAAAAAAAAAEAAAAHAAAAAQAAAAAAAAAB",
        )
    }
}
