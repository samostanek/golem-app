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
 * Tapping opens it in [PlotScreen].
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
