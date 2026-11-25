package app.golem.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

enum class ShotStatus { PLASMA, NO_PLASMA, ABORTED, ANALYSING, NO_ANALYSIS }

/** Everything the widget shows about one discharge. Null values = not available. */
data class Shot(
    val number: Int,
    val status: ShotStatus,
    val timeMillis: Long?,
    val comment: String?,
    val ipMaxKA: Double?,
    val durationMs: Double?,
    val btT: Double?,
    val uLoopV: Double?,
    val tStartMs: Double? = null,
    val tEndMs: Double? = null,
    /** Flat-top (quasi-stationary) phase [ms]. */
    val flatStartMs: Double? = null,
    val flatEndMs: Double? = null,
    /** Line-averaged electron density, mean over the plasma [m⁻³]. Only for plasma shots. */
    val neMean: Double? = null,
    /** Working gas as requested, e.g. "H" or "He". */
    val gas: String? = null,
    /** Chamber pressure just before the discharge [mPa]. */
    val pressureMPa: Double? = null,
    /** Capacitor bank voltages at firing [V]. */
    val uBtV: Double? = null,
    val uCdV: Double? = null,
    /** Trigger delays of the Bt and current-drive banks [µs]. */
    val tBtUs: Double? = null,
    val tCdUs: Double? = null,
)

/** One line of the shot list. */
data class ShotRow(
    val number: Int,
    val timeMillis: Long?,
    val comment: String?,
    /** First shot of the session this shot belongs to (`session_id`). */
    val sessionId: Int?,
    val status: ShotStatus,
    val ipMaxKA: Double?,
    val durationMs: Double?,
)

/** One sample of a time trace: t [ms], value. */
data class Sample(val t: Float, val v: Float)

/** An HTTP response body. [partial] = 206; [totalSize] from Content-Range (or Content-Length). */
data class Resp(
    val body: String,
    val contentType: String? = null,
    val partial: Boolean = false,
    val totalSize: Long? = null,
)

/**
 * Fetches a path below https://golem.fjfi.cvut.cz/shotdir/.
 * Returns null on HTTP 404. Throws IOException on any other failure.
 */
typealias Fetcher = suspend (path: String, rangeHeader: String?) -> Resp?

/**
 * Reads the latest GOLEM discharge from the public shot archive.
 *
 * Layout (verified against conductor-era shots, #54649+):
 *   shotdir/0/shot_no                                    latest published shot number
 *   shotdir/N/shot_date, shot_time                       "26-11-20", "14:39:16" (Prague local)
 *   shotdir/N/comment                                    operator comment
 *   shotdir/N/Diagnostics/PlasmaDetection/Results/...    b_plasma (0/1), t_plasma_start/end/duration [ms]
 *   shotdir/N/Diagnostics/BasicDiagnostics/Results/...   Ip_max [kA], Bt_mean [T], U_loop_mean [V], Ip.csv
 *   shotdir/N/conductor/discharge.json                   ~670 kB; top-level "outcome" sits in the first ~50 kB
 * A 404 on an analysis file means "not available (yet)", not "no plasma".
 */
