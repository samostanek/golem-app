package app.golem.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.Locale

/** One line of the machine setup: what was asked for and what the machine reached. */
data class SetupItem(
    val moduleId: String,
    val title: String,
    val status: ModuleStatus,
    /** e.g. "775 V → 762 V held (±15 %)". */
    val headline: String,
    val details: List<Pair<String, String>>,
)

/** One trigger output of the timed sequence. */
data class TriggerLine(val name: String, val delayUs: Double, val durationUs: Double?)

/** Target vs actual for the machine's infrastructure modules in one discharge. */
data class MachineSetup(val items: List<SetupItem>, val trigger: List<TriggerLine>, val triggerStatus: ModuleStatus?) {
    val isEmpty: Boolean get() = items.isEmpty() && trigger.isEmpty()
}

/**
 * Reads [MachineSetup] from Conductor's record. Every field is optional: older or newer records
 * with other fields just give fewer lines, and modules that didn't take part are left out.
 */
object MachineSetupReader {
    const val BT = "infrastructure.toroidal_magnetic_field"
    const val CD = "infrastructure.toroidal_electric_field"
    const val GAS = "infrastructure.working_gas"
    const val TRIGGER = "infrastructure.triggering"
    const val CURRENT_STAB = "infrastructure.current_stabilization"
    const val POSITION_STAB = "infrastructure.position_stabilization"
    const val REAL_TIME_PID = StabilizationReader.PID

    /** Modules this card covers, in display order. */
    val MODULES = listOf(BT, CD, GAS, CURRENT_STAB, POSITION_STAB, REAL_TIME_PID, TRIGGER)

    private val TRIGGER_NAMES = mapOf("das" to "DAS", "bt" to "Bt", "ecd" to "E_CD", "cd" to "E_CD", "gas" to "Gas", "preionization" to "Preionization")

    fun read(m: DischargeManifest): MachineSetup {
        val ids = m.moduleIds.toSet()
        val items = buildList {
            if (BT in ids) bank(m, BT, "Toroidal magnetic field (Bt bank)")?.let(::add)
            if (CD in ids) bank(m, CD, "Toroidal electric field (E_CD bank)")?.let(::add)
            if (GAS in ids) gas(m)?.let(::add)
            if (CURRENT_STAB in ids) stabilization(m, CURRENT_STAB, "Current stabilization", listOf("main_switch" to null))?.let(::add)
            if (POSITION_STAB in ids) stabilization(
                m, POSITION_STAB, "Position stabilization",
                listOf("main_switch" to null, "radial_switch" to "radial", "vertical_switch" to "vertical"),
            )?.let(::add)
            if (REAL_TIME_PID in ids) pid(m)?.let(::add)
        }
        val trigger = if (TRIGGER in ids) trigger(m) else emptyList()
        return MachineSetup(items, trigger, if (TRIGGER in ids) status(m, TRIGGER) else null)
    }

    private fun steps(m: DischargeManifest, id: String): Map<String, JsonObject> = m.phases(id).associate { it.name to it.fields }

    private fun status(m: DischargeManifest, id: String) = m.phases(id).fold(ModuleStatus.UNKNOWN) { acc, p -> worst(acc, p.status) }

    private fun param(m: DischargeManifest, id: String, key: String): Double? =
        m.parameters(id).firstOrNull { it.first == key }?.second?.toDoubleOrNull()

    /** A charged capacitor bank: requested → held voltage, within the charge tolerance. */
    private fun bank(m: DischargeManifest, id: String, title: String): SetupItem? {
        val s = steps(m, id)
        val requested = param(m, id, "voltage_v") ?: s["arming"].num("requested_voltage_v") ?: s["executing"].num("target_voltage_v")
        val ready = s["ready_for_trigger"]
        val held = ready.num("held_voltage_v")
        val tolerance = ready.num("charge_tolerance_fraction") ?: param(m, id, "charge_tolerance_fraction")
        if (requested == null && held == null) return null
        val headline = buildString {
            append(requested?.let { v(it) } ?: "—")
            if (held != null) {
                append(" → ").append(v(held)).append(" held")
                if (requested != null && requested != 0.0) append(" (").append(signedPercent(held / requested - 1)).append(")")
            }
            tolerance?.let { append(" · tolerance ±").append(percent(it)) }
        }
        val details = buildList {
            s["executing"].num("disconnect_t_s")?.let { add("Charged in" to secs(it)) }
            s["executing"].num("disconnect_voltage_v")?.let { add("Voltage at disconnect" to v(it)) }
            s["publishing"].num("peak_bank_voltage_v")?.let { add("Peak bank voltage" to v(it)) }
            s["securing"].num("decided_on_v")?.let { add("After the shot" to v(it)) }
            ready.bool("ready")?.let { add("Ready for trigger" to if (it) "yes" else "no") }
        }
        return SetupItem(id, title, status(m, id), headline, details)
    }

    private fun gas(m: DischargeManifest): SetupItem? {
        val s = steps(m, GAS)
        val ready = s["ready_for_trigger"]
        val gas = s.values.firstNotNullOfOrNull { it.text("gas") } ?: m.parameters(GAS).firstOrNull { it.first == "gas" }?.second
        val requested = ready.num("requested_pressure_mpa") ?: s["arming"].num("requested_pressure_mpa") ?: param(m, GAS, "pressure_mpa")
        val before = ready.num("pressure_predischarge_mpa")
        if (requested == null && before == null) return null
        val headline = buildString {
            gas?.let { append(it).append(" · ") }
            append(requested?.let { mpa(it) } ?: "—")
            before?.let { append(" → ").append(mpa(it)).append(" before the shot") }
        }
        val details = buildList {
            ready.num("tolerance_mpa")?.let { add("Tolerance" to "±" + mpa(it)) }
            ready.num("difference_mpa")?.let { add("Difference" to (if (it > 0) "+" else "") + mpa(it)) }
            s["preparing"].num("pressure_before_mpa")?.let { add("Before filling" to mpa(it)) }
            s["securing"].num("pressure_after_mpa")?.let { add("After the shot" to mpa(it)) }
            s["preparing"].text("mode")?.let { mode -> add("Mode" to mode + (s["arming"].text("mode")?.takeIf { it != mode }?.let { " → $it" } ?: "")) }
        }
        return SetupItem(GAS, "Working gas", status(m, GAS), headline, details)
    }

