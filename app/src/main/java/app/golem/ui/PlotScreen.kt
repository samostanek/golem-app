package app.golem.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.golem.core.ScaledSource
import app.golem.core.Units
import app.golem.data.ShotRepository
import app.golem.modules.ModuleHandlers
import app.golem.plot.InteractivePlot
import app.golem.plot.PlotState
import app.golem.plot.PlotTrace

/**
 * Interactive plot of one or more sources of a shot ([PlotRef]): CSV files of the shot server or
 * series from Conductor's record. Each contributes its selected columns; more can be overlaid,
 * including every time trace of the module the plot belongs to.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlotScreen(initialPaths: List<String>, repo: ShotRepository, nav: Nav) {
    val paths = remember { mutableStateListOf(*initialPaths.toTypedArray()) }
    val sources = remember { mutableStateMapOf<String, Resolved?>() }
    // Selected value columns per source (default: what the ref asks for, else the main ones).
    val selected = rememberSaveable(saver = selectionSaver) { mutableStateMapOf<String, Set<Int>>() }
    var adding by remember { mutableStateOf(false) }
    val shot = initialPaths.firstNotNullOfOrNull(PlotRef::shot)
    val marks = rememberLoad(shot) {
        shot?.let { repo.shot(it) }?.let { listOfNotNull(it.tStartMs?.toFloat(), it.tEndMs?.toFloat()) }.orEmpty()
    }

    for (p in paths) {
        androidx.compose.runtime.LaunchedEffect(p) {
            if (p !in sources) {
                val r = runCatching { resolvePlotRef(p, repo) }.getOrNull()
                sources[p] = r
                if (r != null && selected[p] == null) selected[p] = r.defaults
            }
        }
    }
    val palette = plotPalette()
    class Raw(val key: String, val label: String, val unit: String?, val source: app.golem.core.SignalSource, val column: Int)
    val raw = paths.flatMap { p ->
        val r = sources[p] ?: return@flatMap emptyList()
        (selected[p] ?: r.defaults).sorted().mapNotNull { c ->
            val column = r.source.columns.getOrNull(c) ?: return@mapNotNull null
            val name = if (PlotRef.seriesOf(p) == null) Units.split(column).first else column
            Raw("$p#$c", if (r.source.columns.size == 1) r.title else name, r.units.getOrNull(c), r.source, c)
        }
    }
    // Same quantity with different prefixes (kA next to A): show all in the base unit.
    val mixed = raw.mapNotNull { it.unit }.groupBy { Units.base(it).first }.filterValues { it.distinct().size > 1 }.keys
    val traces = raw.mapIndexed { i, t ->
        val (baseUnit, factor) = t.unit?.let(Units::base) ?: (null to 1.0)
        val convert = baseUnit != null && baseUnit in mixed && factor != 1.0
        PlotTrace(
            t.key, t.label, if (convert) baseUnit else t.unit, palette[i % palette.size],
            if (convert) ScaledSource(t.source, factor.toFloat()) else t.source, t.column,
        )
    }
    val sharedScale = rememberSharedScale(traces)
    val allInMs = paths.all { sources[it]?.timeInMs != false }

    val ready = traces.isNotEmpty()
    val full = if (ready) traces.minOf { it.source.tFirst }..traces.maxOf { it.source.tLast } else 0f..1f
    val state = remember(ready) { PlotState(full) }
    if (state.full != full && ready) {
        // Asked before widening: a source that loads later must not leave the old range "zoomed".
        val wasZoomed = state.zoomed
        state.full = full
        if (!wasZoomed) state.view = full
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        (shot?.let { "#$it · " } ?: "") + paths.joinToString(", ") { sources[it]?.title ?: PlotRef.base(it).substringAfterLast('/').removeSuffix(".csv") },
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = { IconButton(onClick = nav.back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    if (state.zoomed) IconButton(onClick = { state.reset() }) { Icon(Icons.Filled.ZoomOutMap, "Show the whole record") }
                    IconButton(onClick = { adding = true }) { Icon(Icons.Filled.Add, "Overlay another signal") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (!ready) {
                val failed = paths.isNotEmpty() && paths.all { it in sources && sources[it] == null }
                if (failed) Text("Nothing plottable here.", Modifier.padding(16.dp))
                else Loaded(Load.Loading) {}
            } else {
                InteractivePlot(
                    traces, state, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 4.dp, vertical = 8.dp),
                    marks = if (allInMs) (marks as? Load.Ok)?.value.orEmpty() else emptyList(),
                    timeUnit = if (allInMs) "ms" else "",
                    sharedScale = sharedScale,
                )
                Text(
                    "Pinch to zoom · drag to pan · tap for values · double-tap to reset" +
                        if (paths.any { sources[it]?.isWaveform == true }) " · waveforms are interpolated linearly between set points" else "",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            LazyColumn(Modifier.fillMaxWidth().weight(0.55f)) {
                items(paths.toList(), key = { it }) { p ->
                    val r = sources[p]
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (PlotRef.seriesOf(p) != null) r?.title ?: "Recorded by Conductor" else PlotRef.base(p).substringAfter('/'),
                                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            if (paths.size > 1) IconButton(onClick = { paths.remove(p); selected.remove(p); sources.remove(p) }) { Icon(Icons.Filled.Close, "Remove") }
                        }
                        if (r != null && r.source.columns.size > 1) {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                r.source.columns.forEachIndexed { c, name ->
                                    val cur = selected[p] ?: r.defaults
                                    val on = c in cur
                                    FilterChip(
                                        selected = on,
                                        onClick = {
                                            val next = if (on) cur - c else cur + c
                                            if (next.isNotEmpty()) selected[p] = next
                                        },
                                        label = { Text(name) },
                                    )
                                }
                            }
                        }
                        traces.filter { it.key.startsWith("$p#") }.forEach { t ->
                            Text(
                                "— ${t.label}${t.unit?.let { " [$it]" } ?: ""}",
                                color = t.color, style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
        }
    }

    if (adding) AddSignalDialog(paths.toList(), repo, onDismiss = { adding = false }, onAdd = { adding = false; if (it !in paths) paths += it })
}

/**
 * One scale for all traces when they share a unit and their peaks are within a factor of 20
 * (setpoint and plasma current, three bank voltages), else one scale per trace.
 */
