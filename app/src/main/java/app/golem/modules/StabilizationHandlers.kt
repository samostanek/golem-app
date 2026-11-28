package app.golem.modules

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.golem.core.DischargeManifest
import app.golem.core.LoadedChannel
import app.golem.core.ModuleInfo
import app.golem.core.Sample
import app.golem.core.StabilizationReader
import app.golem.core.StepOutcome
import app.golem.plot.PlotLine
import app.golem.plot.TracePlot
import app.golem.ui.LabelValue
import app.golem.ui.PlotRef
import app.golem.ui.Load
import app.golem.ui.rememberLoad
import java.util.Locale

/** The record, the shot summary (plasma window) and BasicDiagnostics' Ip (kA) of the shot. */
private class ShotContext(val manifest: DischargeManifest?, val tStart: Double?, val tEnd: Double?, val ipKa: List<Sample>?)

@Composable
private fun rememberShotContext(ctx: ModuleContext): ShotContext? {
    val n = ctx.shot
    val load = rememberLoad("stab-$n") {
        val shot = runCatching { ctx.repo.shot(n) }.getOrNull()
        val ip = runCatching { ctx.repo.trace(n, "Ip", shot?.tStartMs, shot?.tEndMs) }.getOrNull()
        ShotContext(ctx.repo.manifest(n), shot?.tStartMs, shot?.tEndMs, ip)
    }
    return (load as? Load.Ok)?.value
}

@Composable
private fun StabCard(title: String, onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).let { if (onClick != null) it.clickable(onClick = onClick) else it }) {
        Column(Modifier.padding(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 6.dp))
            content()
        }
    }
}

@Composable
private fun ipLine(ctx: ShotContext, scale: Float = 1f, label: String = "Ip"): PlotLine? =
    ctx.ipKa?.let { s -> PlotLine(label, if (scale == 1f) s else s.map { Sample(it.t, it.v * scale) }, MaterialTheme.colorScheme.outline, fill = true, strokeDp = 1f) }

/** BasicDiagnostics' plasma current, for overlaying on the plot page. */
private fun ipCsv(n: Int) = "$n/Diagnostics/BasicDiagnostics/Results/Ip.csv"

private fun steps(list: List<StepOutcome>) = list.joinToString(" → ") { (it.outcome ?: it.step).replace('_', ' ') }

private fun loadedText(l: LoadedChannel) = listOfNotNull(
    l.channel?.let { "channel $it" },
    l.points?.let { "$it points" },
    l.max?.let { "peak ${num(it)} V" },
    l.burstDelayMs?.let { "burst delay ${num(it)} ms" },
).joinToString(" · ")

private fun num(x: Double): String =
    (if (x < 0) "−" else "") + String.format(Locale.ROOT, "%.4g", kotlin.math.abs(x)).let { if ('.' in it && 'e' !in it) it.trimEnd('0').trimEnd('.') else it }

private fun num(x: Float) = num(x.toDouble())

private fun switchText(s: String?) = when (s) { "on" -> "on"; "off" -> "off"; null -> "—"; else -> s }

/** `infrastructure.current_stabilization`: generator waveform (V) to the Kepco supplies. */
object CurrentStabilizationHandler : ModuleHandler {
    override val conductorId = StabilizationReader.CURRENT

    override fun shownSeries(m: ModuleInfo) = setOf("wave:waveform")
    override fun seriesUnit(seriesId: String) = if (seriesId.startsWith("wave:")) "V" else null

    @Composable
    override fun Cards(ctx: ModuleContext) {
        val sc = rememberShotContext(ctx) ?: return
        val cs = sc.manifest?.let(StabilizationReader::current) ?: return
        val on = cs.main == "on"
        StabCard(
            if (on) "Current stabilization on · tap to explore" else "Current stabilization off",
            onClick = cs.waveform?.let {
                {
                    ctx.nav.plot(listOfNotNull(PlotRef.series(ctx.shot, ctx.module.id, "wave:waveform"), sc.ipKa?.let { ipCsv(ctx.shot) }))
                }
            },
        ) {
            cs.waveform?.let { w ->
                TracePlot(
                    listOfNotNull(
                        ipLine(sc, label = "Ip [kA]"),
                        PlotLine("Waveform [V]", w.samples, if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, strokeDp = 2f),
                    ),
                    markStart = sc.tStart, markEnd = sc.tEnd,
                )
                LabelValue("Waveform", "${num(w.min)} to ${num(w.max)} V over ${num(w.setPoints.first().t)}–${num(w.setPoints.last().t)} ms")
            }
            cs.loaded?.let { LabelValue("Generator loaded", loadedText(it)) }
            if (cs.steps.isNotEmpty()) LabelValue("Steps", steps(cs.steps))
        }
    }
}

