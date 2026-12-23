package app.pubky.attachments

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Builds MP4 files as phones write them, and stranger ones, field by field. Shares no code with what it tests. */
internal class TestMp4 {
    val video = Track("vide", hevcEntry(), List(12) { videoSample(it) }).apply {
        durations = listOf(5 to 3000, 7 to 3003)
        offsets = listOf(1 to 0, 10 to 1500, 1 to 3000)
        syncSamples = listOf(1, 7)
        chunks = listOf(3, 3, 3, 3)
        edits = listOf(longArrayOf(40, -1, 1), longArrayOf(400, 1500, 1))
        width = 1920
        height = 1080
        matrix = QUARTER_TURN
    }
    val audio = Track("soun", aacEntry(), List(8) { index -> ByteArray(20 + index) { (index * 31 + it).toByte() } }).apply {
        durations = listOf(8 to 1024)
        chunks = listOf(2, 2, 2, 2)
        timescale = 48000
        volume = 0x100
    }

    /** Whatever other tracks there are. */
    var tracks = listOf(video, audio)
    var brands = listOf("mp42", "isom", "mp42")
    var movieBoxes = listOf<ByteArray>()
    var topLevelBoxes = listOf<ByteArray>()
    var trailer = ByteArray(0)

    /** Before each chunk in the media data. */
    var gap = ByteArray(0)
    var movieFirst = false
    var longSizes = false

    /** The media data says "to the end of the file". */
    var openEnd = false

    /** The version of the boxes that have two. */
    var version = 0
    var times = 0L
    var rate = 0x10000
    var matrix = IDENTITY

    class Track(val handler: String, var entry: ByteArray, var samples: List<ByteArray>) {
        var durations = listOf(samples.size to 1000)
        var offsets: List<Pair<Int, Int>>? = null
        var offsetsVersion = 0
        var syncSamples: List<Int>? = null
        var chunks = listOf(samples.size)
        var edits = listOf<LongArray>()
        var timescale = 90000
        var volume = 0
        var width = 0
        var height = 0
        var matrix = IDENTITY
        var handlerName = "Handle"
        var language = 0
        var constantSize = false
        var hasLongOffsets = false
        var boxes = listOf<ByteArray>()
        var mediaBoxes = listOf<ByteArray>()
        var tableBoxes = listOf<ByteArray>()
        var dataReference = box("url ", ints(1))

        /** Makes it H.264. */
        fun avc(entry: ByteArray = avcEntry()) {
            this.entry = entry
            samples = List(samples.size) { videoSample(it, message = bytes(6, 1), slice = bytes(0x65)) }
        }

        /** Moves where the table says a chunk is. */
        var shift: (chunk: Int, place: Long) -> Long = { _, place -> place }
    }

    fun build(): ByteArray {
        val start = box("ftyp", text(brands[0]), ints(512), *brands.drop(1).map(::text).toTypedArray()) + topLevelBoxes.fold(ByteArray(0), ByteArray::plus)
        val data = ByteArrayOutputStream()
        val places = tracks.map { mutableListOf<Long>() }
        val left = tracks.map { it.samples.iterator() }
        for (chunk in 0 until tracks.maxOf { it.chunks.size }) {
            tracks.forEachIndexed { index, track ->
                val count = track.chunks.getOrNull(chunk) ?: return@forEachIndexed
                data.write(gap)
                places[index] += data.size().toLong()
                repeat(count) { data.write(left[index].next()) }
            }
        }
        data.write(gap)
        val dataHeader = when {
            openEnd -> ints(0) + text("mdat")
            longSizes -> ints(1) + text("mdat") + long(16L + data.size())
            else -> ints(8 + data.size()) + text("mdat")
        }
        val movieSize = movie(places, 0).size
        val base = start.size + dataHeader.size + (if (movieFirst) movieSize else 0)
        val movie = movie(places, base.toLong())
        val body = dataHeader + data.toByteArray()
        return start + (if (movieFirst) movie + body else body + movie) + trailer
    }

    private fun time(value: Long) = if (version == 1) long(value) else ints(value.toInt())
    private fun head(flags: Int = 0) = ints((version shl 24) or flags)

    private fun movie(places: List<List<Long>>, base: Long) = box(
        "moov",
        box("mvhd", head(), time(times), time(times), ints(1000), time(440), ints(rate, 0x01000000, 0, 0, *matrix, 0, 0, 0, 0, 0, 0, 9)),
        *tracks.mapIndexed { index, track -> track(index + 1, track, places[index].map { it + base }) }.toTypedArray(),
        *movieBoxes.toTypedArray(),
    )

