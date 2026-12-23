package app.pubky.attachments

import java.io.RandomAccessFile

/** A box of an MP4 file: its type and where its content is, which is inside the file and inside the box around it. */
internal class Mp4Box(val type: String, val start: Long, val end: Long)

/** An untrusted MP4 file, read through one small window. Whatever does not fit where it says it is, is [damaged]. */
internal class Mp4File(private val input: RandomAccessFile) {
    val length: Long = input.length()
    private val window = ByteArray(WINDOW_BYTES)
    private var windowStart = 0L
    private var windowSize = 0

    /** The boxes of the file itself. What follows the movie and its data and is no box is a trailer, and is left out. */
    fun topLevel(): List<Mp4Box> {
        val boxes = mutableListOf<Mp4Box>()
        var position = 0L
        while (position < length) {
            val box = try {
                box(position, length, mayReachTheEnd = true)
            } catch (error: VideoCleaningException) {
                if (boxes.any { it.type == "moov" } && boxes.any { it.type == "mdat" }) break
                throw error
            }
            position = box.end
            boxes.addBounded(box)
        }
        return boxes
    }

    fun boxes(parent: Mp4Box): List<Mp4Box> = boxes(parent.start, parent.end)

    /** The boxes that fill [start] to [end]. */
    fun boxes(start: Long, end: Long): List<Mp4Box> {
        val boxes = mutableListOf<Mp4Box>()
        var position = start
        while (position < end) {
            val box = box(position, end, mayReachTheEnd = false)
            position = box.end
            boxes.addBounded(box)
        }
        return boxes
    }

    private fun MutableList<Mp4Box>.addBounded(box: Mp4Box) {
        if (size == MAX_BOXES) unsupported()
        add(box)
    }

    private fun box(position: Long, end: Long, mayReachTheEnd: Boolean): Mp4Box {
        val header = Fields(position, end)
        val shortSize = header.u32()
        val type = header.type()
        val size = when (shortSize) {
            0L -> if (mayReachTheEnd) end - position else damaged()
            1L -> header.u64()
            else -> shortSize
        }
        if (size < header.position - position || size > end - position) damaged()
        return Mp4Box(type, header.position, position + size)
    }

    fun fields(box: Mp4Box) = Fields(box.start, box.end)

    /** The fields from [position] to [end], in order. None is read beyond [end]. */
    inner class Fields(position: Long, private val end: Long) {
        var position = position
            private set
        val left: Long get() = end - position

        fun skip(count: Long) {
            if (count < 0 || count > left) damaged()
            position += count
        }

        fun u8(): Int {
            if (left < 1) damaged()
            if (position < windowStart || position >= windowStart + windowSize) fill(position)
            return window[(position++ - windowStart).toInt()].toInt() and 0xFF
        }

        fun u16(): Int = (u8() shl 8) or u8()
        fun i32(): Int = (u16() shl 16) or u16()
        fun u32(): Long = i32().toLong() and 0xFFFFFFFFL

        /** More than a `Long` holds is more than any file has. */
        fun u64(): Long = i64().also { if (it < 0) damaged() }
        fun i64(): Long = (i32().toLong() shl 32) or u32()

        /** Four characters, for comparing only. */
        fun type(): String = String(bytes(4), Charsets.ISO_8859_1)

        /** [count] has a small limit of the caller's. */
        fun bytes(count: Int): ByteArray {
            if (count < 0 || count > left) damaged()
            return ByteArray(count) { u8().toByte() }
        }

        /** [count] numbers of 4 bytes. Nothing is allocated for more than there are, or more than [limit]. */
        fun ints(count: Long, limit: Int): IntArray {
            if (count > limit || count > left / 4) damaged()
            return IntArray(count.toInt()) { i32() }
        }

        /** Of a full box: its version, which is at most [newest]. The flags go to [flags]. */
        fun version(newest: Int = 0): Int {
            val version = u8()
            flags = (u8() shl 16) or u16()
            return if (version > newest) unsupported() else version
        }

        var flags = 0
            private set
    }

    private fun fill(position: Long) {
        windowSize = 0
        input.seek(position)
        val count = minOf(WINDOW_BYTES.toLong(), length - position).toInt()
        input.readFully(window, 0, count)
        windowStart = position
        windowSize = count
    }

    /** For the samples: [count] bytes from [position], both checked before. */
    fun read(position: Long, buffer: ByteArray, count: Int) {
        input.seek(position)
        input.readFully(buffer, 0, count)
    }

    private companion object {
        const val WINDOW_BYTES = 16 * 1024

        /** In one box, or in the file. Phones write a few dozen; without a limit 100 MiB of empty ones would take minutes. */
        const val MAX_BOXES = 1024
    }
}

/** The one box of [type]; null without one. Of two, readers disagree which counts. */
internal fun List<Mp4Box>.only(type: String): Mp4Box? {
    val found = filter { it.type == type }
    return if (found.size > 1) damaged() else found.firstOrNull()
}

internal fun List<Mp4Box>.required(type: String): Mp4Box = only(type) ?: damaged()
