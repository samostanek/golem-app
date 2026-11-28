package app.golem.widget

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.TimeUnit
import app.golem.core.GolemApi
import app.golem.core.Shot
import app.golem.data.AppGraph

/** Fetches the latest shot and pushes it into every placed widget's Glance state. */
class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Notifications (new shot, module errors, session) and starting the session watcher.
        try {
            app.golem.notify.Notifier.createChannels(applicationContext)
            app.golem.notify.Watcher.periodic(applicationContext)
        } catch (e: Exception) {
            // never let notifications break the widget refresh
        }
        val ids = GlanceAppWidgetManager(applicationContext).getGlanceIds(GolemWidget::class.java)
        if (ids.isEmpty()) return Result.success()
        val api = AppGraph.get(applicationContext).api
        val shown = getAppWidgetState<Preferences>(applicationContext, PreferencesGlanceStateDefinition, ids.first())
        val latest = try {
            api.latestNumber()
        } catch (e: Exception) {
            null
        }
        // The same shot as shown, with its final status: nothing in it changes any more.
        if (latest != null && latest == shown[WidgetKeys.NUMBER] && shown[WidgetKeys.STALE] != true &&
            shown[WidgetKeys.STATUS] in FINAL && shown[WidgetKeys.TRACE_SHOT] == latest
        ) {
            for (id in ids) {
                updateAppWidgetState(applicationContext, PreferencesGlanceStateDefinition, id) { prefs ->
                    prefs.toMutablePreferences().apply {
                        this[WidgetKeys.FETCHED_AT] = System.currentTimeMillis()
                        this[WidgetKeys.REFRESHING] = false
                    }
                }
                GolemWidget().update(applicationContext, id)
            }
            return Result.success()
        }
        val shot = try {
            latest?.let { api.shot(it) }
        } catch (e: Exception) {
            null
        }

        // Traces only change with the shot number, so fetch them once per shot.
        // Ip is required for the plot; U_loop is drawn when available.
        val traceShot = shown[WidgetKeys.TRACE_SHOT]
        val needTrace = shot != null && traceShot != shot.number
        suspend fun traceOrNull(signal: String) = try {
            api.trace(shot!!.number, signal, shot.tStartMs, shot.tEndMs)
        } catch (e: Exception) {
            null
        }
        val (trace, uLoopTrace) = if (needTrace) {
            coroutineScope {
                val ip = async { traceOrNull("Ip") }
                val ul = async { traceOrNull("U_loop") }
                ip.await() to ul.await()
            }
        } else {
            null to null
        }

        for (id in ids) {
            updateAppWidgetState(applicationContext, PreferencesGlanceStateDefinition, id) { prefs ->
                prefs.toMutablePreferences().apply {
                    if (shot != null) writeShot(shot) else this[WidgetKeys.STALE] = true
                    if (trace != null) {
                        this[WidgetKeys.TRACE] = GolemApi.encode(trace)
                        if (uLoopTrace != null) this[WidgetKeys.TRACE_ULOOP] = GolemApi.encode(uLoopTrace)
                        else remove(WidgetKeys.TRACE_ULOOP)
                        this[WidgetKeys.TRACE_SHOT] = shot!!.number
                    } else if (needTrace) {
                        // New shot without a trace (yet): drop the old shot's plot, retry next run.
                        remove(WidgetKeys.TRACE)
                        remove(WidgetKeys.TRACE_ULOOP)
                        remove(WidgetKeys.TRACE_SHOT)
                    }
                    this[WidgetKeys.REFRESHING] = false
                }
            }
            GolemWidget().update(applicationContext, id)
        }
        return Result.success()
    }

    companion object {
        private const val PERIODIC = "golem-periodic"
        private const val NOW = "golem-now"

        private val FINAL = setOf(app.golem.core.ShotStatus.PLASMA.name, app.golem.core.ShotStatus.NO_PLASMA.name, app.golem.core.ShotStatus.ABORTED.name)

        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /**
         * The 15-minute check. With mobile data turned off it waits for an unmetered network, so
         * it doesn't even wake up for nothing on mobile data. UPDATE keeps the schedule and
         * applies a changed setting.
         */
        fun schedulePeriodic(context: Context, wifiOnly: Boolean = !AppGraph.get(context).dataPolicy.mobileDataAllowed.value) {
            val req = PeriodicWorkRequestBuilder<RefreshWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build(),
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        fun refreshNow(context: Context) {
            val req = OneTimeWorkRequestBuilder<RefreshWorker>().setConstraints(network).build()
            WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, req)
        }

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        }
    }
}

private fun MutablePreferences.writeShot(s: Shot) {
    this[WidgetKeys.NUMBER] = s.number
    this[WidgetKeys.STATUS] = s.status.name
    this[WidgetKeys.STALE] = false
    this[WidgetKeys.FETCHED_AT] = System.currentTimeMillis()
    fun <T> put(key: Preferences.Key<T>, v: T?) {
        if (v == null) remove(key) else this[key] = v
    }
    put(WidgetKeys.TIME, s.timeMillis)
    put(WidgetKeys.COMMENT, s.comment)
    put(WidgetKeys.IP_MAX, s.ipMaxKA)
    put(WidgetKeys.DURATION, s.durationMs)
    put(WidgetKeys.BT, s.btT)
    put(WidgetKeys.ULOOP, s.uLoopV)
    put(WidgetKeys.T_START, s.tStartMs)
    put(WidgetKeys.T_END, s.tEndMs)
    put(WidgetKeys.FLAT_START, s.flatStartMs)
    put(WidgetKeys.FLAT_END, s.flatEndMs)
    put(WidgetKeys.NE, s.neMean)
    put(WidgetKeys.GAS, s.gas)
    put(WidgetKeys.PRESSURE, s.pressureMPa)
    put(WidgetKeys.U_BT, s.uBtV)
    put(WidgetKeys.U_CD, s.uCdV)
    put(WidgetKeys.T_BT, s.tBtUs)
    put(WidgetKeys.T_CD, s.tCdUs)
}
