package app.golem.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import app.golem.data.AppGraph
import kotlinx.coroutines.launch
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.golem.core.DischargeManifest
import app.golem.core.GolemApi
import app.golem.core.ModuleInfo
import app.golem.core.ModuleStatus
import app.golem.core.Shot
import app.golem.data.ShotRepository
import app.golem.plot.PlotLine
import app.golem.plot.TracePlot
import java.time.Duration

/** Everything the shot page needs, loaded together. */
class ShotPage(val shot: Shot, val manifest: DischargeManifest?, val modules: List<ModuleInfo>) {
    val setup: app.golem.core.MachineSetup? by lazy { manifest?.let(app.golem.core.MachineSetupReader::read)?.takeIf { !it.isEmpty } }
}

suspend fun loadShotPage(repo: ShotRepository, n: Int, refresh: Boolean): ShotPage =
    ShotPage(repo.shot(n, refresh), repo.manifest(n), repo.modules(n, refresh))

/** One shot: top bar with previous/next, and the shared [ShotContent]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShotScreen(n: Int, repo: ShotRepository, nav: Nav) {
    var refresh by remember { mutableIntStateOf(0) }
    val page = rememberLoad(n, refresh) { loadShotPage(repo, n, refresh > 0) }
    val context = LocalContext.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("#$n") },
                navigationIcon = { IconButton(onClick = nav.back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { nav.replaceShot(n - 1) }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous shot") }
                    IconButton(onClick = { nav.replaceShot(n + 1) }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next shot") }
                    IconButton(onClick = { openInBrowser(context, GolemApi.shotPageUrl(n)) }) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, "Open shot page on the website")
                    }
                },
            )
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = page.isRefreshing,
            onRefresh = { refresh++ },
            modifier = Modifier.padding(padding).clipToBounds(), // hide the resting spinner under the top bar
        ) {
            FullScreenLoaded(page, onRetry = { refresh++ }) {
                ShotContent((page as Load.Ok).value, repo, nav)
            }
        }
    }
}

@Composable
/** [brief]: the Latest screen's short summary (plasma, field, gas; no timing or bank values). */
fun ShotContent(page: ShotPage, repo: ShotRepository, nav: Nav, brief: Boolean = false, header: LazyListScope.() -> Unit = {}) {
    val n = page.shot.number
    LazyColumn(Modifier.fillMaxWidth()) {
        header()
        item { SummaryCard(page.shot, brief) }
        item { ShotPlotCard(page.shot, repo) { nav.plot(listOf("Ip", "U_loop").map { "$n/Diagnostics/BasicDiagnostics/Results/$it.csv" }) } }
        page.manifest?.let { m -> item { ConductorCard(m) } }
        page.setup?.let { setup -> item(key = "machine-setup") { MachineSetupCard(setup) { id -> nav.module(n, id) } } }
        page.modules.groupBy { it.category }.forEach { (category, modules) ->
            item(key = "cat-$category") { SectionTitle(category) }
            items(modules, key = { it.id }) { m -> ModuleRow(m) { nav.module(n, m.id) } }
        }
        page.manifest?.let { m -> item(key = "conductor-log") { ConductorLog(m) } }
        item { SectionTitle("Files") }
        item {
            ListItem(
                headlineContent = { Text("Shot folder") },
                supportingContent = { Text("Everything published for #$n, including Devices, Operation and Production") },
                leadingContent = { Icon(Icons.Filled.Folder, null) },
                modifier = Modifier.clickable { nav.folder("$n/") },
            )
        }
        item { Spacer(Modifier.padding(bottom = 24.dp)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SummaryCard(shot: Shot, brief: Boolean = false) {
    val context = LocalContext.current
    val favourites = remember { AppGraph.get(context).favourites }
    val starred by remember { favourites.shots }.collectAsState(initial = emptySet())
    val scope = rememberCoroutineScope()
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("#${shot.number}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(12.dp))
                StatusBadge(shot.status)
                Spacer(Modifier.weight(1f))
                val on = shot.number in starred
                IconButton(onClick = { scope.launch { favourites.toggle(shot.number) } }) {
                    Icon(
                        if (on) Icons.Filled.Star else Icons.Outlined.StarBorder,
                        if (on) "Remove from favourites" else "Add to favourites",
                        tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            shot.timeMillis?.let {
                Text(
                    "${relativeTime(it)} · ${absoluteTime(it)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            shot.comment?.let { Text(it, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 8.dp)) }
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for ((label, value) in shotMetrics(shot).let { if (brief) it.take(BRIEF_METRICS) else it }) Metric(label, value)
            }
        }
    }
}

/** Ip max, Plasma, Bt, U_loop, ne, Gas: the first two rows of [shotMetrics]. */
private const val BRIEF_METRICS = 6

fun shotMetrics(s: Shot): List<Pair<String, String>> = listOf(
    "Ip max" to fmt(s.ipMaxKA, 2, "kA"),
    "Plasma" to fmt(s.durationMs, 1, "ms"),
    "Bt" to fmt(s.btT, 3, "T"),
    "U_loop" to fmt(s.uLoopV, 1, "V"),
    "ne" to (s.neMean?.let { String.format(java.util.Locale.getDefault(), "%.1fe18 m⁻³", it / 1e18) } ?: "—"),
    "Gas" to listOfNotNull(s.gas, s.pressureMPa?.let { fmt(it, 1, "mPa") }).joinToString(" ").ifEmpty { "—" },
    "Span" to span(s.tStartMs, s.tEndMs),
    "Flat-top" to span(s.flatStartMs, s.flatEndMs),
    "U_Bt" to fmt(s.uBtV, 0, "V"),
    "U_CD" to fmt(s.uCdV, 0, "V"),
    "t_Bt" to fmt(s.tBtUs, 0, "µs"),
    "t_CD" to fmt(s.tCdUs, 0, "µs"),
)

private fun span(a: Double?, b: Double?): String =
    if (a == null || b == null) "—" else "${fmt(a, if (a < 10) 1 else 0)}–${fmt(b, if (b < 10) 1 else 0)} ms"

@Composable
private fun Metric(label: String, value: String) {
    Column(Modifier.width(96.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ShotPlotCard(shot: Shot, repo: ShotRepository, onOpen: () -> Unit) {
    val traces = rememberLoad(shot.number) {
        repo.trace(shot.number, "Ip", shot.tStartMs, shot.tEndMs) to repo.trace(shot.number, "U_loop", shot.tStartMs, shot.tEndMs)
    }
    val (ip, ul) = (traces as? Load.Ok)?.value ?: return
    if (ip == null || ip.size < 2) return
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).clickable(onClick = onOpen)) {
        TracePlot(
            lines = listOfNotNull(
                PlotLine("Ip", ip, MaterialTheme.colorScheme.primary, fill = true, strokeDp = 2f),
                ul?.let { PlotLine("U_loop", it, MaterialTheme.colorScheme.tertiary, strokeDp = 1.25f) },
            ),
            markStart = shot.tStartMs,
            markEnd = shot.tEndMs,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun ConductorCard(m: DischargeManifest) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("Conductor", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 6.dp))
            m.sessionNumber?.let { LabelValue("Session · shift", "$it · ${m.shiftNumber ?: "—"}") }
            (m.setupName ?: m.setupId)?.let { LabelValue("Setup", it) }
            LabelValue("Mode · outcome", "${m.mode ?: "—"} · ${m.outcome ?: "—"}")
            val started = m.startedAt
            val completed = m.completedAt
            if (started != null) {
                val dur = completed?.let { Duration.between(started, it) }
                LabelValue("Ran", clockTime(started) + (completed?.let { "–${clockTime(it)}" } ?: "") +
                    (dur?.let { " (${it.toMinutes()} min ${it.seconds % 60} s)" } ?: ""))
            }
            m.codeCommit?.let { LabelValue("Code", it.take(10) + if (m.codeDirty == true) " (dirty)" else "") }
        }
    }
}

@Composable
fun ModuleRow(m: ModuleInfo, onClick: () -> Unit) {
    val errors = m.errors
    val subtitle = when {
        errors.isNotEmpty() -> errors.first()
        !m.isConductor -> "analysis only"
        m.phases.isNotEmpty() -> m.phases.joinToString(" › ") { it.name.replace('_', ' ') }
        else -> m.id
    }
    ListItem(
        headlineContent = { Text(m.name) },
        supportingContent = {
            Text(
                subtitle, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (m.status == ModuleStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leadingContent = { ModuleStatusIcon(m.status) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}
