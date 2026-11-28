package app.golem.ui

import app.golem.core.EvidenceSeries
import app.golem.core.FileKind
import app.golem.core.MemorySource
import app.golem.core.ModuleInfo
import app.golem.core.Sample
import app.golem.core.SeriesSet
import app.golem.core.SignalSource
import app.golem.core.Units
import app.golem.data.ShotRepository
import app.golem.modules.ModuleHandlers

/**
 * What the plot page can show, as a string that fits in a route:
 *  - a CSV of the shot server: `55090/Diagnostics/BasicDiagnostics/Results/Ip.csv`;
 *  - a series from Conductor's record: `54976/@series/infrastructure.real_time_pid/wave:FPGA_waveform`.
 * Either may end in `#col1,col2` to pick the columns shown first (CSV header names, series keys).
 */
object PlotRef {
    private const val SERIES = "@series"

    fun csv(path: String, columns: List<String> = emptyList()) = path + fragment(columns)

    fun series(n: Int, module: String, id: String, columns: List<String> = emptyList()) = "$n/$SERIES/$module/$id" + fragment(columns)

    private fun fragment(columns: List<String>) = if (columns.isEmpty()) "" else "#" + columns.joinToString(",")

    fun base(ref: String) = ref.substringBefore('#')

    fun columns(ref: String) = ref.substringAfter('#', "").split(',').filter { it.isNotEmpty() }

    fun shot(ref: String) = ref.substringBefore('/').toIntOrNull()

    /** (module id, series id) of a series ref, else null. */
    fun seriesOf(ref: String): Pair<String, String>? {
        val parts = base(ref).split('/', limit = 4)
        if (parts.size < 4 || parts[1] != SERIES) return null
        return parts[2] to parts[3]
    }
}

/** A plot source with its column units, the columns to show first and a title. */
class Resolved(
    val source: SignalSource,
    val units: List<String?>,
    val defaults: Set<Int>,
    val title: String,
    val isWaveform: Boolean = false,
    /** Time in ms (CSV files, or series converted to ms); false for a series of unknown time unit. */
    val timeInMs: Boolean = true,
)

/** Opens [ref] (see [PlotRef]); null if it can't be read. */
suspend fun resolvePlotRef(ref: String, repo: ShotRepository): Resolved? {
    val base = PlotRef.base(ref)
    val wanted = PlotRef.columns(ref)
    val series = PlotRef.seriesOf(ref)
    if (series != null) {
        val n = PlotRef.shot(ref) ?: return null
        val (moduleId, id) = series
        val m = repo.module(n, moduleId) ?: return null
        val set = EvidenceSeries.find(m.phases, m.parameters).firstOrNull { it.id == id } ?: return null
        val (ms, inMs) = inMs(set)
        val picked = wanted.mapNotNull { k -> ms.columns.indexOfFirst { it.key == k }.takeIf { it >= 0 } }.toSet()
        val handler = ModuleHandlers.forModule(m)
        return Resolved(
            MemorySource.of(ms), ms.columns.map { it.unit ?: handler?.seriesUnit(set.id) },
            picked.ifEmpty { ms.mainColumns.map { ms.columns.indexOf(it) }.toSet() },
            set.title, set.isWaveform, inMs,
        )
    }
    val csv = repo.csv(base) ?: return null
    val picked = wanted.mapNotNull { k -> csv.columns.indexOf(k).takeIf { it >= 0 } }.toSet()
    return Resolved(
        csv, csv.columns.map { Units.split(it).second ?: ModuleHandlers.signalUnit(base) },
        picked.ifEmpty { setOf(0) }, base.substringAfterLast('/').removeSuffix(".csv"),
    )
}

/** [set] with its time axis in ms when its unit is known (s, µs); the flag says whether it is. */
private fun inMs(set: SeriesSet): Pair<SeriesSet, Boolean> {
    val factor = when (set.timeUnit) {
        "ms" -> return set to true
        "s" -> 1000f
        "µs" -> 0.001f
        else -> return set to false
    }
    return set.copy(
        timeUnit = "ms",
        columns = set.columns.map { c -> c.copy(samples = c.samples.map { Sample(it.t * factor, it.v) }) },
    ) to true
}

/** One entry of the "overlay a signal" list. */
class PlotCandidate(val ref: String, val title: String, val detail: String, val group: String, val plotted: Boolean = false)

/**
 * What can be overlaid on a plot of [refs]: every time trace of the module the plot belongs to
 * (its analysis CSVs, Conductor's capture files, recorded series and programmed waveforms), the
 * shot's basic diagnostics, and other CSVs in the same folders.
 */
suspend fun plotCandidates(refs: List<String>, repo: ShotRepository): List<PlotCandidate> {
    val n = refs.firstNotNullOfOrNull(PlotRef::shot) ?: return emptyList()
    val bases = refs.map(PlotRef::base).toSet()
    val modules = runCatching { repo.modules(n) }.getOrDefault(emptyList())
    val module: ModuleInfo? = refs.firstNotNullOfOrNull { r -> PlotRef.seriesOf(r)?.first?.let { id -> modules.firstOrNull { it.id == id } } }
        ?: modules.firstOrNull { m -> bases.any { b -> m.analysisDir?.let(b::startsWith) == true || m.conductorFiles.any { it.path == b } } }
    val out = mutableListOf<PlotCandidate>()
    if (module != null) {
        val group = "This module · ${module.name}"
        val signals = runCatching { repo.contents(module).signals }.getOrDefault(emptyList())
        (module.conductorFiles.filter { it.kind == FileKind.CSV } + signals).distinctBy { it.path }.forEach { f ->
            out += PlotCandidate(f.path, f.name, f.path.substringAfter('/').substringBeforeLast('/'), group)
        }
        EvidenceSeries.find(module.phases, module.parameters).forEach { s ->
            out += PlotCandidate(
                PlotRef.series(n, module.id, s.id), s.title,
                (if (s.isWaveform) "programmed waveform" else "recorded by Conductor") + " · " +
                    s.columns.joinToString { it.name + (it.unit?.let { u -> " [$u]" } ?: "") },
                group,
            )
        }
    }
    val bd = "$n/Diagnostics/BasicDiagnostics/Results/"
    repo.listing(bd).orEmpty().filter { it.kind == FileKind.CSV }.forEach { out += PlotCandidate(bd + it.name, it.name, "Basic diagnostics", "Basic diagnostics") }
    val dirs = bases.filter { PlotRef.seriesOf(it) == null }.map { it.substringBeforeLast('/') + "/" }.distinct() - bd
    for (d in dirs) {
        repo.listing(d).orEmpty().filter { it.kind == FileKind.CSV }.forEach { out += PlotCandidate(d + it.name, it.name, d.substringAfter('/'), "Same folder") }
    }
    // Already on the plot: still listed (so the module's list is complete), but not addable.
    return out.distinctBy { it.ref }.map { c ->
        if (PlotRef.base(c.ref) in bases) PlotCandidate(c.ref, c.title, "already plotted", c.group, plotted = true) else c
    }
}
