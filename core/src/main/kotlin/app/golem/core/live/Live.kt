package app.golem.core.live

import app.golem.core.DischargeManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One entry of the Shift audit log (events.jsonl or the public event table). */
data class ShiftEvent(val sequence: Long?, val timestamp: Instant?, val kind: String, val details: JsonObject?) {
    fun detail(key: String): String? = (details?.get(key) as? JsonPrimitive)?.contentOrNull

    /** The module this event is about, if any (`details.module`, or the prefix of `details.role`). */
    val module: String?
        get() = detail("module") ?: detail("role")?.split('.')?.takeIf { it.size >= 3 }?.take(2)?.joinToString(".")

    /** Shot number the event mentions, if any. */
    val shot: Int?
        get() = (detail("shot_number") ?: detail("number"))?.toIntOrNull()

    /** Compact one-line rendering of the details. */
    val summary: String
        get() = details?.entries?.joinToString(", ") { (k, v) -> "$k: ${DischargeManifest.display(v)}" }.orEmpty()

    val isWarning: Boolean get() = "warn" in kind || "stale" in kind || detail("severity") == "warning"
    val isError: Boolean get() = "fail" in kind || "error" in kind || "abort" in kind || detail("severity") == "error" ||
        listOf("outcome", "status").any { k -> detail(k)?.let { "fail" in it || it == "aborted" } == true }
}

/** One chamber monitoring observation. */
data class ChamberSample(val at: Instant?, val channels: List<Channel>) {
    data class Channel(val name: String, val value: Double?, val unit: String?, val validity: String?)
}

data class ShiftInfo(val number: Int?, val status: String?, val openedAt: Instant?, val closedAt: Instant?) {
    val isOpen: Boolean get() = status?.startsWith("open", ignoreCase = true) == true && closedAt == null
}

data class SessionInfo(val number: Int?, val status: String?, val openedAt: Instant?, val setup: String?) {
    val isOpen: Boolean get() = number != null && status?.contains("clos", ignoreCase = true) != true
}

/**
 * The last WORKFLOW/ABORT lines one place shows. A discharge prints its phases only to its
 * stdout, which ends up in the tmux "shot" pane, the remote queue log or a discharge log,
 * depending on how it was started.
 */
data class WorkflowLog(
    /** "tmux", "remote-queue" or "discharge". */
    val source: String,
    /** When the pane or file last changed (tG's clock), if known. */
    val changedAt: Instant?,
    val lines: List<String>,
) {
    val label: String
        get() = when (source) {
            "tmux" -> "tmux 'shot'"
            "remote-queue" -> "remote queue log"
            "discharge" -> "discharge log"
            else -> source
        }

    /** Lines of the last run only: whatever follows the previous run's last line. */
    val lastRun: List<String>
        get() {
            val end = lines.dropLast(1).indexOfLast(::isFinal)
            return lines.drop(end + 1)
        }

    /** "ARMING" from "WORKFLOW: ARMING …"; an ABORT line as it is. */
    val phase: String?
        get() = lines.lastOrNull()?.let { l -> if ("WORKFLOW:" in l) l.substringAfter("WORKFLOW:").trim() else l.trim() }?.takeIf { it.isNotEmpty() }

    /** The last line ends a run ("Discharge complete." or an abort). */
    val finished: Boolean get() = lines.lastOrNull()?.let(::isFinal) == true

    companion object {
        fun isFinal(line: String) = "Discharge complete" in line || "ABORT" in line
    }
}

