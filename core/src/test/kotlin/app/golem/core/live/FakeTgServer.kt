package app.golem.core.live

import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Paths
import java.time.Instant
import kotlin.concurrent.thread

/**
 * A stand-in for tG for trying the app's live monitor on an emulator without touching GOLEM.
 * Answers only the app's read-only commands, with a discharge cycling through its phases.
 *
 *     FAKE_TG=1 ./gradlew :core:test --tests '*FakeTgServer*' -i
 *
 * In the app (emulator): host 10.0.2.2, port [PORT], user [USER], password [PASSWORD].
 * These are throwaway test credentials for this fake server only.
 */
class FakeTgServer {
    companion object {
        const val PORT = 2222
        const val USER = "golem"
        const val PASSWORD = "fake-tg-test"
        private val PHASES = listOf("NUMBERING", "PREPARING", "ARMING", "EXECUTING", "FIRING", "COLLECTING", "SECURING", "PUBLISHING")
    }

    private val t0 = System.currentTimeMillis()
    private fun cycle() = ((System.currentTimeMillis() - t0) / 1000 / 8).toInt() // 8 s per phase
    /** A new session every two discharges (~3 min), to try "session started" notifications. */
    private fun session() = 4809 + cycle() / (2 * (PHASES.size + 4))
    private fun now() = Instant.now().toString()
    private var seq = 5000L

    @Test fun run() {
        assumeTrue(System.getenv("FAKE_TG") == "1")
        val server = SshServer.setUpDefaultServer().apply {
            port = PORT
            keyPairProvider = SimpleGeneratorHostKeyProvider(Paths.get("build/fake-tg-hostkey.ser"))
            setPasswordAuthenticator { u, p, _ -> u == USER && p == PASSWORD }
            setCommandFactory { _, command -> Respond(command) }
        }
        server.start()
        println("FAKE_TG listening on port $PORT")
        Thread.sleep(System.getenv("FAKE_TG_MINUTES")?.toLongOrNull()?.times(60_000) ?: 30 * 60_000L)
        server.stop()
    }

