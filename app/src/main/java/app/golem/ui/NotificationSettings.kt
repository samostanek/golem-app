package app.golem.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.golem.core.ErrorRule
import app.golem.data.AppGraph
import app.golem.notify.LiveWatchService
import app.golem.notify.Notifier
import app.golem.notify.WatchSettings
import kotlinx.coroutines.launch

/** Settings → Notifications: what to be told about, which errors count, background watching. */
@SuppressLint("BatteryLife")
@Composable
fun NotificationSettings() {
    val context = LocalContext.current
    val prefs = remember { AppGraph.get(context).watchPrefs }
    val s by prefs.settings.collectAsState(initial = WatchSettings())
    val scope = rememberCoroutineScope()
    // Re-read system state (permission, battery exemption) whenever the screen comes back.
    var resumed by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { resumed++; onPauseOrDispose {} }
    val allowed = remember(resumed) { Notifier.canPost(context) }
    val exempt = remember(resumed) {
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { resumed++ }

    fun set(f: (WatchSettings) -> WatchSettings) {
        scope.launch { prefs.update(f) }
        if (!allowed && Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    Column {
        SectionTitle("Notifications")
        if (!allowed) {
            ListItem(
                headlineContent = { Text("Notifications are off for this app") },
                supportingContent = { Text("Tap to allow them.") },
                leadingContent = { Icon(Icons.Filled.NotificationsActive, null, tint = MaterialTheme.colorScheme.error) },
                modifier = Modifier.clickable {
                    if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                },
            )
        }
        Toggle("Session started", "When someone opens a session on GOLEM", s.sessionStarted) { v -> set { it.copy(sessionStarted = v) } }
        Toggle("Every new shot", "Shot number, status, Ip max and the comment", s.newShots) { v -> set { it.copy(newShots = v) } }
        Toggle("Module errors", "About 3 min after a shot, once its analyses are done", s.moduleErrors) { v -> set { it.copy(moduleErrors = v) } }
        if (s.moduleErrors) {
            Text(
                "What counts as an error", style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(start = 72.dp, top = 4.dp),
            )
            ErrorRule.entries.forEach { rule ->
                ListItem(
                    headlineContent = { Text(rule.title) },
                    supportingContent = { Text(rule.description) },
                    leadingContent = {
                        Checkbox(checked = rule in s.errorRules, onCheckedChange = { on ->
                            set { it.copy(errorRules = if (on) it.errorRules + rule else it.errorRules - rule) }
                        })
                    },
                    modifier = Modifier.padding(start = 40.dp),
                )
            }
        }
        Toggle(
            "Watch open sessions in the background",
            "While a shift or session is open, keep following it (ongoing notification) so notifications arrive at once. " +
                "Otherwise the app checks every 15 minutes.",
            s.backgroundWatch,
        ) { v ->
            set { it.copy(backgroundWatch = v) }
            if (!v) LiveWatchService.stop(context)
        }
        if (s.backgroundWatch && !exempt) {
            ListItem(
                headlineContent = { Text("Allow starting in the background") },
                supportingContent = {
                    Text(
                        "Android only lets the 15-minute check start the watcher if the app is exempt from battery optimisation. " +
                            "Without it, watching starts only while you have the app open.",
                    )
                },
                leadingContent = { Icon(Icons.Filled.BatteryAlert, null) },
                modifier = Modifier.clickable {
                    context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
                },
            )
        }
        ListItem(
            headlineContent = { Text("Send a test notification") },
            modifier = Modifier.clickable {
                if (!allowed && Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS) else Notifier.test(context)
            },
        )
    }
    LaunchedEffect(Unit) { Notifier.createChannels(context) }
}

@Composable
internal fun Toggle(title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(description) },
        trailingContent = { Switch(checked = checked, onCheckedChange = onChange) },
        modifier = Modifier.clickable { onChange(!checked) },
    )
}
