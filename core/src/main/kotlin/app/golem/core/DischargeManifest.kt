package app.golem.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.time.format.DateTimeFormatter

/** Description of a module quantity from discharge.json `quantities`. */
data class Quantity(
    val name: String,
    /** "parameters" (requested settings) or "discharge" (measured quantities). */
    val section: String,
    val latex: String?,
    val description: String?,
    val unit: String?,
) {
    /** [unit] for display: none for dimensionless quantities (Conductor writes "1"). */
    val displayUnit: String? get() = unit?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in DIMENSIONLESS }

    private companion object {
        val DIMENSIONLESS = setOf("1", "-", "none", "dimensionless", "n/a")
    }
}

/** A device role a module binds to (from `plan.modules[].roles`). */
data class Role(
    val role: String,
    val access: String?,
    val device: String?,
    val bound: Boolean?,
    val optional: Boolean?,
)

/**
 * One step of one module in a discharge (`evidence.modules.<id>.<phase>`).
 * [fields] keeps everything Conductor recorded, for the generic detail view.
 */
data class Phase(
    val name: String,
    val outcome: String?,
    val observedAt: Instant?,
    val errors: List<String>,
    val status: ModuleStatus,
    val fields: JsonObject,
)

enum class ModuleStatus { OK, WARNING, FAILED, UNKNOWN }

fun worst(a: ModuleStatus, b: ModuleStatus): ModuleStatus = when {
    a == ModuleStatus.FAILED || b == ModuleStatus.FAILED -> ModuleStatus.FAILED
    a == ModuleStatus.WARNING || b == ModuleStatus.WARNING -> ModuleStatus.WARNING
    a == ModuleStatus.OK || b == ModuleStatus.OK -> ModuleStatus.OK
    else -> ModuleStatus.UNKNOWN
}

/**
 * Conductor's per-shot record, `shotdir/N/conductor/discharge.json` (schema 0.1).
 * Parsed tolerantly: unknown keys are ignored, missing ones are null/empty, so new
 * Conductor versions and new modules keep working.
 */
class DischargeManifest(val raw: JsonObject) {
    val schemaVersion: String? get() = raw.str("schema_version")
    val number: Int? get() = raw.str("number")?.toIntOrNull()
    val mode: String? get() = raw.str("mode")
    val target: String? get() = raw.str("target")
    val sessionNumber: Int? get() = raw.str("session_number")?.toIntOrNull()
    val shiftNumber: Int? get() = raw.str("shift_number")?.toIntOrNull()
    val comment: String? get() = raw.str("comment")?.takeIf { it.isNotBlank() }
    val outcome: String? get() = raw.str("outcome")
    val startedAt: Instant? get() = instant(raw.str("started_at"))
    val completedAt: Instant? get() = instant(raw.str("completed_at"))
    val codeCommit: String? get() = raw.obj("code_revision")?.str("commit")
    val codeDirty: Boolean? get() = (raw.obj("code_revision")?.get("dirty") as? JsonPrimitive)?.booleanOrNull

    private val plan: JsonObject? get() = raw.obj("plan")
    val setupId: String? get() = plan?.str("setup")
    val setupName: String? get() = plan?.obj("setup_document")?.str("name")

    /** Every module id the record mentions, participating ones first, in record order. */
    val moduleIds: List<String>
        get() = buildList {
            raw.arr("modules_participating")?.mapNotNull { it.str() }?.let(::addAll)
            plan?.arr("modules")?.mapNotNull { (it as? JsonObject)?.str("module") }?.let(::addAll)
            raw.obj("quantities")?.keys?.let(::addAll)
            raw.obj("parameters")?.keys?.let(::addAll)
            raw.obj("evidence")?.obj("modules")?.keys?.let(::addAll)
        }.distinct()

    val participating: Set<String>
        get() = raw.arr("modules_participating")?.mapNotNull { it.str() }?.toSet().orEmpty()

    private fun planModule(id: String): JsonObject? =
        plan?.arr("modules")?.firstOrNull { (it as? JsonObject)?.str("module") == id } as? JsonObject

    fun variant(id: String): String? =
        planModule(id)?.str("variant") ?: plan?.obj("setup_document")?.obj("modules")?.obj(id)?.str("variant")

    fun roles(id: String): List<Role> = planModule(id)?.arr("roles")?.mapNotNull { r ->
        (r as? JsonObject)?.let {
            Role(
                role = it.str("role") ?: return@let null,
                access = it.str("access"),
                device = it.str("device"),
                bound = (it["bound"] as? JsonPrimitive)?.booleanOrNull,
                optional = (it["optional"] as? JsonPrimitive)?.booleanOrNull,
            )
        }
    }.orEmpty()

    fun quantities(id: String): List<Quantity> {
        val q = raw.obj("quantities")?.obj(id) ?: return emptyList()
        return listOf("parameters", "discharge").flatMap { section ->
            q.obj(section)?.entries?.map { (name, v) ->
                val o = v as? JsonObject
                Quantity(name, section, o?.str("latex"), o?.str("description"), o?.str("unit"))
            }.orEmpty()
        }
    }

