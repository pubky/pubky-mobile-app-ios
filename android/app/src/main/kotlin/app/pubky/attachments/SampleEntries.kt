package app.pubky.attachments

import java.io.ByteArrayOutputStream

/** What decodes a track: the box that says so, made anew, and how the units in a video's samples are told. */
internal class SampleEntry(val box: NewBox, /** 0 for audio. */ val unitLengthBytes: Int)

/**
 * The sample description of H.264 and HEVC video and of AAC, which is what phones record. Anything else, and any box within these that is not
 * known here, is refused: without it the video might not be the same, and with it nobody knows what is uploaded.
 */
internal class SampleEntries(private val file: Mp4File) {
    fun read(descriptions: Mp4Box, isVideo: Boolean): SampleEntry {
        val fields = file.fields(descriptions)
        fields.version()
        if (fields.u32() != 1L) unsupported()
        val entry = file.boxes(fields.position, descriptions.end).singleOrNull() ?: damaged()
        return if (isVideo) video(entry) else audio(entry)
    }

    private fun video(entry: Mp4Box): SampleEntry {
        val configuration = when (entry.type) {
            "avc1", "avc3" -> "avcC"
            "hvc1", "hev1" -> "hvcC"
            else -> unsupported()
        }
        val fields = file.fields(entry)
        fields.skip(6)
        if (fields.u16() != 1) unsupported()
        fields.skip(16)
        val width = fields.u16()
        val height = fields.u16()
        if (width == 0 || height == 0) damaged()
        // Resolution, frames per sample, the encoder's name, depth.
        fields.skip(50)
        val boxes = file.boxes(fields.position, entry.end).filter { it.type !in DROPPED }
        if (boxes.distinctBy { it.type }.size != boxes.size) damaged()

        val bytes = bytes(boxes.required(configuration), MAX_CONFIGURATION_BYTES)
        val unitLengthBytes = if (configuration == "avcC") checkAvc(bytes) else checkHevc(bytes)
        val kept = boxes.map { if (it.type == configuration) NewBox.of(configuration, bytes) else NewBox.of(it.type, looks(it)) }
        val start = words(0, 1, 0, 0, 0, 0, (width shl 16) or height, DPI, DPI, 0, 1 shl 16) + ByteArray(30) + words(0x18FFFF)
        return SampleEntry(NewBox.of(entry.type, start, kept), unitLengthBytes)
    }

    /** What says how the pictures look: numbers only. */
    private fun looks(box: Mp4Box): ByteArray {
        val size = when (box.type) {
            // The shape of a pixel, the part that is shown, the fields of interlaced video.
            "pasp" -> 8
            "clap" -> 32
            "fiel" -> 2
            // HDR: the display it was made on, its brightest light, the light around it.
            "mdcv" -> 24
            "clli" -> 4
            "amve" -> 8
            "dvcC", "dvvC", "dvwC" -> return dolbyVision(box)
            "colr" -> return colour(box)
            else -> unsupported()
        }
        return exactly(size, box)
    }

    /** By number. An ICC profile can name the device. */
    private fun colour(box: Mp4Box): ByteArray = when (file.fields(box).type()) {
        "nclx" -> exactly(11, box).also { it[10] = (it[10].toInt() and 0x80).toByte() }
        "nclc" -> exactly(10, box)
        else -> unsupported()
    }

    /** Version, profile, level and layers are in 5 bytes; the rest is reserved, and written as such. */
    private fun dolbyVision(box: Mp4Box): ByteArray = exactly(24, box).copyOf(5).copyOf(24)

    private fun exactly(size: Int, box: Mp4Box): ByteArray = if (box.end - box.start != size.toLong()) damaged() else file.fields(box).bytes(size)

    private fun bytes(box: Mp4Box, limit: Int): ByteArray {
        val size = box.end - box.start
        return if (size > limit) unsupported() else file.fields(box).bytes(size.toInt())
    }

