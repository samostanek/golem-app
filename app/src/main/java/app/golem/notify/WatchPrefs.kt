package app.golem.notify

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import app.golem.core.ErrorRule
import app.golem.data.golemStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** What to notify about, and what has been notified already. */
data class WatchSettings(
    val sessionStarted: Boolean = true,
    val newShots: Boolean = true,
    val moduleErrors: Boolean = true,
    val errorRules: Set<ErrorRule> = setOf(ErrorRule.PHASE_FAILED),
    /** Keep a foreground service watching while a shift/session is open. */
    val backgroundWatch: Boolean = true,
) {
    val anyNotifications: Boolean get() = sessionStarted || newShots || (moduleErrors && errorRules.isNotEmpty())
}

class WatchPrefs(context: Context) {
    private val store = context.applicationContext.golemStore

    private object K {
        val session = booleanPreferencesKey("notify_session")
        val shots = booleanPreferencesKey("notify_shots")
        val errors = booleanPreferencesKey("notify_errors")
        val rules = stringSetPreferencesKey("notify_error_rules")
        val background = booleanPreferencesKey("watch_background")
        val lastShot = intPreferencesKey("watch_last_shot")
        val lastSession = intPreferencesKey("watch_last_session")
        val lastErrorShot = intPreferencesKey("watch_last_error_shot")
        val stoppedSession = intPreferencesKey("watch_stopped_session")
    }

    val settings: Flow<WatchSettings> = store.data.map { it.toSettings() }

    suspend fun current(): WatchSettings = settings.first()

    suspend fun update(f: (WatchSettings) -> WatchSettings) {
        store.edit { p ->
            val s = f(p.toSettings())
            p[K.session] = s.sessionStarted
            p[K.shots] = s.newShots
            p[K.errors] = s.moduleErrors
            p[K.rules] = s.errorRules.map { it.name }.toSet()
            p[K.background] = s.backgroundWatch
        }
    }

    private fun Preferences.toSettings() = WatchSettings(
        sessionStarted = this[K.session] ?: true,
        newShots = this[K.shots] ?: true,
        moduleErrors = this[K.errors] ?: true,
        errorRules = this[K.rules]?.mapNotNull { n -> ErrorRule.entries.firstOrNull { it.name == n } }?.toSet() ?: setOf(ErrorRule.PHASE_FAILED),
        backgroundWatch = this[K.background] ?: true,
    )

    // Bookkeeping, so the periodic job and the service never notify the same thing twice.
    suspend fun lastShot(): Int = store.data.first()[K.lastShot] ?: 0
    suspend fun setLastShot(n: Int) = store.edit { it[K.lastShot] = n }
    suspend fun lastSession(): Int = store.data.first()[K.lastSession] ?: 0
    suspend fun setLastSession(n: Int) = store.edit { it[K.lastSession] = n }
    suspend fun lastErrorShot(): Int = store.data.first()[K.lastErrorShot] ?: 0
    suspend fun setLastErrorShot(n: Int) = store.edit { it[K.lastErrorShot] = n }

    /** The session the user stopped watching from the notification; not restarted for it. */
    suspend fun stoppedSession(): Int = store.data.first()[K.stoppedSession] ?: 0
    suspend fun setStoppedSession(n: Int) = store.edit { it[K.stoppedSession] = n }
}
