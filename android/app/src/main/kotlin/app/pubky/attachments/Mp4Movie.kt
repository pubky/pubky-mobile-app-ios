package app.pubky.attachments

import kotlin.math.abs

/** Where the samples of one track are in the file, checked: its chunks are in order, do not overlap, and hold exactly its samples. */
internal class SampleTables(
    /** Of each sample. */
    val sizes: IntArray,
    /** As in `stsc`: the first chunk of a run, its samples per chunk, and 1 for the only sample description. */
    val runs: IntArray,
    /** Of each chunk. */
    val starts: LongArray,
    val byteCounts: IntArray,
)

/** What is kept of a video or audio track: numbers, and its codec's configuration. */
internal class KeptTrack(
    val isVideo: Boolean,
    val header: TrackHeader,
    val timescale: Int,
    val duration: Long,
    val edits: List<Edit>,
    val entry: SampleEntry,
    val samples: SampleTables,
    /** As in `stts`: pairs of a count and a duration. */
    val durations: IntArray,
    /**
     * As in `ctts`: pairs of a count and an offset; null without one. Offsets are read as signed in version 0 too, as common players do: writers
     * put ones below zero there.
     */
    val offsets: IntArray?,
    val offsetsVersion: Int,
    /** As in `stss`; null when every sample is one. */
    val syncSamples: IntArray?,
)

/** Of `tkhd`. [flags]: enabled, in the movie, in the preview, size is a ratio. */
internal class TrackHeader(
    val flags: Int,
    val duration: Long,
    val layer: Int,
    val volume: Int,
    val matrix: IntArray,
    val width: Int,
    val height: Int,
)

/** The times of a track's samples together, in its own timescale. */
internal class Times(
    /** When the last picture or sound is over. */
    val end: Long,
    /** What rounding and a guessed last sample can add: the longest sample, or a tenth of a second. */
    val margin: Long,
)

/** Of `elst`. [mediaTime] is -1 for a pause, and [rate] 1 for playing or 0 for one picture held. */
internal class Edit(val duration: Long, val mediaTime: Long, val rate: Int)

/** An MP4 file as far as [VideoCleaner] understands it. */
internal class Mp4Movie(val timescale: Int, val matrix: IntArray, val tracks: List<KeptTrack>) {
    companion object {
        /** Of all tracks together: 80 minutes at 60 pictures a second with sound. It bounds the memory the tables take to about 30 MB. */
        const val MAX_SAMPLES = 1 shl 19

        private const val MAX_BRAND_BYTES = 256L
        private const val MAX_TRACKS = 32
        private const val MAX_EDITS = 1024

        /** The base format and MP4 itself, and what Android writes for 3GP. */
        private val BRANDS = setOf("isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1", "3gp4", "3gp5", "3gp6")
        private const val QUICKTIME = "qt  "

        fun read(file: Mp4File): Mp4Movie = Reader(file).movie()
    }

    private class Reader(private val file: Mp4File) {
        private var samplesLeft = MAX_SAMPLES

        fun movie(): Mp4Movie {
            checkBrand()
            val boxes = file.topLevel()
            // A fragmented file has samples `moov` does not know.
            if (boxes.any { it.type == "moof" }) unsupported()
            val movie = file.boxes(boxes.required("moov"))
            if (movie.any { it.type == "mvex" }) unsupported()

            val header = file.fields(movie.required("mvhd"))
            val isLong = header.version(newest = 1) == 1
            header.skip(if (isLong) 16 else 8)
            val timescale = header.timescale()
            // The duration is worked out anew: it may be that of a track that is not kept.
            header.skip(if (isLong) 8 else 4)
            // At another speed than 1.
            if (header.i32() != ONE) unsupported()
            // Volume, and what is reserved.
            header.skip(12)
            val matrix = header.matrix()

            val kept = mutableListOf<KeptTrack>()
            val dropped = mutableListOf<SampleTables>()
            val tracks = movie.filter { it.type == "trak" }
            if (tracks.size > MAX_TRACKS) unsupported()
            for (track in tracks) {
                val trackBoxes = file.boxes(track)
                val media = file.boxes(trackBoxes.required("mdia"))
                val table = file.boxes(file.boxes(media.required("minf")).required("stbl"))
                when (handler(media)) {
                    "vide" -> kept += track(isVideo = true, trackBoxes, media, table)
                    "soun" -> kept += track(isVideo = false, trackBoxes, media, table)
                    // Positions, movement, time codes, captions, whatever. Its samples are looked up only so that none is taken for another's.
                    else -> dropped += samples(table)
                }
            }
            // A second picture or sound is one the user may not know of.
            if (kept.count { it.isVideo } != 1 || kept.size > 2) unsupported()
            checkPlaces(kept.map { it.samples }, dropped, boxes.filter { it.type == "mdat" })
            // The video first, whatever the order was.
            val movieTracks = kept.sortedByDescending { it.isVideo }
            checkEdits(movieTracks, timescale)
            // It may be turned already.
            checkPlace(matrix, sizes(movieTracks[0]).flatMap { (width, height) -> listOf(width to height, height to width) })
            return Mp4Movie(timescale, matrix, movieTracks)
        }

