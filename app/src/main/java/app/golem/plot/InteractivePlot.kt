package app.golem.plot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.golem.core.SignalSource
import app.golem.core.Sample
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** One curve: a value column of a source (a CSV on the server, or series in memory). */
class PlotTrace(
    val key: String,
    val label: String,
    val unit: String?,
    val color: Color,
    val source: SignalSource,
    val column: Int,
)

/** Visible time window and cursor; survives recomposition, shared with the caption. */
@Stable
class PlotState(full: ClosedFloatingPointRange<Float>) {
    var full by mutableStateOf(full)
    var view by mutableStateOf(full)
    var cursor by mutableStateOf<Float?>(null)

    fun reset() {
        view = full
        cursor = null
    }

    val zoomed: Boolean get() = view.endInclusive - view.start < (full.endInclusive - full.start) * 0.999f
}

/**
 * Zoomable, pannable plot of [traces], each on its own vertical scale (left axis for the first,
 * right axis for the second). Pinch zooms time around the fingers, drag pans, tap sets a
 * cursor with a value readout, double-tap resets. When zoomed in, rows for the visible window
 * are fetched (full resolution once few enough rows are visible).
 */
@OptIn(FlowPreview::class)
@Composable
fun InteractivePlot(
    traces: List<PlotTrace>,
    state: PlotState,
    modifier: Modifier = Modifier,
    marks: List<Float> = emptyList(),
    timeUnit: String = "ms",
    /** One vertical scale for all traces (same unit and similar size), drawn on the left. */
    sharedScale: Boolean = false,
) {
    val overview = remember { mutableStateMapOf<String, List<Sample>>() }
    val detail = remember { mutableStateMapOf<String, Pair<ClosedFloatingPointRange<Float>, List<Sample>>>() }

    for (t in traces) {
        LaunchedEffect(t.key) {
            if (overview[t.key] == null) overview[t.key] = runCatching { t.source.window(column = t.column) }.getOrDefault(emptyList())
        }
    }
    LaunchedEffect(traces.map { it.key }) {
        snapshotFlow { state.view }.debounce(250).collect { view ->
            if (!state.zoomed) {
                detail.clear()
                return@collect
            }
            for (t in traces) {
                val have = detail[t.key]
                if (have != null && view.start >= have.first.start && view.endInclusive <= have.first.endInclusive &&
                    (have.first.endInclusive - have.first.start) < 2.5f * (view.endInclusive - view.start)
                ) continue
                // Fetch a bit more than visible so small pans don't refetch.
                val w = view.endInclusive - view.start
                val range = (view.start - w * 0.25f)..(view.endInclusive + w * 0.25f)
                val samples = runCatching { t.source.window(range.start, range.endInclusive, t.column) }.getOrNull() ?: continue
                detail[t.key] = range to samples
            }
        }
    }

    val textMeasurer = rememberTextMeasurer()
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val surface = MaterialTheme.colorScheme.surfaceContainerHighest
    val onSurface = MaterialTheme.colorScheme.onSurface
    val labelStyle = TextStyle(fontSize = 10.sp, color = axisColor)

    Box(modifier) {
        Canvas(
            Modifier.fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val v = state.view
                        val f = state.full
                        val w = v.endInclusive - v.start
                        val plotW = size.width - LEFT.toPx() - RIGHT.toPx()
                        val tAt = v.start + (centroid.x - LEFT.toPx()) / plotW * w
                        val newW = (w / zoom).coerceIn((f.endInclusive - f.start) / 20000f, f.endInclusive - f.start)
                        var start = tAt - (tAt - v.start) * newW / w - pan.x / plotW * newW
                        start = start.coerceIn(f.start, f.endInclusive - newW)
                        state.view = start..(start + newW)
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = { state.reset() },
                        onTap = { p ->
                            val v = state.view
                            val plotW = size.width - LEFT.toPx() - RIGHT.toPx()
                            val t = v.start + (p.x - LEFT.toPx()) / plotW * (v.endInclusive - v.start)
                            state.cursor = if (state.cursor != null && abs((state.cursor ?: t) - t) < (v.endInclusive - v.start) / 40) null else t
                        },
                    )
                },
        ) {
            val left = LEFT.toPx()
            val right = RIGHT.toPx()
            val top = 8.dp.toPx()
            val bottom = BOTTOM.toPx()
            val plot = Size(size.width - left - right, size.height - top - bottom)
            val v = state.view
            val w = (v.endInclusive - v.start).coerceAtLeast(1e-9f)
            fun x(t: Float) = left + (t - v.start) / w * plot.width

            // Time grid and labels.
            val step = niceStep(w)
            var tick = (floor(v.start / step) * step).toFloat()
            while (tick <= v.endInclusive) {
                if (tick >= v.start) {
                    val px = x(tick)
                    drawLine(gridColor, Offset(px, top), Offset(px, top + plot.height), strokeWidth = 1f)
                    val label = textMeasurer.measure(fmtTick(tick, step), labelStyle)
                    drawText(label, topLeft = Offset((px - label.size.width / 2f).coerceIn(0f, size.width - label.size.width), top + plot.height + 4.dp.toPx()))
                }
                tick += step
            }
            val msLabel = textMeasurer.measure(timeUnit, labelStyle)
            drawText(msLabel, topLeft = Offset(size.width - msLabel.size.width, top + plot.height + 4.dp.toPx() + msLabel.size.height))

            // Marks (e.g. plasma start/end).
            for (m in marks) if (m in v) {
                drawLine(axisColor, Offset(x(m), top), Offset(x(m), top + plot.height), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f)))
            }

            val shown = traces.map { visible(overview[it.key].orEmpty(), detail[it.key], v) }
            val all = shown.filter { it.size >= 2 }.flatten()
            traces.forEachIndexed { i, t ->
                val samples = shown[i]
                if (samples.size < 2) return@forEachIndexed
                val range = if (sharedScale) all else samples
                var lo = range.minOf { it.v }
                var hi = range.maxOf { it.v }
                if (hi - lo < 1e-12f) { lo -= 1f; hi += 1f }
                val pad = (hi - lo) * 0.06f
                lo -= pad; hi += pad
                fun y(value: Float) = top + plot.height - (value - lo) / (hi - lo) * plot.height

                if (sharedScale) {
                    if (i == 0) yAxis(textMeasurer, labelStyle, lo, hi, ::y, 0f, left - 4.dp.toPx(), true)
                } else if (i < 2) {
                    yAxis(textMeasurer, TextStyle(fontSize = 10.sp, color = t.color), lo, hi, ::y, if (i == 0) 0f else size.width - right + 4.dp.toPx(), if (i == 0) left - 4.dp.toPx() else size.width, i == 0)
                }
                if (lo < 0 && hi > 0 && i == 0) drawLine(axisColor.copy(alpha = 0.6f), Offset(left, y(0f)), Offset(left + plot.width, y(0f)), 1f)

                val path = Path()
                samples.forEachIndexed { j, s -> if (j == 0) path.moveTo(x(s.t), y(s.v)) else path.lineTo(x(s.t), y(s.v)) }
                drawPath(path, t.color, style = Stroke(width = 1.5.dp.toPx()))
            }

            // Cursor and readout.
            state.cursor?.takeIf { it in v }?.let { c ->
                drawLine(onSurface, Offset(x(c), top), Offset(x(c), top + plot.height), 1.dp.toPx())
                val lines = listOf("t = ${fmtTick(c, step / 10)} $timeUnit" to onSurface) + traces.mapNotNull { t ->
                    val s = nearest(visible(overview[t.key].orEmpty(), detail[t.key], v), c) ?: return@mapNotNull null
                    "${t.label} = ${fmtValue(s.v)}${t.unit?.let { " $it" } ?: ""}" to t.color
                }
                val measured = lines.map { (text, color) -> textMeasurer.measure(text, TextStyle(fontSize = 11.sp, color = color)) }
                val boxW = measured.maxOf { it.size.width } + 12.dp.toPx()
                val boxH = measured.sumOf { it.size.height } + 8.dp.toPx()
                val bx = if (x(c) + boxW + 8.dp.toPx() < size.width - right) x(c) + 6.dp.toPx() else x(c) - boxW - 6.dp.toPx()
                drawRect(surface, Offset(bx, top + 4.dp.toPx()), Size(boxW, boxH))
                var yy = top + 8.dp.toPx()
                measured.forEach { drawText(it, topLeft = Offset(bx + 6.dp.toPx(), yy)); yy += it.size.height }
            }
        }
    }
}

