package app.golem.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** One value column of a [SeriesSet], e.g. "bank" in volts. */
data class SeriesColumn(val key: String, val name: String, val unit: String?, val samples: List<Sample>)

/**
 * A time series found in Conductor's record: a list of records with a time key (e.g. capacitor
 * charging `samples`), or a programmed waveform (e.g. `"1000,0;18000,0;…"`).
 */
data class SeriesSet(
    /** Stable id within the module, e.g. "executing/samples" or "wave:waveform". */
    val id: String,
    val title: String,
    /** Unit of the time axis as plotted ("s", "ms", …), null if unknown. */
    val timeUnit: String?,
    val columns: List<SeriesColumn>,
    /** True for programmed waveforms (straight lines between set points). */
    val isWaveform: Boolean = false,
) {
    companion object {
        const val MAX_MAIN = 4
    }

    /** Directly in a step record ("executing/samples"), not nested deeper. */
    val isTopLevel: Boolean get() = isWaveform || id.count { it == '/' } <= 1

    /**
     * Whether a plot should include zero: false when the values stay far from it
     * (e.g. a bank settling between 320 and 340 V), so the scale fits the data.
     */
    fun includesZero(columns: List<SeriesColumn> = mainColumns): Boolean {
        val values = columns.flatMap { c -> c.samples.map { it.v } }
        if (values.isEmpty()) return true
        val lo = values.min()
        val hi = values.max()
        return when {
            lo <= 0f && hi >= 0f -> true
            lo > 0f -> lo < 0.3f * hi
            else -> hi > 0.3f * lo
        }
    }

    /** The columns to show first: up to [MAX_MAIN] sharing the most common unit. */
    val mainColumns: List<SeriesColumn>
        get() {
            val unit = columns.groupBy { it.unit }.maxByOrNull { (u, cs) -> cs.size * 2 + if (u != null) 1 else 0 }?.key
            return columns.filter { it.unit == unit }.ifEmpty { columns.take(1) }.take(MAX_MAIN)
        }
}

/**
 * Finds plottable series in a module's evidence and parameters, with no module-specific code:
 *  - arrays of at least [MIN_POINTS] objects with a time key ([TIME_KEYS]) and numeric fields,
 *    anywhere in a step record (nested objects and arrays included);
 *  - waveform strings `"t,v;t,v;…"` (times in µs, or in ms when short: see [waveformMs]),
 *    plotted in ms, resampled with linear interpolation between the set points.
 */
object EvidenceSeries {
    const val MIN_POINTS = 3

    /** Time keys and the unit each implies, most specific first. */
    val TIME_KEYS = listOf(
        "t_s" to "s", "time_s" to "s", "t_ms" to "ms", "time_ms" to "ms", "t_us" to "µs", "time_us" to "µs",
        "t" to null, "time" to null,
    )

    private const val MAX_DEPTH = 6

    fun find(phases: List<Phase>, parameters: List<Pair<String, String>> = emptyList()): List<SeriesSet> {
        val out = mutableListOf<SeriesSet>()
        for (p in phases) walk(p.fields, listOf(p.name), 0, null, out)
        // A step's own records first ("publishing/samples"), nested ones after, in step order.
        val ordered = out.withIndex().sortedWith(compareBy({ !it.value.isTopLevel }, { it.index })).map { it.value }
        return (ordered + waveforms(phases, parameters)).distinctBy { it.id }
    }

    /**
     * Whether [columns] read best on one vertical scale: same unit and peaks within a factor
     * of 20 (three bank voltages yes; a 17 V loop voltage and a 0.05 V probe no).
     */
    fun sameScale(columns: List<SeriesColumn>): Boolean {
        if (columns.size < 2 || columns.map { it.unit }.distinct().size != 1) return false
        val peaks = columns.mapNotNull { c -> c.samples.maxOfOrNull { kotlin.math.abs(it.v) }?.takeIf { it > 0f } }
        return peaks.isEmpty() || peaks.max() / peaks.min() <= 20f
    }

    /** Programmed waveforms: from the requested settings first, then from step records, once per value. */
    fun waveforms(phases: List<Phase>, parameters: List<Pair<String, String>> = emptyList()): List<SeriesSet> {
        val found = linkedMapOf<String, String>() // value → key
        for ((k, v) in parameters) if (parseWaveform(v) != null) found.putIfAbsent(v.trim(), k)
        fun scan(e: JsonElement, key: String, depth: Int) {
            if (depth > MAX_DEPTH) return
            when (e) {
                is JsonObject -> e.forEach { (k, v) -> scan(v, k, depth + 1) }
                is JsonPrimitive -> if (e.isString && parseWaveform(e.content) != null) found.putIfAbsent(e.content.trim(), key)
                else -> {}
            }
        }
        for (p in phases) scan(p.fields, p.name, 0)
        return found.map { (value, key) ->
            val points = waveformMs(parseWaveform(value)!!)
            SeriesSet(
                id = "wave:$key",
                title = ModuleCatalog.humanize(key),
                timeUnit = "ms",
                columns = listOf(SeriesColumn(key, ModuleCatalog.humanize(key), null, interpolate(points))),
                isWaveform = true,
            )
        }
    }

    /**
     * Set points with times in ms. Conductor writes most waveforms in µs ("1000,0;…;65000,0", as
     * `loaded.times_us` shows), but some in ms (real_time_pid: "0,0;4.5,1000;…;50,0"). A GOLEM
     * shot lasts tens of ms, so a waveform whose last time is under 1000 is taken as ms.
     */
    fun waveformMs(points: List<Sample>): List<Sample> =
        if (points.last().t < 1000f) points else points.map { Sample(it.t / 1000f, it.v) }

