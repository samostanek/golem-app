package app.golem.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.runtime.collectAsState
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.golem.BuildConfig
import app.golem.data.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onAddWidget: (() -> Unit)?, nav: Nav) {
    val context = LocalContext.current
    val graph = remember { AppGraph.get(context) }
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    val used = rememberLoad("cache", refresh) { withContext(Dispatchers.IO) { graph.cacheBytes() } }
    Scaffold(topBar = { TopAppBar(title = { Text("Settings") }) }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {
            SectionTitle("Live monitor")
            val form by remember { graph.sshSettings.form }.collectAsState(initial = null)
            ListItem(
                headlineContent = { Text("SSH to tG") },
                supportingContent = {
                    Text(
                        form?.let { f -> if (f.toConfig() != null) "${f.user}@${f.host}" + (if (f.useJump) " via ${f.jumpHost}" else "") else "Not set up: the live monitor uses the public shift page" } ?: "…",
                    )
                },
                leadingContent = { Icon(Icons.Filled.Terminal, null) },
                modifier = Modifier.clickable(onClick = nav.sshSettings),
            )
            NotificationSettings()
            SectionTitle("Data use")
            val mobile by graph.dataPolicy.mobileDataAllowed.collectAsState()
            val metered by graph.dataPolicy.metered.collectAsState()
            Toggle(
                "Use mobile data",
                (if (mobile) "The app goes online on any network. " else "Off: on mobile data the app shows only what it has cached; " +
                    "the live monitor, notifications and the widget pause until Wi-Fi. ") +
                    if (metered) "Now on mobile data (or a metered network)." else "Now on Wi-Fi or offline.",
                mobile,
            ) { v ->
                scope.launch {
                    graph.dataPolicy.setMobileDataAllowed(v)
                    app.golem.widget.RefreshWorker.schedulePeriodic(context, wifiOnly = !v)
                }
            }
            SectionTitle("Offline cache")
            ListItem(
                headlineContent = { Text("Cached shot data") },
                supportingContent = {
                    Text(
                        ((used as? Load.Ok)?.value?.let(::humanSize) ?: "…") + " of ${humanSize(AppGraph.HTTP_CACHE_BYTES)}. " +
                            "Shots, logs, plots and figures you opened stay readable offline; the oldest are dropped first.",
                    )
                },
                leadingContent = { Icon(Icons.Filled.Storage, null) },
            )
            ListItem(
                headlineContent = { Text("Clear cache") },
                leadingContent = { Icon(Icons.Filled.DeleteSweep, null) },
                modifier = Modifier.clickable {
                    scope.launch {
                        withContext(Dispatchers.IO) { graph.clearCache() }
                        refresh++
                    }
                },
            )
            if (onAddWidget != null) {
                SectionTitle("Widget")
                ListItem(
                    headlineContent = { Text("Add widget to home screen") },
                    supportingContent = { Text("Latest shot with status, values and the Ip / U_loop plot") },
                    leadingContent = { Icon(Icons.Outlined.Widgets, null) },
                    modifier = Modifier.clickable(onClick = onAddWidget),
                )
            }
            SectionTitle("About")
            ListItem(
                headlineContent = { Text("GOLEM ${BuildConfig.VERSION_NAME}") },
                supportingContent = { Text("Data from golem.fjfi.cvut.cz/shotdir. Read-only: the app never changes anything on GOLEM.") },
                leadingContent = { Icon(Icons.Filled.Info, null) },
            )
        }
    }
}
