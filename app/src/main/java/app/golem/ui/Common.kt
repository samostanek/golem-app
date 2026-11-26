package app.golem.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.text.format.DateUtils
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.golem.core.ModuleStatus
import app.golem.core.ShotStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

@Composable
fun GolemTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

/** Result of an async load. */
sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    /** [refreshing]: a reload is under way while [value] stays shown. */
    data class Ok<T>(val value: T, val refreshing: Boolean = false) : Load<T>
    data class Err(val error: Throwable) : Load<Nothing>
}

/**
 * Runs [block] for [key] and exposes its result. A new [key] starts from a spinner; bumping
 * [refresh] reloads while the previous value stays visible.
 */
@Composable
fun <T> rememberLoad(key: Any?, refresh: Int = 0, block: suspend () -> T): Load<T> {
    var state by remember(key) { mutableStateOf<Load<T>>(Load.Loading) }
    LaunchedEffect(key, refresh) {
        when (val s = state) {
            is Load.Err -> state = Load.Loading
            is Load.Ok -> if (refresh > 0) state = s.copy(refreshing = true)
            Load.Loading -> {}
        }
        state = try {
            Load.Ok(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Load.Err(e)
        }
    }
    return state
}

/** Shows a spinner, an error with retry, or [content]. */
@Composable
fun <T> Loaded(load: Load<T>, onRetry: (() -> Unit)? = null, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    when (load) {
        is Load.Ok -> content(load.value)
        Load.Loading -> Box(modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        is Load.Err -> Column(modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Couldn't load: ${load.error.message ?: load.error::class.simpleName}", color = MaterialTheme.colorScheme.error)
            if (onRetry != null) Button(onClick = onRetry, modifier = Modifier.padding(top = 8.dp)) { Text("Retry") }
        }
    }
}

/** True while a reload runs with the previous value still shown. */
val Load<*>.isRefreshing: Boolean get() = (this as? Load.Ok<*>)?.refreshing == true

@Composable
fun FullScreenLoaded(load: Load<*>, onRetry: (() -> Unit)? = null, content: @Composable () -> Unit) {
    if (load is Load.Ok<*>) content() else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Loaded(load, onRetry) {}
    }
}

@Composable
fun StatusBadge(status: ShotStatus, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val (bg, fg) = when (status) {
        ShotStatus.PLASMA -> c.primaryContainer to c.onPrimaryContainer
        ShotStatus.NO_PLASMA, ShotStatus.NO_ANALYSIS -> c.secondaryContainer to c.onSecondaryContainer
        ShotStatus.ABORTED -> c.errorContainer to c.onErrorContainer
        ShotStatus.ANALYSING -> c.tertiaryContainer to c.onTertiaryContainer
    }
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(50), modifier = modifier) {
        Text(
            statusLabel(status),
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

fun statusLabel(status: ShotStatus) = when (status) {
    ShotStatus.PLASMA -> "plasma"
    ShotStatus.NO_PLASMA -> "no plasma"
    ShotStatus.ABORTED -> "aborted"
    ShotStatus.ANALYSING -> "analysing…"
    ShotStatus.NO_ANALYSIS -> "no analysis"
}

@Composable
fun moduleStatusColor(status: ModuleStatus): Color = when (status) {
    ModuleStatus.OK -> MaterialTheme.colorScheme.primary
    ModuleStatus.WARNING -> MaterialTheme.colorScheme.tertiary
    ModuleStatus.FAILED -> MaterialTheme.colorScheme.error
    ModuleStatus.UNKNOWN -> MaterialTheme.colorScheme.outline
}

@Composable
fun ModuleStatusIcon(status: ModuleStatus, modifier: Modifier = Modifier) {
    val icon = when (status) {
        ModuleStatus.OK -> Icons.Filled.CheckCircle
        ModuleStatus.WARNING -> Icons.Filled.Warning
        ModuleStatus.FAILED -> Icons.Filled.Error
        ModuleStatus.UNKNOWN -> Icons.Filled.HelpOutline
    }
    Icon(icon, contentDescription = moduleStatusLabel(status), tint = moduleStatusColor(status), modifier = modifier.size(20.dp))
}

fun moduleStatusLabel(status: ModuleStatus) = when (status) {
    ModuleStatus.OK -> "OK"
    ModuleStatus.WARNING -> "warning"
    ModuleStatus.FAILED -> "failed"
    ModuleStatus.UNKNOWN -> "analysis only"
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 6.dp),
    )
}

@Composable
fun Dot(color: Color, modifier: Modifier = Modifier) {
    Surface(color = color, shape = CircleShape, modifier = modifier.size(8.dp)) {}
}

@Composable
fun LabelValue(label: String, value: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.42f))
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(0.58f))
    }
}

private val ABSOLUTE = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm:ss", Locale.getDefault())
private val CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.getDefault())

fun absoluteTime(millis: Long): String = ABSOLUTE.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
fun clockTime(i: Instant): String = CLOCK.format(i.atZone(ZoneId.systemDefault()))
fun relativeTime(millis: Long): String =
    DateUtils.getRelativeTimeSpanString(millis, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

fun fmt(v: Double?, decimals: Int, unit: String = ""): String =
    if (v == null) "—" else String.format(Locale.getDefault(), "%.${decimals}f", v) + if (unit.isEmpty()) "" else " $unit"

fun humanSize(bytes: Long?): String = when {
    bytes == null -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f kB", bytes / 1024.0)
    else -> String.format(Locale.getDefault(), "%.1f MB", bytes / 1024.0 / 1024.0)
}

fun openInBrowser(context: Context, url: String) {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
