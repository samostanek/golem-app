package app.golem.core.live

/**
 * A shell command the app may run on tG. The constructor is private: the only instances are
 * the ones in [ReadOnlyCommands], so the SSH layer can't be handed anything else.
 */
class ReadOnlyCommand private constructor(
    val id: String,
    val title: String,
    /** When and why the app runs it, shown in Settings. */
    val purpose: String,
    val command: String,
    /** Keeps running and streams lines (tail -F) until the app closes the channel. */
    val streaming: Boolean = false,
) {
    override fun toString() = id

    internal companion object {
        fun of(id: String, title: String, purpose: String, command: String, streaming: Boolean = false) =
            ReadOnlyCommand(id, title, purpose, command.trimIndent().trim(), streaming)
    }
}

/**
 * Everything the app ever runs over SSH. Each command only reads files, lists processes or
 * locks, or runs a read-only SELECT; none of them touches hardware, takes a lock or writes
 * anything (see docs/CONDUCTOR-STATUS-READONLY.md). Settings lists them verbatim.
 */
object ReadOnlyCommands {
    private const val P = "/tG/data/production"

    /** Output sections are introduced by "@@name" lines, so one round trip reads everything. */
    val STATUS = ReadOnlyCommand.of(
        "status",
        "Shift, session and discharge status",
        "Every 5 s while the live monitor is open: shift and session records, the discharge hold, " +
            "whether a discharge process runs, held locks, and the last workflow phase lines wherever a discharge " +
            "prints them (the tmux 'shot' pane, the newest remote queue log, the newest discharge log), each with " +
            "the time it last changed.",
        """
        L=$P/live; S=$P/state
        echo @@shift; cat ${'$'}L/shift/shift.json 2>/dev/null; echo
        echo @@session; cat ${'$'}L/session/session.json 2>/dev/null; echo
        echo @@hold; cat ${'$'}S/discharge-hold 2>/dev/null; echo
        echo @@process; pgrep -af '^/tG/Conductor/.venv/bin/python -m conductor .*discharge run'; echo
        echo @@locks; lslocks -n -o COMMAND,PID,MODE,PATH 2>/dev/null | grep $P/state/; echo
        echo @@workflow:tmux; tmux display-message -p -t shot '#{window_activity}' 2>/dev/null; tmux capture-pane -p -t shot -S -400 2>/dev/null | grep -E 'WORKFLOW|ABORT' | tail -n 8; echo
        for k in remote-queue discharge; do echo "@@workflow:${'$'}k"; F=${'$'}(ls -t $P/${'$'}k-*.log 2>/dev/null | head -n 1); [ -n "${'$'}F" ] && stat -c %Y "${'$'}F" && tail -n 4000 "${'$'}F" | grep -E 'WORKFLOW|ABORT' | tail -n 8; echo; done
        echo @@end
        """,
    )

    val EVENTS = ReadOnlyCommand.of(
        "events",
        "Shift event log (live)",
        "While the live monitor is open, and in the background while a session is open: follows the " +
            "Shift audit log, starting with its last 300 events.",
        "tail -n 300 -F $P/live/shift/events.jsonl",
        streaming = true,
    )

    val SAMPLES = ReadOnlyCommand.of(
        "samples",
        "Chamber pressure and temperature (live)",
        "While the live monitor is open: follows the chamber monitoring samples (about every 2.5 s), " +
            "starting with the last 720.",
        "tail -n 720 -F $P/live/shift/samples.jsonl",
        streaming = true,
    )

    val OPERATIONS = ReadOnlyCommand.of(
        "operations",
        "Background operations and remote queue",
        "Every 30 s while the live monitor is open: running Conductor processes, tmux sessions, the last " +
            "lines of today's pump-down, baking and glow logs, and the remote queue (control word, log, " +
            "waiting and running requests; e-mail and IP columns are never selected).",
        """
        D=${'$'}(date +%Y%m%d)
        echo @@processes; pgrep -af '^/tG/Conductor/.venv/bin/python -m (conductor|modules[.]|operation[.])'; echo
        echo @@tmux; tmux ls 2>/dev/null; echo
        for f in pumpdown baking glow; do echo "@@log:${'$'}f"; tail -n 8 "$P/${'$'}f-${'$'}D.log" 2>/dev/null; echo; done
        echo @@queue_control; cat /tmp/golemRemoteCommand 2>/dev/null; echo
        echo @@queue_log; tail -n 12 "${'$'}(ls -t $P/remote-queue-*.log 2>/dev/null | head -1)" 2>/dev/null; echo
        echo @@queue_requests; PGPASSWORD="${'$'}(cat /tG/production/psql_password 2>/dev/null)" psql -h 127.0.0.1 -U golem -d golem_database -At -F '|' -c "SELECT vshotno, status, shotno, plazma, date, identification, comment FROM remote.shots WHERE status < 2 ORDER BY date;" 2>/dev/null; echo
        echo @@end
        """,
    )

    /** The full event log of shift [shift] (for a shot's "Conductor log"); falls back to the live shift. */
    fun shiftEvents(shift: Int): ReadOnlyCommand {
        require(shift in 1..9_999_999) { "Bad shift number" }
        return shiftEventsTemplate(shift.toString())
    }

    private fun shiftEventsTemplate(shift: String) = ReadOnlyCommand.of(
        "shift-events",
        "Event log of one shift",
        "When you open a shot or module page: reads the event log of the shift the shot belongs to, " +
            "to show the Conductor events of that discharge.",
        """
        F=$P/shifts/$shift/events.jsonl; [ -f "${'$'}F" ] || F=$P/live/shift/events.jsonl; cat "${'$'}F"
        """,
    )

    /** One-shot commands Settings may run to show their raw output. */
    val runnable: List<ReadOnlyCommand> = listOf(STATUS, OPERATIONS)

    /** For display in Settings. */
    val all: List<ReadOnlyCommand> = listOf(STATUS, EVENTS, SAMPLES, OPERATIONS, shiftEventsTemplate("<shift>"))
}
