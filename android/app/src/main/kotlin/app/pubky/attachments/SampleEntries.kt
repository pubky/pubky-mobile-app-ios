package app.pubky.attachments

import java.io.ByteArrayOutputStream
import kotlin.math.abs

/** What decodes a track: the box that says so, made anew, and of a video its size and how the units in its samples are told. */
internal class SampleEntry(val box: NewBox, val width: Int = 0, val height: Int = 0, val unitLengthBytes: Int = 0, val isHevc: Boolean = false)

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
        val kept = boxes.map { if (it.type == configuration) NewBox.of(configuration, bytes) else NewBox.of(it.type, looks(it, width, height)) }
        val start = words(0, 1, 0, 0, 0, 0, (width shl 16) or height, DPI, DPI, 0, 1 shl 16) + ByteArray(30) + words(0x18FFFF)
        return SampleEntry(NewBox.of(entry.type, start, kept), width, height, unitLengthBytes, isHevc = configuration == "hvcC")
    }

    /** What says how the pictures look: numbers only, in the range the format gives them. */
    private fun looks(box: Mp4Box, width: Int, height: Int): ByteArray {
        val size = when (box.type) {
            "pasp" -> 8
            "clap" -> 32
            "fiel" -> 2
            "mdcv" -> 24
            "clli" -> 4
            "amve" -> 8
            "dvcC", "dvvC", "dvwC" -> 24
            // By number. An ICC profile can name the device.
            "colr" -> when (file.fields(box).type()) {
                "nclx" -> 11
                "nclc" -> 10
                else -> unsupported()
            }
            else -> unsupported()
        }
        if (box.end - box.start != size.toLong()) damaged()
        val bytes = file.fields(box).bytes(size)
        val reader = Reader(bytes)
        when (box.type) {
            "pasp" -> repeat(2) { if (reader.u32() !in 1..0xFFFF) damaged() }
            "clap" -> checkAperture(reader, width, height)
            "fiel" -> if (reader.u8() !in 1..2 || reader.u8() !in FIELD_ORDERS) damaged()
            "mdcv" -> checkDisplay(reader)
            "clli" -> checkBrightest(reader)
            "amve" -> checkSurroundings(reader)
            "colr" -> checkColour(reader, bytes)
            else -> checkDolbyVision(reader, bytes)
        }
        return bytes
    }

    private fun checkColour(reader: Reader, bytes: ByteArray) {
        val kind = reader.type()
        if (reader.u16() !in COLOUR_PRIMARIES || reader.u16() !in COLOUR_TRANSFERS || reader.u16() !in COLOUR_MATRICES) damaged()
        // Full range or not. The other bits are reserved.
        if (kind == "nclx") bytes[10] = (bytes[10].toInt() and 0x80).toByte()
    }

    /** The part that is shown: width, height and how far its middle is moved, each a fraction. It is within the picture, give or take a pixel. */
    private fun checkAperture(reader: Reader, width: Int, height: Int) {
        val (shownWidth, shownHeight, across, down) = List(4) { index ->
            // The size is above 0; a movement can be either way.
            val numerator = reader.u32().let { if (index < 2) it else it.toInt().toLong() }
            val denominator = reader.u32()
            if (denominator !in 1..0x10000 || (index < 2 && numerator == 0L)) damaged()
            numerator.toDouble() / denominator
        }
        if (shownWidth + 2 * abs(across) > width + 1 || shownHeight + 2 * abs(down) > height + 1) damaged()
    }

    /** The display it was made on: three colours and white, up to 1 in steps of 0.00002, then its light, up to 10,000 in steps of 0.0001. All zeros: unknown. */
    private fun checkDisplay(reader: Reader) {
        repeat(4) { checkChromaticity(reader) }
        val brightest = reader.u32()
        if (brightest > MAX_LUMINANCE || reader.u32() > brightest) damaged()
    }

    private fun checkChromaticity(reader: Reader) {
        // The two add up to at most 1, give or take their rounding.
        if (reader.u16() + reader.u16() > 50_000 + 2) damaged()
    }

    /** The brightest pixel and the brightest picture on average, which cannot be more. 0: unknown. */
    private fun checkBrightest(reader: Reader) {
        val pixel = reader.u16()
        val picture = reader.u16()
        if (pixel > 10_000 || picture > 10_000 || (pixel != 0 && picture > pixel)) damaged()
    }

    /** The light around the viewer, up to that of the sun, and its colour. */
    private fun checkSurroundings(reader: Reader) {
        if (reader.u32() > MAX_ILLUMINANCE) damaged()
        checkChromaticity(reader)
    }

    /** Version, profile, level and layers are in 5 bytes; the rest is reserved, and written as such. */
    private fun checkDolbyVision(reader: Reader, bytes: ByteArray) {
        if (reader.u8() !in 1..3 || reader.u8() > 9 || reader.u8() shr 1 !in DOLBY_VISION_PROFILES) unsupported()
        bytes[4] = (bytes[4].toInt() and 0xFC).toByte()
        bytes.fill(0, 5)
    }

    private fun bytes(box: Mp4Box, limit: Int): ByteArray {
        val size = box.end - box.start
        return if (size > limit) unsupported() else file.fields(box).bytes(size.toInt())
    }

    /**
     * That it is a header and parameter sets, and nothing after them. Reserved bits are written as the format has them. Profile and level say what the first
     * parameter set does. The sets themselves are not read. Answers how many bytes the length of a unit has.
     */
    private fun checkAvc(bytes: ByteArray): Int {
        val reader = Reader(bytes)
        if (reader.u8() != 1) unsupported()
        val profile = reader.bytes(3)
        val lengthBytes = lengthBytes(reader.reserved(0xFC))
        val sets = List(reader.reserved(0xE0) and 0x1F) { reader.unit() }
        // Some files have them only among the samples: then nothing here can be compared.
        if (sets.isEmpty() || sets.any { it[0].toInt() and 0x9F != AVC_SEQUENCE }) unsupported()
        if (sets[0].size < 4 || !sets[0].copyOfRange(1, 4).contentEquals(profile)) damaged()
        repeat(reader.u8()) { if (reader.unit()[0].toInt() and 0x9F != AVC_PICTURE) unsupported() }
        // Of the high profiles, and only from some writers: chroma format and depths, then more parameter sets.
        if (reader.left > 0) {
            if (profile[0].toInt() in AVC_PLAIN_PROFILES) unsupported()
            reader.reserved(0xFC)
            repeat(2) { reader.reserved(0xF8) }
            repeat(reader.u8()) { if (reader.unit()[0].toInt() and 0x9F != AVC_SEQUENCE_EXTENSION) unsupported() }
        }
        if (reader.left != 0) unsupported()
        return lengthBytes
    }

    /** As [checkAvc]. Android copies the profile from the VPS and others from the SPS, so each of its fields has to be in one of them. */
    private fun checkHevc(bytes: ByteArray): Int {
        val reader = Reader(bytes)
        if (reader.u8() != 1) unsupported()
        val profile = reader.bytes(PROFILE_BYTES)
        // The smallest slices, then parallel decoding, chroma format and the two depths.
        reader.reserved(0xF0)
        reader.skip(1)
        repeat(2) { reader.reserved(0xFC) }
        repeat(2) { reader.reserved(0xF8) }
        // The average rate, any number.
        reader.skip(2)
        val lengthBytes = lengthBytes(reader.u8())
        val profiles = mutableListOf<ByteArray>()
        repeat(reader.u8()) {
            val type = reader.reserved(0x40, isSet = false) and 0x3F
            if (type !in HEVC_PARAMETERS && type != HEVC_SEI) unsupported()
            repeat(reader.u16()) {
                val unit = reader.unit()
                if (unit.size < 3 || !isHevcHeader(unit[0], unit[1]) || unit[0].toInt() shr 1 != type) unsupported()
                when (type) {
                    HEVC_SEI -> checkSei(unit)
                    HEVC_VIDEO -> profiles += profile(unit, at = 6)
                    HEVC_SEQUENCE -> profiles += profile(unit, at = 3)
                }
            }
        }
        if (reader.left != 0 || profiles.isEmpty()) unsupported()
        // Space, tier and profile; compatible profiles; constraints; level.
        for (field in listOf(0..0, 1..4, 5..10, 11..11)) {
            if (profiles.none { it.sliceArray(field).contentEquals(profile.sliceArray(field)) }) damaged()
        }
        return lengthBytes
    }

    private fun profile(unit: ByteArray, at: Int): ByteArray = Reader(unescaped(unit)).run {
        skip(at)
        bytes(PROFILE_BYTES)
    }

    /** iPhones put the light around the viewer here. Any other message than these four about light can be text, such as x265's settings. */
    private fun checkSei(unit: ByteArray) {
        val reader = Reader(unescaped(unit))
        reader.skip(2)
        while (reader.left > 1) {
            val type = reader.u8()
            val size = reader.u8()
            if (HEVC_LIGHT[type] != size) unsupported()
            val message = Reader(reader.bytes(size))
            when (type) {
                137 -> checkDisplay(message)
                144 -> checkBrightest(message)
                147 -> if (message.u8() !in COLOUR_TRANSFERS) damaged()
                148 -> checkSurroundings(message)
            }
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
        return SampleEntry(NewBox.of("mp4a", start, listOf(NewBox.of("esds", aac(boxes.required("esds"))))))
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

    /**
     * AAC-LC, HE-AAC or HE-AAC v2 with one of the numbered layouts of channels, read to its end. Layout 0 brings a description, with room for text.
     * After the fields there can be the older way of saying HE-AAC, which decoders that do not know it skip, and zeros.
     */
    private fun checkAac(configuration: ByteArray) {
        if (configuration.size !in 2..MAX_AAC_BYTES) unsupported()
        val bits = Bits(configuration)
        val type = bits.next(5)
        if (type != AAC_LC && type != AAC_SBR && type != AAC_PS) unsupported()
        checkRate(bits)
        if (bits.next(4) !in AAC_CHANNELS) unsupported()
        if (type != AAC_LC) {
            checkRate(bits)
            if (bits.next(5) != AAC_LC) unsupported()
        }
        // The length of a frame, either; another coder below this one and an extension, neither.
        bits.next(1)
        if (bits.next(2) != 0) unsupported()
        if (type == AAC_LC && bits.isNext(11, AAC_SBR_SYNC)) {
            bits.next(11)
            if (bits.next(5) != AAC_SBR) unsupported()
            if (bits.next(1) == 1) {
                checkRate(bits)
                if (bits.isNext(11, AAC_PS_SYNC)) bits.next(12)
            }
        }
        while (bits.left > 0) if (bits.next(1) != 0) unsupported()
    }

    /** By number, or in hertz. */
    private fun checkRate(bits: Bits) {
        val index = bits.next(4)
        if (index in 13..14 || (index == 15 && bits.next(24) !in 1..96_000)) unsupported()
    }

    private class Bits(private val bytes: ByteArray) {
        private var position = 0
        val left: Int get() = 8 * bytes.size - position

        fun next(count: Int): Int {
            if (count > left) damaged()
            var value = 0
            repeat(count) {
                value = (value shl 1) or ((bytes[position / 8].toInt() shr (7 - position % 8)) and 1)
                position += 1
            }
            return value
        }

        fun isNext(count: Int, value: Int): Boolean {
            if (count > left) return false
            val start = position
            return (next(count) == value).also { position = start }
        }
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
        fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()
        fun type(): String = String(bytes(4), Charsets.ISO_8859_1)

        /** A byte whose bits of [mask] are reserved, and are always 1 or, if not [isSet], 0. The array gets them so. */
        fun reserved(mask: Int, isSet: Boolean = true): Int {
            val byte = if (isSet) u8() or mask else u8() and mask.inv()
            bytes[position - 1] = byte.toByte()
            return byte
        }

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

        /** Baseline, main and extended. */
        val AVC_PLAIN_PROFILES = setOf(66, 77, 88)
        const val HEVC_VIDEO = 32
        const val HEVC_SEQUENCE = 33
        val HEVC_PARAMETERS = 32..34

        /** Of the general profile, the same in `hvcC`, a VPS and an SPS. */
        const val PROFILE_BYTES = 12
        const val HEVC_SEI = 39

        /** Type to size: the mastering display, the brightest light, another transfer function, the light around. */
        val HEVC_LIGHT = mapOf(137 to 24, 144 to 4, 147 to 1, 148 to 8)

        const val MPEG4_AUDIO = 0x40
        const val AAC_LC = 2
        const val AAC_SBR = 5
        const val AAC_PS = 29
        const val AAC_SBR_SYNC = 0x2B7
        const val AAC_PS_SYNC = 0x548
        val AAC_CHANNELS = (1..7) + (11..14)

        /** ITU-T H.273's code points; 2 is "unspecified", which Android writes for what it does not know. */
        val COLOUR_PRIMARIES = setOf(1, 2, 4, 5, 6, 7, 8, 9, 10, 11, 12, 22)
        val COLOUR_TRANSFERS = setOf(1, 2) + (4..18)
        val COLOUR_MATRICES = setOf(0, 1, 2) + (4..17)

        /** One field to a picture, or the ways two are ordered. */
        val FIELD_ORDERS = setOf(0, 1, 6, 9, 14)
        const val MAX_LUMINANCE = 100_000_000L

        /** 100,000 lux in steps of 0.0001. */
        const val MAX_ILLUMINANCE = 1_000_000_000L

        /** Those whose picture is H.264 or HEVC. */
        val DOLBY_VISION_PROFILES = setOf(4, 5, 7, 8, 9)
    }
}

/** The first two bytes of an HEVC unit, of the one layer there is: a bit that is 0, the type, layer 0, and a temporal layer from 1. */
internal fun isHevcHeader(first: Byte, second: Byte): Boolean = first.toInt() and 0x81 == 0 && second in 1..7

/** The first byte of an H.264 unit: a type that is in use, and for what only marks a place no word that others refer to it. */
internal fun isAvcHeader(first: Byte): Boolean {
    val type = first.toInt() and 0x1F
    return first >= 0 && type != 0 && type !in 16..18 && type !in 22..23 && (type !in 9..12 || first.toInt() == type)
}

/**
 * Checks, as the samples of a video go by, that each is made of whole units: a length, then a header, up to its last byte. Every decoder needs
 * that, and most of what is no video does not have it, so most tables that lead to other bytes of the file are found [damaged]. It does not read
 * the units: other bytes that begin like one pass, and so does a last unit whose end was replaced.
 */
internal class UnitCheck(entry: SampleEntry, private val sizes: IntArray) {
    private val lengthBytes = entry.unitLengthBytes
    private val isHevc = entry.isHevc
    private val headerBytes = if (isHevc) 2 else 1
    private var sample = 0
    private var leftInSample = 0
    private var leftInUnit = 0
    private var headerLeft = 0
    private var first: Byte = 0
    private var length = 0L
    private var lengthRead = 0

    /** Whether any unit so far is a part of a picture. Messages and marks alone are no video. */
    var hasPicture = false
        private set

    /** The next [count] bytes of all samples in a row. */
    fun next(bytes: ByteArray, count: Int) {
        var position = 0
        while (position < count) {
            while (leftInSample == 0) leftInSample = sizes[sample++]
            val step = if (leftInUnit > 0 && headerLeft == 0) minOf(leftInUnit, count - position) else 1
            when {
                leftInUnit == 0 -> length(bytes[position])
                else -> {
                    if (headerLeft > 0) header(bytes[position])
                    leftInUnit -= step
                }
            }
            leftInSample -= step
            position += step
        }
    }

    private fun length(byte: Byte) {
        if (leftInSample < lengthBytes - lengthRead) damaged()
        length = (length shl 8) or (byte.toLong() and 0xFF)
        lengthRead += 1
        if (lengthRead < lengthBytes) return
        // This byte still counts as left.
        if (length < headerBytes || length > leftInSample - 1) damaged()
        leftInUnit = length.toInt()
        headerLeft = headerBytes
        length = 0
        lengthRead = 0
    }

    private fun header(byte: Byte) {
        headerLeft -= 1
        if (!isHevc) {
            if (!isAvcHeader(byte)) damaged()
            hasPicture = hasPicture || byte.toInt() and 0x1F in AVC_PICTURES
        } else if (headerLeft == 1) {
            first = byte
        } else {
            if (!isHevcHeader(first, byte)) damaged()
            hasPicture = hasPicture || first.toInt() shr 1 in HEVC_PICTURES
        }
    }

    private companion object {
        val AVC_PICTURES = 1..5

        /** The types below 32 that are in use. */
        val HEVC_PICTURES = (0..9) + (16..21)
    }
}