    private val WAVEFORM = Regex("""^\s*-?\d+(\.\d+)?\s*,\s*-?\d+(\.\d+)?(\s*;\s*-?\d+(\.\d+)?\s*,\s*-?\d+(\.\d+)?)+\s*;?\s*$""")

    /** "1000,0;18000,0;20000,1" → set points (time as written, value); null if not a waveform. */
    fun parseWaveform(s: String): List<Sample>? {
        if (!WAVEFORM.matches(s)) return null
        val pts = s.split(';').map { it.trim() }.filter { it.isNotEmpty() }.map { pair ->
            val (t, v) = pair.split(',').map { it.trim().toFloat() }
            Sample(t, v)
        }
        if (pts.size < 2 || pts.zipWithNext().any { (a, b) -> b.t < a.t }) return null
        return pts
    }

    /**
     * Linear interpolation between set points, sampled on [n] even steps plus every set point
     * (so corners stay sharp and a cursor anywhere reads the interpolated value).
     */
    fun interpolate(points: List<Sample>, n: Int = 400): List<Sample> {
        if (points.size < 2) return points
        val t0 = points.first().t
        val t1 = points.last().t
        if (t1 <= t0) return points
        val setTimes = points.map { it.t }.toSet()
        val grid = (0..n).map { t0 + (t1 - t0) * it / n }.filter { it !in setTimes }.map { Sample(it, valueAt(points, it)) }
        // Stable sort: set points at the same time (a vertical step) keep their order.
        return (grid + points).sortedBy { it.t }
    }

    /** The waveform value at [t], interpolated linearly; held flat outside the set points. */
    fun valueAt(points: List<Sample>, t: Float): Float {
        if (t <= points.first().t) return points.first().v
        if (t >= points.last().t) return points.last().v
        val i = points.indexOfLast { it.t <= t }.coerceIn(0, points.size - 2)
        val a = points[i]
        val b = points[i + 1]
        if (b.t == a.t) return b.v
        return a.v + (b.v - a.v) * (t - a.t) / (b.t - a.t)
    }

    /** [units]: a `signal_units` (or `units`) object next to the array, column → unit. */
    private fun walk(e: JsonElement, path: List<String>, depth: Int, units: JsonObject?, out: MutableList<SeriesSet>) {
        if (depth > MAX_DEPTH) return
        when (e) {
            is JsonObject -> {
                val shared = (e["signal_units"] ?: e["units"]) as? JsonObject
                e.forEach { (k, v) ->
                    // "stabilization_samples" takes "stabilization_signal_units" before the shared ones.
                    val own = if (k.endsWith("samples")) e[k.removeSuffix("samples") + "signal_units"] as? JsonObject else null
                    walk(v, path + k, depth + 1, own ?: shared, out)
                }
            }
            is JsonArray -> {
                val set = records(e, path, units)
                if (set != null) out += set
                else e.forEachIndexed { i, v -> walk(v, path + "${i + 1}", depth + 1, null, out) }
            }
            else -> {}
        }
    }

    /** A series from an array of records with a time key, or null. */
    private fun records(a: JsonArray, path: List<String>, units: JsonObject?): SeriesSet? {
        if (a.size < MIN_POINTS) return null
        val rows = a.map { it as? JsonObject ?: return null }
        val (timeKey, timeUnit) = TIME_KEYS.firstOrNull { (k, _) -> rows.count { number(it[k]) != null } >= MIN_POINTS } ?: return null
        val keys = rows.flatMap { it.keys }.distinct().filter { k -> k != timeKey && TIME_KEYS.none { it.first == k } }
        val columns = keys.mapNotNull { k ->
            val samples = rows.mapNotNull { r ->
                val t = number(r[timeKey]) ?: return@mapNotNull null
                val v = number(r[k]) ?: return@mapNotNull null
                Sample(t.toFloat(), v.toFloat())
            }.sortedBy { it.t }
            if (samples.size < 2) return@mapNotNull null
            val (name, unit) = Units.split(k)
            val given = (units?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content
            SeriesColumn(k, name.replace('_', ' '), given ?: unit, samples)
        }
        if (columns.isEmpty()) return null
        return SeriesSet(path.joinToString("/"), title(path), timeUnit, columns)
    }

    /** ["executing", "no_load_disconnects", "2", "response", "samples"] → "Executing · no load disconnects 2 · response samples". */
    private fun title(path: List<String>): String {
        val parts = mutableListOf<String>()
        for (p in path) {
            if (p.all(Char::isDigit) && parts.isNotEmpty()) parts[parts.size - 1] = parts.last() + " " + p
            else parts += p.replace('_', ' ')
        }
        val phase = parts.first().replaceFirstChar(Char::uppercaseChar)
        val rest = parts.drop(1)
        // Merge a trailing "samples" into the part before it ("response samples").
        val merged = if (rest.size >= 2 && rest.last() == "samples") rest.dropLast(2) + (rest[rest.size - 2] + " samples") else rest
        return (listOf(phase) + merged).joinToString(" · ")
    }

    private fun number(e: JsonElement?): Double? {
        val p = e as? JsonPrimitive ?: return null
        if (p.isString || p.booleanOrNull != null) return null
        return p.doubleOrNull?.takeIf { it.isFinite() }
    }
}
