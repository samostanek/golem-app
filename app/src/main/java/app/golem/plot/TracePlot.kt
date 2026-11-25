package app.golem.plot

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.golem.core.Sample
import java.util.Locale

/** A trace for [TracePlot]: samples, legend label and colour. */
class PlotLine(val label: String, val samples: List<Sample>, val color: Color, val fill: Boolean = false, val strokeDp: Float = 1.5f)

/**
 * Static plot of one or more traces, each on its own vertical scale with a shared zero line
 * (see [PlotRenderer]). Dashed lines mark [markStart]/[markEnd] (e.g. the plasma window).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TracePlot(
    lines: List<PlotLine>,
    modifier: Modifier = Modifier,
    height: Dp = 180.dp,
    markStart: Double? = null,
    markEnd: Double? = null,
    unitLabel: String? = null,
    timeUnit: String = "ms",
    sharedScale: Boolean = false,
    zeroBased: Boolean = true,
) {
    val drawn = lines.filter { it.samples.size >= 2 }
    if (drawn.isEmpty()) return
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(height)) {
            val density = LocalDensity.current
            val wPx = with(density) { maxWidth.roundToPx() }
            val hPx = with(density) { maxHeight.roundToPx() }
            val bitmaps = remember(drawn, wPx, hPx, markStart, markEnd, sharedScale, zeroBased) {
                PlotRenderer.render(
                    drawn.map { Series(it.samples, it.fill, it.strokeDp) },
                    markStart?.toFloat(), markEnd?.toFloat(), wPx, hPx, density.density, sharedScale, zeroBased,
                )
            } ?: return@BoxWithConstraints
            Box(Modifier.fillMaxSize()) {
                Image(
                    bitmaps.axes.asImageBitmap(), null, Modifier.fillMaxSize(),
                    contentScale = ContentScale.FillBounds, colorFilter = ColorFilter.tint(axisColor),
                )
                drawn.indices.reversed().forEach { i ->
                    Image(
                        bitmaps.curves[i].asImageBitmap(), null, Modifier.fillMaxSize(),
                        contentScale = ContentScale.FillBounds, colorFilter = ColorFilter.tint(drawn[i].color),
                    )
                }
            }
        }
        val tMin = drawn.minOf { it.samples.first().t }
        val tMax = drawn.maxOf { it.samples.last().t }
        // Long or many names get their own wrapping line under the time axis.
        val ownLine = drawn.size > 1 && drawn.sumOf { it.label.length } > 24
        @Composable
        fun legend(line: PlotLine) {
            val range = String.format(Locale.getDefault(), "%.3g…%.3g", line.samples.minOf { it.v }, line.samples.maxOf { it.v })
            Text(
                if (drawn.size == 1) "${line.label}  $range${unitLabel?.let { " $it" } ?: ""}" else line.label,
                style = MaterialTheme.typography.labelSmall, color = line.color, maxLines = 1,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(String.format(Locale.getDefault(), "%.1f %s", tMin, timeUnit), style = MaterialTheme.typography.labelSmall, color = axisColor)
            if (!ownLine) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { drawn.forEach { legend(it) } }
            Text(String.format(Locale.getDefault(), "%.1f %s", tMax, timeUnit), style = MaterialTheme.typography.labelSmall, color = axisColor)
        }
        if (ownLine) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) { drawn.forEach { legend(it) } }
    }
}