    private fun stabilization(m: DischargeManifest, id: String, title: String, switches: List<Pair<String, String?>>): SetupItem? {
        val params = m.parameters(id).toMap()
        val settings = steps(m, id).values.firstNotNullOfOrNull { it["settings"] as? JsonObject }
        fun value(k: String) = params[k] ?: settings.text(k)
        val main = value("main_switch") ?: return null
        val parts = switches.drop(1).mapNotNull { (k, label) -> value(k)?.let { "$label $it" } }
        val headline = if (main == "on" && parts.isNotEmpty()) parts.joinToString(", ") else main
        val waves = EvidenceSeries.waveforms(m.phases(id), m.parameters(id))
        val details = waves.map { w ->
            val pts = w.columns.first().samples
            // The generator waveforms are in volts (Kepco supply control).
            w.title to "${num(pts.minOf { it.v }.toDouble())} to ${num(pts.maxOf { it.v }.toDouble())} V over ${num(pts.first().t.toDouble())}–${num(pts.last().t.toDouble())} ms"
        }
        return SetupItem(id, title, status(m, id), headline, details)
    }

    /** The SignalLab current loop: setpoint plateau and Ki, or feed-forward only. */
    private fun pid(m: DischargeManifest): SetupItem? {
        val pid = StabilizationReader.pid(m) ?: return null
        val ki = pid.ki?.let { "Ki ${num(it)}" }
        val headline = when (pid.mode) {
            RealTimePid.Mode.FEEDBACK, RealTimePid.Mode.FEEDBACK_AND_FEED_FORWARD -> listOfNotNull(
                pid.plateau?.let { (v, a, b) -> "setpoint ${num(v.toDouble())} A, ${num(a.toDouble())}–${num(b.toDouble())} ms" } ?: "feedback",
                if (pid.mode == RealTimePid.Mode.FEEDBACK_AND_FEED_FORWARD) "feed-forward" else null,
                ki,
            )
            else -> listOfNotNull(pid.mode.label.lowercase(), ki)
        }.joinToString(" · ")
        val details = buildList {
            pid.tracking?.let { add("Tracking on the plateau" to "mean ${num(it.meanErrorA.toDouble())} A off (${fmt(it.meanErrorPercent.toDouble(), 1)} %)") }
            pid.bitstream?.let { b ->
                add("FPGA bitstream" to listOfNotNull(b.version?.let { "v$it" }, when (b.matchesBoard) { true -> "matches board"; false -> "differs from board"; null -> null }, if (b.dirty == true) "dirty" else null).joinToString(" · "))
            }
        }
        return SetupItem(REAL_TIME_PID, "Real-time PID", status(m, REAL_TIME_PID), headline, details)
    }

    /** Trigger outputs from the fired pulse plan, else from the requested delays. */
    private fun trigger(m: DischargeManifest): List<TriggerLine> {
        val plan = (steps(m, TRIGGER)["firing"]?.get("pulse") as? JsonObject)?.get("plan") as? JsonObject
        val lines = plan?.mapNotNull { (name, v) ->
            val o = v as? JsonObject ?: return@mapNotNull null
            TriggerLine(TRIGGER_NAMES[name] ?: name.uppercase(), o.num("delay_us") ?: return@mapNotNull null, o.num("duration_us"))
        }
        if (!lines.isNullOrEmpty()) return lines.sortedBy { it.delayUs }
        val params = m.parameters(TRIGGER).toMap()
        return params.keys.filter { it.endsWith("_delay_us") }.mapNotNull { k ->
            val name = k.removeSuffix("_delay_us")
            TriggerLine(TRIGGER_NAMES[name] ?: name.uppercase(), params[k]?.toDoubleOrNull() ?: return@mapNotNull null, params["${name}_duration_us"]?.toDoubleOrNull())
        }.sortedBy { it.delayUs }
    }

    private fun JsonObject?.num(key: String): Double? =
        (this?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

    private fun JsonObject?.bool(key: String): Boolean? = (this?.get(key) as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun fmt(x: Double, d: Int) = String.format(Locale.ROOT, "%.${d}f", x)
    private fun num(x: Double) = (if (x < 0) "−" else "") + String.format(Locale.ROOT, "%.4g", kotlin.math.abs(x)).let { if ('.' in it && 'e' !in it) it.trimEnd('0').trimEnd('.') else it }
    private fun v(x: Double) = fmt(x, if (kotlin.math.abs(x) >= 100) 0 else 1) + " V"
    private fun mpa(x: Double) = (if (x < 0) "−" else "") + fmt(kotlin.math.abs(x), if (kotlin.math.abs(x) < 1 && x != 0.0) 2 else 1) + " mPa"
    private fun secs(x: Double) = fmt(x, 1) + " s"
    private fun percent(f: Double) = fmt(f * 100, 0) + " %"
    private fun signedPercent(f: Double) = (if (f >= 0) "+" else "−") + fmt(kotlin.math.abs(f) * 100, 1) + " %"
}