@Composable
private fun rememberSharedScale(traces: List<PlotTrace>): Boolean {
    val units = traces.map { it.unit }.distinct()
    val keys = traces.map { it.key }
    var shared by remember(keys, units) { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(keys, units) {
        shared = false
        if (traces.size < 2 || units.size != 1 || units[0] == null) return@LaunchedEffect
        val peaks = traces.mapNotNull { t ->
            runCatching { t.source.window(column = t.column, n = 200) }.getOrNull()?.maxOfOrNull { kotlin.math.abs(it.v) }?.takeIf { it > 0f }
        }
        shared = peaks.isEmpty() || peaks.max() / peaks.min() <= 20f
    }
    return shared
}

@Composable
internal fun plotPalette(): List<Color> = listOf(
    MaterialTheme.colorScheme.primary,
    MaterialTheme.colorScheme.tertiary,
    MaterialTheme.colorScheme.error,
    Color(0xFF2E7D32),
    Color(0xFFEF6C00),
    MaterialTheme.colorScheme.secondary,
)

/** Every time trace of the plot's module, the basic diagnostics and CSVs in the same folders. */
@Composable
private fun AddSignalDialog(paths: List<String>, repo: ShotRepository, onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    val candidates = rememberLoad(paths.joinToString()) { plotCandidates(paths, repo) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Overlay a signal") },
        text = {
            Loaded(candidates) { list ->
                if (list.isEmpty()) Text("No other signals found.")
                else LazyColumn {
                    list.groupBy { it.group }.forEach { (group, items) ->
                        item(key = "g-$group") {
                            Text(group, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                        }
                        items(items, key = { it.ref }) { c ->
                            ListItem(
                                headlineContent = { Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { Text(c.detail, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                leadingContent = { Icon(Icons.AutoMirrored.Filled.ShowChart, null) },
                                modifier = Modifier.clickable(enabled = !c.plotted) { onAdd(c.ref) }
                                    .let { if (c.plotted) it.alpha(0.5f) else it },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

private val selectionSaver = androidx.compose.runtime.saveable.Saver<androidx.compose.runtime.snapshots.SnapshotStateMap<String, Set<Int>>, ArrayList<String>>(
    save = { map -> ArrayList(map.map { (k, v) -> k + "\u0000" + v.joinToString(",") }) },
    restore = { list ->
        mutableStateMapOf<String, Set<Int>>().apply {
            list.forEach { e -> put(e.substringBefore('\u0000'), e.substringAfter('\u0000').split(',').mapNotNull(String::toIntOrNull).toSet()) }
        }
    },
)
