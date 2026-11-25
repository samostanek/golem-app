package app.golem.widget

import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.layout.ContentScale
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ColumnScope
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.state.GlanceStateDefinition
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontStyle
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import java.util.Locale
import app.golem.MainActivity
import app.golem.R
import app.golem.core.GolemApi
import app.golem.core.Sample
import app.golem.core.ShotStatus
import app.golem.plot.PlotRenderer
import app.golem.plot.Series

object WidgetKeys {
    val NUMBER = intPreferencesKey("number")
    val STATUS = stringPreferencesKey("status")
    val TIME = longPreferencesKey("time")
    val COMMENT = stringPreferencesKey("comment")
    val IP_MAX = doublePreferencesKey("ip_max")
    val DURATION = doublePreferencesKey("duration")
    val BT = doublePreferencesKey("bt")
    val ULOOP = doublePreferencesKey("uloop")
    val T_START = doublePreferencesKey("t_start")
    val T_END = doublePreferencesKey("t_end")
    val FLAT_START = doublePreferencesKey("flat_start")
    val FLAT_END = doublePreferencesKey("flat_end")
    val NE = doublePreferencesKey("ne")
    val GAS = stringPreferencesKey("gas")
    val PRESSURE = doublePreferencesKey("pressure")
    val U_BT = doublePreferencesKey("u_bt")
    val U_CD = doublePreferencesKey("u_cd")
    val T_BT = doublePreferencesKey("t_bt")
    val T_CD = doublePreferencesKey("t_cd")
    val TRACE = stringPreferencesKey("trace")
    val TRACE_ULOOP = stringPreferencesKey("trace_uloop")
    // Bumped when the trace format changes (v2: + U_loop, v3: denser, window-targeted) to force a re-fetch.
    val TRACE_SHOT = intPreferencesKey("trace_shot_v3")
    val FETCHED_AT = longPreferencesKey("fetched_at")
    val STALE = booleanPreferencesKey("stale")
    val REFRESHING = booleanPreferencesKey("refreshing")
}

class GolemWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = GolemWidget()

    override fun onUpdate(
        context: Context,
        appWidgetManager: android.appwidget.AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        RefreshWorker.schedulePeriodic(context)
        RefreshWorker.refreshNow(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        RefreshWorker.cancelAll(context)
    }
}

class RefreshCallback : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        updateAppWidgetState(context, PreferencesGlanceStateDefinition, glanceId) { prefs ->
            prefs.toMutablePreferences().apply { this[WidgetKeys.REFRESHING] = true }
        }
        GolemWidget().update(context, glanceId)
        RefreshWorker.refreshNow(context)
    }
}

class GolemWidget : GlanceAppWidget() {
    override val stateDefinition: GlanceStateDefinition<*> = PreferencesGlanceStateDefinition
    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            GlanceTheme {
                Content(currentState())
            }
        }
    }
}

