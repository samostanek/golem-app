package app.golem.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.abs

/** What a function generator channel was loaded with (`arming.loaded`). */
data class LoadedChannel(val channel: Int?, val points: Int?, val max: Double?, val burstDelayMs: Double?)

/** One step of a module and how it ended, e.g. "arming" → "loaded". */
data class StepOutcome(val step: String, val outcome: String?, val status: ModuleStatus)

/** Programmed waveform: set points and their linear interpolation, times in ms. */
data class Waveform(val key: String, val setPoints: List<Sample>, val samples: List<Sample>) {
    val min: Float get() = setPoints.minOf { it.v }
    val max: Float get() = setPoints.maxOf { it.v }
    val isFlatZero: Boolean get() = setPoints.all { it.v == 0f }
}

/** `infrastructure.current_stabilization`: a generator waveform (V) fed to the Kepco supplies. */
data class CurrentStabilization(
    val main: String?,
    val waveform: Waveform?,
    val loaded: LoadedChannel?,
    val steps: List<StepOutcome>,
)

/** One axis of `infrastructure.position_stabilization`. */
data class StabilizationAxis(val name: String, val switch: String?, val waveform: Waveform?, val loaded: LoadedChannel?, val sent: String?)

data class PositionStabilization(
    val main: String?,
    val axes: List<StabilizationAxis>,
    val steps: List<StepOutcome>,
)

/** The FPGA bitstream uploaded to the SignalLab and the one found on the board. */
data class Bitstream(val version: String?, val file: String?, val matchesBoard: Boolean?, val dirty: Boolean?)

/** How closely the reconstructed plasma current followed the setpoint on its plateau. */
data class Tracking(val fromMs: Float, val toMs: Float, val setpointA: Float, val meanErrorA: Float, val maxErrorA: Float) {
    val meanErrorPercent: Float get() = meanErrorA / setpointA * 100f
}

/** One scope capture of the real-time PID: the preview in the record and the full CSV. */
data class PidCapture(val preview: SeriesSet?, val file: String?, val screenshot: String?)

/**
 * `infrastructure.real_time_pid`: the SignalLab FPGA loop that holds the plasma current at a
 * piecewise-linear setpoint (A) through the AE Techron amplifier, with an optional feed-forward.
 */
data class RealTimePid(
    val setpoint: Waveform?,
    /** Added to the PID output; unit not recorded (DAC counts, up to ±8191). */
    val feedForward: Waveform?,
    val feedForwardPassed: Boolean?,
    val ki: Double?,
    val bitstream: Bitstream?,
    /** SignalLab DAC A/B, Rogowski and trigger (`collecting.samples`). */
    val signallab: PidCapture,
    /** Trigger, current clamp and AE Techron current (`collecting.stabilization_samples`). */
    val amplifier: PidCapture,
    /** Conversions recorded by Conductor, e.g. "ip_reconstructed" → 4901 A per V. */
    val perVolt: Map<String, Double>,
    val tracking: Tracking?,
    val steps: List<StepOutcome>,
) {
    enum class Mode(val label: String) {
        FEEDBACK("Feedback"),
        FEEDBACK_AND_FEED_FORWARD("Feedback + feed-forward"),
        FEED_FORWARD("Feed-forward only"),
        IDLE("No setpoint, no feed-forward"),
    }

    val mode: Mode
        get() {
            val feedback = ki != 0.0 && setpoint != null && !setpoint.isFlatZero
            val ff = feedForward != null && !feedForward.isFlatZero
            return when {
                feedback && ff -> Mode.FEEDBACK_AND_FEED_FORWARD
                feedback -> Mode.FEEDBACK
                ff -> Mode.FEED_FORWARD
                else -> Mode.IDLE
            }
        }

    /** The setpoint's highest flat stretch: value (A) and times (ms), or null. */
    val plateau: Triple<Float, Float, Float>? get() = setpoint?.let(::plateauOf)
}

/** Reads the stabilization modules from Conductor's record; every field is optional. */
object StabilizationReader {
    const val CURRENT = "infrastructure.current_stabilization"
    const val POSITION = "infrastructure.position_stabilization"
    const val PID = "infrastructure.real_time_pid"

    fun current(m: DischargeManifest): CurrentStabilization? {
        if (CURRENT !in m.moduleIds) return null
        val steps = m.phases(CURRENT)
        val value = settings(m, CURRENT)
        val loaded = steps.firstNotNullOfOrNull { it.fields["loaded"] as? JsonObject }
        return CurrentStabilization(value("main_switch"), waveform("waveform", value("waveform")), loaded?.let(::loadedChannel), outcomes(steps))
    }

    fun position(m: DischargeManifest): PositionStabilization? {
        if (POSITION !in m.moduleIds) return null
        val steps = m.phases(POSITION)
        val value = settings(m, POSITION)
        val loaded = steps.firstNotNullOfOrNull { it.fields["loaded"] as? JsonObject }
        val sent = steps.firstNotNullOfOrNull { it.fields["sent"] as? JsonObject }
        val axes = listOf("radial", "vertical").mapNotNull { axis ->
            val switch = value("${axis}_switch")
            val wave = waveform("${axis}_waveform", value("${axis}_waveform"))
            if (switch == null && wave == null) return@mapNotNull null
            StabilizationAxis(axis, switch, wave, (loaded?.get(axis) as? JsonObject)?.let(::loadedChannel), sent?.get(axis)?.let(::command))
        }
        return PositionStabilization(value("main_switch"), axes, outcomes(steps))
    }

