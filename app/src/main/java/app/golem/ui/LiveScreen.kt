package app.golem.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.golem.core.live.ChamberSample
import app.golem.core.live.ShiftEvent
import app.golem.data.AppGraph
import app.golem.data.LiveSource
import app.golem.data.LiveState
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.math.log10
import kotlin.math.pow

/**
 * Keeps the live repository running while the calling composable is on screen and the app is
 * in the foreground (a composition stays alive in the background; it mustn't keep polling).
 */
@Composable
fun rememberLiveState(): LiveState {
    val context = LocalContext.current
    val live = remember { AppGraph.get(context).live }
    androidx.lifecycle.compose.LifecycleStartEffect(live) {
        live.acquire()
        onStopOrDispose { live.release() }
    }
    return live.state.collectAsState().value
}

/** A ticking "now" for elapsed-time labels. */
@Composable
private fun rememberNow(periodMs: Long = 1_000): Instant {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(periodMs); now = System.currentTimeMillis() } }
    return Instant.ofEpochMilli(now)
}

/** Compact live status at the top of the start screen. */
@Composable
fun LiveCard(state: LiveState, onOpen: () -> Unit) {
    val now = rememberNow()
    val shift = state.shift
    val progress = state.progress
    val running = progress != null
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(
            containerColor = if (running) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Dot(if (shift?.isOpen == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        running -> "Discharge in progress" + (progress?.shot?.let { " · #$it" } ?: "")
                        state.sessionOpen -> "Session open"
                        shift?.isOpen == true -> "Shift ${shift.number} open"
                        shift != null -> "No shift open"
                        else -> "Live status"
                    },
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
                )
                SourceChip(state)
            }
            if (running) {
                val phase = progress?.phase ?: "running"
                // Hidden if the phone's clock is behind tG's (it would be negative).
                val elapsed = progress?.requestedAt?.let { Duration.between(it, now) }?.takeIf { !it.isNegative }
                Text(
                    phase + (elapsed?.let { " · ${it.toMinutes()}:${String.format(Locale.ROOT, "%02d", it.seconds % 60)}" } ?: ""),
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp),
                )
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
            }
            state.status?.session?.let { s ->
                Text("Session ${s.number ?: "—"}" + (s.setup?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            state.status?.let { holdText(it, now) }?.let { Text("Discharge hold: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            state.samples.lastOrNull()?.channels?.firstOrNull()?.let { c ->
                Text("${channelLabel(c.name)}: ${fmtChannel(c)}", style = MaterialTheme.typography.bodySmall)
            }
            state.events.lastOrNull()?.let { e ->
                Text(
                    "${e.timestamp?.let(::clockTime) ?: ""} ${e.kind.replace('_', ' ')}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                )
            }
            if (state.source != LiveSource.SSH && state.sshProblem != null) {
                Text(state.sshProblem, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
private fun SourceChip(state: LiveState) {
    val (label, color) = when {
        state.connecting -> "connecting…" to MaterialTheme.colorScheme.tertiary
        state.source == LiveSource.SSH -> "tG · SSH" to MaterialTheme.colorScheme.primary
        state.source == LiveSource.PUBLIC -> "public page" to MaterialTheme.colorScheme.secondary
        else -> "offline" to MaterialTheme.colorScheme.error
    }
    Surface(shape = RoundedCornerShape(50), color = color.copy(alpha = 0.15f), contentColor = color) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

/** The full live monitor: status, events, chamber and operations. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveScreen(nav: Nav, openSshSettings: () -> Unit) {
    val state = rememberLiveState()
    var tab by rememberSaveable { mutableStateOf(0) }
    val tabs = listOf("Status", "Events", "Chamber", "Operations")
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Live monitor") },
                navigationIcon = { IconButton(onClick = nav.back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    SourceChip(state)
                    IconButton(onClick = openSshSettings) { Icon(Icons.Filled.Settings, "SSH settings") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (state.source != LiveSource.SSH && state.sshProblem != null) {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth().clickable(onClick = openSshSettings)) {
                    Text(
                        state.sshProblem + if (state.source == LiveSource.PUBLIC) " Showing the public shift page (no phase, operations or queue)." else "",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            TabRow(selectedTabIndex = tab) {
                tabs.forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
            }
            when (tab) {
                0 -> StatusTab(state, nav)
                1 -> {
                    val prev = state.previousShift?.takeIf { state.events.isEmpty() }
                    EventsTab(prev?.events ?: state.events, prev?.let { previousNote(it, "events") })
                }
                2 -> {
                    val prev = state.previousShift?.takeIf { state.samples.isEmpty() }
                    ChamberTab(prev?.samples ?: state.samples, prev?.let { previousNote(it, "chamber samples") })
                }
                else -> OperationsTab(state)
            }
        }
    }
}

/** Says that a tab shows the last (closed) shift from the public page. */
private fun previousNote(p: app.golem.core.live.PublicLive, what: String): String =
    "No shift is open, so tG has no live $what. Showing the last shift" +
        (p.shiftNumber?.let { " ($it)" } ?: "") + " from the public page."

/** "Shutdown · since 18:13 (3 h ago)", or the raw hold text if it has no timestamp. */
private fun holdText(s: app.golem.core.live.LiveStatus, now: java.time.Instant): String? {
    val reason = s.holdReason ?: return null
    val since = s.holdSince ?: return reason
    return "$reason · since ${clockTime(since)} (${ago(since, now)})"
}

@Composable
private fun StatusTab(state: LiveState, nav: Nav) {
    val now = rememberNow()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LiveCard(state) {}
        val shift = state.shift
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("Shift", style = MaterialTheme.typography.titleSmall)
                if (shift == null || shift.number == null && !shift.isOpen) Text("No shift open.", style = MaterialTheme.typography.bodyMedium)
                else LabelValue("Number · status", "${shift.number ?: "—"} · ${shift.status ?: "—"}")
                shift?.openedAt?.let { LabelValue("Opened", clockTime(it) + " (" + ago(it, now) + ")") }
                shift?.closedAt?.let { LabelValue("Closed", clockTime(it)) }
            }
        }
        state.status?.let { s ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Session", style = MaterialTheme.typography.titleSmall)
                    if (s.session == null) Text("No session open.", style = MaterialTheme.typography.bodyMedium)
                    s.session?.let { ses ->
                        LabelValue("Number · status", "${ses.number ?: "—"} · ${ses.status ?: "—"}")
                        ses.setup?.let { LabelValue("Setup", it) }
                        ses.openedAt?.let { LabelValue("Opened", clockTime(it) + " (" + ago(it, now) + ")") }
                    }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Discharge", style = MaterialTheme.typography.titleSmall)
                    LabelValue("Process", s.dischargeProcess?.let { "running" } ?: "none")
                    LabelValue("Hold", holdText(s, now) ?: "none")
                    val progress = state.progress
                    val current = s.runningWorkflow(progress?.requestedAt)
                    val shown = current ?: s.latestWorkflow
                    if (progress?.phaseSource != null && current == null) {
                        LabelValue("Phase", "${progress.phase} (from the Shift events; no workflow lines of this run found)")
                    }
                    if (shown != null) {
                        Text(
                            when {
                                current != null -> "Workflow (${current.label})"
                                s.dischargeProcess != null -> "Last lines in ${shown.label} (from an earlier shot)"
                                else -> "Last lines in ${shown.label} (no discharge running, so these may be from an earlier shot)"
                            } + (shown.changedAt?.let { " · changed ${clockTime(it)}" } ?: ""),
                            style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 6.dp),
                        )
                        Mono((if (current != null) current.lastRun else shown.lines).joinToString("\n"))
                    }
                    if (s.locks.isNotEmpty()) {
                        Text("Held locks", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 6.dp))
                        Mono(s.locks.joinToString("\n"))
                    }
                }
            }
        }
        state.progress?.shot?.let { shot ->
            Text("The shot page appears once the discharge is published.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Open #${shot - 1} (previous)", color = MaterialTheme.colorScheme.primary, modifier = Modifier.clickable { nav.shot(shot - 1) })
        }
        state.updatedAt?.let { Text("Updated ${clockTime(it)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

private enum class EventFilter(val label: String, val test: (ShiftEvent) -> Boolean) {
    ALL("All", { true }),
    DISCHARGES("Discharges", { it.kind.startsWith("discharge") || it.kind.startsWith("shot_") || it.kind.startsWith("session") || it.kind.startsWith("shift") }),
    MODULES("Modules", { it.module != null || it.kind.startsWith("module") || it.kind.startsWith("phase") }),
    PROBLEMS("Problems", { it.isWarning || it.isError }),
}

@Composable
private fun EventsTab(events: List<ShiftEvent>, note: String? = null) {
    var filter by rememberSaveable { mutableStateOf(EventFilter.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            EventFilter.entries.forEach { f -> FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(f.label) }) }
        }
        OutlinedTextField(
            query, { query = it }, singleLine = true, placeholder = { Text("Filter by text, e.g. a module") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        )
        note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
        val shown = events.asReversed().filter { filter.test(it) && (query.isBlank() || query.lowercase() in (it.kind + " " + it.summary).lowercase()) }
        if (shown.isEmpty()) Text("No events yet.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxSize()) { items(shown, key = { "${it.sequence}-${it.kind}-${it.timestamp}" }) { EventRow(it) } }
    }
}

@Composable
fun EventRow(e: ShiftEvent) {
    var open by remember { mutableStateOf(false) }
    val color = when {
        e.isError -> MaterialTheme.colorScheme.error
        e.isWarning -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row {
            Text(e.timestamp?.let(::clockTime) ?: "—", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(72.dp))
            Text(e.kind.replace('_', ' '), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = color)
        }
        if (e.summary.isNotEmpty()) {
            Text(
                e.summary, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp,
                maxLines = if (open) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 72.dp),
            )
        }
    }
    HorizontalDivider(Modifier.padding(start = 16.dp))
}

@Composable
private fun ChamberTab(samples: List<ChamberSample>, note: String? = null) {
    if (samples.isEmpty()) {
        Text(note ?: "No chamber samples yet.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) }
    val names = samples.last().channels.map { it.name }
    val palette = listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.error, Color(0xFF2E7D32))
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        names.forEachIndexed { i, name ->
            val series = samples.mapNotNull { s -> s.channels.firstOrNull { it.name == name }?.let { c -> s.at?.let { it to c } } }
            val last = series.lastOrNull()?.second ?: return@forEachIndexed
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Row {
                        Text(channelLabel(name), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        Text(fmtChannel(last), style = MaterialTheme.typography.titleSmall, color = palette[i % palette.size])
                    }
                    ChamberChart(series.map { it.first to it.second.value }, logScale = last.unit == "Pa", color = palette[i % palette.size])
                    Row {
                        Text(clockTime(series.first().first), style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                        last.validity?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = if (it == "valid") MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error) }
                        Spacer(Modifier.weight(1f))
                        Text(clockTime(series.last().first), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

/** A plain time series, optionally on a log scale (pressures), with min/max labels. */
@Composable
private fun ChamberChart(points: List<Pair<Instant, Double?>>, logScale: Boolean, color: Color) {
    val valid = points.mapNotNull { (t, v) -> v?.takeIf { !logScale || it > 0 }?.let { t to it } }
    if (valid.size < 2) return
    fun tr(v: Double) = if (logScale) log10(v) else v
    val lo = valid.minOf { tr(it.second) }
    val hi = valid.maxOf { tr(it.second) }.let { if (it - lo < 1e-9) it + 1 else it }
    val t0 = valid.first().first.toEpochMilli()
    val t1 = valid.last().first.toEpochMilli().coerceAtLeast(t0 + 1)
    val label = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.width(56.dp).height(120.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Text(fmtAxis(if (logScale) 10.0.pow(hi) else hi), fontSize = 10.sp, color = label)
            Text(fmtAxis(if (logScale) 10.0.pow(lo) else lo), fontSize = 10.sp, color = label)
        }
        Canvas(Modifier.weight(1f).height(120.dp)) {
            val path = Path()
            valid.forEachIndexed { i, (t, v) ->
                val x = (t.toEpochMilli() - t0).toFloat() / (t1 - t0) * size.width
                val y = size.height - ((tr(v) - lo) / (hi - lo)).toFloat() * size.height
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawLine(label.copy(alpha = 0.3f), Offset(0f, size.height), Offset(size.width, size.height))
            drawPath(path, color, style = Stroke(width = 1.5.dp.toPx()))
        }
    }
    if (logScale) Text("logarithmic scale", fontSize = 10.sp, color = label)
}

@Composable
private fun OperationsTab(state: LiveState) {
    val ops = state.operations
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (ops == null) {
            Text(
                if (state.source == LiveSource.SSH) "Loading…" else "Background operations and the remote queue need SSH.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }
        OpsCard("Remote queue") {
            LabelValue("Control word", ops.queueControl ?: "—")
            if (ops.queueRequests.isEmpty()) Text("No waiting or running requests.", style = MaterialTheme.typography.bodySmall)
            ops.queueRequests.forEach { q ->
                Text("${q.vshot} · ${q.statusLabel}" + (q.identification?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                q.comment?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (ops.queueLog.isNotEmpty()) Mono(ops.queueLog.joinToString("\n"))
        }
        ops.logs.forEach { (name, lines) -> OpsCard("Today's $name log") { Mono(lines.joinToString("\n")) } }
        OpsCard("Conductor processes") { Mono(ops.processes.joinToString("\n").ifEmpty { "none" }) }
        OpsCard("tmux sessions") { Mono(ops.tmux.joinToString("\n").ifEmpty { "none" }) }
    }
}

@Composable
private fun OpsCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            content()
        }
    }
}

@Composable
private fun Mono(text: String) {
    SelectionContainer(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(6.dp))
            .horizontalScroll(rememberScrollState()).padding(8.dp),
    ) { Text(text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, softWrap = false) }
}

private fun channelLabel(name: String) = name.replace('_', ' ').replaceFirstChar(Char::uppercaseChar)

private fun fmtChannel(c: ChamberSample.Channel): String =
    (c.value?.let { fmtAxis(it) } ?: "—") + (c.unit?.let { " $it" } ?: "") + if (c.validity != null && c.validity != "valid") " (${c.validity})" else ""

private fun fmtAxis(v: Double): String = if (v != 0.0 && (kotlin.math.abs(v) < 0.01 || kotlin.math.abs(v) >= 1e4)) {
    String.format(Locale.ROOT, "%.2e", v)
} else {
    String.format(Locale.ROOT, "%.3g", v)
}

private fun ago(t: Instant, now: Instant): String {
    val d = Duration.between(t, now)
    return when {
        d.toMinutes() < 1 -> "just now"
        d.toHours() < 1 -> "${d.toMinutes()} min ago"
        else -> "${d.toHours()} h ${d.toMinutes() % 60} min ago"
    }
}

/**
 * Conductor's Shift events around one discharge (optionally one module), read over SSH.
 * Shows nothing when SSH isn't set up.
 */
@Composable
fun ConductorLog(manifest: app.golem.core.DischargeManifest, moduleId: String? = null) {
    val shift = manifest.shiftNumber ?: return
    val start = manifest.startedAt ?: return
    val end = manifest.completedAt ?: start.plusSeconds(600)
    val context = LocalContext.current
    val live = remember { AppGraph.get(context).live }
    val load = rememberLoad("log-$shift-${manifest.number}") { live.shiftEvents(shift) }
    var all by rememberSaveable { mutableStateOf(false) }
    val result = (load as? Load.Ok)?.value
    if (load is Load.Ok && result == null) return // SSH not set up
    Column(Modifier.fillMaxWidth()) {
        SectionTitle(if (moduleId == null) "Conductor log" else "Conductor log of this module")
        when {
            load is Load.Loading -> Text("Reading the shift log on tG…", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
            load is Load.Err -> Text("Couldn't read the log: ${load.error.message}", Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
            result!!.isFailure -> Text(
                "Couldn't read the log over SSH: ${result.exceptionOrNull()?.message}",
                Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
            )
            else -> {
                val events = result.getOrThrow().filter { e ->
                    val t = e.timestamp
                    (t != null && t >= start.minusSeconds(60) && t <= end.plusSeconds(180) || e.shot == manifest.number) &&
                        (moduleId == null || e.module == moduleId || e.detail("module") == moduleId)
                }
                if (events.isEmpty()) Text("No events in this discharge's time window.", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
                val shown = if (all) events else events.take(15)
                shown.forEach { EventRow(it) }
                if (events.size > shown.size) {
                    Text(
                        "Show all ${events.size} events", color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { all = true }.padding(16.dp),
                    )
                }
            }
        }
    }
}