    private inner class Respond(private val command: String) : Command {
        private lateinit var out: OutputStream
        private lateinit var exit: ExitCallback
        @Volatile private var stopped = false
        override fun setInputStream(`in`: InputStream?) {}
        override fun setOutputStream(out: OutputStream) { this.out = out }
        override fun setErrorStream(err: OutputStream?) {}
        override fun setExitCallback(callback: ExitCallback) { exit = callback }
        override fun destroy(channel: ChannelSession?) { stopped = true }

        private fun write(s: String) { out.write(s.toByteArray()); out.flush() }

        override fun start(channel: ChannelSession?, env: Environment?) {
            println("FAKE_TG command: ${command.lineSequence().first()}")
            thread(isDaemon = true) {
                try {
                    when (command) {
                        ReadOnlyCommands.STATUS.command -> write(status())
                        ReadOnlyCommands.OPERATIONS.command -> write(operations())
                        ReadOnlyCommands.EVENTS.command -> events()
                        ReadOnlyCommands.SAMPLES.command -> samples()
                        else -> if (command.contains("/shifts/") && command.contains("events.jsonl")) write(shiftLog()) else write("refused\n")
                    }
                } catch (e: Exception) {
                    // client went away
                }
                exit.onExit(0)
            }
        }

        private fun phase(): String? = (cycle() % (PHASES.size + 4)).let { PHASES.getOrNull(it) }

        private fun status(): String {
            val p = phase()
            val workflow = if (p == null) "" else PHASES.take(PHASES.indexOf(p) + 1).joinToString("\n") { "WORKFLOW: $it …" }
            return """
                @@shift
                {"number": 2012, "status": "open", "opened_at": "2026-11-25T13:36:40+00:00", "closed_at": null}
                @@session
                {"number": ${session()}, "status": "open", "opened_at": "2026-11-25T13:50:00+00:00", "setup_document": {"name": "Fake tG: PRPL 2026 energy confinement"}}
                @@hold
                @@process
                ${if (p != null) "4242 /tG/Conductor/.venv/bin/python -m conductor --target production discharge run --mode real" else ""}
                @@locks
                ${if (p != null) "python 4242 WRITE /tG/data/production/state/session-lifecycle.lock" else ""}
                @@workflow:tmux
                ${System.currentTimeMillis() / 1000}
                $workflow
                @@end
            """.trimIndent() + "\n"
        }

        private fun operations() = """
            @@processes
            111 /tG/Conductor/.venv/bin/python -m modules.infrastructure.chamber.collector
            @@tmux
            shot: 1 windows (created Wed Nov 25 14:00:00 2026)
            remote: 1 windows (created Wed Nov 25 14:00:00 2026)
            @@log:pumpdown
            WORKFLOW: Pumping 3600 s: chamber 0.012 Pa; backing 6.2 Pa.
            @@log:baking
            @@log:glow
            @@queue_control
            run
            @@queue_log
            Remote queue: v101 -> shot 55098, plasma.
            Remote queue: waiting for a request.
            @@queue_requests
            v102|0||||Fake student|U_Bt 800 V, H2 12 mPa
            @@end
        """.trimIndent() + "\n"

        private fun event(kind: String, details: String) = """{"sequence": ${seq++}, "timestamp": "${now()}", "kind": "$kind", "details": $details}""" + "\n"

        private fun events() {
            var openedSession = session()
            write(event("session_opened", """{"number": $openedSession}"""))
            var last = -1
            while (!stopped) {
                val c = cycle()
                if (session() != openedSession) {
                    write(event("session_closed", """{"number": $openedSession}"""))
                    openedSession = session()
                    write(event("session_opened", """{"number": $openedSession}"""))
                }
                if (c != last) {
                    last = c
                    val shot = 60000 + c / (PHASES.size + 4)
                    when (phase()) {
                        "NUMBERING" -> { write(event("discharge_requested", """{"mode": "real"}""")); write(event("shot_number_allocated", """{"shot_number": $shot}""")) }
                        "PREPARING" -> write(event("announcement_played", """{"id": "discharge.charging", "severity": "info"}"""))
                        "FIRING" -> write(event("announcement_played", """{"id": "discharge.countdown"}"""))
                        "COLLECTING" -> write(event("fast_cameras.stale_files", """{"module": "diagnostics.fast_cameras", "severity": "warning"}"""))
                        "PUBLISHING" -> { write(event("legacy_tree_built", """{"shot_number": $shot}""")); write(event("discharge_completed", """{"number": $shot, "outcome": "completed", "session_number": 4809}""")) }
                        else -> {}
                    }
                }
                Thread.sleep(500)
            }
        }

        private fun samples() {
            var i = 0
            while (!stopped) {
                val p = 0.012 + 0.002 * kotlin.math.sin(i / 10.0)
                write("""{"collected_at": "${now()}", "channels": [{"role": "chamber_pressure", "value": $p, "unit": "Pa", "validity": "valid"}, {"role": "backing_pressure", "value": 6.2, "unit": "Pa", "validity": "valid"}, {"role": "chamber_temperature", "value": ${33 + i % 5 * 0.1}, "unit": "°C", "validity": "valid"}]}""" + "\n")
                i++
                Thread.sleep(if (i < 50) 5 else 2500)
            }
        }

        private fun shiftLog(): String = buildString {
            append("""{"sequence": 4300, "timestamp": "2026-11-25T14:08:30+00:00", "kind": "discharge_requested", "details": {"mode": "real"}}""").append('\n')
            append("""{"sequence": 4301, "timestamp": "2026-11-25T14:08:40+00:00", "kind": "shot_number_allocated", "details": {"shot_number": 55074}}""").append('\n')
            append("""{"sequence": 4302, "timestamp": "2026-11-25T14:09:31+00:00", "kind": "module_finished", "details": {"module": "diagnostics.basic_diagnostics_training_courses", "status": "failed", "error": "rigol arm failed: No route to host"}}""").append('\n')
            append("""{"sequence": 4303, "timestamp": "2026-11-25T14:10:46+00:00", "kind": "discharge_completed", "details": {"number": 55074, "outcome": "completed", "session_number": 4809}}""").append('\n')
        }
    }
}
