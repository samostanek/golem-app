package app.golem.notify

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.golem.data.AppGraph
import app.golem.data.LiveSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Watches an open shift/session in the background (foreground service with an ongoing
 * notification), so session and shot notifications arrive at once instead of every 15 min.
 * Stops by itself once no shift or session is open, or when the user taps "Stop watching".
 */
class LiveWatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val session = intent.getIntExtra(EXTRA_SESSION, 0)
            runBlocking { AppGraph.get(this@LiveWatchService).watchPrefs.setStoppedSession(session) }
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground("Connecting…", 0)
        if (!running) {
            running = true
            watch()
        }
        return START_STICKY
    }

    private fun startInForeground(text: String, session: Int) {
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, LiveWatchService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_SESSION, session),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        ServiceCompat.startForeground(
            this, Notifier.WATCH_ID, Notifier.watching(this, text, stop),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
    }

    /** The part of the live state the service acts on; samples arriving every 2.5 s don't change it. */
    private data class Snapshot(
        val session: Int?,
        val open: Boolean,
        val setup: String?,
        val latestCompleted: Int?,
        val text: String,
        val nothingOpen: Boolean,
    )

    private fun snapshot(state: app.golem.data.LiveState): Snapshot {
        val (session, open, setup) = Watcher.session(state)
        val progress = state.progress
        val text = when {
            progress != null -> "Discharge in progress" + (progress.shot?.let { " · #$it" } ?: "") + (progress.phase?.let { " · $it" } ?: "")
            open -> "Session ${session ?: ""} open".replace("  ", " ")
            state.shift?.isOpen == true -> "Shift ${state.shift?.number ?: ""} open"
            else -> "No session open"
        } + when (state.source) {
            LiveSource.SSH -> " · tG"
            LiveSource.PUBLIC -> " · public page"
            LiveSource.NONE -> " · offline"
        }
        return Snapshot(
            session, open, setup,
            state.events.filter { it.kind == "discharge_completed" }.mapNotNull { it.shot }.maxOrNull(),
            text,
            nothingOpen = state.source != LiveSource.NONE && !open && state.shift?.isOpen != true,
        )
    }

    private fun watch() {
        val graph = AppGraph.get(this)
        graph.live.acquire(onScreen = false)
        var idleSince: Long? = null
        // On mobile data with mobile data turned off: stop; the 15-minute job restarts it on Wi-Fi.
        scope.launch {
            graph.dataPolicy.allowed.collect { if (!it) stopSelf() }
        }
        scope.launch {
            val errorChecks = mutableSetOf<Int>()
            graph.live.state.map(::snapshot).distinctUntilChanged().collect { snap ->
                Watcher.onSession(this@LiveWatchService, snap.session, snap.open, snap.setup)
                // Each newly completed discharge: announce it, then check its modules a bit later.
                snap.latestCompleted?.let { n ->
                    if (Watcher.onLatestShot(this@LiveWatchService, n) && errorChecks.add(n)) {
                        launch {
                            delay(Watcher.ERROR_CHECK_DELAY_MS)
                            Watcher.checkErrors(this@LiveWatchService, n, force = true)
                        }
                    }
                }
                startInForeground(snap.text, snap.session ?: 0)
                idleSince = if (snap.nothingOpen) idleSince ?: System.currentTimeMillis() else null
            }
        }
        // Nothing open for a while (and we know it): stop.
        scope.launch {
            while (true) {
                delay(60_000)
                if (idleSince?.let { System.currentTimeMillis() - it > IDLE_STOP_MS } == true) stopSelf()
            }
        }
    }

    override fun onDestroy() {
        if (running) AppGraph.get(this).live.release(onScreen = false)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "app.golem.STOP_WATCHING"
        private const val EXTRA_SESSION = "session"
        private const val IDLE_STOP_MS = 10 * 60_000L

        /**
         * Starts watching if the user wants background watching with notifications, and didn't
         * stop it for this [session]. From the background this only works when the app is
         * exempt from battery optimisation (Android's rule); failures are ignored, the
         * 15-minute check still runs.
         */
        suspend fun startIfWanted(context: Context, session: Int?) {
            val prefs = AppGraph.get(context).watchPrefs
            val s = prefs.current()
            if (!s.backgroundWatch || !s.anyNotifications || !Notifier.canPost(context)) return
            if (!AppGraph.get(context).dataPolicy.allowedNow()) return
            if (session != null && prefs.stoppedSession() == session) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, LiveWatchService::class.java))
            } catch (e: Exception) {
                // ForegroundServiceStartNotAllowedException and friends: not allowed right now.
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LiveWatchService::class.java))
        }
    }
}
