package app.golem.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.golem.core.DischargeManifest
import app.golem.core.EvidenceSeries
import app.golem.core.ErrorRules
import app.golem.core.FileKind
import app.golem.core.ModuleContents
import app.golem.core.ModuleInfo
import app.golem.core.ModuleStatus
import app.golem.core.Phase
import app.golem.core.RemoteFile
import app.golem.data.ShotRepository
import app.golem.modules.ModuleContext
import app.golem.modules.ModuleHandler
import app.golem.modules.ModuleHandlers
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Generic page for any module: works for modules the app has never heard of, using only
 * Conductor's record and the module's analysis folder.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModuleScreen(n: Int, id: String, repo: ShotRepository, nav: Nav) {
    var refresh by remember { mutableStateOf(0) }
    val module = rememberLoad(n to id, refresh) { repo.module(n, id) ?: error("Module $id not found in #$n") }
    val title = (module as? Load.Ok)?.value?.name ?: id
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = nav.back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            FullScreenLoaded(module, onRetry = { refresh++ }) {
                val m = (module as Load.Ok).value
                val contents = rememberLoad(m.id) { repo.contents(m) }
                val stderr = (contents as? Load.Ok)?.value?.logs?.firstOrNull { it.name.contains("stderr") }
                val traceback = rememberLoad(stderr?.path) {
                    stderr?.takeIf { (it.sizeBytes ?: 1) > 0 }?.let { repo.api.text(it.path)?.let(ErrorRules::hasTraceback) } ?: false
                }
                val handler = remember(m.id) { ModuleHandlers.forModule(m) }
                // Series a custom handler already plots aren't plotted again below.
                val shown = remember(m.id, contents is Load.Ok) { if (contents is Load.Ok) handler?.shownSeries(m).orEmpty() else emptySet() }
                val series = remember(m.id, shown) { EvidenceSeries.find(m.phases, m.parameters).filter { it.id !in shown } }
                val recorded = series.filter { !it.isWaveform }
                val waveforms = series.filter { it.isWaveform }
                val shot = rememberLoad(n) { repo.shot(n) }
                val plasma = (shot as? Load.Ok)?.value.let { it?.tStartMs to it?.tEndMs }
                // Screenshots Conductor saved (scopes, displays) join the analysis figures.
                val conductorImages = m.conductorFiles.filter { it.kind == FileKind.IMAGE }
                LazyColumn(Modifier.fillMaxWidth()) {
                    item { HeaderCard(n, m, (traceback as? Load.Ok)?.value == true) }
                    if (handler != null && contents is Load.Ok) item(key = "custom") {
                        handler.Cards(ModuleContext(n, m, contents.value, repo, nav))
                    }
                    if (recorded.isNotEmpty()) {
                        item { SectionTitle("Recorded by Conductor") }
                        items(recorded.filter { it.isTopLevel }, key = { "series-" + it.id }) { set ->
                            SeriesCard(set, { nav.series(n, m.id, set.id) }, if (set.timeUnit == "ms") plasma else null to null)
                        }
                        // Nested records (e.g. one per disconnect) as compact rows.
                        items(recorded.filter { !it.isTopLevel }, key = { "series-" + it.id }) { set ->
                            ListItem(
                                headlineContent = { Text(set.title) },
                                supportingContent = {
                                    Text("${set.mainColumns.first().samples.size} points · " + set.columns.joinToString { it.name + (it.unit?.let { u -> " [$u]" } ?: "") })
                                },
                                leadingContent = { Icon(Icons.AutoMirrored.Filled.ShowChart, null) },
                                modifier = Modifier.clickable { nav.series(n, m.id, set.id) },
                            )
                        }
                    }
                    if (m.parameters.isNotEmpty()) {
                        item { SectionTitle("Requested settings") }
                        items(m.parameters) { (k, v) ->
                            val q = m.quantity(k)
                            val points = EvidenceSeries.parseWaveform(v)?.size
                            val value = when {
                                points == null -> v + (q?.displayUnit?.let { " $it" } ?: "")
                                "wave:$k" in shown -> "$points set points, plotted above"
                                else -> "$points set points, plotted below"
                            }
                            if (q?.description != null) DescribedRow(k, value, q.description) else QuantityRow(k, value)
                        }
                    }
                    if (waveforms.isNotEmpty()) {
                        item { SectionTitle("Programmed waveforms") }
                        items(waveforms, key = { "series-" + it.id }) { set ->
                            SeriesCard(set, { nav.series(n, m.id, set.id) }, plasma)
                        }
                    }
                    when (contents) {
                        is Load.Ok -> contentsSection(contents.value, nav, handler, conductorImages)
                        Load.Loading -> if (m.analysisDir != null) item { Loaded(contents) {} }
                        is Load.Err -> item { Loaded(contents) {} }
                    }
                    if (m.phases.isNotEmpty()) {
                        item { SectionTitle("Conductor steps") }
                        items(m.phases, key = { "phase-${it.name}" }) { PhaseRow(it) }
                    }
                    if (contents !is Load.Ok && conductorImages.isNotEmpty()) figures(conductorImages, nav)
                    val files = m.conductorFiles - conductorImages.toSet()
                    if (files.isNotEmpty()) {
                        item { SectionTitle("Conductor files") }
                        items(files, key = { "cf-" + it.path }) { FileRow(it, nav) }
                    }
                    val measured = m.quantities.filter { it.section == "discharge" }
                    if (measured.isNotEmpty()) {
                        item { SectionTitle("Measured quantities") }
                        items(measured, key = { "q-" + it.name }) { q ->
                            DescribedRow(q.name, q.displayUnit, q.description)
                        }
                    }
                    if (m.roles.isNotEmpty()) {
                        item { SectionTitle("Devices") }
                        items(m.roles, key = { "r-" + it.role }) { r ->
                            QuantityRow(
                                r.role.removePrefix(m.id + "."),
                                listOfNotNull(r.device?.substringAfterLast('/'), r.access, if (r.bound == false) "unbound" else null).joinToString(" · "),
                            )
                        }
                    }
                    if (m.isConductor) item(key = "module-log") {
                        val manifest = rememberLoad(n) { repo.manifest(n) }
                        (manifest as? Load.Ok)?.value?.let { ConductorLog(it, m.id) }
                    }
                    m.analysisDir?.let { dir ->
                        item { SectionTitle("Folder") }
                        item {
                            ListItem(
                                headlineContent = { Text(dir.substringAfter('/')) },
                                supportingContent = { Text("Browse everything in the analysis folder") },
                                leadingContent = { Icon(Icons.Filled.Folder, null) },
                                modifier = Modifier.clickable { nav.folder(dir) },
                            )
                        }
                    }
                    item { Spacer(Modifier.padding(bottom = 32.dp)) }
                }
            }
        }
    }
}