        private fun checkBrand() {
            fun refuse(): Nothing = throw VideoCleaningException(VideoCleaningException.Reason.NOT_MP4)
            if (file.length < 16) refuse()
            val fields = file.Fields(0, file.length)
            val size = fields.u32()
            if (fields.type() != "ftyp" || size !in 16..MAX_BRAND_BYTES || size > file.length) refuse()
            val major = fields.type()
            fields.skip(4)
            val brands = List(((size - 16) / 4).toInt()) { fields.type() } + major
            if (major == QUICKTIME || brands.none { it in BRANDS }) refuse()
        }

        private fun handler(media: List<Mp4Box>): String {
            val fields = file.fields(media.required("hdlr"))
            fields.version()
            fields.skip(4)
            return fields.type()
        }

        private fun track(isVideo: Boolean, track: List<Mp4Box>, media: List<Mp4Box>, table: List<Mp4Box>): KeptTrack {
            checkData(file.boxes(media.required("minf")))
            val header = file.fields(media.required("mdhd"))
            val isLong = header.version(newest = 1) == 1
            header.skip(if (isLong) 16 else 8)
            val timescale = header.timescale()
            val duration = header.duration(isLong)

            val samples = samples(table)
            val count = samples.sizes.size
            // Without a picture. One empty sample among others stays: no recorder is known to write it, and it carries nothing.
            if (isVideo && samples.byteCounts.all { it == 0 }) damaged()
            val offsets = table.only("ctts")?.let(file::fields)
            val offsetsVersion = offsets?.version(newest = 1) ?: 0
            val kept = KeptTrack(
                isVideo = isVideo,
                header = trackHeader(track.required("tkhd")),
                timescale = timescale,
                duration = duration,
                edits = track.only("edts")?.let { file.boxes(it).only("elst") }?.let(::edits).orEmpty(),
                entry = SampleEntries(file).read(table.required("stsd"), isVideo),
                samples = samples,
                durations = file.fields(table.required("stts")).run {
                    version()
                    perSample(count)
                },
                offsets = offsets?.perSample(count),
                offsetsVersion = offsetsVersion,
                syncSamples = table.only("stss")?.let { syncSamples(it, count) },
            )
            checkPlace(kept.header.matrix, if (isVideo) sizes(kept) else emptyList())
            return kept
        }

        /** Of the picture, in the matrix's unit: as it is shown, and as it is encoded. */
        private fun sizes(video: KeptTrack): List<Pair<Long, Long>> = listOf(
            video.header.width.toLong() to video.header.height.toLong(),
            video.entry.width.toLong() * ONE to video.entry.height.toLong() * ONE,
        )

        /** A picture that is turned or mirrored is moved back into sight, by its own size, or not at all, as Android writes it. */
        private fun checkPlace(matrix: IntArray, sizes: List<Pair<Long, Long>>) {
            fun isPlace(moved: Int, byWidth: Int, byHeight: Int) = moved == 0 || sizes.any { (width, height) ->
                val needed = (if (byWidth < 0) width else 0) + (if (byHeight < 0) height else 0)
                needed != 0L && abs(moved - needed) <= BLOCK
            }
            if (!isPlace(matrix[6], matrix[0], matrix[3]) || !isPlace(matrix[7], matrix[1], matrix[4])) damaged()
        }

