package app.golem.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.golem.core.GolemApi
import app.golem.core.RemoteFile
import app.golem.core.stripAnsi
import app.golem.data.ShotRepository
import app.golem.plot.PlotLine
import app.golem.plot.TracePlot

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileScaffold(title: String, url: String, nav: Nav, actions: @Composable () -> Unit = {}, content: @Composable (Modifier) -> Unit) {
    val context = LocalContext.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = nav.back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    actions()
                    IconButton(onClick = { openInBrowser(context, url) }) { Icon(Icons.AutoMirrored.Filled.OpenInNew, "Open in browser") }
                },
            )
        },
    ) { padding -> content(Modifier.padding(padding)) }
}

/** Any listable folder of the shot server. */
@Composable
fun FolderScreen(dir: String, repo: ShotRepository, nav: Nav) {
    var refresh by remember { mutableIntStateOf(0) }
    val entries = rememberLoad(dir, refresh) { repo.listing(dir) ?: error("This folder can't be listed") }
    FileScaffold(dir.trimEnd('/'), GolemApi.BASE + dir, nav) { mod ->
        Column(mod) {
            FullScreenLoaded(entries, onRetry = { refresh++ }) {
                val list = (entries as Load.Ok).value.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
                LazyColumn(Modifier.fillMaxSize()) {
                    items(list, key = { it.name }) { e ->
                        val f = RemoteFile(e.name, dir + e.name + if (e.isDir) "/" else "", e.sizeBytes, e.kind)
                        FileRow(f, nav, supporting = listOfNotNull(humanSize(e.sizeBytes).ifEmpty { null }, e.modified).joinToString(" · ").ifEmpty { null })
                    }
                }
            }
        }
    }
}

/** Plain-text viewer for logs, scalars, JSON, scripts. Shows the first [TEXT_LIMIT] bytes. */
@Composable
fun TextScreen(path: String, repo: ShotRepository, nav: Nav) {
    var wrap by rememberSaveable { mutableStateOf(true) }
    val text = rememberLoad(path) {
        val resp = repo.api.text(path, "bytes=0-${TEXT_LIMIT - 1}") ?: error("File not found")
        stripAnsi(resp)
    }
    FileScaffold(path.substringAfterLast('/'), GolemApi.BASE + path, nav, actions = {
        IconButton(onClick = { wrap = !wrap }) { Icon(Icons.AutoMirrored.Filled.WrapText, if (wrap) "Don't wrap lines" else "Wrap lines") }
    }) { mod ->
        Column(mod) {
            FullScreenLoaded(text) {
                val body = (text as Load.Ok).value
                val scroll = Modifier.verticalScroll(rememberScrollState()).let { if (wrap) it else it.horizontalScroll(rememberScrollState()) }
                SelectionContainer(Modifier.fillMaxSize().then(scroll)) {
                    Column(Modifier.padding(12.dp)) {
                        if (body.isEmpty()) Text("(empty file)", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(body, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp, softWrap = wrap)
                        if (body.length >= TEXT_LIMIT - 1) {
                            Text("… showing the first ${TEXT_LIMIT / 1024} kB", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                        }
                    }
                }
            }
        }
    }
}

private const val TEXT_LIMIT = 512 * 1024

/** Overview plot of a "t, value" CSV (the whole record). Interactive zoom comes in M2. */
@Composable
fun SignalScreen(path: String, repo: ShotRepository, nav: Nav) {
    val samples = rememberLoad(path) { repo.sample(path) }
    FileScaffold(path.substringAfterLast('/'), GolemApi.BASE + path, nav) { mod ->
        Column(mod.fillMaxSize()) {
            FullScreenLoaded(samples) {
                val s = (samples as Load.Ok).value
                if (s == null || s.size < 2) {
                    Text("No plottable \"time, value\" rows in this file.", modifier = Modifier.padding(16.dp))
                } else {
                    Card(Modifier.fillMaxWidth().padding(16.dp)) {
                        TracePlot(
                            listOf(PlotLine(path.substringAfterLast('/').removeSuffix(".csv"), s, MaterialTheme.colorScheme.primary, strokeDp = 1.5f)),
                            height = 260.dp,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                    Text(
                        "${s.size} samples across the record, read with HTTP range requests.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
        }
    }
}
