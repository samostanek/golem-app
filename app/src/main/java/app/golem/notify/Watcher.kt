package app.golem.notify

import android.content.Context
import app.golem.core.ShotStatus
import app.golem.core.live.ShiftEvent
import app.golem.data.AppGraph
import app.golem.data.LiveState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Turns what the app sees (latest shot number, session state, Shift events) into notifications,
 * once each. Shared by the 15-minute job and [LiveWatchService].
 */
object Watcher {
    private val mutex = Mutex()

    /** Module errors are checked this long after publication, when analyses have usually finished. */
    const val ERROR_CHECK_DELAY_MS = 3 * 60_000L

    /** Shot [n] is the latest published one. Notifies new shots (once) and returns whether it was new. */
    suspend fun onLatestShot(context: Context, n: Int): Boolean = mutex.withLock {
        val graph = AppGraph.get(context)
        val prefs = graph.watchPrefs
        val last = prefs.lastShot()
        if (n <= last) return false
        prefs.setLastShot(n)
        // First run: remember where we are, don't announce history.
        if (last == 0) return false
        if (prefs.current().newShots) {
            val row = runCatching { graph.api.row(n) }.getOrNull()
            Notifier.newShot(context, row, n, missed = (n - last - 1).coerceAtMost(99))
        }
        true
    }

    /** Checks module errors of shot [n] once, if it's old enough for its analyses to be done. */
    suspend fun checkErrors(context: Context, n: Int, force: Boolean = false) = mutex.withLock {
        val graph = AppGraph.get(context)
        val prefs = graph.watchPrefs
        val settings = prefs.current()
        if (!settings.moduleErrors || settings.errorRules.isEmpty() || prefs.lastErrorShot() >= n) return
        if (!force) {
            val row = runCatching { graph.api.row(n) }.getOrNull() ?: return
            val age = row.timeMillis?.let { System.currentTimeMillis() - it } ?: return
            if (age < ERROR_CHECK_DELAY_MS || row.status == ShotStatus.ANALYSING && age < 15 * 60_000L) return
        }
        val errors = runCatching { graph.api.moduleErrors(n, settings.errorRules) }.getOrElse { return }
        prefs.setLastErrorShot(n)
        Notifier.moduleErrors(context, n, errors)
    }

    /** Session [number] is open (or [number] is null if closed). Notifies a newly opened session once. */
    suspend fun onSession(context: Context, number: Int?, open: Boolean, setup: String?) = mutex.withLock {
        if (!open || number == null) return
        val prefs = AppGraph.get(context).watchPrefs
        val last = prefs.lastSession()
        if (number <= last) return
        prefs.setLastSession(number)
        if (last != 0 && prefs.current().sessionStarted) Notifier.sessionStarted(context, number, setup)
    }

    /** Session number and setup from whatever the live state knows. */
    fun session(state: LiveState): Triple<Int?, Boolean, String?> {
        state.status?.session?.let { return Triple(it.number, it.isOpen, it.setup) }
        val last = state.events.lastOrNull { it.kind == "session_opened" || it.kind == "session_closed" }
        return Triple(last?.let(::sessionNumber), last?.kind == "session_opened", last?.detail("setup"))
    }

    private fun sessionNumber(e: ShiftEvent): Int? = (e.detail("number") ?: e.detail("session_number"))?.toIntOrNull()

    /** The 15-minute check: latest shot, its errors, the session, and whether to start the watcher. */
    suspend fun periodic(context: Context) {
        val graph = AppGraph.get(context)
        if (!graph.watchPrefs.current().anyNotifications) return
        val latest = runCatching { graph.api.latestNumber() }.getOrNull()
        if (latest != null) {
            onLatestShot(context, latest)
            checkErrors(context, latest)
        }
        val page = runCatching { graph.live.fetchPublic() }.getOrNull() ?: return
        val state = LiveState(publicShift = page.shift, events = page.events)
        val (number, open, setup) = session(state)
        onSession(context, number, open, setup)
        if (open || page.shift.isOpen) LiveWatchService.startIfWanted(context, number)
    }
}