    private fun track(number: Int, track: Track, places: List<Long>) = with(track) {
        val moved = places.mapIndexed { chunk, place -> shift(chunk, place) }
        box(
            "trak",
            box(
                "tkhd", head(7), time(times), time(times), ints(number, 0), time(440), ints(0, 0, 0, volume shl 16, *matrix),
                ints(width shl 16, height shl 16),
            ),
            if (edits.isEmpty()) {
                ByteArray(0)
            } else {
                box("edts", box("elst", head(), ints(edits.size), *edits.map { time(it[0]) + time(it[1]) + ints(it[2].toInt() shl 16) }.toTypedArray()))
            },
            box(
                "mdia",
                box("mdhd", head(), time(times), time(times), ints(timescale), time(36021), ints(language shl 16)),
                box("hdlr", ints(0, 0), text(handler), ints(0, 0, 0), text(handlerName), ByteArray(1)),
                box(
                    "minf",
                    when (handler) {
                        "vide" -> box("vmhd", ints(1, 0, 0))
                        "soun" -> box("smhd", ints(0, 0))
                        else -> box("nmhd", ints(0))
                    },
                    box("dinf", box("dref", ints(0, 1), dataReference)),
                    box(
                        "stbl",
                        box("stsd", ints(0, 1), entry),
                        pairs("stts", 0, durations),
                        offsets?.let { pairs("ctts", offsetsVersion, it) } ?: ByteArray(0),
                        syncSamples?.let { box("stss", ints(0, it.size, *it.toIntArray())) } ?: ByteArray(0),
                        if (constantSize) {
                            box("stsz", ints(0, samples[0].size, samples.size))
                        } else {
                            box("stsz", ints(0, 0, samples.size, *samples.map { it.size }.toIntArray()))
                        },
                        box("stsc", ints(0, chunks.size, *chunks.flatMapIndexed { index, count -> listOf(index + 1, count, 1) }.toIntArray())),
                        if (hasLongOffsets) {
                            box("co64", ints(0, moved.size), *moved.map(::long).toTypedArray())
                        } else {
                            box("stco", ints(0, moved.size, *moved.map { it.toInt() }.toIntArray()))
                        },
                        *tableBoxes.toTypedArray(),
                    ),
                ),
                *mediaBoxes.toTypedArray(),
            ),
            *boxes.toTypedArray(),
        )
    }

    private fun pairs(type: String, version: Int, pairs: List<Pair<Int, Int>>) =
        box(type, ints(version shl 24, pairs.size, *pairs.flatMap { it.toList() }.toIntArray()))

    companion object {
        /** In whatever must not be uploaded. */
        const val MARKER = "+47.3769+008.5417/"

        val IDENTITY = intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)
        val QUARTER_TURN = intArrayOf(0, 0x10000, 0, -0x10000, 0, 0, 1080 shl 16, 0, 0x40000000)

