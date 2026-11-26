package app.golem.core.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTest {
    private fun fixture(name: String) = javaClass.getResource("/fixtures/$name")!!.readText()

    /** Shaped like docs/CONDUCTOR-STATUS-READONLY.md describes the live files. */
    private val statusOutput = """
        @@shift
        {"number": 2012, "status": "open", "opened_at": "2026-11-25T13:36:40.1+00:00", "closed_at": null, "last_event_sequence": 4500}
        @@session
        {"number": 4809, "status": "open", "opened_at": "2026-11-25T13:50:00+00:00", "shift_number": 2012, "setup": "training_courses.x", "setup_document": {"name": "PRPL 2026"}}
        @@hold

        @@process
        12345 /tG/Conductor/.venv/bin/python -m conductor --target production discharge run --mode real --comment Repeat
        @@locks
        python 12345 WRITE /tG/data/production/state/session-lifecycle.lock
        @@workflow
        WORKFLOW: NUMBERING
        WORKFLOW: PREPARING
        WORKFLOW: ARMING
        @@end
    """.trimIndent()

    @Test fun statusSnapshot() {
        val s = LiveParsers.status(statusOutput)
        assertEquals(2012, s.shift!!.number)
        assertTrue(s.shift!!.isOpen)
        assertEquals(4809, s.session!!.number)
        assertEquals("PRPL 2026", s.session!!.setup)
        assertTrue(s.session!!.isOpen)
        assertNull(s.hold)
        assertTrue(s.dischargeProcess!!.contains("discharge run"))
        assertEquals(1, s.locks.size)
        assertEquals("ARMING", s.phase)
    }

    @Test fun indentedMarkersAreAccepted() {
        val s = LiveParsers.status(statusOutput.lines().joinToString("\n") { "    $it" })
        assertEquals(4809, s.session!!.number)
        assertEquals("ARMING", s.phase)
    }

    @Test fun noSessionNoShift() {
        val s = LiveParsers.status("@@shift\n@@session\n@@hold\nmaintenance\n@@process\n@@locks\n@@workflow\n@@end\n")
        // tG removes shift.json when no shift is open: an empty section means "no shift".
        assertEquals(LiveParsers.NO_SHIFT, s.shift)
        assertFalse(s.shift!!.isOpen)
        assertNull(s.session)
        assertEquals("maintenance", s.hold)
        assertNull(s.dischargeProcess)
        assertNull(s.phase)
    }

    /** What tG returned on 2026-11-25 with no shift open (shape of the real output). */
    @Test fun realIdleOutput() {
        val s = LiveParsers.status(
            """
            @@shift

            @@session

            @@hold
            Shutdown 2026-11-25T18:13:59+01:00

            @@process

            @@locks

            @@workflow
            WORKFLOW: PUBLISHING — each module summarizing its record
            WORKFLOW: Shot 55074 published: /tG/database/operation
            WORKFLOW: Discharge complete.

            @@end
            """.trimIndent(),
        )
        assertFalse(s.shift!!.isOpen)
        assertNull(s.session)
        assertEquals("Shutdown", s.holdReason)
        assertEquals(java.time.Instant.parse("2026-11-25T17:13:59Z"), s.holdSince)
        // Old pane contents with no discharge running: no phase.
        assertEquals(3, s.workflows.single().lines.size)
        assertNull(s.phase)
        assertNull(LiveParsers.progress(s, emptyList()))
    }

    /**
     * A queued shot running while the tmux pane still ends in an old "Discharge complete.": the
     * phase comes from the place that changed after the discharge was requested.
     */
    @Test fun phaseFromWhereverTheRunPrints() {
        val output = """
            @@process
            4242 /tG/Conductor/.venv/bin/python -m conductor --target production discharge run --mode real
            @@workflow:tmux
            1795620000
            WORKFLOW: PUBLISHING — each module summarizing its record
            WORKFLOW: Shot 55074 published: /tG/database/operation
            WORKFLOW: Discharge complete.

            @@workflow:remote-queue
            1795708230
            WORKFLOW: Shot 55105 published: /tG/database/operation
            WORKFLOW: Discharge complete.
            WORKFLOW: NUMBERING
            WORKFLOW: PREPARING
            WORKFLOW: ARMING — charging the banks

            @@workflow:discharge

            @@end
        """.trimIndent()
        val s = LiveParsers.status(output)
        assertEquals(listOf("tmux", "remote-queue"), s.workflows.map { it.source })
        assertEquals(java.time.Instant.ofEpochSecond(1795620000), s.workflows[0].changedAt)
        val requested = LiveParsers.events(
            """{"sequence": 4691, "timestamp": "2026-11-26T15:50:14+00:00", "kind": "discharge_requested", "details": {"mode": "real"}}
            {"sequence": 4692, "timestamp": "2026-11-26T15:50:14+00:00", "kind": "shot_number_allocated", "details": {"shot_number": 55106}}""",
        )
        val p = LiveParsers.progress(s, requested)!!
        assertEquals("ARMING — charging the banks", p.phase)
        assertEquals("remote queue log", p.phaseSource)
        assertEquals(55106, p.shot)
        // Only this run's lines are shown.
        assertEquals(3, s.runningWorkflow(p.requestedAt)!!.lastRun.size)

        // Without event times, an unfinished run still wins over the finished one.
        assertEquals("remote-queue", s.runningWorkflow()!!.source)

        // Nothing printed since the request (a shot started from a shell): the events tell the phase.
        val stale = LiveParsers.status(output.replace("1795708230", "1795707000"))
        val countdown = requested + LiveParsers.event(
            """{"sequence": 4694, "timestamp": "2026-11-26T15:51:13+00:00", "kind": "announcement_played", "details": {"id": "discharge.countdown"}}""",
        )!!
        val q = LiveParsers.progress(stale, countdown)!!
        assertEquals("Shift events", q.phaseSource)
        assertTrue(q.phase!!.startsWith("COUNTDOWN"))
        assertEquals("CHARGING", LiveParsers.eventPhase(requested + LiveParsers.event(
            """{"sequence": 4693, "kind": "announcement_played", "timestamp": "2026-11-26T15:50:25+00:00", "details": {"id": "discharge.charging"}}""",
        )!!))
    }

    /**
     * Shot 55118 (2026-11-26) as tG showed it: the tmux pane last changed with shot 55105, the queue
     * and discharge logs are older still, and the shot printed its phases nowhere. Only the
     * events tell the phase; it must never read the pane's old "Discharge complete.".
     */
    @Test fun realShotWithNoWorkflowLines() {
        val status = LiveParsers.status(
            """
            @@shift
            {"number": 2014, "status": "open", "opened_at": "2026-11-26T14:01:08+00:00", "closed_at": null}
            @@process
            4242 /tG/Conductor/.venv/bin/python -m conductor --target production discharge run --mode real
            @@workflow:tmux
            1795707217
            WORKFLOW: Shot 55105 published: /tG/database/operation/shots/55105 -> http://gol
            WORKFLOW: Shot 55105: FasXCam data announced to the COMPASS CDB (HTTP 200).
            WORKFLOW: Discharge complete.

            @@workflow:remote-queue
            1795606510
            WORKFLOW: Discharge complete.

            @@workflow:discharge
            1793802720
            WORKFLOW: Discharge complete.

            @@end
            """.trimIndent(),
        )
        val all = LiveParsers.events(
            """
            {"sequence": 4811, "timestamp": "2026-11-26T16:54:34+00:00", "kind": "announcement_played", "details": {"id": "discharge.completed"}}
            {"sequence": 4812, "timestamp": "2026-11-26T16:55:19+00:00", "kind": "discharge_requested", "details": {"mode": "real", "session_number": 4812}}
            {"sequence": 4813, "timestamp": "2026-11-26T16:55:19+00:00", "kind": "shot_number_allocated", "details": {"shot_number": 55118}}
            {"sequence": 4814, "timestamp": "2026-11-26T16:55:31+00:00", "kind": "announcement_played", "details": {"id": "discharge.charging"}}
            {"sequence": 4815, "timestamp": "2026-11-26T16:56:19+00:00", "kind": "announcement_played", "details": {"id": "discharge.countdown"}}
            """.trimIndent(),
        )
        val phases = (2..all.size).map { n -> LiveParsers.progress(status, all.take(n))!! }
        assertEquals(listOf("REQUESTED", "PREPARING", "CHARGING"), phases.take(3).map { it.phase })
        assertTrue(phases.last().phase!!.startsWith("COUNTDOWN"))
        assertTrue(phases.all { it.phaseSource == "Shift events" })
        assertNull(phases.first().shot) // not allocated yet
        assertTrue(phases.drop(1).all { it.shot == 55118 })
        assertNull(status.runningWorkflow(phases.last().requestedAt))
    }

    @Test fun holdWithoutTimestamp() {
        val s = LiveParsers.status("@@hold\nmaintenance by Vojta\n@@end\n")
        assertEquals("maintenance by Vojta", s.holdReason)
        assertNull(s.holdSince)
    }

    @Test fun operationsSnapshot() {
        val ops = LiveParsers.operations(
            """
            @@processes
            111 /tG/Conductor/.venv/bin/python -m modules.infrastructure.chamber.collector
            @@tmux
            pumpdown: 1 windows (created Wed Nov 25 13:00:00 2026)
            @@log:pumpdown
            WORKFLOW: Pumping 120 s: chamber 0.02 Pa; backing 6 Pa.
            @@log:baking

            @@log:glow

            @@queue_control
            pause
            @@queue_log
            Remote queue: paused.
            @@queue_requests
            v77|0||||Student A|first shot | with pipe
            @@end
            """.trimIndent(),
        )
        assertEquals(1, ops.processes.size)
        assertEquals(setOf("pumpdown"), ops.logs.keys)
        assertEquals("pause", ops.queueControl)
        val q = ops.queueRequests.single()
        assertEquals("waiting", q.statusLabel)
        assertEquals("Student A", q.identification)
        assertEquals("first shot | with pipe", q.comment)
    }

    @Test fun eventsAndProgress() {
        val events = LiveParsers.events(
            """
            {"sequence": 10, "timestamp": "2026-11-25T15:50:02+00:00", "kind": "discharge_requested", "details": {"mode": "real"}}
            {"sequence": 11, "timestamp": "2026-11-25T15:50:12+00:00", "kind": "shot_number_allocated", "details": {"shot_number": 55091}}
            not json
            {"sequence": 12, "timestamp": "2026-11-25T15:50:20+00:00", "kind": "announcement_played", "details": {"id": "discharge.charging"}}
            """.trimIndent(),
        )
        assertEquals(3, events.size)
        assertEquals(55091, events[1].shot)
        val p = LiveParsers.progress(LiveParsers.status(statusOutput), events)!!
        assertEquals(55091, p.shot)
        assertEquals("ARMING", p.phase)

        val done = events + LiveParsers.event(
            """{"sequence": 20, "timestamp": "2026-11-25T15:54:01+00:00", "kind": "discharge_completed", "details": {"number": 55091, "outcome": "completed"}}""",
        )!!
        assertNull(LiveParsers.progress(LiveParsers.status("@@process\n@@end"), done))
    }

    @Test fun eventModule() {
        val e = LiveParsers.event("""{"sequence": 1, "timestamp": "2026-11-25T15:50:02+00:00", "kind": "module_finished", "details": {"role": "diagnostics.fast_cameras.pc", "status": "failed"}}""")!!
        assertEquals("diagnostics.fast_cameras", e.module)
        assertTrue(e.isError)
    }

    @Test fun chamberSample() {
        val s = LiveParsers.sample(
            """{"collected_at": "2026-11-25T17:01:09+00:00", "channels": [
                {"role": "chamber_pressure", "value": 0.0119, "unit": "Pa", "validity": "valid"},
                {"role": "chamber_temperature", "value": 33.1, "unit": "°C", "validity": "stale"}]}""",
        )!!
        assertEquals(2, s.channels.size)
        assertEquals(0.0119, s.channels[0].value!!, 1e-9)
        assertEquals("stale", s.channels[1].validity)
    }

    @Test fun publicLivePage() {
        val p = PublicLive.parse(fixture("public-live.html"))!!
        assertEquals(2012, p.shiftNumber)
        assertTrue(p.shift.isOpen)
        assertEquals("2026-11-25T13:36:40Z", p.shift.openedAt.toString())
        assertTrue("samples: ${p.samples.size}", p.samples.size >= 10)
        val last = p.samples.last()
        assertEquals(listOf("Chamber pressure", "Backing-line pressure", "Chamber temperature"), last.channels.map { it.name })
        assertEquals("Pa", last.channels[0].unit)
        assertEquals("valid", last.channels[0].validity)
        assertTrue(p.events.size > 100)
        val completed = p.events.first { it.kind == "discharge_completed" }
        assertNotNull(completed.shot)
        assertEquals("completed", completed.detail("outcome"))
        assertTrue(p.events.zipWithNext().all { (a, b) -> (a.sequence ?: 0) <= (b.sequence ?: 0) })
    }

    @Test fun publicParserRejectsOtherPages() {
        assertNull(PublicLive.parse("<html><title>Index of /shotdir</title></html>"))
    }

    /** The allowlist must stay read-only: no writes, no actuation, no operator input. */
    @Test fun commandsAreReadOnly() {
        val forbidden = listOf(
            Regex("""(^|[^2])>"""), Regex("""\brm\b"""), Regex("""\btouch\b"""), Regex("""\bflock\b"""), Regex("""\bkill"""),
            Regex("""\bsudo\b"""), Regex("""\btee\b"""), Regex("""\bmv\b"""), Regex("""\bcp\b"""), Regex("""\bchmod\b"""),
            Regex("""tmux (attach|send-keys|kill)"""), Regex("""\bCn\b"""), Regex("""RemoteQueue"""), Regex("""Dirigent"""),
            Regex("""\bsystemctl\b"""), Regex("""(?i)\b(insert|update|delete|drop|alter)\b"""), Regex("""\bemail\b"""), Regex("""\bip\b"""),
        )
        val all = ReadOnlyCommands.all.filter { "<shift>" !in it.command } + ReadOnlyCommands.shiftEvents(2012)
        for (cmd in all) {
            val text = cmd.command.replace("2>/dev/null", "")
            for (f in forbidden) assertFalse("${cmd.id} matches ${f.pattern}", f.containsMatchIn(text))
        }
        assertTrue(ReadOnlyCommands.EVENTS.streaming && ReadOnlyCommands.SAMPLES.streaming)
        assertFalse(ReadOnlyCommands.STATUS.streaming)
    }

    @Test(expected = IllegalArgumentException::class)
    fun shiftNumberIsValidated() {
        ReadOnlyCommands.shiftEvents(-1)
    }
}