    /** Requested settings of a module, as display strings, in record order. */
    fun parameters(id: String): List<Pair<String, String>> =
        raw.obj("parameters")?.obj(id)?.entries?.map { (k, v) -> k to display(v) }.orEmpty()

    /** The module's steps, in discharge order. */
    fun phases(id: String): List<Phase> {
        val steps = raw.obj("evidence")?.obj("modules")?.obj(id) ?: return emptyList()
        return steps.entries.mapNotNull { (name, v) ->
            val o = v as? JsonObject ?: return@mapNotNull null
            val errors = errorsOf(o)
            Phase(name, o.str("outcome"), instant(o.str("observed_at")), errors, statusOf(o, errors), o)
        }.sortedWith(compareBy({ PHASE_ORDER.indexOf(it.name).let { i -> if (i < 0) PHASE_ORDER.size else i } }, { it.observedAt }))
    }

    /**
     * Files Conductor saved for a module, by name, with sizes where known. They live in
     * `conductor/modules/<category>/<name>/`, a folder that can't be listed (it has an index.html).
     */
    fun moduleFiles(id: String): Map<String, Long?> {
        val out = linkedMapOf<String, Long?>()
        raw.obj("evidence")?.obj("modules")?.obj(id)?.values?.forEach { step ->
            val o = step as? JsonObject ?: return@forEach
            o.obj("files")?.forEach { (name, size) -> out[name] = size.str()?.toLongOrNull() }
            // "capture_file", "screenshot", and prefixed ones such as "stabilization_capture_file".
            for (key in o.keys.filter { k -> FILE_KEY_ENDINGS.any { k.endsWith(it) } }) {
                o.str(key)?.takeIf { it.isNotBlank() && '/' !in it }?.let { out.putIfAbsent(it, null) }
            }
        }
        return out
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /** Canonical step order; unknown steps go last, by time. */
        val PHASE_ORDER = listOf(
            "preparing", "arming", "executing", "ready_for_trigger", "firing", "collecting", "securing", "publishing",
        )
        private val FILE_KEY_ENDINGS = listOf("capture_file", "screenshot")

        fun parse(text: String): DischargeManifest? = try {
            (json.parseToJsonElement(text) as? JsonObject)?.let(::DischargeManifest)
        } catch (e: Exception) {
            null
        }

        fun instant(s: String?): Instant? = try {
            s?.let { Instant.from(DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(it)) }
        } catch (e: Exception) {
            null
        }

        /**
         * Error texts recorded in a step: `error`, `errors` (object or list), `not_ready_because`,
         * and failures of records nested in it (e.g. `collecting.scope` of real_time_pid: the step
         * "armed" while its scope capture failed), prefixed with their path.
         */
        fun errorsOf(o: JsonObject): List<String> = buildList {
            addAll(ownErrors(o))
            o.arr("not_ready_because")?.forEach { add("not ready: ${display(it)}") }
            nestedErrors(o, "", 0, this)
        }

        private fun ownErrors(o: JsonObject): List<String> = buildList {
            o.str("error")?.takeIf { it.isNotBlank() }?.let(::add)
            when (val e = o["errors"]) {
                is JsonObject -> e.forEach { (k, v) -> add("$k: ${display(v)}") }
                is JsonArray -> e.forEach { add(display(it)) }
                is JsonPrimitive -> e.contentOrNull?.takeIf { it.isNotBlank() }?.let(::add)
                else -> {}
            }
        }

        private fun failedOutcome(o: JsonObject): Boolean {
            val outcome = o.str("outcome")?.lowercase().orEmpty()
            return "fail" in outcome || "error" in outcome || outcome == "aborted" || "timeout" in outcome
        }

        private fun nestedErrors(o: JsonObject, path: String, depth: Int, out: MutableList<String>) {
            if (depth >= 4) return
            for ((k, v) in o) {
                val child = v as? JsonObject ?: continue
                val here = if (path.isEmpty()) k else "$path.$k"
                val own = ownErrors(child)
                when {
                    own.isNotEmpty() -> own.forEach { out += "$here: $it" }
                    failedOutcome(child) -> out += "$here: ${child.str("outcome")}"
                }
                nestedErrors(child, here, depth + 1, out)
            }
        }

        fun statusOf(o: JsonObject, errors: List<String> = errorsOf(o)): ModuleStatus {
            val outcome = o.str("outcome")?.lowercase().orEmpty()
            val ready = (o["ready"] as? JsonPrimitive)?.booleanOrNull
            return when {
                errors.isNotEmpty() && o["not_ready_because"] == null -> ModuleStatus.FAILED
                "fail" in outcome || "error" in outcome || outcome == "aborted" || "timeout" in outcome -> ModuleStatus.FAILED
                ready == false || errors.isNotEmpty() -> ModuleStatus.WARNING
                outcome.startsWith("not_") || outcome.startsWith("no_") || "skipped" in outcome -> ModuleStatus.WARNING
                else -> ModuleStatus.OK
            }
        }

        /** A compact one-line rendering of any JSON value. */
        fun display(v: JsonElement): String = when (v) {
            is JsonNull -> "—"
            is JsonPrimitive -> v.contentOrNull ?: "—"
            else -> v.toString()
        }
    }
}

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
internal fun JsonObject.str(key: String): String? = this[key]?.str()
internal fun JsonElement.str(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