    /** That it is parameter sets and nothing else. Answers how many bytes the length of a unit has. */
    private fun checkAvc(bytes: ByteArray): Int {
        val reader = Reader(bytes)
        if (reader.u8() != 1) unsupported()
        reader.skip(3)
        val lengthBytes = lengthBytes(reader.u8())
        repeat(reader.u8() and 0x1F) { if (reader.unit()[0].toInt() and 0x9F != AVC_SEQUENCE) unsupported() }
        repeat(reader.u8()) { if (reader.unit()[0].toInt() and 0x9F != AVC_PICTURE) unsupported() }
        // Of the high profiles, and only from some writers: chroma format and depths, then more parameter sets.
        if (reader.left > 0) {
            reader.skip(3)
            repeat(reader.u8()) { if (reader.unit()[0].toInt() and 0x9F != AVC_SEQUENCE_EXTENSION) unsupported() }
        }
        if (reader.left != 0) unsupported()
        return lengthBytes
    }

    private fun checkHevc(bytes: ByteArray): Int {
        val reader = Reader(bytes)
        if (reader.u8() != 1) unsupported()
        reader.skip(20)
        val lengthBytes = lengthBytes(reader.u8())
        repeat(reader.u8()) {
            val type = reader.u8() and 0x3F
            if (type !in HEVC_PARAMETERS && type != HEVC_SEI) unsupported()
            repeat(reader.u16()) {
                val unit = reader.unit()
                if (unit.size < 3 || (unit[0].toInt() and 0xFF) shr 1 != type) unsupported()
                if (type == HEVC_SEI) checkSei(unit)
            }
        }
        if (reader.left != 0) unsupported()
        return lengthBytes
    }

    /** iPhones put the light around the camera here. Any other message than these four about light can be text, such as x265's settings. */
    private fun checkSei(unit: ByteArray) {
        val reader = Reader(unescaped(unit))
        reader.skip(2)
        while (reader.left > 1) {
            val type = reader.u8()
            val size = reader.u8()
            if (HEVC_LIGHT[type] != size) unsupported()
            reader.skip(size)
        }
        if (reader.left != 1 || reader.u8() != 0x80) unsupported()
    }

    /** Without the 3 that keeps two zeros from looking like the start of a unit. */
    private fun unescaped(unit: ByteArray): ByteArray {
        val result = ByteArrayOutputStream(unit.size)
        var zeros = 0
        for (byte in unit) {
            if (zeros >= 2 && byte == 3.toByte()) {
                zeros = 0
                continue
            }
            zeros = if (byte == 0.toByte()) zeros + 1 else 0
            result.write(byte.toInt())
        }
        return result.toByteArray()
    }

    private fun lengthBytes(byte: Int): Int = ((byte and 3) + 1).also { if (it == 3) unsupported() }

    private fun audio(entry: Mp4Box): SampleEntry {
        if (entry.type != "mp4a") unsupported()
        val fields = file.fields(entry)
        fields.skip(6)
        if (fields.u16() != 1) unsupported()
        // Another version has more fields.
        if (fields.u16() != 0) unsupported()
        fields.skip(6)
        val channels = fields.u16()
        val sampleBits = fields.u16()
        fields.skip(4)
        val rate = fields.i32()
        val boxes = file.boxes(fields.position, entry.end).filter { it.type !in DROPPED }
        if (boxes.any { it.type != "esds" }) unsupported()
        val start = words(0, 1, 0, 0, (channels shl 16) or sampleBits, 0, rate)
        return SampleEntry(NewBox.of("mp4a", start, listOf(NewBox.of("esds", aac(boxes.required("esds"))))), 0)
    }

    /** The descriptors of an AAC stream, made anew from its bit rates and its configuration. */
    private fun aac(box: Mp4Box): ByteArray {
        val reader = Reader(bytes(box, MAX_DESCRIPTOR_BYTES))
        reader.skip(4)
        val stream = reader.descriptor(3)
        stream.skip(2)
        // What it depends on, an address, a clock.
        if (stream.u8() and 0xE0 != 0) unsupported()
        val decoder = stream.descriptor(4)
        if (decoder.u8() != MPEG4_AUDIO) unsupported()
        decoder.skip(1)
        val rates = decoder.bytes(11)
        val configuration = decoder.descriptor(5).run { bytes(left) }
        checkAac(configuration)

        // Tag, length, content; the last one says that nothing is added to the samples.
        val inner = byteArrayOf(MPEG4_AUDIO.toByte(), 0x15) + rates + byteArrayOf(5, configuration.size.toByte()) + configuration
        val outer = byteArrayOf(0, 0, 0, 4, inner.size.toByte()) + inner + byteArrayOf(6, 1, 2)
        return words(0) + byteArrayOf(3, outer.size.toByte()) + outer
    }

