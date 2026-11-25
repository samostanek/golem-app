package app.golem.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.golem.core.EvidenceSeries
import app.golem.core.MemorySource
import app.golem.core.SeriesSet
import app.golem.data.ShotRepository
import app.golem.plot.InteractivePlot
import app.golem.plot.PlotLine
import app.golem.plot.PlotState
import app.golem.plot.PlotTrace
import app.golem.plot.TracePlot

/**
 * A series Conductor recorded (or a programmed waveform), as a small plot of its main columns.
 * Tapping opens [SeriesPlotScreen].
 */
@Composable
fun SeriesCard(set: SeriesSet, onOpen: () -> Unit, marks: Pair<Double?, Double?> = null to null) {
    val palette = plotPalette()
    val main = set.mainColumns
    val shared = EvidenceSeries.sameScale(main)
    val unit = main.first().unit
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clickable(onClick = onOpen)) {
        Column(Modifier.padding(12.dp)) {
            Text(set.title + " · tap to explore", style = MaterialTheme.typography.titleSmall)
            val more = set.columns.size - main.size
            Text(
                listOfNotNull(
                    if (set.isWaveform) "set points joined by straight lines" else "${main.first().samples.size} points",
                    unit?.takeIf { main.all { c -> c.unit == it } }?.let { if (shared || main.size == 1) "in $it" else "all in $it, each on its own scale" },
                    if (more > 0) "$more more column${if (more > 1) "s" else ""}" else null,
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 6.dp),
            )
            TracePlot(
                main.mapIndexed { i, c -> PlotLine(c.name, c.samples, palette[i % palette.size], fill = main.size == 1, strokeDp = 1.5f) },
                height = 140.dp,
                unitLabel = unit,
                timeUnit = set.timeUnit ?: "",
                sharedScale = shared,
                zeroBased = set.includesZero(main),
                markStart = marks.first, markEnd = marks.second,
            )
        }
    }
}

/** Every series of a module of a shot, found again from Conductor's record. */
suspend fun seriesOf(repo: ShotRepository, n: Int, moduleId: String): List<SeriesSet> {
    val m = repo.module(n, moduleId) ?: return emptyList()
    return EvidenceSeries.find(m.phases, m.parameters)
}

/** Interactive plot of one [SeriesSet] of a module, with a chip per column. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SeriesPlotScreen(n: Int, moduleId: String, seriesId: String, repo: ShotRepository, nav: Nav) {
    val load = rememberLoad(Triple(n, moduleId, seriesId)) {
        val set = seriesOf(repo, n, moduleId).firstOrNull { it.id == seriesId } ?: error("Series $seriesId not found")
        val shot = runCatching { repo.shot(n) }.getOrNull()
        set to listOfNotNull(shot?.tStartMs?.toFloat(), shot?.tEndMs?.toFloat())
    }
    val module = (load as? Load.Ok)?.value?.first
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("#$n · " + (module?.title ?: seriesId), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = nav.back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            FullScreenLoaded(load) {
                val (set, plasma) = (load as Load.Ok).value
                SeriesPlot(set, if (set.timeUnit == "ms") plasma else emptyList())
            }
        }
    }
}

@Composable
private fun SeriesPlot(set: SeriesSet, marks: List<Float>) {
    val palette = plotPalette()
    val defaults = set.mainColumns.map { set.columns.indexOf(it) }.toSet()
    var selected by rememberSaveable(set.id) { mutableStateOf(defaults.toList()) }
    val source = remember(set.id) { MemorySource.of(set) }
    val chosen = selected.sorted().map { set.columns[it] }
    val traces = selected.sorted().mapIndexed { i, c ->
        val col = set.columns[c]
        PlotTrace("${set.id}#$c", col.name, col.unit, palette[i % palette.size], source, c)
    }
    val state = remember(set.id) { PlotState(source.tFirst..source.tLast) }
    Column(Modifier.fillMaxSize()) {
        if (state.zoomed) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { state.reset() }) { Icon(Icons.Filled.ZoomOutMap, "Show the whole record") }
        }
        InteractivePlot(
            traces, state, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 4.dp, vertical = 8.dp),
            marks = marks, timeUnit = set.timeUnit ?: "", sharedScale = EvidenceSeries.sameScale(chosen),
        )
        Text(
            "Pinch to zoom · drag to pan · tap for values · double-tap to reset" +
                if (set.isWaveform) " · values between set points are interpolated linearly" else "",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        if (set.columns.size > 1) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                set.columns.forEachIndexed { c, col ->
                    val on = c in selected
                    FilterChip(
                        selected = on,
                        onClick = { if (!on) selected = selected + c else if (selected.size > 1) selected = selected - c },
                        label = { Text(col.name + (col.unit?.let { " [$it]" } ?: "")) },
                    )
                }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            traces.forEach { t ->
                Text("— ${t.label}${t.unit?.let { " [$it]" } ?: ""}", color = t.color, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