/** `infrastructure.position_stabilization`: radial and vertical generator waveforms (V). */
object PositionStabilizationHandler : ModuleHandler {
    override val conductorId = StabilizationReader.POSITION

    override fun shownSeries(m: ModuleInfo) = setOf("wave:radial_waveform", "wave:vertical_waveform")
    override fun seriesUnit(seriesId: String) = if (seriesId.startsWith("wave:")) "V" else null

    @Composable
    override fun Cards(ctx: ModuleContext) {
        val sc = rememberShotContext(ctx) ?: return
        val ps = sc.manifest?.let(StabilizationReader::position) ?: return
        val title = if (ps.main == "on") "Position stabilization on · " + ps.axes.joinToString(" · ") { "${it.name} ${switchText(it.switch)}" }
        else "Position stabilization ${switchText(ps.main)}"
        val colors = mapOf("radial" to MaterialTheme.colorScheme.primary, "vertical" to MaterialTheme.colorScheme.tertiary)
        val waveRefs = ps.axes.filter { it.waveform != null }.map { PlotRef.series(ctx.shot, ctx.module.id, "wave:${it.name}_waveform") }
        StabCard(
            if (waveRefs.isNotEmpty()) "$title · tap to explore" else title,
            onClick = if (waveRefs.isEmpty()) null else { { ctx.nav.plot(waveRefs + listOfNotNull(sc.ipKa?.let { ipCsv(ctx.shot) })) } },
        ) {
            val waves = ps.axes.mapNotNull { a ->
                a.waveform?.let { w ->
                    val active = ps.main == "on" && a.switch == "on"
                    PlotLine("${a.name.replaceFirstChar(Char::uppercaseChar)} [V]", w.samples, if (active) colors[a.name] ?: MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant, strokeDp = 2f)
                }
            }
            if (waves.isNotEmpty()) TracePlot(
                listOfNotNull(ipLine(sc, label = "Ip [kA]")) + waves,
                markStart = sc.tStart, markEnd = sc.tEnd,
            )
            ps.axes.forEach { a ->
                val parts = listOfNotNull(
                    switchText(a.switch),
                    a.waveform?.let { "${num(it.min)} to ${num(it.max)} V" },
                    a.loaded?.let(::loadedText),
                    a.sent?.let { "sent $it" },
                )
                LabelValue(a.name.replaceFirstChar(Char::uppercaseChar), parts.joinToString(" · "))
            }
            if (ps.steps.isNotEmpty()) LabelValue("Steps", steps(ps.steps))
        }
    }
}

/** `infrastructure.real_time_pid`: the SignalLab FPGA current loop. */
object RealTimePidHandler : ModuleHandler {
    override val conductorId = StabilizationReader.PID

    // Both scope previews (their other columns are a tap away) and both waveforms.
    override fun shownSeries(m: ModuleInfo) =
        setOf("collecting/samples", "collecting/stabilization_samples", "wave:FPGA_waveform", "wave:waveform_FF")

    // The setpoint is a plasma current; the feed-forward's unit isn't recorded.
    override fun seriesUnit(seriesId: String) = if (seriesId == "wave:FPGA_waveform") "A" else null

