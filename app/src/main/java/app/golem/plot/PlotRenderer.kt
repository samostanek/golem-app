package app.golem.plot

import app.golem.core.Sample

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path

/** One trace to draw. [fill] shades the area down to zero. */
class Series(val samples: List<Sample>, val fill: Boolean, val strokeDp: Float)

/**
 * White-on-transparent bitmaps, all the same size, so the widget can tint each with a theme
 * colour (Material You, day/night) instead of baking colours in:
 *  - [curves]: one per series, in input order
 *  - [axes]:   the shared zero baseline and dashed plasma start/end markers
 */
class PlotBitmaps(val curves: List<Bitmap>, val axes: Bitmap, val tMin: Float, val tMax: Float)

object PlotRenderer {
    /**
     * Every series gets its own vertical scale (they have different units), but all share one
     * zero line: each series' positive range fills the top, and the space below zero is sized
     * for whichever series dips furthest below zero relative to its own maximum.
     * The time axis spans all series.
     */
    fun render(
        series: List<Series>,
        tStart: Float?,
        tEnd: Float?,
        widthPx: Int,
        heightPx: Int,
        density: Float,
    ): PlotBitmaps? {
        val drawn = series.filter { it.samples.size >= 2 }
        if (drawn.isEmpty() || widthPx < 10 || heightPx < 10) return null
        val tMin = drawn.minOf { it.samples.first().t }
        val tMax = drawn.maxOf { it.samples.last().t }
        if (tMax <= tMin) return null

        // Shared zero line: below-zero fraction r = max over series of (−min / max).
        val maxes = drawn.map { s -> maxOf(s.samples.maxOf { it.v }, 1e-6f) }
        val r = drawn.indices.maxOf { i -> maxOf(0f, -drawn[i].samples.minOf { it.v } / maxes[i]) }
            .coerceAtMost(1f) // a trace that's mostly negative shouldn't flatten the others

        val pad = 2f * density
        val w = widthPx.toFloat()
        val h = heightPx.toFloat()
        fun x(t: Float) = (t - tMin) / (tMax - tMin) * w
        // v in [−r·max, max] → [h − pad, pad]
        fun y(v: Float, max: Float) = h - pad - (v + r * max) / ((1 + r) * max) * (h - 2 * pad)
        val y0 = y(0f, 1f)

        val curves = drawn.mapIndexed { i, s ->
            val max = maxes[i]
            Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888).also { bmp ->
                Canvas(bmp).apply {
                    val pts = s.samples
                    val line = Path().apply {
                        moveTo(x(pts[0].t), y(pts[0].v, max).coerceIn(0f, h))
                        for (p in pts.drop(1)) lineTo(x(p.t), y(p.v, max).coerceIn(0f, h))
                    }
                    if (s.fill) {
                        val fill = Path(line).apply {
                            lineTo(x(pts.last().t), y0)
                            lineTo(x(pts.first().t), y0)
                            close()
                        }
                        drawPath(fill, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF; style = Paint.Style.FILL })
                    }
                    drawPath(line, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = 0xFFFFFFFF.toInt()
                        style = Paint.Style.STROKE
                        strokeWidth = s.strokeDp * density
                        strokeJoin = Paint.Join.ROUND
                        strokeCap = Paint.Cap.ROUND
                    })
                }
            }
        }

        val axes = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        Canvas(axes).apply {
            drawLine(0f, y0, w, y0, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x99FFFFFF.toInt()
                strokeWidth = density
            })
            val dashed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xCCFFFFFF.toInt()
                strokeWidth = density
                style = Paint.Style.STROKE
                pathEffect = DashPathEffect(floatArrayOf(4 * density, 3 * density), 0f)
            }
            for (t in listOfNotNull(tStart, tEnd)) {
                if (t in tMin..tMax) drawPath(Path().apply { moveTo(x(t), 0f); lineTo(x(t), h) }, dashed)
            }
        }
        return PlotBitmaps(curves, axes, tMin, tMax)
    }
}
