package app.golem.modules

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import app.golem.core.ModuleContents
import app.golem.core.ModuleInfo
import app.golem.data.ShotRepository
import app.golem.plot.PlotLine
import app.golem.plot.TracePlot
import app.golem.ui.LabelValue
import app.golem.ui.Load
import app.golem.ui.Nav
import app.golem.ui.rememberLoad
import java.util.Locale

/** What a custom handler gets to work with. */
class ModuleContext(
    val shot: Int,
    val module: ModuleInfo,
    val contents: ModuleContents,
    val repo: ShotRepository,
    val nav: Nav,
)

/**
 * Optional module-specific presentation on top of the generic module page. A module without a
 * handler is still fully browsable; a handler only adds cards and units.
 */
interface ModuleHandler {
    /** Analysis folder name (e.g. "BasicDiagnostics") this handler is for; null if it has none. */
    val folder: String? get() = null
    /** Conductor module id, if the module has one. */
    val conductorId: String? get() = null

    fun matches(m: ModuleInfo): Boolean = (folder != null && m.folder == folder) || (conductorId != null && m.id == conductorId)

    /** Unit of a single-value result such as "Ip_max". */
    fun resultUnit(name: String): String? = null

    /** Unit of a headerless "t, value" CSV such as "Ip.csv". */
    fun signalUnit(file: String): String? = null

    /**
     * Ids of Conductor series ([app.golem.core.SeriesSet.id], e.g. "wave:waveform") that [Cards]
     * already plots; the generic page leaves them out instead of plotting them again.
     */
    fun shownSeries(m: ModuleInfo): Set<String> = emptySet()

    /** Unit of a series column the record gives none for, e.g. a programmed waveform's ("wave:waveform" → "V"). */
    fun seriesUnit(seriesId: String): String? = null

    /** Cards shown above the generic sections. */
    @Composable
    fun Cards(ctx: ModuleContext) {}
}

/** Last folder of the module's analysis directory, e.g. "PlasmaDetection". */
val ModuleInfo.folder: String? get() = analysisDir?.trimEnd('/')?.substringAfterLast('/')

object ModuleHandlers {
    val all: List<ModuleHandler> = listOf(
        BasicDiagnosticsHandler, PlasmaDetectionHandler, InterferometryHandler,
        CurrentStabilizationHandler, PositionStabilizationHandler, RealTimePidHandler,
    )

    fun forModule(m: ModuleInfo): ModuleHandler? = all.firstOrNull { it.matches(m) }

    /** Unit of a signal file from its path, e.g. "55095/Diagnostics/BasicDiagnostics/Results/Ip.csv" → "kA". */
    fun signalUnit(path: String): String? {
        val segments = path.split('/')
        return all.firstOrNull { h -> h.folder?.let { it in segments } == true }?.signalUnit(segments.last())
    }
}

object BasicDiagnosticsHandler : ModuleHandler {
    override val folder = "BasicDiagnostics"
    override val conductorId = "diagnostics.basic_diagnostics"
    private val units = mapOf("Ip" to "kA", "U_loop" to "V", "Bt" to "T")

    override fun resultUnit(name: String) = units[name.substringBeforeLast('_')]
    override fun signalUnit(file: String) = units[file.removeSuffix(".csv")]

    @Composable
    override fun Cards(ctx: ModuleContext) {
        val n = ctx.shot
        val traces = rememberLoad("basic-$n") {
            val s = ctx.repo.shot(n)
            Triple(s, ctx.repo.trace(n, "Ip", s.tStartMs, s.tEndMs), ctx.repo.trace(n, "U_loop", s.tStartMs, s.tEndMs)) to
                ctx.repo.trace(n, "Bt", s.tStartMs, s.tEndMs)
        }
        val (triple, bt) = (traces as? Load.Ok)?.value ?: return
        val (shot, ip, ul) = triple
        if (ip == null) return
        val dir = ctx.module.analysisDir ?: return
        Card(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).clickable {
                ctx.nav.plot(listOf("Ip", "U_loop", "Bt").map { "${dir}Results/$it.csv" })
            },
        ) {
            Column(Modifier.padding(12.dp)) {
                Text("Ip, U_loop and Bt · tap to explore", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 6.dp))
                TracePlot(
                    listOfNotNull(
                        PlotLine("Ip", ip, MaterialTheme.colorScheme.primary, fill = true, strokeDp = 2f),
                        ul?.let { PlotLine("U_loop", it, MaterialTheme.colorScheme.tertiary, strokeDp = 1.25f) },
                        bt?.let { PlotLine("Bt", it, MaterialTheme.colorScheme.error, strokeDp = 1.25f) },
                    ),
                    markStart = shot.tStartMs, markEnd = shot.tEndMs,
                )
            }
        }
    }
}