        fun box(type: String, vararg content: ByteArray): ByteArray = ints(8 + content.sumOf { it.size }) + type.toByteArray(Charsets.ISO_8859_1) + join(*content)
        fun join(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().also { out -> parts.forEach(out::write) }.toByteArray()
        fun text(text: String): ByteArray = text.toByteArray(Charsets.ISO_8859_1)
        fun ints(vararg values: Int): ByteArray = ByteBuffer.allocate(4 * values.size).also { buffer -> values.forEach(buffer::putInt) }.array()
        fun shorts(vararg values: Int): ByteArray = ByteBuffer.allocate(2 * values.size).also { buffer -> values.forEach { buffer.putShort(it.toShort()) } }.array()
        fun long(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()
        fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

        /** Two units with their lengths: what a slice and its message look like from outside, by the first bytes of each. HEVC's, unless told otherwise. */
        fun videoSample(index: Int, message: ByteArray = bytes(0x4E, 1), slice: ByteArray = bytes(0x26, 1)): ByteArray {
            val picture = ByteArray(40 + 7 * index) { (it * 13 + index).toByte() }.also(slice::copyInto)
            return ints(message.size + 1) + message + bytes(index) + ints(picture.size) + picture
        }

        val AVC_CONFIGURATION = bytes(1, 0x64, 0, 0x28, 0xFF, 0xE1, 0, 6, 0x67, 0x64, 0, 0x28, 0x11, 0x22, 1, 0, 4, 0x68, 0xEE, 0x3C, 0x80, 0xFD, 0xF8, 0xF8, 0)

        /** Profile and level: one byte, compatible ones, constraints, and level 5.1. HLG video of an iPhone. */
        val PROFILE = bytes(2, 0x20, 0, 0, 0, 0xB0, 0, 0, 0, 0, 0, 0x99)

        /** [PROFILE] as it is inside a unit, where a 3 follows two zeros. */
        private val ESCAPED_PROFILE = bytes(2, 0x20, 0, 0, 3, 0, 0xB0, 0, 0, 3, 0, 0, 3, 0, 0x99)

        /** A message as an iPhone's: the light around the camera (148). */
        val LIGHT_MESSAGE = bytes(0x4E, 1, 148, 8, 0, 0, 3, 0, 0x2F, 0x3D, 0x13, 0x40, 0x42, 0x80)

        fun hevcConfiguration(message: ByteArray? = LIGHT_MESSAGE, profile: ByteArray = PROFILE): ByteArray {
            val video = bytes(0x40, 1, 0x0C, 1, 0xFF, 0xFF) + ESCAPED_PROFILE + bytes(0x95, 0x98, 9)
            val sequence = bytes(0x42, 1, 1) + ESCAPED_PROFILE + bytes(0xA0, 1, 0xE0, 0x20)
            val units = listOfNotNull(video, sequence, bytes(0x44, 1, 0xC1, 0x72), message)
            return bytes(1) + profile + bytes(0xF0, 0, 0xFC, 0xFD, 0xFA, 0xFA, 0, 0, 0x0F, units.size) +
                units.fold(ByteArray(0)) { all, unit -> all + bytes((unit[0].toInt() shr 1) or 0x80) + shorts(1, unit.size) + unit }
        }

        val COLOUR = box("colr", text("nclx"), shorts(9, 18, 9), bytes(0))
        val DISPLAY = box("mdcv", shorts(8500, 39850, 6550, 2300, 35400, 14600, 15635, 16450), ints(10_000_000, 500_000))
        val LIGHT = box("clli", shorts(1000, 400))
        val DOLBY_VISION = box("dvvC", bytes(1, 0, 0x10, 0x35, 0x40), ByteArray(19))
        val PIXEL = box("pasp", ints(1, 1))

        fun videoEntry(type: String, vararg boxes: ByteArray, encoder: String = "", vendor: String = "\u0000\u0000\u0000\u0000") = box(
            type, ByteArray(6), shorts(1), ByteArray(4), text(vendor), ByteArray(8), shorts(1920, 1080), ints(0x480000, 0x480000, 0),
            shorts(1), bytes(encoder.length), text(encoder.padEnd(31, '\u0000')), shorts(0x18, -1), *boxes,
        )

        fun hevcEntry(vararg boxes: ByteArray) = videoEntry("hvc1", box("hvcC", hevcConfiguration()), PIXEL, COLOUR, DISPLAY, LIGHT, DOLBY_VISION, *boxes)
        fun avcEntry(vararg boxes: ByteArray) = videoEntry("avc1", box("avcC", AVC_CONFIGURATION), *boxes)

        fun descriptors(configuration: ByteArray, objectType: Int = 0x40): ByteArray {
            val decoder = bytes(objectType, 0x15, 0, 3, 0) + ints(256000, 192000) + bytes(5, 0x80, 0x80, 0x80, configuration.size) + configuration
            return ints(0) + bytes(3, 3 + 2 + decoder.size + 3, 0, 1, 0, 4, decoder.size) + decoder + bytes(6, 1, 2)
        }

        fun aacEntry(vararg boxes: ByteArray, configuration: ByteArray = bytes(0x11, 0x90), type: String = "mp4a", version: Int = 0) =
            box(type, ByteArray(6), shorts(1, version, 0, 0, 0, 2, 16, 0, 0), ints(48000 shl 16), box("esds", descriptors(configuration)), *boxes)

        /** Positions, one to a sample, as cameras write them. */
        fun positions(handler: String = "meta") = Track(handler, box("mett", ByteArray(6), shorts(1), text("\u0000application/gps $MARKER\u0000")), List(4) { text("$it$MARKER") }).apply {
            chunks = listOf(1, 1, 1, 1)
            handlerName = MARKER
        }

        operator fun ByteArray.contains(text: String): Boolean = find(text) >= 0

        fun ByteArray.find(text: String): Int {
            val needle = text(text)
            return (0..size - needle.size).firstOrNull { at -> needle.indices.all { this[at + it] == needle[it] } } ?: -1
        }
    }
}

/** An MP4 file as a simple reader sees it. Throws whatever it likes when it cannot be read. */
internal class ReadMp4(private val bytes: ByteArray) {
    class Sample(val bytes: List<Byte>, val decodedAt: Long, val shownAt: Long, val isSync: Boolean, val place: Int)