@Composable
private fun Content(prefs: Preferences) {
    val context = LocalContext.current
    val size = LocalSize.current
    val number = prefs[WidgetKeys.NUMBER]
    // One UI reports a 1-row widget as ~100 dp tall, so 2×2 metrics need >= 140 dp.
    val wide = size.width >= 220.dp
    val tall = size.height >= 80.dp
    val roomy = size.height >= 140.dp

    val onSurface = GlanceTheme.colors.onSurface
    val muted = GlanceTheme.colors.onSurfaceVariant

    val open = if (number != null) {
        actionStartActivity(
            Intent(Intent.ACTION_VIEW, MainActivity.shotUri(number)).setPackage(context.packageName),
        )
    } else {
        actionRunCallback<RefreshCallback>()
    }

    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(GlanceTheme.colors.widgetBackground)
            .cornerRadius(20.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clickable(open),
    ) {
        // Header: shot number, status badge, refresh button.
        Row(modifier = GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (number != null) "#$number" else "GOLEM",
                style = TextStyle(color = onSurface, fontSize = 17.sp, fontWeight = FontWeight.Bold),
                maxLines = 1,
            )
            Spacer(GlanceModifier.width(6.dp))
            val status = prefs[WidgetKeys.STATUS]?.let { runCatching { ShotStatus.valueOf(it) }.getOrNull() }
            if (status != null) StatusBadge(status)
            Spacer(GlanceModifier.defaultWeight())
            Image(
                provider = ImageProvider(R.drawable.ic_refresh),
                contentDescription = "Refresh",
                colorFilter = ColorFilter.tint(if (prefs[WidgetKeys.REFRESHING] == true) GlanceTheme.colors.primary else muted),
                modifier = GlanceModifier.size(20.dp).clickable(actionRunCallback<RefreshCallback>()),
            )
        }

        if (number == null) {
            Text(
                text = if (prefs[WidgetKeys.STALE] == true) "Can't reach GOLEM — tap ↻" else "Loading latest shot…",
                style = TextStyle(color = muted, fontSize = 12.sp),
            )
            return@Column
        }

        Text(
            text = timeLine(context, prefs[WidgetKeys.TIME], withAbsolute = wide, stale = prefs[WidgetKeys.STALE] == true),
            style = TextStyle(color = muted, fontSize = 12.sp),
            maxLines = 1,
        )

        val comment = prefs[WidgetKeys.COMMENT]
        if (comment != null && tall) {
            Text(
                text = comment,
                style = TextStyle(color = onSurface, fontSize = 12.sp, fontStyle = FontStyle.Italic),
                maxLines = if (wide && roomy) 2 else 1,
            )
        }

        if (wide && tall && !roomy) {
            // Compact: units identify each value (kA = Ip max, ms = plasma duration, T = Bt, V = U_loop).
            Text(
                text = listOf(
                    fmt(prefs[WidgetKeys.IP_MAX], 2, "kA"),
                    fmt(prefs[WidgetKeys.DURATION], 1, "ms"),
                    fmt(prefs[WidgetKeys.BT], 3, "T"),
                    fmt(prefs[WidgetKeys.ULOOP], 1, "V"),
                ).joinToString("  ·  "),
                style = TextStyle(color = onSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold),
                maxLines = 1,
            )
        } else if (wide && roomy) {
            val current = prefs[WidgetKeys.TRACE_SHOT] == number
            val trace = if (current) GolemApi.decode(prefs[WidgetKeys.TRACE]) else emptyList()
            val uLoopTrace = if (current) GolemApi.decode(prefs[WidgetKeys.TRACE_ULOOP]) else emptyList()

            // Grid fills the space: columns by width, rows by height, values in priority order.
            // The plot (if any) keeps at least PLOT_MIN_DP and gets whatever height is left over.
            val metrics = metrics(prefs)
            val cols = ((size.width.value - 24) / CELL_MIN_DP).toInt().coerceIn(2, 4)
            val headerDp = 12 + 24 + 16 + (if (comment != null) 32 else 0) + 6
            val plotReserve = if (trace.size >= 2) PLOT_MIN_DP + PLOT_CHROME_DP else 0f
            val maxRows = (metrics.size + cols - 1) / cols
            val rows = ((size.height.value - headerDp - plotReserve) / ROW_DP).toInt().coerceIn(2, maxRows)
            Spacer(GlanceModifier.height(6.dp))
            for (row in metrics.take(rows * cols).chunked(cols)) {
                Row(modifier = GlanceModifier.fillMaxWidth()) {
                    for ((label, value) in row) Metric(label, value, GlanceModifier.defaultWeight())
                    repeat(cols - row.size) { Spacer(GlanceModifier.defaultWeight()) }
                }
            }

            // Ip(t) + U_loop(t) plot in whatever height is left (estimate; the Image stretches to fit).
            val plotHeight = size.height.value - headerDp - rows * ROW_DP - PLOT_CHROME_DP
            if (trace.size >= 2 && plotHeight >= 36) {
                TracePlot(
                    ip = trace,
                    uLoop = uLoopTrace,
                    tStart = prefs[WidgetKeys.T_START]?.toFloat(),
                    tEnd = prefs[WidgetKeys.T_END]?.toFloat(),
                    widthDp = size.width.value - 24,
                    heightDp = plotHeight,
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.TracePlot(
    ip: List<Sample>,
    uLoop: List<Sample>,
    tStart: Float?,
    tEnd: Float?,
    widthDp: Float,
    heightDp: Float,
) {
    val density = LocalContext.current.resources.displayMetrics.density
    // Keep bitmaps modest: RemoteViews bitmap memory is capped.
    val scale = minOf(density, 900f / widthDp)
    val series = buildList {
        add(Series(ip, fill = true, strokeDp = 2f))
        if (uLoop.size >= 2) add(Series(uLoop, fill = false, strokeDp = 1.25f))
    }
    val plot = PlotRenderer.render(
        series, tStart, tEnd,
        widthPx = (widthDp * scale).toInt(),
        heightPx = (heightDp * scale).toInt(),
        density = scale,
    ) ?: return
    val muted = GlanceTheme.colors.onSurfaceVariant
    val ipColor = GlanceTheme.colors.primary
    val uLoopColor = GlanceTheme.colors.tertiary

    Spacer(GlanceModifier.height(6.dp))
    Box(modifier = GlanceModifier.fillMaxWidth().defaultWeight()) {
        Image(
            provider = ImageProvider(plot.axes),
            contentDescription = null,
            contentScale = ContentScale.FillBounds,
            colorFilter = ColorFilter.tint(muted),
            modifier = GlanceModifier.fillMaxSize(),
        )
        // Draw U_loop first so the Ip curve (the main signal) sits on top.
        plot.curves.withIndex().reversed().forEach { (i, bmp) ->
            Image(
                provider = ImageProvider(bmp),
                contentDescription = if (i == 0) "Plasma current Ip(t)" else "Loop voltage U_loop(t)",
                contentScale = ContentScale.FillBounds,
                colorFilter = ColorFilter.tint(if (i == 0) ipColor else uLoopColor),
                modifier = GlanceModifier.fillMaxSize(),
            )
        }
    }
    // Time range plus legend (colours match the curves; each trace has its own vertical scale).
    Row(modifier = GlanceModifier.fillMaxWidth()) {
        val label = TextStyle(color = muted, fontSize = 10.sp)
        Text(text = String.format(Locale.getDefault(), "%.0f ms", plot.tMin), style = label)
        Spacer(GlanceModifier.defaultWeight())
        Text(text = "Ip", style = TextStyle(color = ipColor, fontSize = 10.sp, fontWeight = FontWeight.Bold))
        if (plot.curves.size > 1) {
            Text(text = "   U_loop", style = TextStyle(color = uLoopColor, fontSize = 10.sp, fontWeight = FontWeight.Bold))
        }
        Spacer(GlanceModifier.defaultWeight())
        Text(text = String.format(Locale.getDefault(), "%.0f ms", plot.tMax), style = label)
    }
}

@Composable
private fun StatusBadge(status: ShotStatus) {
    val c = GlanceTheme.colors
    val (label, bg, fg) = when (status) {
        ShotStatus.PLASMA -> Triple("plasma", c.primaryContainer, c.onPrimaryContainer)
        ShotStatus.NO_PLASMA -> Triple("no plasma", c.secondaryContainer, c.onSecondaryContainer)
        ShotStatus.ABORTED -> Triple("aborted", c.errorContainer, c.onErrorContainer)
        ShotStatus.ANALYSING -> Triple("analysing…", c.tertiaryContainer, c.onTertiaryContainer)
        ShotStatus.NO_ANALYSIS -> Triple("no analysis", c.secondaryContainer, c.onSecondaryContainer)
    }
    Box(
        modifier = GlanceModifier.background(bg).cornerRadius(8.dp).padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        Text(text = label, style = TextStyle(color = fg, fontSize = 11.sp, fontWeight = FontWeight.Medium), maxLines = 1)
    }
}

// Grid layout estimates (dp). One UI scales the whole widget, so these only need to be close.
private const val CELL_MIN_DP = 100f
private const val ROW_DP = 20f
private const val PLOT_MIN_DP = 70f
/** Spacer above the plot plus the time-axis/legend row below it. */
private const val PLOT_CHROME_DP = 6f + 14f

/** Grid values in priority order; laid out row by row, so pairs/quads line up sensibly. */
private fun metrics(p: Preferences): List<Pair<String, String>> = listOf(
    "Ip max" to fmt(p[WidgetKeys.IP_MAX], 2, "kA"),
    "Bt" to fmt(p[WidgetKeys.BT], 3, "T"),
    "Plasma" to fmt(p[WidgetKeys.DURATION], 1, "ms"),
    "U_loop" to fmt(p[WidgetKeys.ULOOP], 1, "V"),
    "ne" to (p[WidgetKeys.NE]?.let { String.format(Locale.getDefault(), "%.1fe18 m⁻³", it / 1e18) } ?: "—"),
    "Gas" to listOfNotNull(p[WidgetKeys.GAS], p[WidgetKeys.PRESSURE]?.let { fmt(it, 1, "mPa") })
        .joinToString(" ").ifEmpty { "—" },
    "Span" to span(p[WidgetKeys.T_START], p[WidgetKeys.T_END]),
    "Flat" to span(p[WidgetKeys.FLAT_START], p[WidgetKeys.FLAT_END]),
    "U_Bt" to fmt(p[WidgetKeys.U_BT], 0, "V"),
    "U_CD" to fmt(p[WidgetKeys.U_CD], 0, "V"),
    "t_Bt" to fmt(p[WidgetKeys.T_BT], 0, "µs"),
    "t_CD" to fmt(p[WidgetKeys.T_CD], 0, "µs"),
)

/** "3.1–11 ms": one decimal below 10 ms, none above, to keep cells narrow. */
private fun span(a: Double?, b: Double?): String {
    if (a == null || b == null) return "—"
    fun f(v: Double) = String.format(Locale.getDefault(), if (v < 10) "%.1f" else "%.0f", v)
    return "${f(a)}–${f(b)} ms"
}

@Composable
private fun Metric(label: String, value: String, modifier: GlanceModifier = GlanceModifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(text = "$label ", style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 12.sp), maxLines = 1)
        Text(
            text = value,
            style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold),
            maxLines = 1,
        )
    }
}

private fun fmt(v: Double?, decimals: Int, unit: String): String =
    if (v == null) "—" else String.format(Locale.getDefault(), "%.${decimals}f %s", v, unit)

private fun timeLine(context: Context, millis: Long?, withAbsolute: Boolean, stale: Boolean): String {
    val parts = mutableListOf<String>()
    if (millis != null) {
        parts += DateUtils.getRelativeTimeSpanString(
            millis, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE,
        ).toString()
        if (withAbsolute) {
            parts += DateUtils.formatDateTime(
                context, millis,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME,
            )
        }
    } else {
        parts += "time unknown"
    }
    if (stale) parts += "offline"
    return parts.joinToString(" · ")
}

