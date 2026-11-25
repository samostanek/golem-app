package app.golem.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.golem.core.MachineSetup
import app.golem.core.MachineSetupReader
import app.golem.core.SetupItem
import app.golem.core.TriggerLine
import java.util.Locale

/**
 * What the machine was asked for and what it reached: bank voltages, gas, stabilization and
 * the trigger sequence. Each line expands to details and links to its module page.
 */
@Composable
fun MachineSetupCard(setup: MachineSetup, onModule: (String) -> Unit) {
    if (setup.isEmpty) return
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(vertical = 12.dp)) {
            Text("Machine setup", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(horizontal = 16.dp))
            Text(
                "requested → reached",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            )
            setup.items.forEach { SetupRow(it, onModule) }
            if (setup.trigger.isNotEmpty()) TriggerRow(setup, onModule)
        }
    }
}

@Composable
private fun SetupRow(item: SetupItem, onModule: (String) -> Unit) {
    var open by rememberSaveable(item.moduleId) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ModuleStatusIcon(item.status)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.bodyMedium)
                Text(item.headline, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (open) "Hide details" else "Show details")
        }
        AnimatedVisibility(open) { Details(item.details) { onModule(item.moduleId) } }
    }
    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
}

@Composable
private fun Details(details: List<Pair<String, String>>, onOpen: () -> Unit) {
    Column(Modifier.padding(start = 30.dp, top = 4.dp)) {
        details.forEach { (k, v) -> LabelValue(k, v) }
        TextButton(onClick = onOpen, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) { Text("Open module page") }
    }
}

@Composable
private fun TriggerRow(setup: MachineSetup, onModule: (String) -> Unit) {
    var open by rememberSaveable("trigger") { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            setup.triggerStatus?.let { ModuleStatusIcon(it) }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Trigger sequence", style = MaterialTheme.typography.bodyMedium)
                Text(
                    setup.trigger.joinToString(" · ") { "${it.name} ${time(it.delayUs)}" },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (open) "Hide details" else "Show details")
        }
        TriggerTimeline(setup.trigger, Modifier.padding(start = 30.dp, top = 6.dp))
        AnimatedVisibility(open) {
            Details(setup.trigger.map { "${it.name} delay · length" to "${time(it.delayUs)} · ${it.durationUs?.let(::time) ?: "—"}" }) {
                onModule(MachineSetupReader.TRIGGER)
            }
        }
    }
}

/** Trigger delays on a time line from 0, labels alternating above and below so close ones don't overlap. */
@Composable
private fun TriggerTimeline(lines: List<TriggerLine>, modifier: Modifier = Modifier) {
    val tm = rememberTextMeasurer()
    val color = MaterialTheme.colorScheme.primary
    val axis = MaterialTheme.colorScheme.outline
    val style = TextStyle(fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val end = (lines.maxOf { it.delayUs } * 1.25).coerceAtLeast(1.0)
    Canvas(modifier.fillMaxWidth().height(44.dp)) {
        val y = size.height / 2
        val pad = 6.dp.toPx()
        fun x(us: Double) = pad + (us / end * (size.width - 2 * pad)).toFloat()
        drawLine(axis, Offset(pad, y), Offset(size.width - pad, y), 1.dp.toPx())
        lines.forEachIndexed { i, l ->
            val px = x(l.delayUs)
            drawLine(color, Offset(px, y - 5.dp.toPx()), Offset(px, y + 5.dp.toPx()), 2.dp.toPx())
            val label = tm.measure(l.name, style)
            val lx = (px - label.size.width / 2f).coerceIn(0f, size.width - label.size.width)
            val ly = if (i % 2 == 0) y - 7.dp.toPx() - label.size.height else y + 7.dp.toPx()
            drawText(label, topLeft = Offset(lx, ly))
        }
    }
}

private fun time(us: Double): String = when {
    us == 0.0 -> "0"
    kotlin.math.abs(us) >= 1000 -> String.format(Locale.ROOT, "%.1f ms", us / 1000).replace(".0 ms", " ms")
    else -> String.format(Locale.ROOT, "%.0f µs", us)
}