        private fun times(track: KeptTrack): Times {
            var longest = 0L
            var total = 0L
            var end = 0L
            var run = 0
            var left = 0
            track.durations.forEachPair { count, duration ->
                val length = duration.toLong() and 0xFFFFFFFFL
                if (count > 0) longest = maxOf(longest, length)
                repeat(count) {
                    var offset = 0
                    if (track.offsets != null) {
                        while (left == 0) left = track.offsets[2 * run++]
                        offset = track.offsets[2 * run - 1]
                        left -= 1
                    }
                    total += length
                    end = maxOf(end, total + offset)
                }
            }
            val margin = maxOf(longest, track.timescale / 10L)
            track.offsets?.forEachPair { _, offset -> if (abs(offset.toLong()) > total + margin) damaged() }
            return Times(end, margin)
        }

        /** Every edit shows a part there is, and none waits for longer than the longest track lasts. */
        private fun checkEdits(tracks: List<KeptTrack>, timescale: Int) {
            val times = tracks.map(::times)
            val longest = tracks.indices.maxOf { times[it].end.toDouble() / tracks[it].timescale }
            tracks.forEachIndexed { index, track ->
                val tick = track.timescale.toDouble() / timescale
                val end = times[index].end + times[index].margin + 2 * tick
                for (edit in track.edits) {
                    val isPlayed = edit.mediaTime >= 0 && edit.rate == 1
                    if (edit.mediaTime + (if (isPlayed) edit.duration * tick else 0.0) > end) damaged()
                    if (!isPlayed && edit.duration.toDouble() / timescale > longest + 1) damaged()
                }
            }
        }

        private inline fun IntArray.forEachPair(action: (first: Int, second: Int) -> Unit) {
            for (index in indices step 2) action(this[index], this[index + 1])
        }

        /** The samples are in this file, and not in one it names. */
        private fun checkData(information: List<Mp4Box>) {
            val references = file.boxes(information.required("dinf")).required("dref")
            val fields = file.fields(references)
            fields.version()
            if (fields.u32() != 1L) unsupported()
            val reference = file.boxes(fields.position, references.end).singleOrNull() ?: damaged()
            val flags = file.fields(reference).apply { version() }.flags
            if (reference.type != "url " || flags and 1 == 0) unsupported()
        }

        private fun trackHeader(box: Mp4Box): TrackHeader {
            val fields = file.fields(box)
            val isLong = fields.version(newest = 1) == 1
            // The times, the number of the track, and what is reserved.
            fields.skip(if (isLong) 24 else 16)
            val duration = fields.duration(isLong)
            fields.skip(8)
            val layer = fields.u16()
            fields.skip(2)
            val volume = fields.u16()
            fields.skip(2)
            return TrackHeader(fields.flags and 0xF, duration, layer, volume, fields.matrix(), fields.i32(), fields.i32())
        }

        private fun edits(box: Mp4Box): List<Edit> {
            val fields = file.fields(box)
            val isLong = fields.version(newest = 1) == 1
            val count = fields.u32()
            if (count > MAX_EDITS) unsupported()
            return List(count.toInt()) {
                val duration = if (isLong) fields.u64() else fields.u32()
                val mediaTime = if (isLong) fields.i64() else fields.i32().toLong()
                val rate = fields.u16()
                if (mediaTime < -1 || rate > 1 || fields.u16() != 0) unsupported()
                Edit(duration, mediaTime, rate)
            }
        }

        private fun Mp4File.Fields.timescale(): Int = i32().also { if (it <= 0) damaged() }

        /** All ones say that it is not known, which only a file that is still being written has. */
        private fun Mp4File.Fields.duration(isLong: Boolean): Long {
            val duration = if (isLong) u64() else u32()
            return if (!isLong && duration == 0xFFFFFFFFL) unsupported() else duration
        }

        /** Turned by quarters, mirrored, or neither. */
        private fun Mp4File.Fields.matrix(): IntArray {
            val matrix = IntArray(9) { i32() }
            val (a, b, u, c, d) = matrix
            val isTurn = listOf(a, b, c, d).all { it == 0 || it == ONE || it == -ONE } && (a == 0) == (d == 0) && (b == 0) == (c == 0) && (a == 0) != (b == 0)
            if (!isTurn || u != 0 || matrix[5] != 0 || matrix[8] != ONE shl 14) unsupported()
            return matrix
        }

        /** Pairs of a count of samples and a number, which together speak of each sample once. */
        private fun Mp4File.Fields.perSample(count: Int): IntArray {
            val entries = u32()
            if (entries > count) damaged()
            val pairs = ints(entries * 2, count * 2)
            var total = 0L
            for (index in pairs.indices step 2) total += pairs[index].toLong() and 0xFFFFFFFFL
            if (total != count.toLong()) damaged()
            return pairs
        }