@Composable
private fun HeaderCard(n: Int, m: ModuleInfo, traceback: Boolean) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ModuleStatusIcon(m.status)
                Spacer(Modifier.width(8.dp))
                Text(moduleStatusLabel(m.status), style = MaterialTheme.typography.titleSmall, color = moduleStatusColor(m.status))
            }
            Text(
                if (m.isConductor) m.id else "Analysis folder without a Conductor module",
                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
            )
            LabelValue("Shot · category", "#$n · ${m.category}")
            m.variant?.let { LabelValue("Variant", it) }
            if (!m.participating) LabelValue("Participating", "no")
        }
    }
    val errors = m.errors + if (traceback) listOf("analysis: Python traceback in jup-nb_stderr.log") else emptyList()
    if (errors.isNotEmpty()) {
        Card(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        ) {
            Column(Modifier.padding(16.dp)) {
                Text("Errors", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onErrorContainer)
                errors.forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

private fun LazyListScope.contentsSection(c: ModuleContents, nav: Nav, handler: ModuleHandler?, extraImages: List<RemoteFile>) {
    if (c.results.isNotEmpty()) {
        item { SectionTitle("Results") }
        items(c.results, key = { "res-" + it.file.path }) { r ->
            val unit = handler?.resultUnit(r.name) ?: r.quantity?.displayUnit
            val value = r.value + (unit?.let { " $it" } ?: "")
            r.quantity?.description?.let { DescribedRow(r.name, value, it) } ?: QuantityRow(r.name, value)
        }
    }
    figures(extraImages + c.images, nav)
    fun group(title: String, files: List<RemoteFile>) {
        if (files.isEmpty()) return
        item { SectionTitle(title) }
        items(files, key = { title + it.path }) { FileRow(it, nav) }
    }
    group("Signals", c.signals)
    group("Logs", c.logs)
    group("Reports and documents", c.reports)
    group("Notebooks", c.notebooks)
    group("Other files", c.other)
    group("Subfolders", c.folders)
}

/** A row of image thumbnails; tapping one opens the image viewer. */
private fun LazyListScope.figures(images: List<RemoteFile>, nav: Nav) {
    if (images.isEmpty()) return
    item { SectionTitle("Figures") }
    item(key = "figures") {
        LazyRow(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(images, key = { "img-" + it.path }) { f ->
                Column(Modifier.width(140.dp).clickable { nav.file(f) }) {
                    AsyncImage(
                        model = f.url, contentDescription = f.name, contentScale = ContentScale.Fit,
                        modifier = Modifier.size(140.dp, 105.dp).background(Color.White, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp)),
                    )
                    Text(f.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * A named value with a description: name and value on the first line, the description below
 * across the full width (descriptions run to several sentences).
 */
@Composable
private fun DescribedRow(name: String, value: String?, description: String?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Text(name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            if (!value.isNullOrBlank()) {
                Spacer(Modifier.width(12.dp))
                Text(
                    value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                    textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.widthIn(max = 220.dp),
                )
            }
        }
        if (!description.isNullOrBlank()) Text(
            description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun QuantityRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.6f))
        Spacer(Modifier.width(12.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.weight(0.4f))
    }
}

@Composable
private fun PhaseRow(p: Phase) {
    var open by rememberSaveable(p.name) { mutableStateOf(p.status == ModuleStatus.FAILED) }
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ModuleStatusIcon(p.status)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(p.name.replace('_', ' '), style = MaterialTheme.typography.bodyLarge)
                Text(
                    listOfNotNull(p.outcome?.replace('_', ' '), p.observedAt?.let(::clockTime)).joinToString(" · ").ifEmpty { "—" },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (open) "Hide details" else "Show details")
        }
        p.errors.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 30.dp, top = 4.dp)) }
        AnimatedVisibility(open) {
            Column(Modifier.padding(start = 30.dp, top = 6.dp)) {
                jsonLines(p.fields).forEach { (k, v) ->
                    Text(
                        "$k: $v", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                        maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 1.dp),
                    )
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
}

/** Flattens a step record to "a.b: value" lines; long arrays are summarised. */
private fun jsonLines(o: JsonObject, prefix: String = "", depth: Int = 0): List<Pair<String, String>> =
    o.entries.filter { it.key !in setOf("module", "variant", "outcome", "observed_at") || depth > 0 }.flatMap { (k, v) ->
        val key = prefix + k
        when {
            v is JsonObject && depth < 2 && v.isNotEmpty() -> jsonLines(v, "$key.", depth + 1)
            v is JsonArray && v.size > 6 -> listOf(key to "[${v.size} values]")
            else -> listOf(key to DischargeManifest.display(v as JsonElement))
        }
    }

private fun iconFor(kind: FileKind): ImageVector = when (kind) {
    FileKind.DIRECTORY -> Icons.Filled.Folder
    FileKind.CSV -> Icons.AutoMirrored.Filled.ShowChart
    FileKind.LOG -> Icons.Filled.Terminal
    FileKind.HTML -> Icons.Filled.Language
    FileKind.NOTEBOOK -> Icons.Filled.Code
    FileKind.IMAGE -> Icons.Filled.Image
    FileKind.PDF -> Icons.Filled.PictureAsPdf
    FileKind.VIDEO -> Icons.Filled.Movie
    FileKind.TEXT, FileKind.JSON, FileKind.SCALAR -> Icons.AutoMirrored.Filled.Article
    FileKind.BINARY -> Icons.Filled.InsertDriveFile
}

@Composable
fun FileRow(f: RemoteFile, nav: Nav, supporting: String? = null) {
    ListItem(
        headlineContent = { Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = (supporting ?: humanSize(f.sizeBytes).takeIf { it.isNotEmpty() })?.let { { Text(it) } },
        leadingContent = { Icon(iconFor(f.kind), null) },
        modifier = Modifier.clickable { nav.file(f) },
    )
}