    fun pid(m: DischargeManifest): RealTimePid? {
        if (PID !in m.moduleIds) return null
        val phases = m.phases(PID)
        val value = settings(m, PID)
        val arming = phases.firstOrNull { it.name == "arming" }?.fields
        val collecting = phases.firstOrNull { it.name == "collecting" }?.fields
        val series = EvidenceSeries.find(phases).associateBy { it.id }
        val setpoint = waveform("FPGA_waveform", value("FPGA_waveform"))
        val signallab = PidCapture(series["collecting/samples"], collecting.text("capture_file"), collecting.text("screenshot"))
        val amplifier = PidCapture(
            series["collecting/stabilization_samples"],
            collecting.text("stabilization_capture_file"), collecting.text("stabilization_screenshot"),
        )
        val perVolt = buildMap {
            for (key in listOf("conversions", "stabilization_conversions")) {
                (collecting?.get(key) as? JsonObject)?.forEach { (name, v) -> (v as? JsonObject).num("per_volt")?.let { put(name, it) } }
            }
        }
        val bitstream = (arming?.get("bitstream") as? JsonObject)?.let { b ->
            val up = b["uploaded"] as? JsonObject
            val board = b["on_board"] as? JsonObject
            val a = up.text("sha256")
            val c = board.text("sha256")
            Bitstream(
                version = board.text("version") ?: up.text("version"),
                file = up.text("file"),
                matchesBoard = if (a != null && c != null) a == c else null,
                dirty = (board?.get("dirty") as? JsonPrimitive)?.booleanOrNull,
            )
        }
        val ip = signallab.preview?.columns?.firstOrNull { it.key == "ip_reconstructed" }?.samples
        return RealTimePid(
            setpoint = setpoint,
            feedForward = waveform("waveform_FF", value("waveform_FF")),
            feedForwardPassed = ((arming?.get("waveforms") as? JsonObject)?.get("feed_forward_passed") as? JsonPrimitive)?.booleanOrNull,
            ki = value("PID_Ki")?.toDoubleOrNull(),
            bitstream = bitstream,
            signallab = signallab,
            amplifier = amplifier,
            perVolt = perVolt,
            tracking = if (setpoint != null && ip != null) tracking(setpoint, ip) else null,
            steps = outcomes(phases),
        )
    }

    /** Requested setting [key]: the parameters first, else a step's `settings`. Blank = absent. */
    private fun settings(m: DischargeManifest, id: String): (String) -> String? {
        val params = m.parameters(id).toMap()
        val recorded = m.phases(id).firstNotNullOfOrNull { it.fields["settings"] as? JsonObject }
        return { k -> (params[k] ?: recorded.text(k) ?: (recorded?.get(k) as? JsonPrimitive)?.content)?.takeIf { it.isNotBlank() } }
    }

    fun waveform(key: String, text: String?): Waveform? {
        val pts = text?.let(EvidenceSeries::parseWaveform)?.let(EvidenceSeries::waveformMs) ?: return null
        return Waveform(key, pts, EvidenceSeries.interpolate(pts))
    }

    private fun loadedChannel(o: JsonObject) = LoadedChannel(
        channel = o.num("channel")?.toInt(),
        points = o.num("points")?.toInt(),
        max = o.num("max"),
        burstDelayMs = (o.num("burst_delay") ?: o.text("burst_delay")?.toDoubleOrNull())?.let { it * 1000 },
    )

    /** `[":OUTP1 ON", ":OUTP2 ON"]` → ":OUTP1 ON, :OUTP2 ON". */
    private fun command(e: kotlinx.serialization.json.JsonElement): String? = when (e) {
        is JsonArray -> e.mapNotNull { (it as? JsonPrimitive)?.content }.joinToString(", ").ifEmpty { null }
        is JsonPrimitive -> e.content
        else -> null
    }

    private fun outcomes(phases: List<Phase>) = phases.map { StepOutcome(it.name, it.outcome, it.status) }

    /**
     * Mean and max |Ip − setpoint| over the setpoint's plateau, leaving out its first 10 % while
     * the loop settles. Null when the setpoint has no plateau above zero or no samples fall in it.
     */
    fun tracking(setpoint: Waveform, ip: List<Sample>): Tracking? {
        val (value, from, to) = plateauOf(setpoint) ?: return null
        val start = from + (to - from) * 0.1f
        val errors = ip.filter { it.t in start..to }.map { abs(it.v - value) }
        if (errors.isEmpty()) return null
        return Tracking(from, to, value, errors.average().toFloat(), errors.max())
    }

    private fun JsonObject?.num(key: String): Double? =
        (this?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

    private fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/** The highest stretch where two set points in a row hold the same value above zero. */
private fun plateauOf(w: Waveform): Triple<Float, Float, Float>? =
    w.setPoints.zipWithNext().filter { (a, b) -> a.v == b.v && a.v > 0f && b.t > a.t }
        .maxByOrNull { (a, _) -> a.v }?.let { (a, b) -> Triple(a.v, a.t, b.t) }