        private fun syncSamples(box: Mp4Box, count: Int): IntArray {
            val fields = file.fields(box)
            fields.version()
            val numbers = fields.ints(fields.u32(), count)
            var last = 0
            for (number in numbers) {
                if (number <= last || number > count) damaged()
                last = number
            }
            return numbers
        }

        private fun samples(table: List<Mp4Box>): SampleTables {
            if (table.any { it.type == "stz2" }) damaged()
            val sizes = sizes(table.required("stsz"))
            val short = table.only("stco")
            val long = table.only("co64")
            if ((short == null) == (long == null)) damaged()
            val places = file.fields(short ?: long!!)
            places.version()
            val chunks = places.u32()
            // Every chunk has a sample.
            if (chunks > sizes.size || chunks > places.left / (if (long == null) 4 else 8)) damaged()
            val starts = LongArray(chunks.toInt()) { if (long == null) places.u32() else places.u64() }
            val runs = runs(table.required("stsc"), starts.size)

            val byteCounts = IntArray(starts.size)
            var sample = 0
            var end = 0L
            var run = 0
            for (chunk in starts.indices) {
                if (run + 3 < runs.size && runs[run + 3] == chunk + 1) run += 3
                val samples = runs[run + 1]
                if (samples > sizes.size - sample) damaged()
                var bytes = 0L
                repeat(samples) { bytes += sizes[sample++] }
                if (starts[chunk] < end || bytes > file.length - starts[chunk]) damaged()
                byteCounts[chunk] = bytes.toInt()
                end = starts[chunk] + bytes
            }
            if (sample != sizes.size) damaged()
            return SampleTables(sizes, runs, starts, byteCounts)
        }

        private fun sizes(box: Mp4Box): IntArray {
            val fields = file.fields(box)
            fields.version()
            val all = fields.i32()
            val count = fields.u32()
            if (count > samplesLeft) unsupported()
            samplesLeft -= count.toInt()
            val sizes = if (all == 0) fields.ints(count, MAX_SAMPLES) else IntArray(count.toInt()) { all }
            if (sizes.any { it < 0 || it > file.length }) damaged()
            return sizes
        }

        private fun runs(box: Mp4Box, chunks: Int): IntArray {
            val fields = file.fields(box)
            fields.version()
            val count = fields.u32()
            if (count > chunks || (count == 0L) != (chunks == 0)) damaged()
            val runs = fields.ints(count * 3, chunks * 3)
            for (index in runs.indices step 3) {
                val isInOrder = if (index == 0) runs[0] == 1 else runs[index] > runs[index - 3]
                if (!isInOrder || runs[index] > chunks || runs[index + 1] < 1) damaged()
                if (runs[index + 2] != 1) unsupported()
            }
            return runs
        }

        /** Every chunk that is kept is in the media data, and no byte of it is another track's too. */
        private fun checkPlaces(kept: List<SampleTables>, dropped: List<SampleTables>, data: List<Mp4Box>) {
            var part = 0
            var keptEnd = 0L
            var droppedEnd = 0L
            inFileOrder(kept + dropped) { track, chunk ->
                val start = track.starts[chunk]
                val end = start + track.byteCounts[chunk]
                if (start < keptEnd) damaged()
                if (track in kept) {
                    if (start < droppedEnd) damaged()
                    while (part < data.size && data[part].end < end) part += 1
                    if (part == data.size || start < data[part].start) damaged()
                    keptEnd = end
                } else {
                    droppedEnd = maxOf(droppedEnd, end)
                }
            }
        }

        private companion object {
            /** 1 in the matrix, but in its last column. */
            const val ONE = 0x10000

            /** 16 pixels: encoders round sizes up to whole blocks. */
            const val BLOCK = 16L * ONE
        }
    }
}

/** Every chunk of [tracks], in the order they have in the file. */
internal inline fun inFileOrder(tracks: List<SampleTables>, action: (track: SampleTables, chunk: Int) -> Unit) {
    val next = IntArray(tracks.size)
    while (true) {
        var first = -1
        for (index in tracks.indices) {
            if (next[index] == tracks[index].starts.size) continue
            if (first < 0 || tracks[index].starts[next[index]] < tracks[first].starts[next[first]]) first = index
        }
        if (first < 0) return
        action(tracks[first], next[first]++)
    }
}