/** The 5-second status snapshot ([ReadOnlyCommands.STATUS]). */
data class LiveStatus(
    val shift: ShiftInfo?,
    val session: SessionInfo?,
    /** Reason text if a discharge hold is set. */
    val hold: String?,
    /** Command line of a running `discharge run` process. */
    val dischargeProcess: String?,
    val locks: List<String>,
    /** Workflow lines from each place a discharge may print them; only places with lines. */
    val workflows: List<WorkflowLog>,
) {
    /**
     * The workflow of the running discharge, or null if none runs or nothing shows it. A place
     * counts if it changed after the discharge was requested ([requestedAt], tG's clock); without
     * a time, if its last run hasn't finished. Seen on tG: the tmux pane still ends in
     * "Discharge complete." from a shot 27 shots back while queued shots print to the queue log.
     */
    fun runningWorkflow(requestedAt: Instant? = null): WorkflowLog? {
        if (dischargeProcess == null) return null
        return workflows.filter { w ->
            val at = w.changedAt
            if (at != null && requestedAt != null) !at.isBefore(requestedAt.minusSeconds(5)) else !w.finished
        }.maxByOrNull { it.changedAt ?: Instant.MIN }
    }

    /** The phase of the running discharge from its workflow lines (see [runningWorkflow]). */
    val phase: String? get() = runningWorkflow()?.phase

    /** The most recently changed workflow lines, whatever they belong to. */
    val latestWorkflow: WorkflowLog? get() = workflows.maxByOrNull { it.changedAt ?: Instant.MIN }

    /** The hold reason without its trailing timestamp ("Shutdown 2026-11-25T18:13:59+01:00" → "Shutdown"). */
    val holdReason: String? get() = hold?.let { h -> HOLD_TIME.find(h)?.let { h.substring(0, it.range.first).trim().ifEmpty { null } } ?: h }

    /** When the hold was set, if its text ends with a timestamp. */
    val holdSince: Instant? get() = hold?.let { HOLD_TIME.find(it)?.value?.trim() }?.let(LiveParsers::instant)

    private companion object {
        val HOLD_TIME = Regex("""\s*\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(\.\d+)?(Z|[+-]\d\d:\d\d)\s*$""")
    }
}

data class QueueRequest(
    val vshot: String,
    val status: Int?,
    val shot: String?,
    val plasma: String?,
    val date: String?,
    val identification: String?,
    val comment: String?,
) {
    val statusLabel: String
        get() = when (status) {
            0 -> "waiting"; 1 -> "running"; 2 -> "done"; 3 -> "refused (queue paused)"; 4 -> "parked"; else -> "status $status"
        }
}

/** The 30-second operations snapshot ([ReadOnlyCommands.OPERATIONS]). */
data class Operations(
    val processes: List<String>,
    val tmux: List<String>,
    /** Today's last lines by operation ("pumpdown", "baking", "glow"); only non-empty logs. */
    val logs: Map<String, List<String>>,
    val queueControl: String?,
    val queueLog: List<String>,
    val queueRequests: List<QueueRequest>,
)

/** A discharge in progress, as far as the events and processes tell. */
data class DischargeProgress(
    val shot: Int?,
    val requestedAt: Instant?,
    val phase: String?,
    val processRunning: Boolean,
    /** Where [phase] comes from: a [WorkflowLog.label], or "Shift events". */
    val phaseSource: String? = null,
)

object LiveParsers {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Splits "@@name\n…" sections. */
    fun sections(text: String): Map<String, String> {
        val out = linkedMapOf<String, StringBuilder>()
        var current: StringBuilder? = null
        for (line in text.lines()) {
            if (line.trimStart().startsWith("@@")) {
                current = StringBuilder().also { out[line.trimStart().removePrefix("@@").trim()] = it }
            } else {
                current?.append(line)?.append('\n')
            }
        }
        return out.mapValues { it.value.toString().trim() }
    }

    private fun obj(text: String?): JsonObject? = try {
        text?.takeIf { it.isNotBlank() }?.let { json.parseToJsonElement(it) as? JsonObject }
    } catch (e: Exception) {
        null
    }