    class Track(val handler: String, val header: ByteArray, val edits: List<List<Long>>, val entry: ByteArray, val samples: List<Sample>)

    private class Box(val type: String, val from: Int, val start: Int, val end: Int)

    private val buffer = ByteBuffer.wrap(bytes)

    /** Of every box in the containers there are, with the place of the first byte of its content. */
    val types = mutableSetOf<String>()
    private val top = boxes(0, bytes.size)
    val order = top.map { it.type }
    private val movie = children(top.single { it.type == "moov" })
    val tracks = movie.filter { it.type == "trak" }.map(::track)
    val video get() = tracks.single { it.handler == "vide" }
    val audio get() = tracks.single { it.handler == "soun" }

    private fun boxes(start: Int, end: Int): List<Box> {
        val found = mutableListOf<Box>()
        var at = start
        while (at < end) {
            var size = buffer.getInt(at).toLong() and 0xFFFFFFFFL
            val type = String(bytes, at + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                size = buffer.getLong(at + 8)
                header = 16
            } else if (size == 0L) {
                size = (end - at).toLong()
            }
            // What follows the movie and its data and is no box.
            if ((size < header || size > end - at) && start == 0 && found.any { it.type == "moov" } && found.any { it.type == "mdat" }) break
            check(size >= header && size <= end - at) { "box" }
            found += Box(type, at, at + header, at + size.toInt())
            types += type
            at += size.toInt()
        }
        return found
    }

    private fun children(box: Box) = boxes(box.start, box.end)
    private fun content(box: Box) = bytes.copyOfRange(box.start, box.end)

    private fun edits(box: Box): List<List<Long>> = List(buffer.getInt(box.start + 4)) {
        val isLong = bytes[box.start] == 1.toByte()
        val at = box.start + 8 + it * (if (isLong) 20 else 12)
        if (isLong) {
            listOf(buffer.getLong(at), buffer.getLong(at + 8), buffer.getInt(at + 16).toLong())
        } else {
            listOf(buffer.getInt(at).toLong(), buffer.getInt(at + 4).toLong(), buffer.getInt(at + 8).toLong())
        }
    }

    private fun track(box: Box): Track {
        val children = children(box)
        val media = children(children.single { it.type == "mdia" })
        val information = children(media.single { it.type == "minf" })
        children(information.single { it.type == "dinf" }).forEach { boxes(it.start + 8, it.end) }
        val table = children(information.single { it.type == "stbl" })
        fun ints(type: String): List<Int>? = table.singleOrNull { it.type == type }?.let { found -> List((found.end - found.start) / 4) { buffer.getInt(found.start + 4 * it) } }

        val sizes = ints("stsz")!!.let { if (it[1] == 0) it.drop(3).also { sizes -> check(sizes.size == it[2]) } else List(it[2]) { _ -> it[1] } }
        val places = ints("stco")?.drop(2)
            ?: table.single { it.type == "co64" }.let { found -> List(buffer.getInt(found.start + 4)) { buffer.getLong(found.start + 8 + 8 * it).toInt() } }
        val runs = ints("stsc")!!.drop(2).chunked(3)
        fun each(type: String) = ints(type)?.drop(2)?.chunked(2)?.flatMap { (count, value) -> check(count <= sizes.size); List(count) { value } }
        val durations = each("stts")!!
        val offsets = each("ctts") ?: List(sizes.size) { 0 }
        check(durations.size == sizes.size && offsets.size == sizes.size) { "times" }
        val sync = ints("stss")?.drop(2)

        val samples = mutableListOf<Sample>()
        var time = 0L
        places.forEachIndexed { chunk, place ->
            var at = place
            repeat(runs.last { it[0] <= chunk + 1 }[1]) {
                val index = samples.size
                val size = sizes[index]
                check(top.any { it.type == "mdat" && at >= it.start && at + size <= it.end }) { "place" }
                samples += Sample(bytes.slice(at until at + size), time, time + offsets[index], sync == null || index + 1 in sync, at)
                at += size
                time += durations[index]
            }
        }
        check(samples.size == sizes.size) { "samples" }
        val handler = media.single { it.type == "hdlr" }
        val description = table.single { it.type == "stsd" }
        types += boxes(description.start + 8, description.end).single().type
        return Track(
            handler = String(bytes, handler.start + 8, 4, Charsets.ISO_8859_1),
            header = content(children.single { it.type == "tkhd" }),
            edits = children.singleOrNull { it.type == "edts" }?.let { edits(children(it).single()) }.orEmpty(),
            entry = bytes.copyOfRange(description.start + 8, description.end),
            samples = samples,
        )
    }
}