class GolemApi(
    private val fetch: Fetcher = ::httpFetch,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Text of a file below shotdir/, or null if it doesn't exist. */
    suspend fun text(path: String, range: String? = null): String? = fetch(path, range)?.body

    /** The latest published shot number. */
    suspend fun latestNumber(): Int = text(LATEST_SHOT_NO)?.trim()?.toIntOrNull()
        ?: throw IOException("Could not read latest shot number")

    suspend fun latestShot(): Shot = shot(latestNumber())

    /** Entries of a shot-server folder ([dir] ends with '/'), or null if it can't be listed. */
    suspend fun listing(dir: String): List<DirEntry>? = text(dir)?.let(Listing::parse)

    /** Conductor's record of shot [n]; null for pre-Conductor shots. */
    suspend fun manifest(n: Int): DischargeManifest? =
        text("$n/conductor/discharge.json")?.let(DischargeManifest::parse)

    /** Module folders under each analysis root of shot [n]. */
    suspend fun analysisFolders(n: Int): Map<String, List<String>> = coroutineScope {
        ModuleCatalog.ANALYSIS_ROOTS.map { root ->
            async { root to listing("$n/$root/")?.filter { it.isDir }?.map { it.name }.orEmpty() }
        }.awaitAll().filter { it.second.isNotEmpty() }.toMap()
    }

    /** All modules of shot [n], with the Conductor record if there is one. */
    suspend fun modules(n: Int, manifest: DischargeManifest?): List<ModuleInfo> =
        ModuleCatalog.build(n, manifest, analysisFolders(n))

    /** Lists a module's analysis folder and reads its single-value results. */
    suspend fun moduleContents(module: ModuleInfo): ModuleContents = coroutineScope {
        val dir = module.analysisDir ?: return@coroutineScope ModuleContents.EMPTY
        val entries = listing(dir).orEmpty()
        val results = if (entries.any { it.isDir && it.name == "Results" }) listing(dir + "Results/").orEmpty() else emptyList()
        val scalarPaths = entries.filter { it.kind == FileKind.SCALAR }.map { dir + it.name } +
            results.filter { it.kind == FileKind.SCALAR }.map { dir + "Results/" + it.name }
        val values = scalarPaths.map { p -> async { p to text(p) } }.awaitAll()
            .mapNotNull { (p, v) -> v?.let { p to it } }.toMap()
        ModuleContents.group(dir, entries, results, values, module)
    }

    /** The light summary shown in the shot list. Null if the shot doesn't exist. */
    suspend fun row(n: Int): ShotRow? = coroutineScope {
        val date = async { text("$n/shot_date") }
        val time = async { text("$n/shot_time") }
        val comment = async { text("$n/comment") }
        val session = async { text("$n/session_id") }
        val bPlasma = async { num("$n/$PLASMA_DETECTION/b_plasma") }
        val ipMax = async { num("$n/$BASIC/Ip_max") }
        val duration = async { num("$n/$PLASMA_DETECTION/t_plasma_duration") }
        val d = date.await()
        val t = time.await()
        if (d == null && t == null && comment.await() == null) return@coroutineScope null
        val millis = pragueToMillis(d, t)
        val b = bPlasma.await()
        ShotRow(
            number = n,
            timeMillis = millis,
            comment = comment.await()?.trim()?.takeIf { it.isNotEmpty() },
            sessionId = session.await()?.trim()?.toIntOrNull(),
            status = when {
                b != null -> if (b >= 0.5) ShotStatus.PLASMA else ShotStatus.NO_PLASMA
                millis != null && now() - millis < ANALYSIS_GRACE_MS -> ShotStatus.ANALYSING
                else -> ShotStatus.NO_ANALYSIS
            },
            ipMaxKA = ipMax.await(),
            durationMs = duration.await()?.takeIf { it > 0 },
        )
    }

    suspend fun shot(n: Int): Shot = coroutineScope {
        val date = async { text("$n/shot_date") }
        val time = async { text("$n/shot_time") }
        val comment = async { text("$n/comment") }
        val bPlasma = async { num("$n/$PLASMA_DETECTION/b_plasma") }
        val ipMax = async { num("$n/$BASIC/Ip_max") }
        val duration = async { num("$n/$PLASMA_DETECTION/t_plasma_duration") }
        val tStart = async { num("$n/$PLASMA_DETECTION/t_plasma_start") }
        val tEnd = async { num("$n/$PLASMA_DETECTION/t_plasma_end") }
        val bt = async { num("$n/$BASIC/Bt_mean") }
        val uLoop = async { num("$n/$BASIC/U_loop_mean") }
        val flatStart = async { num("$n/$PLASMA_DETECTION/t_plasma_qs_start") }
        val flatEnd = async { num("$n/$PLASMA_DETECTION/t_plasma_qs_end") }
        val ne = async { num("$n/Diagnostics/Interferometry/Results/ne_lav_mean") }
        val gas = async { text("$n/$DISCHARGE/X_working_gas_discharge_request")?.trim()?.takeIf { it.isNotEmpty() } }
        val pressure = async { num("$n/$DISCHARGE/p_chamber_pressure_predischarge") }
        val uBt = async { num("$n/$DISCHARGE/U_Bt_final") }
        val uCd = async { num("$n/$DISCHARGE/U_CD_final") }
        val tBt = async { num("$n/$DISCHARGE/t_bt_discharge_request") }
        val tCd = async { num("$n/$DISCHARGE/t_cd_discharge_request") }

        var timeMillis = pragueToMillis(date.await(), time.await())
        val b = bPlasma.await()

        val status = if (b != null) {
            if (b >= 0.5) ShotStatus.PLASMA else ShotStatus.NO_PLASMA
        } else {
            // Not analysed: find out whether the discharge was aborted.
            val head = text("$n/conductor/discharge.json", "bytes=0-98303")
            val (startedAt, outcome) = parseDischargeHead(head)
            if (timeMillis == null) timeMillis = startedAt
            when {
                outcome == "aborted" -> ShotStatus.ABORTED
                timeMillis != null && now() - timeMillis > ANALYSIS_GRACE_MS -> ShotStatus.NO_ANALYSIS
                else -> ShotStatus.ANALYSING
            }
        }

        Shot(
            number = n,
            status = status,
            timeMillis = timeMillis,
            comment = comment.await()?.trim()?.takeIf { it.isNotEmpty() },
            ipMaxKA = ipMax.await(),
            durationMs = duration.await()?.takeIf { it > 0 }, // -1 means "no plasma"
            btT = bt.await(),
            uLoopV = uLoop.await(),
            tStartMs = tStart.await()?.takeIf { it >= 0 },
            tEndMs = tEnd.await()?.takeIf { it >= 0 },
            flatStartMs = flatStart.await()?.takeIf { it >= 0 },
            flatEndMs = flatEnd.await()?.takeIf { it >= 0 },
            neMean = ne.await()?.takeIf { status == ShotStatus.PLASMA && it > 0 }, // no plasma → just noise
            gas = gas.await(),
            pressureMPa = pressure.await(),
            uBtV = uBt.await(),
            uCdV = uCd.await(),
            tBtUs = tBt.await(),
            tCdUs = tCd.await(),
        )
    }

    /**
     * Time trace of [signal] (a BasicDiagnostics `Results/<signal>.csv`, e.g. "Ip" [kA] or
     * "U_loop" [V]) for shot [n], sampled ~[SAMPLES] times across the plot window:
     * [t_start − 2 ms, t_end + 5 ms] clipped to the record, or the whole record if the plasma
     * window is unknown. Records are 40–55 ms long; the CSVs are 0.7–1.6 MB ("t_ms,value",
     * one row per µs), so instead of downloading one:
     *  1. one request for the first and last rows gives the record's time span and byte size;
     *  2. one request for [ANCHORS] rows spread through the file calibrates byte offset ↔ time
     *     (rows differ in length, so the mapping is only roughly linear);
     *  3. each wanted time is interpolated to a byte offset, and batches of [MAX_RANGES] small
     *     ranges (Apache's limit) are fetched as multi-range requests (~40 kB each); the first
     *     whole row of each range is kept.
     * If the server ignores ranges, the full file is cropped and downsampled instead.
     * Returns null if there is no trace (yet).
     */
    suspend fun trace(n: Int, signal: String, tStartMs: Double?, tEndMs: Double?): List<Sample>? =
        sampleCsv("$n/$BASIC/$signal.csv", tStartMs, tEndMs)

    /**
     * Samples any "t_ms,value" CSV below shotdir/ (a header row is skipped) the same way as
     * [trace]. With [tStartMs]/[tEndMs] null the whole record is sampled.
     */
    suspend fun sampleCsv(path: String, tStartMs: Double?, tEndMs: Double?): List<Sample>? = coroutineScope {
        val probe = fetch(path, "bytes=0-${CHUNK - 1},-$CHUNK") ?: return@coroutineScope null
        val parts = multipartParts(probe)
        if (parts == null || parts.size < 2 || parts[0].total == null) {
            // Ranges ignored (whole file) or merged (tiny file): use what we got.
            val all = parseCsv(probe.body)
            if (all.size < 2) return@coroutineScope null
            val (lo, hi) = window(all.first().t, all.last().t, tStartMs, tEndMs)
            return@coroutineScope downsample(all.filter { it.t in lo..hi }, SAMPLES).takeIf { it.size >= 2 }
        }
        val total = parts[0].total!!
        val tFirst = parseCsv(parts[0].text).firstOrNull()?.t
        val tLast = parts[1].text.split('\n').lastOrNull { it.isNotBlank() }?.let(::parseLine)?.t
        if (tFirst == null || tLast == null || tLast <= tFirst) return@coroutineScope null

        // Byte offset ↔ time is only roughly linear (row length depends on number formatting,
        // e.g. "-0.9996670000000001,0.0" vs "3.497,0.0142"), so calibrate with anchor rows.
        val anchors = mutableListOf(0L to tFirst)
        val anchorStarts = (1 until ANCHORS).map { it * total / ANCHORS }
        fetch(path, rangesHeader(anchorStarts))?.let(::multipartParts)?.forEach { part ->
            val start = part.start ?: return@forEach
            val nl = part.text.indexOf('\n').takeIf { it >= 0 } ?: return@forEach
            firstWholeLine(part.text)?.let { anchors += (start + nl + 1) to it.t }
        }
        anchors += total to tLast
        anchors.sortBy { it.first }
        fun offsetOf(t: Float): Long {
            val i = anchors.indexOfFirst { it.second >= t }.let { if (it <= 0) 1 else it }.coerceAtMost(anchors.size - 1)
            val (o0, t0) = anchors[i - 1]
            val (o1, t1) = anchors[i]
            val f = if (t1 > t0) ((t - t0) / (t1 - t0)).coerceIn(0f, 1f) else 0f
            return (o0 + f * (o1 - o0)).toLong()
        }

        val (lo, hi) = window(tFirst, tLast, tStartMs, tEndMs)
        // Start each range a few bytes early so its first whole row is at (not after) the target.
        val offsets = (0 until SAMPLES).map { i ->
            (offsetOf(lo + (hi - lo) * i / (SAMPLES - 1)) - CHUNK / 2).coerceIn(0, maxOf(0, total - CHUNK))
        }.distinct()
        val responses = offsets.chunked(MAX_RANGES).map { batch ->
            async { fetch(path, rangesHeader(batch)) }
        }.awaitAll()
        val samples = responses.filterNotNull().flatMap { resp ->
            val ps = multipartParts(resp)
            when {
                ps != null -> ps.mapNotNull { firstWholeLine(it.text) }
                resp.partial -> listOfNotNull(firstWholeLine(resp.body))
                else -> parseCsv(resp.body).filter { it.t in lo..hi }.let { downsample(it, SAMPLES) }
            }
        }.sortedBy { it.t }.distinctBy { it.t }
        samples.takeIf { it.size >= 2 }
    }

    private suspend fun num(path: String): Double? = text(path)?.trim()?.toDoubleOrNull()

    companion object {
        const val BASE = "https://golem.fjfi.cvut.cz/shotdir/"
        /** Always changes when a new shot is published: never serve it from a cache. */
        const val LATEST_SHOT_NO = "0/shot_no"
        /** First shot recorded by Conductor (2 Nov 2026); earlier shots use the Dirigent layout. */
        const val FIRST_CONDUCTOR_SHOT = 54649
        private const val PLASMA_DETECTION = "Diagnostics/PlasmaDetection/Results"
        private const val BASIC = "Diagnostics/BasicDiagnostics/Results"
        private const val DISCHARGE = "Operation/Discharge"
        private const val ANALYSIS_GRACE_MS = 3 * 60 * 60 * 1000L
        /** Apache's default MaxRanges is 200; above that it answers with the whole file. */
        const val MAX_RANGES = 199
        /** Rows read to calibrate byte offset ↔ time. */
        private const val ANCHORS = 32
        /** Samples per trace: two multi-range requests. */
        const val SAMPLES = 2 * MAX_RANGES
        private const val CHUNK = 112L
        private val PRAGUE: ZoneId = ZoneId.of("Europe/Prague")
        private val DATE = DateTimeFormatter.ofPattern("yy-MM-dd")
        private val BOUNDARY = Regex("boundary=\"?([^\";]+)\"?")
        private val CONTENT_RANGE = Regex("(?i)content-range:\\s*bytes\\s+(\\d+)-(\\d+)/(\\d+)")

        fun pragueToMillis(date: String?, time: String?): Long? = try {
            if (date == null || time == null) null
            else ZonedDateTime.of(
                LocalDate.parse(date.trim(), DATE),
                LocalTime.parse(time.trim()),
                PRAGUE,
            ).toInstant().toEpochMilli()
        } catch (e: Exception) {
            null
        }

        private val STARTED_AT = Regex("\"started_at\"\\s*:\\s*\"([^\"]+)\"")
        private val OUTCOME = Regex("\"outcome\"\\s*:\\s*\"([^\"]+)\"")

        /** Returns (started_at epoch millis, top-level outcome) from the start of discharge.json. */
        fun parseDischargeHead(head: String?): Pair<Long?, String?> {
            if (head == null) return null to null
            val started = STARTED_AT.find(head)
            val startedMillis = started?.groupValues?.get(1)?.let {
                try { Instant.from(DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(it)).toEpochMilli() } catch (e: Exception) { null }
            }
            // The discharge-level outcome follows started_at/completed_at; earlier
            // "outcome" keys (if any) belong to nested objects.
            val outcome = OUTCOME.find(head, started?.range?.last ?: 0)?.groupValues?.get(1)
            return startedMillis to outcome
        }

        private fun parseLine(line: String): Sample? {
            val comma = line.indexOf(',')
            if (comma <= 0) return null
            val t = line.substring(0, comma).trim().toFloatOrNull() ?: return null
            val v = line.substring(comma + 1).trim().toFloatOrNull() ?: return null
            return if (t.isFinite() && v.isFinite()) Sample(t, v) else null
        }

        fun parseCsv(body: String): List<Sample> = body.lineSequence().mapNotNull(::parseLine).toList()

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

        /** The first complete row of a chunk that starts mid-row: the text between its 1st and 2nd '\n'. */
        fun firstWholeLine(chunk: String): Sample? {
            val lines = chunk.split('\n')
            return if (lines.size >= 3) parseLine(lines[1]) else null
        }

        private fun rangesHeader(starts: List<Long>) = "bytes=" + starts.joinToString(",") { "$it-${it + CHUNK - 1}" }

        /** Plot window: [t_start − 2 ms, t_end + 5 ms] clipped to the record, else the whole record. */
        fun window(tFirst: Float, tLast: Float, tStartMs: Double?, tEndMs: Double?): Pair<Float, Float> {
            if (tStartMs == null || tEndMs == null || tEndMs <= tStartMs) return tFirst to tLast
            val lo = maxOf(tFirst, (tStartMs - 2).toFloat())
            val hi = minOf(tLast, (tEndMs + 5).toFloat())
            return if (hi - lo >= 1f) lo to hi else tFirst to tLast
        }

        fun downsample(samples: List<Sample>, n: Int): List<Sample> {
            if (samples.size <= n) return samples
            val step = samples.size.toDouble() / n
            return (0 until n).map { samples[(it * step).toInt()] }
        }

        fun encode(samples: List<Sample>): String =
            samples.joinToString(";") { String.format(java.util.Locale.ROOT, "%.3f,%.4f", it.t, it.v) }

        fun decode(s: String?): List<Sample> =
            s?.split(';')?.mapNotNull(::parseLine).orEmpty()

        const val USER_AGENT = "golem-app/0.1"

        fun shotPageUrl(n: Int) = "https://golem.fjfi.cvut.cz/shots/$n/"

        suspend fun httpFetch(path: String, rangeHeader: String?): Resp? = withContext(Dispatchers.IO) {
            val conn = URL(BASE + path).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = 20_000
                conn.setRequestProperty("User-Agent", USER_AGENT)
                if (rangeHeader != null) conn.setRequestProperty("Range", rangeHeader)
                when (val code = conn.responseCode) {
                    200, 206 -> {
                        val total = conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                            ?: conn.contentLengthLong.takeIf { it >= 0 }
                        Resp(
                            body = conn.inputStream.bufferedReader().use { it.readText() },
                            contentType = conn.contentType,
                            partial = code == 206,
                            totalSize = total,
                        )
                    }
                    404 -> null
                    else -> throw IOException("HTTP $code for $path")
                }
            } catch (e: FileNotFoundException) {
                null
            } finally {
                conn.disconnect()
            }
        }
    }
}
