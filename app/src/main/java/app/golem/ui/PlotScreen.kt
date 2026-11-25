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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.golem.core.CsvSource
import app.golem.core.FileKind
import app.golem.core.Units
import app.golem.data.ShotRepository
import app.golem.modules.ModuleHandlers
import app.golem.plot.InteractivePlot
import app.golem.plot.PlotState
import app.golem.plot.PlotTrace

/**
 * Interactive plot of one or more CSV files of the shot server. Each file contributes its
 * selected value columns; more files of the same shot can be overlaid.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlotScreen(initialPaths: List<String>, repo: ShotRepository, nav: Nav) {
    val paths = remember { mutableStateListOf(*initialPaths.toTypedArray()) }
    val sources = remember { mutableStateMapOf<String, CsvSource?>() }
    // Selected value columns per file (default: the first).
    val selected = rememberSaveable(saver = selectionSaver) { mutableStateMapOf<String, Set<Int>>() }
    var adding by remember { mutableStateOf(false) }
    val shot = initialPaths.firstOrNull()?.substringBefore('/')?.toIntOrNull()
    val marks = rememberLoad(shot) {
        shot?.let { repo.shot(it) }?.let { listOfNotNull(it.tStartMs?.toFloat(), it.tEndMs?.toFloat()) }.orEmpty()
    }

    for (p in paths) {
        androidx.compose.runtime.LaunchedEffect(p) { if (p !in sources) sources[p] = runCatching { repo.csv(p) }.getOrNull() }
    }
    val palette = plotPalette()
    val traces = paths.flatMap { p ->
        val src = sources[p] ?: return@flatMap emptyList()
        (selected[p] ?: setOf(0)).sorted().mapNotNull { c ->
            val column = src.columns.getOrNull(c) ?: return@mapNotNull null
            val (name, unit) = Units.split(column)
            val file = p.substringAfterLast('/').removeSuffix(".csv")
            PlotTrace(
                key = "$p#$c",
                label = if (src.columns.size == 1) file else name,
                unit = unit ?: ModuleHandlers.signalUnit(p),
                color = Color.Unspecified,
                source = src,
                column = c,
            )
        }
    }.mapIndexed { i, t -> PlotTrace(t.key, t.label, t.unit, palette[i % palette.size], t.source, t.column) }

    val ready = traces.isNotEmpty()
    val full = if (ready) traces.minOf { it.source.tFirst }..traces.maxOf { it.source.tLast } else 0f..1f
    val state = remember(ready) { PlotState(full) }
    if (state.full != full && ready) {
        state.full = full
        if (!state.zoomed) state.view = full
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        (shot?.let { "#$it · " } ?: "") + paths.joinToString(", ") { it.substringAfterLast('/').removeSuffix(".csv") },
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
                if (failed) Text("No plottable \"time, value\" rows in this file.", Modifier.padding(16.dp))
                else Loaded(Load.Loading) {}
            } else {
                InteractivePlot(
                    traces, state, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 4.dp, vertical = 8.dp),
                    marks = (marks as? Load.Ok)?.value.orEmpty(),
                )
                Text(
                    "Pinch to zoom · drag to pan · tap for values · double-tap to reset",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            LazyColumn(Modifier.fillMaxWidth().weight(0.55f)) {
                items(paths.toList(), key = { it }) { p ->
                    val src = sources[p]
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(p.substringAfter('/'), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (paths.size > 1) IconButton(onClick = { paths.remove(p); selected.remove(p) }) { Icon(Icons.Filled.Close, "Remove") }
                        }
                        if (src != null && src.columns.size > 1) {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                src.columns.forEachIndexed { c, name ->
                                    val on = c in (selected[p] ?: setOf(0))
                                    FilterChip(
                                        selected = on,
                                        onClick = {
                                            val cur = selected[p] ?: setOf(0)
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

@Composable
internal fun plotPalette(): List<Color> = listOf(
    MaterialTheme.colorScheme.primary,
    MaterialTheme.colorScheme.tertiary,
    MaterialTheme.colorScheme.error,
    Color(0xFF2E7D32),
    Color(0xFFEF6C00),
    MaterialTheme.colorScheme.secondary,
)

/** Lists CSVs next to the plotted ones, plus the shot's basic diagnostics. */
@Composable
private fun AddSignalDialog(paths: List<String>, repo: ShotRepository, onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    val shot = paths.firstOrNull()?.substringBefore('/')
    val candidates = rememberLoad(paths.joinToString()) {
        val dirs = (paths.map { it.substringBeforeLast('/') + "/" } + listOfNotNull(shot?.let { "$it/Diagnostics/BasicDiagnostics/Results/" })).distinct()
        dirs.flatMap { d -> repo.listing(d).orEmpty().filter { it.kind == FileKind.CSV }.map { d + it.name } }
            .filter { it !in paths }.distinct()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Overlay a signal") },
        text = {
            Loaded(candidates) { list ->
                if (list.isEmpty()) Text("No other CSV files nearby.")
                else LazyColumn {
                    items(list) { p ->
                        ListItem(
                            headlineContent = { Text(p.substringAfterLast('/')) },
                            supportingContent = { Text(p.substringAfter('/').substringBeforeLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingContent = { Icon(Icons.AutoMirrored.Filled.ShowChart, null) },
                            modifier = Modifier.clickable { onAdd(p) },
                        )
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