private val LEFT = 44.dp
private val RIGHT = 44.dp
private val BOTTOM = 30.dp

/** Overview samples, with the detail window spliced in where it covers the view. */
private fun visible(overview: List<Sample>, detail: Pair<ClosedFloatingPointRange<Float>, List<Sample>>?, view: ClosedFloatingPointRange<Float>): List<Sample> {
    val dense = detail?.second?.takeIf { it.size >= 2 } ?: return clip(overview, view)
    val merged = overview.filter { it.t < dense.first().t } + dense + overview.filter { it.t > dense.last().t }
    return clip(merged, view)
}

/** Samples inside [view] plus one on each side, so lines reach the edges. */
private fun clip(s: List<Sample>, view: ClosedFloatingPointRange<Float>): List<Sample> {
    if (s.isEmpty()) return s
    val from = (s.indexOfFirst { it.t >= view.start } - 1).coerceAtLeast(0)
    val to = s.indexOfLast { it.t <= view.endInclusive }.let { if (it < 0) s.size - 1 else (it + 1).coerceAtMost(s.size - 1) }
    return if (from <= to) s.subList(from, to + 1) else emptyList()
}

private fun nearest(s: List<Sample>, t: Float): Sample? = s.minByOrNull { abs(it.t - t) }

private fun DrawScope.yAxis(
    tm: androidx.compose.ui.text.TextMeasurer,
    style: TextStyle,
    lo: Float,
    hi: Float,
    y: (Float) -> Float,
    xLeft: Float,
    xRight: Float,
    alignRight: Boolean,
) {
    val step = niceStep(hi - lo, 4)
    var v = (floor(lo / step) * step).toFloat()
    while (v <= hi) {
        if (v >= lo) {
            val label = tm.measure(fmtValue(v, step), style)
            val lx = if (alignRight) xRight - label.size.width else xLeft
            drawText(label, topLeft = Offset(lx, y(v) - label.size.height / 2f))
        }
        v += step
    }
}

/** A 1/2/5 × 10ⁿ step giving about [target] ticks over [range]. */
fun niceStep(range: Float, target: Int = 6): Float {
    if (range <= 0f) return 1f
    val raw = range / target
    val mag = 10.0.pow(floor(log10(raw.toDouble()))).toFloat()
    val n = raw / mag
    return mag * when {
        n < 1.5f -> 1f
        n < 3.5f -> 2f
        n < 7.5f -> 5f
        else -> 10f
    }
}

private fun decimalsFor(step: Float): Int = if (step >= 1f) 0 else (-floor(log10(step.toDouble()))).toInt().coerceAtMost(6)

private fun fmtTick(v: Float, step: Float): String = String.format(Locale.ROOT, "%.${decimalsFor(step)}f", v)

fun fmtValue(v: Float, step: Float? = null): String {
    val a = abs(v)
    return when {
        v == 0f -> "0"
        a >= 1e5f || a < 1e-3f -> String.format(Locale.ROOT, "%.3g", v)
        step != null -> String.format(Locale.ROOT, "%.${decimalsFor(step)}f", v)
        else -> String.format(Locale.ROOT, "%.4g", v)
    }
}