object PlasmaDetectionHandler : ModuleHandler {
    override val folder = "PlasmaDetection"
    override val conductorId = "analysis.plasma_detection"

    override fun resultUnit(name: String) = if (name.startsWith("t_")) "ms" else null

    @Composable
    override fun Cards(ctx: ModuleContext) {
        val r = ctx.contents.results.associate { it.name to it.value.trim().toDoubleOrNull() }
        val plasma = r["b_plasma"]?.let { it >= 0.5 }
        val start = r["t_plasma_start"]?.takeIf { it >= 0 }
        val end = r["t_plasma_end"]?.takeIf { it >= 0 }
        val qsStart = r["t_plasma_qs_start"]?.takeIf { it >= 0 }
        val qsEnd = r["t_plasma_qs_end"]?.takeIf { it >= 0 }
        Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    when (plasma) { true -> "Plasma detected"; false -> "No plasma"; null -> "Plasma detection" },
                    style = MaterialTheme.typography.titleMedium,
                )
                if (start != null && end != null) {
                    val primary = MaterialTheme.colorScheme.primary
                    val flat = MaterialTheme.colorScheme.tertiary
                    val track = MaterialTheme.colorScheme.outlineVariant
                    val tMax = maxOf(end + 5, 40.0)
                    Canvas(Modifier.fillMaxWidth().height(28.dp).padding(vertical = 8.dp)) {
                        fun x(t: Double) = (t / tMax * size.width).toFloat()
                        val r6 = CornerRadius(6f, 6f)
                        drawRoundRect(track, size = size, cornerRadius = r6)
                        drawRoundRect(primary, Offset(x(start), 0f), Size(x(end) - x(start), size.height), r6)
                        if (qsStart != null && qsEnd != null) drawRoundRect(flat, Offset(x(qsStart), size.height * 0.25f), Size(x(qsEnd) - x(qsStart), size.height * 0.5f), r6)
                    }
                    Text("0 … ${f(tMax, 0)} ms · outer bar: plasma · inner bar: flat-top", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LabelValue("Plasma", "${f(start)} – ${f(end)} ms (${f(end - start)} ms)")
                    if (qsStart != null && qsEnd != null) LabelValue("Flat-top", "${f(qsStart)} – ${f(qsEnd)} ms (${f(qsEnd - qsStart)} ms)")
                }
            }
        }
    }

    private fun f(v: Double, d: Int = 2) = String.format(Locale.getDefault(), "%.${d}f", v)
}

object InterferometryHandler : ModuleHandler {
    override val folder = "Interferometry"
    override val conductorId = "diagnostics.interferometry"

    override fun resultUnit(name: String) = if (name.startsWith("ne_")) "m⁻³" else null
    override fun signalUnit(file: String) = if (file.startsWith("ne_")) "m⁻³" else null

    @Composable
    override fun Cards(ctx: ModuleContext) {
        val csv = ctx.contents.signals.firstOrNull { it.name == "ne_lav.csv" } ?: return
        val r = ctx.contents.results.associate { it.name to it.value.trim().toDoubleOrNull() }
        val samples = rememberLoad(csv.path) {
            val s = ctx.repo.shot(ctx.shot)
            s to ctx.repo.api.sampleCsv(csv.path, s.tStartMs, s.tEndMs)
        }
        val (shot, ne) = (samples as? Load.Ok)?.value ?: return
        Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).clickable { ctx.nav.plot(listOf(csv.path)) }) {
            Column(Modifier.padding(12.dp)) {
                Text("Line-averaged density · tap to explore", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 6.dp))
                r["ne_lav_mean"]?.let { LabelValue("Mean", ne18(it)) }
                r["ne_lav_max"]?.let { LabelValue("Max", ne18(it)) }
                if (ne != null) TracePlot(
                    listOf(PlotLine("ne", ne, MaterialTheme.colorScheme.primary, fill = true, strokeDp = 1.5f)),
                    markStart = shot.tStartMs, markEnd = shot.tEndMs, unitLabel = "m⁻³",
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }

    private fun ne18(v: Double) = String.format(Locale.getDefault(), "%.2f × 10¹⁸ m⁻³", v / 1e18)
}
