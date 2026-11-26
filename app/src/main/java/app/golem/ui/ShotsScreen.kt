package app.golem.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.size
import app.golem.data.AppGraph
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.golem.core.ShotRow
import app.golem.data.ShotRepository

/** Newest-first list of every shot, grouped by session. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShotsScreen(repo: ShotRepository, nav: Nav) {
    var refresh by remember { mutableIntStateOf(0) }
    var jump by remember { mutableStateOf(false) }
    var onlyFavourites by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val favourites by remember { AppGraph.get(context).favourites.shots }.collectAsState(initial = emptySet())
    val latest = rememberLoad("latest", refresh) { repo.latestNumber() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Shots") },
                actions = {
                    IconButton(onClick = { jump = true }) { Icon(Icons.Filled.Search, "Go to shot number") }
                    IconButton(onClick = { refresh++ }) { Icon(Icons.Filled.Refresh, "Refresh") }
                },
            )
        },
    ) { padding ->
        PullToRefreshBox(isRefreshing = latest.isRefreshing, onRefresh = { refresh++ }, modifier = Modifier.padding(padding).clipToBounds()) {
            FullScreenLoaded(latest, onRetry = { refresh++ }) {
                val top = (latest as Load.Ok).value
                Column {
                    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = !onlyFavourites, onClick = { onlyFavourites = false }, label = { Text("All") })
                        FilterChip(
                            selected = onlyFavourites, onClick = { onlyFavourites = true },
                            label = { Text("Favourites (${favourites.size})") },
                            leadingIcon = { Icon(Icons.Filled.Star, null, Modifier.size(18.dp)) },
                        )
                    }
                    LazyColumn(Modifier.fillMaxSize()) {
                        if (onlyFavourites) {
                            val list = favourites.sortedDescending()
                            if (list.isEmpty()) item {
                                Text(
                                    "No favourites yet. Star a shot on its page to keep it here.",
                                    Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            items(list, key = { "f$it" }) { n -> ShotListItem(n, repo, nav, sessions = false) }
                        } else {
                            // Shot numbers count down from the latest; rows load as they scroll into view.
                            items(count = top, key = { top - it }) { i -> ShotListItem(top - i, repo, nav) }
                        }
                    }
                }
            }
        }
    }
    if (jump) JumpDialog(onDismiss = { jump = false }, onGo = { jump = false; nav.shot(it) })
}

@Composable
private fun ShotListItem(n: Int, repo: ShotRepository, nav: Nav, sessions: Boolean = true) {
    val row = rememberLoad(n) { repo.row(n) }
    // A header starts each session: compare with the newer neighbour (cached, so cheap).
    val newer = rememberLoad(n + 1) { if (sessions) repo.row(n + 1) else null }
    val r = (row as? Load.Ok)?.value
    val newerSession = (newer as? Load.Ok)?.value?.sessionId
    Column {
        if (sessions && r?.sessionId != null && r.sessionId != newerSession && newer is Load.Ok) {
            Text(
                "Session from #${r.sessionId}" + (r.timeMillis?.let { " · " + absoluteTime(it).substringBefore(',') } ?: ""),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 18.dp, bottom = 4.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth().clickable { nav.shot(n) }.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("#$n", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.width(76.dp))
            when (row) {
                is Load.Ok -> if (r == null) Text("not available", color = MaterialTheme.colorScheme.onSurfaceVariant) else RowBody(r)
                Load.Loading -> Spacer(Modifier.height(40.dp))
                is Load.Err -> Text("couldn't load", color = MaterialTheme.colorScheme.error)
            }
        }
        HorizontalDivider(Modifier.padding(start = 16.dp))
    }
}

@Composable
private fun RowBody(r: ShotRow) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusBadge(r.status)
            val values = listOfNotNull(r.ipMaxKA?.let { fmt(it, 2, "kA") }, r.durationMs?.let { fmt(it, 1, "ms") }).joinToString(" · ")
            if (values.isNotEmpty()) Text(values, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.weight(1f))
            r.timeMillis?.let { Text(absoluteTime(it).substringAfter(", ").substringBeforeLast(':'), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        r.comment?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
fun JumpDialog(onDismiss: () -> Unit, onGo: (Int) -> Unit) {
    var text by remember { mutableStateOf("") }
    val n = text.trim().toIntOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Go to shot") },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it.filter(Char::isDigit) }, singleLine = true,
                label = { Text("Shot number") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        },
        confirmButton = { TextButton(onClick = { n?.let(onGo) }, enabled = n != null && n > 0) { Text("Open") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The start screen: the latest shot (live monitoring joins it in M3). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LatestScreen(repo: ShotRepository, nav: Nav) {
    var refresh by remember { mutableIntStateOf(0) }
    val page = rememberLoad("latest", refresh) { loadShotPage(repo, repo.latestNumber(), refresh > 0) }
    val live = rememberLiveState()
    // While the app is open during a session, Android allows starting the background watcher.
    val context = androidx.compose.ui.platform.LocalContext.current
    val sessionOpen = live.sessionOpen || live.shift?.isOpen == true
    androidx.compose.runtime.LaunchedEffect(sessionOpen) {
        if (sessionOpen) app.golem.notify.LiveWatchService.startIfWanted(context, app.golem.notify.Watcher.session(live).first)
    }
    // A newly published shot replaces the one shown.
    val completed = live.events.lastOrNull { it.kind == "discharge_completed" }?.shot
    androidx.compose.runtime.LaunchedEffect(completed) {
        val shown = (page as? Load.Ok)?.value?.shot?.number
        if (completed != null && shown != null && completed > shown) refresh++
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("GOLEM · latest shot") },
                actions = {
                    IconButton(onClick = { refresh++ }) { Icon(Icons.Filled.Refresh, "Refresh") }
                },
            )
        },
    ) { padding ->
        PullToRefreshBox(isRefreshing = page.isRefreshing, onRefresh = { refresh++ }, modifier = Modifier.padding(padding).clipToBounds()) {
            FullScreenLoaded(page, onRetry = { refresh++ }) {
                ShotContent((page as Load.Ok).value, repo, nav, brief = true, header = { item(key = "live") { LiveCard(live, nav.live) } })
            }
        }
    }
}
