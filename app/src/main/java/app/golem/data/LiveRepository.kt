package app.golem.data

import app.golem.core.live.ChamberSample
import app.golem.core.live.DischargeProgress
import app.golem.core.live.LiveParsers
import app.golem.core.live.LiveStatus
import app.golem.core.live.Operations
import app.golem.core.live.PublicLive
import app.golem.core.live.ReadOnlyCommand
import app.golem.core.live.ReadOnlyCommands
import app.golem.core.live.ShiftEvent
import app.golem.core.live.ShiftInfo
import app.golem.core.live.SshAuthException
import app.golem.core.live.SshConnection
import app.golem.core.live.UntrustedHostKeyException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.Instant

enum class LiveSource { SSH, PUBLIC, NONE }

/** Everything the live monitor shows. */
data class LiveState(
    val source: LiveSource = LiveSource.NONE,
    val connecting: Boolean = false,
    /** Why SSH isn't used right now (not configured, unreachable, untrusted key…). */
    val sshProblem: String? = null,
    val status: LiveStatus? = null,
    /** Shift info when only the public page is available. */
    val publicShift: ShiftInfo? = null,
    val events: List<ShiftEvent> = emptyList(),
    val samples: List<ChamberSample> = emptyList(),
    val operations: Operations? = null,
    val updatedAt: Instant? = null,
    /**
     * Over SSH with no shift open, tG has no live event log or samples; the public page still
     * shows the last shift, so the Events and Chamber tabs show that instead (kept apart from
     * [events] so nothing mistakes it for live data).
     */
    val previousShift: PublicLive? = null,
) {
    val shift: ShiftInfo? get() = status?.shift ?: publicShift
    val progress: DischargeProgress? get() = LiveParsers.progress(status, events)

    /** Session open according to the status file, or to the last session event of the shift. */
    val sessionOpen: Boolean
        get() = status?.session?.isOpen ?: events.lastOrNull { it.kind == "session_opened" || it.kind == "session_closed" }?.kind.let { it == "session_opened" }
}

/**
 * Keeps [state] up to date while anyone holds it (see [acquire]). Uses SSH to tG when it's
 * configured and reachable, otherwise the public shift page.
 */
