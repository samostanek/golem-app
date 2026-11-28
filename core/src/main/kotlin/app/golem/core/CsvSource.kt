package app.golem.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * A time-series CSV on the shot server ("t, v1, v2, …", optional header row), read on demand.
 *
 * GOLEM signals are 1–6 MB with one row per µs, so the file is never downloaded whole:
 *  - [open] reads the first and last few rows (one request) to learn the columns, the time
 *    span and the file size, then 31 rows spread through the file (one request) to map byte
 *    offsets to times (rows differ in length, so the mapping is only roughly linear);
 *  - [window] then reads a time window either as ~[n] small ranges aimed at evenly spaced
 *    times (multi-range requests, at most [MAX_RANGES] per request: Apache's limit), or, when
 *    the window holds few enough rows, as one contiguous range at full resolution.
 *
 * If the server ignores ranges, the whole file is parsed once and windows are cut from it.
 */
class CsvSource private constructor(
    private val fetch: Fetcher,
    val path: String,
    /** Names of the value columns (from the header, else "value" / "column N"). */
    override val columns: List<String>,
    override val tFirst: Float,
    override val tLast: Float,
    private val total: Long,
    private val chunk: Long,
    private val anchors: List<Pair<Long, Float>>,
    private val rows: List<FloatArray>?,
) : SignalSource {
    /** Time between rows, estimated from the first rows. */
    var rowSpacing = 0.001f
        private set

    /**
     * Samples of value column [column] in [lo]..[hi] (clipped to the record): every row if
     * the window holds at most [FULL_RES_FACTOR]·[n] rows, else about [n] evenly spaced rows.
     */
    override suspend fun window(lo: Float, hi: Float, column: Int, n: Int): List<Sample> = coroutineScope {
        val a = lo.coerceIn(tFirst, tLast)
        val b = hi.coerceIn(tFirst, tLast)
        if (b <= a) return@coroutineScope emptyList()
        rows?.let { all ->
            val inWindow = all.filter { it[0] in a..b }.mapNotNull { it.sample(column) }
            return@coroutineScope if (inWindow.size <= n * FULL_RES_FACTOR) inWindow else downsample(inWindow, n)
        }
        val rowsInWindow = (b - a) / rowSpacing
        if (rowsInWindow <= n * FULL_RES_FACTOR) {
            // Few rows: read them all in one range.
            val from = (offsetOf(a) - chunk).coerceAtLeast(0)
            val to = (offsetOf(b) + chunk).coerceAtMost(total - 1)
            val resp = fetch(path, "bytes=$from-$to") ?: return@coroutineScope emptyList()
            val lines = resp.body.split('\n')
            // Drop the first (cut) and last (maybe cut) lines.
            return@coroutineScope lines.drop(if (from > 0) 1 else 0).dropLast(1)
                .mapNotNull { parseRow(it)?.sample(column) }.filter { it.t in a..b }
        }
        val offsets = (0 until n).map { i ->
            (offsetOf(a + (b - a) * i / (n - 1)) - chunk / 2).coerceIn(0, maxOf(0, total - chunk))
        }.distinct()
        offsets.chunked(MAX_RANGES).map { batch -> async { fetch(path, rangesHeader(batch, chunk)) } }
            .awaitAll().filterNotNull().flatMap { resp ->
                val parts = multipartParts(resp)
                when {
                    parts != null -> parts.mapNotNull { firstWholeRow(it.text)?.sample(column) }
                    resp.partial -> listOfNotNull(firstWholeRow(resp.body)?.sample(column))
                    else -> parseRows(resp.body).filter { it[0] in a..b }.mapNotNull { it.sample(column) }.let { downsample(it, n) }
                }
            }.sortedBy { it.t }.distinctBy { it.t }
    }

    private fun offsetOf(t: Float): Long {
        val i = anchors.indexOfFirst { it.second >= t }.let { if (it <= 0) 1 else it }.coerceAtMost(anchors.size - 1)
        val (o0, t0) = anchors[i - 1]
        val (o1, t1) = anchors[i]
        val f = if (t1 > t0) ((t - t0) / (t1 - t0)).coerceIn(0f, 1f) else 0f
        return (o0 + f * (o1 - o0)).toLong()
    }

    companion object {
        /** Apache's default MaxRanges is 200; above that it answers with the whole file. */
        const val MAX_RANGES = 199
        const val SAMPLES = 2 * MAX_RANGES
        /** Read every row when the window holds at most this many times the requested samples. */
        const val FULL_RES_FACTOR = 4
        private const val ANCHORS = 32
        private const val HEAD = 4096
        private const val TAIL = 1024

        /** Opens [path]; null if it doesn't exist or has no "number, number…" rows. */
        suspend fun open(fetch: Fetcher, path: String): CsvSource? {
            val probe = fetch(path, "bytes=0-${HEAD - 1},-$TAIL") ?: return null
            val parts = multipartParts(probe)
            if (parts == null || parts.size < 2 || parts[0].total == null) {
                // Ranges ignored, or a small file whose two ranges were merged: use the whole file.
                val body = if (probe.partial) fetch(path, null)?.body ?: return null else probe.body
                return fromWholeFile(fetch, path, body)
            }
            val total = parts[0].total!!
            val headLines = parts[0].text.split('\n')
            val complete = headLines.dropLast(1)
            val header = complete.firstOrNull()?.takeIf { parseRow(it) == null }
            val dataStart = header?.let { it.toByteArray().size + 1L } ?: 0L
            val firstRows = complete.mapNotNull(::parseRow)
            val first = firstRows.firstOrNull() ?: return null
            val last = parts[1].text.split('\n').lastOrNull { parseRow(it) != null }?.let(::parseRow) ?: return null
            if (last[0] <= first[0]) return null
            val maxRow = complete.drop(if (header != null) 1 else 0).maxOfOrNull { it.length } ?: 40
            // Two longest rows and some slack: each range must hold one whole row after a cut.
            val chunk = maxOf(64L, 2L * maxRow + 16)

            val anchors = mutableListOf(dataStart to first[0])
            val starts = (1 until ANCHORS).map { dataStart + it * (total - dataStart) / ANCHORS }
            fetch(path, rangesHeader(starts, chunk))?.let(::multipartParts)?.forEach { part ->
                val start = part.start ?: return@forEach
                val nl = part.text.indexOf('\n').takeIf { it >= 0 } ?: return@forEach
                firstWholeRow(part.text)?.let { anchors += (start + nl + 1) to it[0] }
            }
            anchors += total to last[0]
            anchors.sortBy { it.first }

            return CsvSource(fetch, path, columnNames(header, first.size - 1), first[0], last[0], total, chunk, anchors, null).also {
                it.rowSpacing = firstRows.zipWithNext { a, b -> b[0] - a[0] }.filter { d -> d > 0 }.minOrNull() ?: 0.001f
            }
        }

        private fun fromWholeFile(fetch: Fetcher, path: String, body: String): CsvSource? {
            val lines = body.split('\n')
            val header = lines.firstOrNull()?.takeIf { parseRow(it) == null }
            val rows = parseRows(body)
            if (rows.size < 2) return null
            return CsvSource(
                fetch, path, columnNames(header, rows[0].size - 1), rows.first()[0], rows.last()[0],
                body.length.toLong(), 112, listOf(0L to rows.first()[0], body.length.toLong() to rows.last()[0]), rows,
            )
        }

        private fun columnNames(header: String?, n: Int): List<String> {
            val names = header?.split(',')?.drop(1)?.map { it.trim() }.orEmpty()
            return (0 until n).map { i -> names.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: if (n == 1) "value" else "column ${i + 2}" }
        }

        /** "t,v1,v2" → floats, or null for headers, blank or cut rows. */
        fun parseRow(line: String): FloatArray? {
            val s = line.trim()
            if (s.isEmpty()) return null
            val fields = s.split(',')
            if (fields.size < 2) return null
            val out = FloatArray(fields.size)
            for (i in fields.indices) {
                val v = fields[i].trim().toFloatOrNull() ?: return null
                out[i] = v
            }
            return out
        }

        fun parseRows(body: String): List<FloatArray> = body.lineSequence().mapNotNull(::parseRow).toList()

        /** The first complete row of a chunk that starts mid-row: between its 1st and 2nd '\n'. */
        fun firstWholeRow(chunk: String): FloatArray? {
            val lines = chunk.split('\n')
            return if (lines.size >= 3) parseRow(lines[1]) else null
        }

        private fun FloatArray.sample(column: Int): Sample? {
            val v = getOrNull(column + 1) ?: return null
            return if (this[0].isFinite() && v.isFinite()) Sample(this[0], v) else null
        }

        private fun rangesHeader(starts: List<Long>, chunk: Long) =
            "bytes=" + starts.joinToString(",") { "$it-${it + chunk - 1}" }

        private val BOUNDARY = Regex("boundary=\"?([^\";]+)\"?")
        private val CONTENT_RANGE = Regex("(?i)content-range:\\s*bytes\\s+(\\d+)-(\\d+)/(\\d+)")

        /** One part of a multipart/byteranges body: its byte range start, the file size, its text. */
        class Part(val start: Long?, val total: Long?, val text: String)

        /** Splits a multipart/byteranges response into parts, or null if it isn't one. */
        fun multipartParts(resp: Resp): List<Part>? {
            val boundary = resp.contentType?.let { BOUNDARY.find(it)?.groupValues?.get(1) } ?: return null
            return resp.body.split("--$boundary").mapNotNull { part ->
                val sep = part.indexOf("\r\n\r\n").takeIf { it >= 0 } ?: return@mapNotNull null
                val range = CONTENT_RANGE.find(part.substring(0, sep))?.groupValues
                // Each part is followed by CRLF before the next delimiter; that CRLF isn't data.
                Part(range?.get(1)?.toLong(), range?.get(3)?.toLong(), part.substring(sep + 4).removeSuffix("\r\n"))
            }
        }

        fun downsample(samples: List<Sample>, n: Int): List<Sample> {
            if (samples.size <= n) return samples
            val step = samples.size.toDouble() / n
            return (0 until n).map { samples[(it * step).toInt()] }
        }
    }
}