    private fun JsonObject.s(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun lines(s: String?): List<String> = s?.lines()?.map { it.trimEnd() }?.filter { it.isNotBlank() }.orEmpty()

    /** tG has no shift record: no shift is open. */
    val NO_SHIFT = ShiftInfo(null, "none", null, null)

    fun status(text: String): LiveStatus {
        val sec = sections(text)
        val shift = obj(sec["shift"])?.let {
            ShiftInfo(it.s("number")?.toIntOrNull(), it.s("status"), instant(it.s("opened_at")), instant(it.s("closed_at")))
        } ?: if ("shift" in sec) NO_SHIFT else null // tG removes shift.json when no shift is open
        val session = obj(sec["session"])?.let {
            val setup = (it["setup_document"] as? JsonObject)?.s("name") ?: it.s("setup")
                ?: (it["setup"] as? JsonObject)?.let { o -> o.s("name") ?: o.s("id") }
            SessionInfo(it.s("number")?.toIntOrNull(), it.s("status"), instant(it.s("opened_at")), setup)
        }
        return LiveStatus(
            shift = shift,
            session = session,
            hold = sec["hold"]?.takeIf { it.isNotBlank() },
            dischargeProcess = lines(sec["process"]).firstOrNull(),
            locks = lines(sec["locks"]),
            workflows = sec.filterKeys { it == "workflow" || it.startsWith("workflow:") }.mapNotNull { (k, v) ->
                val ls = lines(v)
                // The first line is the time it last changed (epoch seconds), when tG could tell.
                val at = ls.firstOrNull()?.takeIf { l -> l.all(Char::isDigit) }?.toLongOrNull()?.let(Instant::ofEpochSecond)
                val body = if (at != null) ls.drop(1) else ls
                if (body.isEmpty()) null else WorkflowLog(k.substringAfter(':', "tmux"), at, body)
            },
        )
    }

    fun operations(text: String): Operations {
        val sec = sections(text)
        return Operations(
            processes = lines(sec["processes"]),
            tmux = lines(sec["tmux"]),
            logs = sec.filterKeys { it.startsWith("log:") }.mapKeys { it.key.removePrefix("log:") }
                .mapValues { lines(it.value) }.filterValues { it.isNotEmpty() },
            queueControl = sec["queue_control"]?.takeIf { it.isNotBlank() },
            queueLog = lines(sec["queue_log"]),
            queueRequests = lines(sec["queue_requests"]).map { row ->
                val f = row.split('|')
                QueueRequest(
                    vshot = f.getOrElse(0) { "" }, status = f.getOrNull(1)?.toIntOrNull(), shot = f.getOrNull(2)?.ifBlank { null },
                    plasma = f.getOrNull(3)?.ifBlank { null }, date = f.getOrNull(4)?.ifBlank { null },
                    identification = f.getOrNull(5)?.ifBlank { null }, comment = f.drop(6).joinToString("|").ifBlank { null },
                )
            },
        )
    }

    /** One events.jsonl line. */
    fun event(line: String): ShiftEvent? {
        val o = obj(line) ?: return null
        return ShiftEvent(o.s("sequence")?.toLongOrNull(), instant(o.s("timestamp")), o.s("kind") ?: return null, o["details"] as? JsonObject)
    }

    fun events(text: String): List<ShiftEvent> = text.lineSequence().mapNotNull(::event).toList()

    /** One samples.jsonl line: {"collected_at": …, "channels": [{"role", "value", "unit", "validity"}…]}. */
    fun sample(line: String): ChamberSample? {
        val o = obj(line) ?: return null
        val channels = (o["channels"] as? JsonArray)?.mapNotNull { c ->
            val ch = c as? JsonObject ?: return@mapNotNull null
            ChamberSample.Channel(
                name = ch.s("role") ?: ch.s("name") ?: ch.s("quantity") ?: return@mapNotNull null,
                value = (ch["value"] as? JsonPrimitive)?.doubleOrNull,
                unit = ch.s("unit"),
                validity = ch.s("validity"),
            )
        } ?: (o["channels"] as? JsonObject)?.mapNotNull { (name, v) ->
            val ch = v as? JsonObject ?: return@mapNotNull null
            ChamberSample.Channel(name, (ch["value"] as? JsonPrimitive)?.doubleOrNull, ch.s("unit"), ch.s("validity"))
        } ?: return null
        return ChamberSample(instant(o.s("collected_at") ?: o.s("timestamp")), channels)
    }

    /**
     * The discharge in progress: a shot number allocated after the last completed one, or a
     * running `discharge run` process. Null if nothing runs.
     */
    fun progress(status: LiveStatus?, events: List<ShiftEvent>): DischargeProgress? {
        val allocated = events.lastOrNull { it.kind == "shot_number_allocated" }
        val requested = events.lastOrNull { it.kind == "discharge_requested" }
        val completed = events.lastOrNull { it.kind == "discharge_completed" }
        val running = status?.dischargeProcess != null
        val pending = requested != null && (completed == null || (requested.sequence ?: 0) > (completed.sequence ?: 0))
        if (!running && !pending) return null
        val shot = allocated?.takeIf { (it.sequence ?: 0) > (completed?.sequence ?: -1) }?.shot
        val workflow = status?.runningWorkflow(requested?.timestamp)
        val fromEvents = if (workflow == null && pending) eventPhase(events.filter { (it.sequence ?: 0) >= (requested?.sequence ?: 0) }) else null
        return DischargeProgress(
            shot, requested?.timestamp, workflow?.phase ?: fromEvents, running,
            phaseSource = workflow?.label ?: fromEvents?.let { "Shift events" },
        )
    }

    /**
     * A coarse phase from the events since the discharge was requested, for when no workflow
     * lines show it (a shot started from a shell, or no SSH).
     */
    fun eventPhase(sinceRequest: List<ShiftEvent>): String? {
        for (e in sinceRequest.asReversed()) {
            when {
                e.kind == "discharge_completed" -> return "Discharge complete."
                e.kind == "shot_archived" || e.kind == "legacy_tree_built" -> return "PUBLISHING"
                e.kind == "announcement_played" && e.detail("id") == "discharge.countdown" -> return "COUNTDOWN, firing, then collecting and analysis"
                e.kind == "announcement_played" && e.detail("id") == "discharge.charging" -> return "CHARGING"
                e.kind == "shot_number_allocated" -> return "PREPARING"
                e.kind == "discharge_requested" -> return "REQUESTED"
            }
        }
        return null
    }

    fun instant(s: String?): Instant? = try {
        s?.takeIf { it.isNotBlank() }?.let { Instant.from(DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(it)) }
    } catch (e: Exception) {
        null
    }
}

/** What the public shift page (golem.fjfi.cvut.cz/shifts/0/) shows, for use without SSH. */
data class PublicLive(
    val shiftNumber: Int?,
    val shift: ShiftInfo,
    val samples: List<ChamberSample>,
    val events: List<ShiftEvent>,
) {
    companion object {
        private val PRAGUE: ZoneId = ZoneId.of("Europe/Prague")
        private val LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val TITLE = Regex("<h1>[^<]*Shift\\s+(\\d+)</h1>")
        private val DL = Regex("<dt>([^<]+)</dt><dd>(.*?)</dd>", RegexOption.DOT_MATCHES_ALL)
        private val ROW = Regex("<tr>(.*?)</tr>", RegexOption.DOT_MATCHES_ALL)
        private val CELL = Regex("<td[^>]*>(.*?)</td>", RegexOption.DOT_MATCHES_ALL)
        private val TAG = Regex("<[^>]+>")
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun parse(html: String): PublicLive? {
            if (!html.contains("GOLEM Conductor")) return null
            val number = TITLE.find(html)?.groupValues?.get(1)?.toIntOrNull()
            val dl = DL.findAll(html).associate { text(it.groupValues[1]) to text(it.groupValues[2]) }
            val shift = ShiftInfo(number, dl["Status"], local(dl["Opened"]), local(dl["Closed"]))

            val samples = mutableListOf<ChamberSample>()
            val events = mutableListOf<ShiftEvent>()
            val headers = Regex("<thead>(.*?)</thead>", RegexOption.DOT_MATCHES_ALL).findAll(html).toList()
            for (h in headers) {
                val names = Regex("<th>(.*?)</th>").findAll(h.groupValues[1]).map { text(it.groupValues[1]) }.toList()
                val bodyStart = h.range.last
                val bodyEnd = html.indexOf("</tbody>", bodyStart).takeIf { it > 0 } ?: continue
                val rows = ROW.findAll(html.substring(bodyStart, bodyEnd)).map { r -> CELL.findAll(r.groupValues[1]).map { it.groupValues[1] }.toList() }
                if (names.firstOrNull() == "Collection time") {
                    rows.forEach { cells ->
                        samples += ChamberSample(local(text(cells.firstOrNull() ?: "")), cells.drop(1).mapIndexed { i, c ->
                            val (valueText, validity) = c.split("<br>").let { text(it[0]) to it.getOrNull(1)?.let(::text) }
                            val parts = valueText.split(' ', limit = 2)
                            ChamberSample.Channel(names.getOrElse(i + 1) { "channel ${i + 1}" }, parts[0].toDoubleOrNull(), parts.getOrNull(1), validity)
                        })
                    }
                } else if (names.take(3) == listOf("Sequence", "Time", "Event")) {
                    rows.forEach { cells ->
                        if (cells.size < 3) return@forEach
                        val details = cells.getOrNull(3)?.let { d ->
                            try { json.parseToJsonElement(unescape(text(d))) as? JsonObject } catch (e: Exception) { null }
                        }
                        events += ShiftEvent(text(cells[0]).toLongOrNull(), local(text(cells[1])), text(cells[2]), details)
                    }
                }
            }
            // The page lists samples newest first; keep everything oldest first.
            return PublicLive(number, shift, samples.sortedBy { it.at }, events.sortedBy { it.sequence ?: 0 })
        }

        private fun text(html: String) = unescape(TAG.replace(html, " ")).replace(Regex("\\s+"), " ").trim()

        private fun unescape(s: String) = s.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&#x27;", "'").replace("&#39;", "'").replace("&nbsp;", " ").replace("&amp;", "&")

        /** "2026-11-25 14:36:40 CET" (Prague local time). */
        private fun local(s: String?): Instant? = try {
            s?.takeIf { it.length >= 19 && it[0].isDigit() }?.let { LocalDateTime.parse(it.substring(0, 19), LOCAL).atZone(PRAGUE).toInstant() }
        } catch (e: Exception) {
            null
        }
    }
}