    @Composable
    override fun Cards(ctx: ModuleContext) {
        val sc = rememberShotContext(ctx) ?: return
        val pid = sc.manifest?.let(StabilizationReader::pid) ?: return
        val n = ctx.shot
        val id = ctx.module.id
        fun path(file: String?) = file?.let { f -> ctx.module.conductorFiles.firstOrNull { it.name == f }?.path }
        /** Column [csvColumn] of the full-resolution capture, else [key] of the preview in the record. */
        fun signal(capture: app.golem.core.PidCapture, seriesId: String, key: String, csvColumn: String): String? =
            path(capture.file)?.let { PlotRef.csv(it, listOf(csvColumn)) }
                ?: capture.preview?.takeIf { p -> p.columns.any { it.key == key } }?.let { PlotRef.series(n, id, seriesId, listOf(key)) }

        StabCard(pid.mode.label) {
            pid.ki?.let { LabelValue("Ki", num(it)) }
            pid.plateau?.let { (v, a, b) -> LabelValue("Setpoint", "${num(v)} A, ${num(a)}–${num(b)} ms") }
            pid.feedForward?.let { w ->
                LabelValue("Feed-forward", "${num(w.min)} to ${num(w.max)} (DAC counts) · " + when (pid.feedForwardPassed) { true -> "passed"; false -> "not passed"; null -> "—" })
            }
            pid.tracking?.let { t ->
                LabelValue("Tracking", "mean ${num(t.meanErrorA)} A off (${String.format(Locale.ROOT, "%.1f", t.meanErrorPercent)} %), max ${num(t.maxErrorA)} A")
            }
            pid.bitstream?.let { b ->
                val ok = b.matchesBoard != false && b.dirty != true
                Text(
                    "FPGA bitstream " + listOfNotNull(
                        b.version?.let { "v$it" },
                        when (b.matchesBoard) { true -> "matches board"; false -> "differs from the uploaded file"; null -> null },
                        if (b.dirty == true) "dirty build" else null,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (pid.steps.isNotEmpty()) LabelValue("Steps", steps(pid.steps))
        }

        // Plasma current against the setpoint, in A on one scale.
        val rec = pid.signallab.preview?.columns?.firstOrNull { it.key == "ip_reconstructed" }
        val setpoint = pid.setpoint?.takeIf { !it.isFlatZero }
        if (rec != null || setpoint != null) {
            val refs = listOfNotNull(
                signal(pid.signallab, "collecting/samples", "ip_reconstructed", "ip_reconstructed_A"),
                setpoint?.let { PlotRef.series(n, id, "wave:FPGA_waveform") },
                sc.ipKa?.let { ipCsv(n) },
            )
            StabCard("Plasma current vs setpoint · tap to explore", onClick = { ctx.nav.plot(refs) }) {
                TracePlot(
                    listOfNotNull(
                        ipLine(sc, scale = 1000f, label = "Ip (BasicDiagnostics)"),
                        rec?.let { PlotLine("Ip (FPGA)", it.samples, MaterialTheme.colorScheme.primary, strokeDp = 1.5f) },
                        setpoint?.let { PlotLine("Setpoint", it.samples, MaterialTheme.colorScheme.error, strokeDp = 2f) },
                    ),
                    markStart = sc.tStart, markEnd = sc.tEnd, unitLabel = "A", sharedScale = true,
                )
                pid.perVolt["ip_reconstructed"]?.let {
                    Text("FPGA Ip = DAC B × ${num(it)} A/V, baseline before the trigger", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        // What the loop did: DAC A, the amplifier current and the feed-forward.
        val ctrl = pid.signallab.preview?.columns?.firstOrNull { it.key == "signallab_ctrl" }
        val amp = pid.amplifier.preview?.columns?.firstOrNull { it.key == "aetechron_current" }
        if (ctrl != null || amp != null) {
            val refs = listOfNotNull(
                signal(pid.amplifier, "collecting/stabilization_samples", "aetechron_current", "aetechron_current_A"),
                signal(pid.signallab, "collecting/samples", "signallab_ctrl", "signallab_ctrl_v"),
                pid.feedForward?.let { PlotRef.series(n, id, "wave:waveform_FF") },
            )
            StabCard("Actuator · tap to explore", onClick = { ctx.nav.plot(refs) }) {
                TracePlot(
                    listOfNotNull(
                        amp?.let { PlotLine("AE Techron [A]", it.samples, MaterialTheme.colorScheme.tertiary, fill = true, strokeDp = 1.5f) },
                        ctrl?.let { PlotLine("DAC A [V]", it.samples, MaterialTheme.colorScheme.primary, strokeDp = 1.5f) },
                        pid.feedForward?.let { PlotLine("Feed-forward", it.samples, MaterialTheme.colorScheme.error, strokeDp = 1.25f) },
                    ),
                    markStart = sc.tStart, markEnd = sc.tEnd,
                )
                pid.perVolt["aetechron_current"]?.let {
                    Text("AE Techron current = monitor × ${num(it)} A/V", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