class LiveRepository(
    private val scope: CoroutineScope,
    private val settings: SshSettings,
    private val http: OkHttpClient,
    private val policy: DataPolicy,
) {
    private val _state = MutableStateFlow(LiveState())
    val state: StateFlow<LiveState> = _state.asStateFlow()

    private var holders = 0
    private var job: Job? = null
    private val lock = Any()

    /**
     * Holders with the app on screen. With none (only the background watcher), the repository
     * follows just the event log and polls status and the public page every 30 s instead of
     * every 5–10 s, and leaves out chamber samples and operations.
     */
    private val visible = MutableStateFlow(0)

    /** Starts watching; call [release] with the same [onScreen] when done. Reference-counted. */
    fun acquire(onScreen: Boolean = true) = synchronized(lock) {
        holders++
        if (onScreen) visible.update { it + 1 }
        if (job?.isActive != true) job = scope.launch { run() }
    }

    fun release(onScreen: Boolean = true) = synchronized(lock) {
        holders = (holders - 1).coerceAtLeast(0)
        if (onScreen) visible.update { (it - 1).coerceAtLeast(0) }
        if (holders == 0) {
            job?.cancel()
            job = null
            connection?.close()
            connection = null
        }
    }

    /** Re-reads settings and reconnects (after the user saved SSH settings). */
    fun restart() = synchronized(lock) {
        if (holders > 0) {
            job?.cancel()
            connection?.close()
            connection = null
            job = scope.launch { run() }
        }
    }

    @Volatile private var connection: SshConnection? = null
    private val connectionMutex = Mutex()

    /** Waits [ms], or less if the app comes on screen meanwhile. */
    private suspend fun pause(ms: Long) {
        if (visible.value > 0) delay(ms) else withTimeoutOrNull(ms) { visible.first { it > 0 } }
    }

    /** Online only while [DataPolicy] allows it; pauses (closing SSH) on mobile data otherwise. */
    private suspend fun run() = policy.allowed.collectLatest { ok ->
        if (ok) runOnline() else {
            connection?.close()
            connection = null
            _state.update { it.copy(source = LiveSource.NONE, connecting = false, sshProblem = "Paused: not on Wi-Fi, and mobile data is off (Settings → Data use).") }
        }
    }

    private suspend fun runOnline() {
        var backoff = 5_000L
        while (scope.isActive) {
            val config = settings.current().toConfig()
            if (config == null) {
                _state.update { it.copy(sshProblem = "SSH isn't set up (Settings → Live monitor).") }
                publicLoop(untilMillis = Long.MAX_VALUE)
                continue
            }
            _state.update { it.copy(connecting = true) }
            val problem = try {
                val c = SshConnection(config, settings.trustedSnapshot())
                c.connect()
                connection = c
                backoff = 5_000L
                _state.update { it.copy(source = LiveSource.SSH, connecting = false, sshProblem = null) }
                sshLoop(c)
                "Connection to tG lost."
            } catch (e: UntrustedHostKeyException) {
                "Host key of ${e.hostPort} isn't trusted yet. Open Settings → Live monitor → Test connection."
            } catch (e: SshAuthException) {
                e.message
            } catch (e: IOException) {
                "tG unreachable: ${e.message}"
            } finally {
                connection?.close()
                connection = null
            }
            _state.update { it.copy(connecting = false, sshProblem = problem) }
            // Fall back to the public page for a while, then try SSH again.
            publicLoop(untilMillis = System.currentTimeMillis() + backoff)
            backoff = (backoff * 2).coerceAtMost(120_000L)
        }
    }

    private suspend fun sshLoop(c: SshConnection) = coroutineScope {
        _state.update { it.copy(events = emptyList(), samples = emptyList()) }
        launch {
            c.stream(ReadOnlyCommands.EVENTS).collect { line ->
                LiveParsers.event(line)?.let { e -> _state.update { it.copy(events = (it.events + e).takeLast(MAX_EVENTS)) } }
            }
            throw IOException("event stream ended")
        }
        // What only the screens show: chamber samples, operations and the last shift's page.
        launch {
            visible.map { it > 0 }.distinctUntilChanged().collectLatest { onScreen ->
                if (!onScreen) return@collectLatest
                coroutineScope {
                    launch {
                        c.stream(ReadOnlyCommands.SAMPLES).collect { line ->
                            LiveParsers.sample(line)?.let { s -> _state.update { it.copy(samples = (it.samples + s).takeLast(MAX_SAMPLES)) } }
                        }
                    }
                    launch {
                        while (isActive) {
                            val known = _state.value.status != null
                            val idle = _state.value.status?.shift == LiveParsers.NO_SHIFT && _state.value.events.isEmpty()
                            val previous = if (idle) runCatching { fetchPublic() }.getOrNull() else null
                            _state.update { it.copy(previousShift = previous) }
                            // Until the first status arrives we don't know whether a shift is open.
                            delay(if (known) 60_000 else 2_000)
                        }
                    }
                    launch {
                        while (isActive) {
                            val ops = LiveParsers.operations(c.exec(ReadOnlyCommands.OPERATIONS))
                            _state.update { it.copy(operations = ops) }
                            delay(30_000)
                        }
                    }
                }
            }
        }
        while (isActive) {
            val status = LiveParsers.status(c.exec(ReadOnlyCommands.STATUS))
            _state.update { it.copy(status = status, updatedAt = Instant.now()) }
            pause(if (visible.value > 0) 5_000 else 30_000)
            if (!c.isConnected) throw IOException("disconnected")
        }
    }

    private suspend fun publicLoop(untilMillis: Long) {
        while (scope.isActive && System.currentTimeMillis() < untilMillis) {
            try {
                val page = fetchPublic()
                if (page != null) _state.update {
                    it.copy(
                        source = LiveSource.PUBLIC, status = null, operations = null, publicShift = page.shift,
                        events = page.events.takeLast(MAX_EVENTS), samples = page.samples, updatedAt = Instant.now(),
                    )
                }
            } catch (e: IOException) {
                _state.update { it.copy(source = LiveSource.NONE) }
            }
            pause(if (visible.value > 0) 10_000 else 30_000)
        }
    }

    /**
     * The public shift page, parsed (null if unavailable). It's 130 kB (21 kB compressed), so it's
     * revalidated by ETag ("max-age=0"): unchanged, it costs a few hundred bytes.
     */
    suspend fun fetchPublic(): PublicLive? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(PUBLIC_LIVE).header("Cache-Control", "max-age=0").build()
        http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string()?.let(PublicLive::parse) else null }
    }

    /** Shift number → (fetched at, events); guarded by [connectionMutex]. */
    private val shiftEventsCache = HashMap<Int, Pair<Long, List<ShiftEvent>>>()

    /**
     * Events of shift [shift] over SSH (null if SSH isn't set up or fails). Uses the live
     * connection when there is one, else a short-lived one.
     */
    /**
     * The raw output of one non-streaming allowlisted command, for Settings → "Show output"
     * (to see what tG really returns). Null without SSH settings.
     */
    suspend fun rawOutput(cmd: ReadOnlyCommand): Result<String>? {
        require(!cmd.streaming) { "streaming commands have no single output" }
        val config = settings.current().toConfig() ?: return null
        return connectionMutex.withLock {
            runCatching {
                val live = connection?.takeIf { it.isConnected }
                live?.exec(cmd) ?: SshConnection(config, settings.trustedSnapshot()).use { c ->
                    c.connect()
                    c.exec(cmd)
                }
            }
        }
    }

    suspend fun shiftEvents(shift: Int): Result<List<ShiftEvent>>? {
        val config = settings.current().toConfig() ?: return null
        if (!policy.allowedNow()) return Result.failure(NoWifiException())
        return connectionMutex.withLock {
            runCatching {
                shiftEventsCache[shift]?.takeIf { it.first > System.currentTimeMillis() - 60_000 }?.let { return@runCatching it.second }
                val live = connection?.takeIf { it.isConnected }
                val text = if (live != null) live.exec(ReadOnlyCommands.shiftEvents(shift)) else {
                    SshConnection(config, settings.trustedSnapshot()).use { c ->
                        c.connect()
                        c.exec(ReadOnlyCommands.shiftEvents(shift))
                    }
                }
                LiveParsers.events(text).also { shiftEventsCache[shift] = System.currentTimeMillis() to it }
            }
        }
    }

    companion object {
        const val PUBLIC_LIVE = "https://golem.fjfi.cvut.cz/shifts/0/"
        private const val MAX_EVENTS = 500
        private const val MAX_SAMPLES = 1500
    }
}
