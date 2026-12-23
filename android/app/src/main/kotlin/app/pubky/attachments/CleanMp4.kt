package app.pubky.attachments

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** A box to be written. Its size is known before its content is asked for. */
internal class NewBox private constructor(private val type: String, private val contentBytes: Long, private val write: (DataOutputStream) -> Unit) {
    val size: Long get() = HEADER_BYTES + contentBytes

    fun writeTo(output: DataOutputStream) {
        output.writeInt(Math.toIntExact(size))
        output.writeBytes(type)
        write(output)
    }

    companion object {
        const val HEADER_BYTES = 8L

        /** [start], then [children]. */
        fun of(type: String, start: ByteArray, children: List<NewBox> = emptyList()) = NewBox(type, start.size + children.sumOf { it.size }) { output ->
            output.write(start)
            children.forEach { it.writeTo(output) }
        }

        fun of(type: String, vararg children: NewBox?) = of(type, ByteArray(0), children.filterNotNull())

        /** [start], then the numbers of [table] as they are when it is written. */
        fun table(type: String, vararg start: Int, table: IntArray) = NewBox(type, 4L * (start.size + table.size)) { output ->
            start.forEach(output::writeInt)
            table.forEach(output::writeInt)
        }
    }
}

/** Numbers of 4 bytes each, one after the other. */
internal fun words(vararg words: Int): ByteArray {
    val bytes = ByteArrayOutputStream(4 * words.size)
    DataOutputStream(bytes).use { words.forEach(it::writeInt) }
    return bytes.toByteArray()
}

/**
 * The new file: brands, the movie, then the samples in the order they had, without what was between them. The movie comes first, so that a
 * player can start before it has all, as on iOS.
 */
internal class CleanMp4(private val movie: Mp4Movie) {
    /** Where each chunk goes, for each track. */
    private val places = movie.tracks.map { IntArray(it.samples.starts.size) }
    private val head = listOf(
        NewBox.of("ftyp", "mp42".toByteArray() + words(0) + "isomiso4mp42".toByteArray()),
        NewBox.of("moov", movieHeader(), *Array(movie.tracks.size, ::track)),
    )
    private val sampleBytes = movie.tracks.sumOf { track -> track.samples.byteCounts.sumOf { it.toLong() } }

    val size: Long = head.sumOf { it.size } + NewBox.HEADER_BYTES + sampleBytes

    /** Reads the samples from [source]. [checkpoint] is called now and then, to end it by throwing. */
    fun write(output: DataOutputStream, source: Mp4File, checkpoint: () -> Unit) {
        val samples = movie.tracks.map { it.samples }
        val next = IntArray(samples.size)
        var place = head.sumOf { it.size } + NewBox.HEADER_BYTES
        inFileOrder(samples) { track, chunk ->
            val index = samples.indexOf(track)
            places[index][next[index]++] = Math.toIntExact(place)
            place += track.byteCounts[chunk]
        }
        head.forEach { it.writeTo(output) }

        output.writeInt(Math.toIntExact(NewBox.HEADER_BYTES + sampleBytes))
        output.writeBytes("mdat")
        val checks = movie.tracks.map { if (it.isVideo) UnitCheck(it.entry, it.samples.sizes) else null }
        val buffer = ByteArray(BUFFER_BYTES)
        inFileOrder(samples) { track, chunk ->
            var position = track.starts[chunk]
            var left = track.byteCounts[chunk]
            while (left > 0) {
                checkpoint()
                val count = minOf(left, buffer.size)
                source.read(position, buffer, count)
                checks[samples.indexOf(track)]?.next(buffer, count)
                output.write(buffer, 0, count)
                position += count
                left -= count
            }
        }
        if (checks.any { it != null && !it.hasPicture }) damaged()
    }

    private fun movieHeader(): NewBox {
        val duration = movie.tracks.maxOf { it.header.duration }
        val times = times(duration, movie.timescale)
        // Normal speed and volume, and the number of the next track.
        return NewBox.of("mvhd", times + words(ONE, 0x01000000, 0, 0, *movie.matrix, 0, 0, 0, 0, 0, 0, movie.tracks.size + 1))
    }

    private fun track(index: Int): NewBox {
        val track = movie.tracks[index]
        val header = track.header
        val isLong = header.duration > MAX_SHORT
        return NewBox.of(
            "trak",
            NewBox.of(
                "tkhd",
                words((if (isLong) 1 shl 24 else 0) or header.flags) + ByteArray(if (isLong) 16 else 8) + words(index + 1, 0) +
                    number(header.duration, isLong) + words(0, 0, header.layer shl 16, header.volume shl 16, *header.matrix, header.width, header.height),
            ),
            edits(track.edits),
            NewBox.of(
                "mdia",
                // No language: "und".
                NewBox.of("mdhd", times(track.duration, track.timescale) + words(0x55C40000)),
                // No name: the empty one.
                NewBox.of("hdlr", words(0, 0) + (if (track.isVideo) "vide" else "soun").toByteArray() + ByteArray(13)),
                NewBox.of(
                    "minf",
                    if (track.isVideo) NewBox.of("vmhd", words(1, 0, 0)) else NewBox.of("smhd", words(0, 0)),
                    // The samples are in this file.
                    NewBox.of("dinf", NewBox.of("dref", words(0, 1), listOf(NewBox.of("url ", words(1))))),
                    table(track, places[index]),
                ),
            ),
        )
    }

    private fun table(track: KeptTrack, places: IntArray) = NewBox.of(
        "stbl",
        NewBox.of("stsd", words(0, 1), listOf(track.entry.box)),
        NewBox.table("stts", 0, track.durations.size / 2, table = track.durations),
        track.offsets?.let { NewBox.table("ctts", track.offsetsVersion shl 24, it.size / 2, table = it) },
        track.syncSamples?.let { NewBox.table("stss", 0, it.size, table = it) },
        NewBox.table("stsz", 0, 0, track.samples.sizes.size, table = track.samples.sizes),
        NewBox.table("stsc", 0, track.samples.runs.size / 3, table = track.samples.runs),
        NewBox.table("stco", 0, places.size, table = places),
    )

    private fun edits(edits: List<Edit>): NewBox? {
        if (edits.isEmpty()) return null
        val isLong = edits.any { it.duration > MAX_SHORT || it.mediaTime > Int.MAX_VALUE }
        val entries = edits.map { number(it.duration, isLong) + number(it.mediaTime, isLong) + words(it.rate shl 16) }
        return NewBox.of("edts", NewBox.of("elst", entries.fold(words(if (isLong) 1 shl 24 else 0, edits.size), ByteArray::plus)))
    }

    /** The start of `mvhd` and `mdhd`: no time of creation or change. */
    private fun times(duration: Long, timescale: Int): ByteArray {
        val isLong = duration > MAX_SHORT
        return words(if (isLong) 1 shl 24 else 0) + ByteArray(if (isLong) 16 else 8) + words(timescale) + number(duration, isLong)
    }

    private fun number(value: Long, isLong: Boolean): ByteArray = if (isLong) words((value ushr 32).toInt(), value.toInt()) else words(value.toInt())

    private companion object {
        const val ONE = 0x10000
        const val BUFFER_BYTES = 64 * 1024

        /** All ones would say "not known". */
        const val MAX_SHORT = 0xFFFFFFFEL
    }
}