    /** AAC-LC, HE-AAC or HE-AAC v2 with one of the numbered layouts of channels. Layout 0 brings a description, with room for text. */
    private fun checkAac(configuration: ByteArray) {
        if (configuration.size !in 2..MAX_AAC_BYTES) unsupported()
        val bits = configuration.copyOf(8).fold(0L) { bits, byte -> (bits shl 8) or (byte.toLong() and 0xFF) }
        val type = (bits ushr 59).toInt()
        val hasOwnRate = (bits ushr 55).toInt() and 0xF == 0xF
        val channels = (bits ushr (if (hasOwnRate) 27 else 51)).toInt() and 0xF
        if (type !in AAC_TYPES || channels == 0) unsupported()
    }

    /** Fields of a configuration that is in memory. */
    private class Reader(private val bytes: ByteArray, private var position: Int = 0, private val end: Int = bytes.size) {
        val left: Int get() = end - position

        fun skip(count: Int) {
            if (count > left) damaged()
            position += count
        }

        fun u8(): Int {
            skip(1)
            return bytes[position - 1].toInt() and 0xFF
        }

        fun u16(): Int = (u8() shl 8) or u8()

        fun bytes(count: Int): ByteArray {
            skip(count)
            return bytes.copyOfRange(position - count, position)
        }

        /** With its length before it. */
        fun unit(): ByteArray = bytes(u16()).also { if (it.isEmpty()) damaged() }

        fun descriptor(tag: Int): Reader {
            if (u8() != tag) unsupported()
            var size = 0
            for (index in 0..3) {
                val byte = u8()
                size = (size shl 7) or (byte and 0x7F)
                if (byte < 0x80) break
                if (index == 3) damaged()
            }
            skip(size)
            return Reader(bytes, position - size, position)
        }
    }

    private companion object {
        /** Room, and bit rates, which the samples and `esds` tell too. */
        val DROPPED = setOf("free", "skip", "btrt")

        const val MAX_CONFIGURATION_BYTES = 16 * 1024
        const val MAX_DESCRIPTOR_BYTES = 256
        const val MAX_AAC_BYTES = 8

        /** 72 dots per inch: the format's constant. */
        const val DPI = 0x480000

        const val AVC_SEQUENCE = 7
        const val AVC_PICTURE = 8
        const val AVC_SEQUENCE_EXTENSION = 13
        val HEVC_PARAMETERS = 32..34
        const val HEVC_SEI = 39

        /** Type to size: the mastering display, the brightest light, another transfer function, the light around. */
        val HEVC_LIGHT = mapOf(137 to 24, 144 to 4, 147 to 1, 148 to 8)

        const val MPEG4_AUDIO = 0x40
        val AAC_TYPES = setOf(2, 5, 29)
    }
}

/**
 * Checks, as the samples of a video go by, that each is made of whole units: a length, then that many bytes, up to its last. Every decoder needs
 * that, and what is no video hardly ever has it, so a table that leads to other bytes of the file is [damaged].
 */
internal class UnitCheck(private val lengthBytes: Int, private val sizes: IntArray) {
    private var sample = 0
    private var leftInSample = 0
    private var leftInUnit = 0
    private var isUnitStart = false
    private var length = 0L
    private var lengthRead = 0

    /** The next [count] bytes of all samples in a row. */
    fun next(bytes: ByteArray, count: Int) {
        var position = 0
        while (position < count) {
            while (leftInSample == 0) leftInSample = sizes[sample++]
            if (leftInUnit > 0) {
                // The first bit of a unit is always 0.
                if (isUnitStart && bytes[position] < 0) damaged()
                isUnitStart = false
                val step = minOf(leftInUnit, count - position)
                leftInUnit -= step
                leftInSample -= step
                position += step
                continue
            }
            if (leftInSample < lengthBytes - lengthRead) damaged()
            length = (length shl 8) or (bytes[position++].toLong() and 0xFF)
            leftInSample -= 1
            lengthRead += 1
            if (lengthRead == lengthBytes) {
                if (length > leftInSample) damaged()
                leftInUnit = length.toInt()
                isUnitStart = true
                length = 0
                lengthRead = 0
            }
        }
    }
}
